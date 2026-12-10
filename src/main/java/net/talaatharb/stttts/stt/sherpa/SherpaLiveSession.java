package net.talaatharb.stttts.stt.sherpa;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import net.talaatharb.stttts.audio.AudioClip;
import net.talaatharb.stttts.model.ProgressListener;
import net.talaatharb.stttts.service.LiveSpeechToTextService;
import net.talaatharb.stttts.service.Transcription;

final class SherpaLiveSession implements LiveSpeechToTextService.LiveSession {
    private static final int RATE = 16000;
    private record Chunk(byte[] data, int sampleRate) { }
    private final Process process;
    private final String modelName;
    private final BlockingQueue<Chunk> chunks = new ArrayBlockingQueue<>(512);
    private volatile boolean finished;
    private volatile boolean overflow;

    SherpaLiveSession(Process process, String modelName) {
        this.process = process;
        this.modelName = modelName;
    }

    @Override
    public void accept(byte[] audio, int sampleRate) {
        if (!finished && !chunks.offer(new Chunk(audio, sampleRate))) overflow = true;
    }

    @Override public void finish() { finished = true; }

    @Override
    public Transcription run(ProgressListener progress, Consumer<String> onPartial) throws IOException {
        long start = System.nanoTime();
        CompletableFuture<JsonNode> output = CompletableFuture.supplyAsync(() -> readOutput(onPartial));
        CompletableFuture<String> errors = CompletableFuture.supplyAsync(() -> {
            try (var input = new BufferedInputStream(process.getErrorStream())) {
                return new String(input.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new CompletionException(e);
            }
        });
        Thread watchdog = new Thread(() -> {
            while (process.isAlive()) {
                if (progress.isCancelled()) {
                    process.destroyForcibly();
                    return;
                }
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "sherpa-cancellation");
        watchdog.setDaemon(true);
        watchdog.start();
        try (DataOutputStream input = new DataOutputStream(new BufferedOutputStream(process.getOutputStream()))) {
            int sampleRate = 0;
            byte[] pending = null;
            int pendingSize = 0;
            while (!finished || !chunks.isEmpty()) {
                progress.checkCancelled();
                if (overflow) throw new IOException("Live transcription could not keep up with the microphone");
                if (output.isDone()) {
                    output.join();
                    throw new IOException(modelName + " worker stopped before recording ended");
                }
                Chunk chunk;
                try {
                    chunk = chunks.poll(100, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new CancellationException("Live transcription interrupted");
                }
                if (chunk == null) continue;
                if (sampleRate == 0) {
                    sampleRate = chunk.sampleRate();
                    if (sampleRate <= 0 || sampleRate > 192000) throw new IOException("Invalid microphone sample rate");
                    pending = new byte[sampleRate * 2];
                } else if (sampleRate != chunk.sampleRate()) {
                    throw new IOException("Microphone sample rate changed during recording");
                }
                if ((chunk.data().length & 1) != 0) throw new IOException("Incomplete microphone PCM sample");
                int offset = 0;
                while (offset < chunk.data().length) {
                    int count = Math.min(pending.length - pendingSize, chunk.data().length - offset);
                    System.arraycopy(chunk.data(), offset, pending, pendingSize, count);
                    pendingSize += count;
                    offset += count;
                    if (pendingSize == pending.length) {
                        send(input, pending, pendingSize, sampleRate);
                        pendingSize = 0;
                    }
                }
            }
            if (overflow) throw new IOException("Live transcription could not keep up with the microphone");
            if (pendingSize > 0) send(input, pending, pendingSize, sampleRate);
            input.writeInt(0);
            input.flush();
            while (!process.waitFor(100, TimeUnit.MILLISECONDS)) progress.checkCancelled();
            String error = errors.join();
            if (process.exitValue() != 0) {
                throw new IOException(modelName + " worker exited with code " + process.exitValue() + ": " + error.strip());
            }
            JsonNode result = output.join();
            String language = result.path("language").asText("");
            return new Transcription(result.path("text").asText(), language.isEmpty() ? null : language,
                    List.of(), Duration.ofNanos(System.nanoTime() - start));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CancellationException("Live transcription interrupted");
        } catch (IOException | CompletionException e) {
            progress.checkCancelled();
            if (process.isAlive()) process.destroyForcibly();
            String diagnostic;
            try {
                diagnostic = errors.join().strip();
            } catch (CompletionException readError) {
                e.addSuppressed(readError);
                diagnostic = "";
            }
            throw new IOException(modelName + " live transcription failed: " + e.getMessage()
                    + (diagnostic.isEmpty() ? "" : ": " + diagnostic), e);
        } finally {
            if (process.isAlive()) process.destroyForcibly();
            watchdog.interrupt();
        }
    }

    private static void send(DataOutputStream output, byte[] bytes, int length, int sampleRate) throws IOException {
        ByteBuffer pcm = ByteBuffer.wrap(bytes, 0, length).order(ByteOrder.LITTLE_ENDIAN);
        float[] samples = new float[length / 2];
        for (int i = 0; i < samples.length; i++) samples[i] = pcm.getShort() / 32768f;
        samples = new AudioClip(samples, sampleRate).atSampleRate(RATE).samples();
        if (samples.length == 0) return;
        output.writeInt(samples.length);
        for (float sample : samples) output.writeFloat(sample);
        output.flush();
    }

    private JsonNode readOutput(Consumer<String> onPartial) {
        ObjectMapper json = new ObjectMapper();
        JsonNode result = null;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                JsonNode message = json.readTree(line);
                if (message == null || !message.path("type").isTextual() || !message.path("text").isTextual()) {
                    throw new IOException("Unexpected " + modelName + " worker output: " + line);
                }
                switch (message.path("type").asText()) {
                    case "ready" -> { }
                    case "partial" -> onPartial.accept(message.path("text").asText());
                    case "final" -> {
                        if (!message.path("language").isTextual()) {
                            throw new IOException("Missing language in " + modelName + " worker output: " + line);
                        }
                        result = message;
                    }
                    default -> throw new IOException("Unknown " + modelName + " worker event: " + line);
                }
            }
            if (result == null) throw new IOException(modelName + " worker ended without a final transcript");
            return result;
        } catch (IOException e) {
            throw new CompletionException(e);
        }
    }

    @Override
    public void close() {
        finished = true;
        if (process.isAlive()) process.destroyForcibly();
    }
}
