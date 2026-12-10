package net.talaatharb.stttts.stt.vosk;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import org.vosk.Model;
import org.vosk.Recognizer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.inject.Inject;
import com.google.inject.Singleton;

import net.talaatharb.stttts.audio.AudioClip;
import net.talaatharb.stttts.model.HuggingFaceDownloader;
import net.talaatharb.stttts.model.HuggingFaceDownloader.RemoteFile;
import net.talaatharb.stttts.model.ModelStore;
import net.talaatharb.stttts.model.ProgressListener;
import net.talaatharb.stttts.service.Language;
import net.talaatharb.stttts.service.SpeechServiceException;
import net.talaatharb.stttts.service.LiveSpeechToTextService;
import net.talaatharb.stttts.service.Transcription;
import net.talaatharb.stttts.service.TranscriptionRequest;

/** Offline English speech recognition using the compact Vosk model. */
@Singleton
public class VoskSpeechToTextService implements LiveSpeechToTextService {
    private static final String MODEL = "vosk-model-small-en-us-0.15";
    private static final String URL = "https://alphacephei.com/vosk/models/" + MODEL + ".zip";
    private static final int RATE = 16000;
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Path directory;
    private final HuggingFaceDownloader downloader;

    @Inject
    public VoskSpeechToTextService(ModelStore store, HuggingFaceDownloader downloader) {
        this.directory = store.directory("vosk");
        this.downloader = downloader;
    }

    @Override public String id() { return "vosk-small-en"; }
    @Override public String displayName() { return "Vosk Small (English)"; }
    @Override public String description() {
        return "English US speech recognition, 40 MB download; Apache 2.0. Runs locally on CPU.";
    }
    @Override public List<Language> languages() { return List.of(new Language("en", "English")); }

    private Path modelDirectory() { return directory.resolve(MODEL); }

    @Override
    public boolean isInstalled() {
        return Files.isRegularFile(modelDirectory().resolve(".installed"))
                && Files.isRegularFile(modelDirectory().resolve("am").resolve("final.mdl"))
                && Files.isRegularFile(modelDirectory().resolve("conf").resolve("model.conf"));
    }

