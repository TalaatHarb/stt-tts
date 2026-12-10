package net.talaatharb.stttts.stt.sherpa;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.k2fsa.sherpa.onnx.OfflineModelConfig;
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizer;
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizerResult;
import com.k2fsa.sherpa.onnx.OfflineStream;
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig;
import com.k2fsa.sherpa.onnx.SileroVadModelConfig;
import com.k2fsa.sherpa.onnx.Vad;
import com.k2fsa.sherpa.onnx.VadModelConfig;

import net.talaatharb.stttts.audio.AudioClip;
import net.talaatharb.stttts.audio.WavIO;

/** Separate JVM keeps Sherpa's native ONNX Runtime independent of the desktop's CPU/DirectML runtime. */
public final class SherpaWorker {
    private static final int RATE = 16000;

    private SherpaWorker() {
    }

    public static void main(String[] args) throws Exception {
        System.setOut(new PrintStream(System.out, true, StandardCharsets.UTF_8));
        if (args.length != 4) throw new IllegalArgumentException("Expected model directory, model type, language and input");
        Path model = Path.of(args[0]);
        String kind = args[1];
        String language = args[2];
        var builder = OfflineModelConfig.builder()
                .setNumThreads(Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors())));
        if ("moonshine".equals(kind)) {
            builder.setMoonshine(OfflineMoonshineModelConfig.builder()
                    .setPreprocessor(model.resolve("preprocess.onnx").toString())
                    .setEncoder(model.resolve("encode.int8.onnx").toString())
                    .setCachedDecoder(model.resolve("cached_decode.int8.onnx").toString())
                    .setUncachedDecoder(model.resolve("uncached_decode.int8.onnx").toString()).build())
                    .setTokens(model.resolve("tokens.txt").toString());
        } else if ("whisper".equals(kind)) {
            builder.setWhisper(OfflineWhisperModelConfig.builder()
                    .setEncoder(model.resolve("tiny-encoder.int8.onnx").toString())
                    .setDecoder(model.resolve("tiny-decoder.int8.onnx").toString())
                    .setLanguage(language).setTask("transcribe").setTailPaddings(300).build())
                    .setTokens(model.resolve("tiny-tokens.txt").toString());
        } else {
            throw new IllegalArgumentException("Unsupported model type: " + kind);
        }
        OfflineModelConfig config = builder.build();
        OfflineRecognizer recognizer = new OfflineRecognizer(
                OfflineRecognizerConfig.builder().setOfflineModelConfig(config).build());
        try {
            SileroVadModelConfig silero = SileroVadModelConfig.builder()
                    .setModel(model.resolve("silero_vad.onnx").toString())
                    .setMinSpeechDuration(0.25f).setMinSilenceDuration(0.5f).setMaxSpeechDuration(15).build();
            Vad vad = new Vad(VadModelConfig.builder().setSileroVadModelConfig(silero).setDebug(false).build());
            try {
                if ("--stream".equals(args[3])) {
                    stream(vad, recognizer, language);
                } else {
                    AudioClip audio = WavIO.read(Path.of(args[3])).atSampleRate(RATE);
                    Transcript text = new Transcript(language);
                    float[] samples = audio.samples();
                    for (int offset = 0; offset < samples.length; offset += 512) {
                        vad.acceptWaveform(Arrays.copyOfRange(samples, offset, Math.min(offset + 512, samples.length)));
                        appendSegments(vad, recognizer, text);
                    }
                    vad.flush();
                    appendSegments(vad, recognizer, text);
                    System.out.println(new ObjectMapper().createObjectNode().put("text", text.text())
                            .put("language", text.language()));
                }
            } finally {
                vad.release();
            }
        } finally {
            recognizer.release();
        }
    }

    private static void appendSegments(Vad vad, OfflineRecognizer recognizer, Transcript text) {
        while (!vad.empty()) {
            float[] samples = vad.front().getSamples();
            text.append(decode(recognizer, samples));
            vad.pop();
        }
    }

    private static OfflineRecognizerResult decode(OfflineRecognizer recognizer, float[] samples) {
        OfflineStream stream = recognizer.createStream();
        try {
            stream.acceptWaveform(samples, RATE);
            recognizer.decode(stream);
            return recognizer.getResult(stream);
        } finally {
            stream.release();
        }
    }

    private static void append(StringBuilder text, String part) {
        part = part.strip();
        if (!part.isEmpty()) {
            if (text.length() > 0) text.append(' ');
            text.append(part);
        }
    }

    private static void emit(String type, String text, String language) {
        System.out.println(new ObjectMapper().createObjectNode().put("type", type).put("text", text)
                .put("language", language));
    }

    private static void stream(Vad vad, OfflineRecognizer recognizer, String language) throws Exception {
        Transcript committed = new Transcript(language);
        SampleBuffer pending = new SampleBuffer();
        long processed = 0;
        long lastPartial = 0;
        emit("ready", "", "");
        DataInputStream input = new DataInputStream(new BufferedInputStream(System.in));
        while (true) {
            int count = input.readInt();
            if (count == 0) break;
            if (count < 0 || count > RATE * 2) throw new IllegalArgumentException("Invalid audio chunk size");
            float[] chunk = new float[count];
            for (int i = 0; i < count; i++) chunk[i] = input.readFloat();
            for (int offset = 0; offset < count; offset += 512) {
                float[] frame = Arrays.copyOfRange(chunk, offset, Math.min(offset + 512, count));
                pending.add(frame);
                processed += frame.length;
                vad.acceptWaveform(frame);
                while (!vad.empty()) {
                    var segment = vad.front();
                    committed.append(decode(recognizer, segment.getSamples()));
                    pending.discardBefore(segment.getStart() + segment.getSamples().length);
                    vad.pop();
                    emit("partial", committed.text(), "");
                    lastPartial = processed;
                }
                if (!vad.isSpeechDetected()) {
                    pending.discardBefore(Math.max(0, processed - RATE));
                } else if (processed - lastPartial >= RATE * 2L && pending.size() >= RATE / 2) {
                    String partial = decode(recognizer, pending.samples()).getText();
                    StringBuilder combined = new StringBuilder(committed.text());
                    append(combined, partial);
                    emit("partial", combined.toString(), "");
                    lastPartial = processed;
                }
            }
        }
        vad.flush();
        appendSegments(vad, recognizer, committed);
        emit("final", committed.text(), committed.language());
    }

    private static final class Transcript {
        private final String requestedLanguage;
        private final StringBuilder text = new StringBuilder();
        private String detectedLanguage;
        private boolean mixed;

        Transcript(String requestedLanguage) { this.requestedLanguage = requestedLanguage; }

        void append(OfflineRecognizerResult result) {
            String part = result.getText().strip();
            if (part.isEmpty()) return;
            SherpaWorker.append(text, part);
            String language = result.getLang();
            if (language == null || language.isBlank()) mixed = true;
            else if (detectedLanguage == null) detectedLanguage = language;
            else if (!detectedLanguage.equals(language)) mixed = true;
        }

        String text() { return text.toString(); }
        String language() {
            if (!requestedLanguage.isEmpty()) return requestedLanguage;
            return mixed || detectedLanguage == null ? "" : detectedLanguage;
        }
    }

    private static final class SampleBuffer {
        private float[] data = new float[RATE * 2];
        private int size;
        private long start;

        void add(float[] samples) {
            if (size + samples.length > data.length) {
                data = Arrays.copyOf(data, Math.max(data.length * 2, size + samples.length));
            }
            System.arraycopy(samples, 0, data, size, samples.length);
            size += samples.length;
        }

        void discardBefore(long position) {
            int count = (int) Math.min(size, Math.max(0, position - start));
            System.arraycopy(data, count, data, 0, size - count);
            size -= count;
            start += count;
        }

        int size() { return size; }
        float[] samples() { return Arrays.copyOf(data, size); }
    }
}