    @Override
    public synchronized void install(ProgressListener progress) throws IOException {
        if (isInstalled()) {
            return;
        }
        Path archive = directory.resolve(MODEL + ".zip");
        downloader.ensure(List.of(RemoteFile.url(URL, archive)), progress.slice(0, 0.9));
        Path root = directory.toAbsolutePath().normalize();
        try (InputStream input = Files.newInputStream(archive); ZipInputStream zip = new ZipInputStream(input)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                progress.checkCancelled();
                Path target = root.resolve(entry.getName()).normalize();
                if (!target.startsWith(root.resolve(MODEL))) {
                    throw new IOException("Unexpected path in Vosk model archive: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(zip, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        } catch (IOException e) {
            Files.deleteIfExists(archive);
            throw e;
        }
        if (!Files.isRegularFile(modelDirectory().resolve("am").resolve("final.mdl"))
                || !Files.isRegularFile(modelDirectory().resolve("conf").resolve("model.conf"))) {
            Files.deleteIfExists(archive);
            throw new IOException("Vosk model archive is incomplete");
        }
        Files.writeString(modelDirectory().resolve(".installed"), MODEL);
        Files.deleteIfExists(archive);
        progress.update("Vosk model installed", 1);
    }

    @Override
    public Transcription transcribe(AudioClip audio, TranscriptionRequest request, ProgressListener progress) {
        if (audio.isEmpty()) {
            throw new IllegalArgumentException("The recording is empty");
        }
        if (!request.autoDetect() && !request.language().equals("en")) {
            throw new IllegalArgumentException("Vosk Small supports English only");
        }
        long start = System.nanoTime();
        try {
            install(progress.slice(0, 0.2));
            progress.update("Transcribing with Vosk...", -1);
            AudioClip converted = audio.atSampleRate(RATE);
            StringBuilder text = new StringBuilder();
            List<Transcription.WordTiming> words = new ArrayList<>();
            try (Model model = new Model(modelDirectory().toString());
                    Recognizer recognizer = new Recognizer(model, RATE)) {
                recognizer.setWords(request.wordTimestamps());
                float[] samples = converted.samples();
                byte[] bytes = new byte[8192];
                for (int offset = 0; offset < samples.length;) {
                    progress.checkCancelled();
                    int count = Math.min(bytes.length / 2, samples.length - offset);
                    for (int i = 0; i < count; i++) {
                        int value = Math.round(Math.max(-1f, Math.min(1f, samples[offset + i])) * 32767);
                        bytes[i * 2] = (byte) value;
                        bytes[i * 2 + 1] = (byte) (value >> 8);
                    }
                    if (recognizer.acceptWaveForm(bytes, count * 2)) {
                        appendResult(recognizer.getResult(), text, words);
                    }
                    offset += count;
                }
                appendResult(recognizer.getFinalResult(), text, words);
            }
            progress.update("Done", 1);
            return new Transcription(text.toString(), "en", words, Duration.ofNanos(System.nanoTime() - start));
        } catch (IOException e) {
            throw new SpeechServiceException("Vosk transcription failed: " + e.getMessage(), e);
        }
    }

    static void appendResult(String result, StringBuilder text, List<Transcription.WordTiming> words)
            throws IOException {
        JsonNode root = JSON.readTree(result);
        if (root == null || !root.path("text").isTextual()) {
            throw new IOException("Unexpected Vosk output: " + result);
        }
        String part = root.path("text").asText().trim();
        if (!part.isEmpty()) {
            if (text.length() > 0) text.append(' ');
            text.append(part);
        }
        for (JsonNode word : root.path("result")) {
            words.add(new Transcription.WordTiming(word.path("word").asText(), word.path("start").asDouble(),
                    word.path("end").asDouble(), word.path("conf").asDouble()));
        }
    }

    @Override
    public LiveSession openLive(TranscriptionRequest request, ProgressListener progress) throws IOException {
        if (!request.autoDetect() && !"en".equals(request.language())) {
            throw new IllegalArgumentException("Vosk Small supports English only");
        }
        install(progress);
        return new LiveSession(new Model(modelDirectory().toString()), request.wordTimestamps());
    }

    /** A single-producer microphone stream decoded by the caller's worker thread. */
    public static final class LiveSession implements LiveSpeechToTextService.LiveSession {
        private record Chunk(byte[] data, int sampleRate) { }
        private final Model model;
        private final boolean wordTimestamps;
        private final BlockingQueue<Chunk> chunks = new ArrayBlockingQueue<>(512);
        private volatile boolean finished;
        private volatile boolean overflow;

        private LiveSession(Model model, boolean wordTimestamps) {
            this.model = model;
            this.wordTimestamps = wordTimestamps;
        }

        public void accept(byte[] data, int sampleRate) {
            if (!finished && !chunks.offer(new Chunk(data, sampleRate))) {
                overflow = true;
            }
        }

        public void finish() {
            finished = true;
        }

        public Transcription run(ProgressListener progress, Consumer<String> onPartial) throws IOException {
            long start = System.nanoTime();
            StringBuilder text = new StringBuilder();
            List<Transcription.WordTiming> words = new ArrayList<>();
            Recognizer recognizer = null;
            int sampleRate = 0;
            try {
                while (!finished || !chunks.isEmpty()) {
                    progress.checkCancelled();
                    if (overflow) {
                        throw new IOException("Live transcription could not keep up with the microphone");
                    }
                    Chunk chunk;
                    try {
                        chunk = chunks.poll(100, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new java.util.concurrent.CancellationException("Live transcription interrupted");
                    }
                    if (chunk == null) continue;
                    if (recognizer == null) {
                        sampleRate = chunk.sampleRate();
                        recognizer = new Recognizer(model, sampleRate);
                        recognizer.setWords(wordTimestamps);
                    } else if (sampleRate != chunk.sampleRate()) {
                        throw new IOException("Microphone sample rate changed during recording");
                    }
                    if (recognizer.acceptWaveForm(chunk.data(), chunk.data().length)) {
                        appendResult(recognizer.getResult(), text, words);
                        onPartial.accept(text.toString());
                    } else {
                        JsonNode partial = JSON.readTree(recognizer.getPartialResult());
                        if (partial == null || !partial.path("partial").isTextual()) {
                            throw new IOException("Unexpected Vosk partial result");
                        }
                        String value = partial.path("partial").asText().trim();
                        onPartial.accept(text + (text.length() > 0 && !value.isEmpty() ? " " : "") + value);
                    }
                }
                if (overflow) throw new IOException("Live transcription could not keep up with the microphone");
                if (recognizer != null) appendResult(recognizer.getFinalResult(), text, words);
                return new Transcription(text.toString(), "en", words, Duration.ofNanos(System.nanoTime() - start));
            } finally {
                if (recognizer != null) recognizer.close();
            }
        }

        @Override public void close() {
            finished = true;
            model.close();
        }
    }
}
