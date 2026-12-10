package net.talaatharb.stttts.stt.whisper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import net.talaatharb.stttts.audio.AudioClip;
import net.talaatharb.stttts.audio.WavIO;
import net.talaatharb.stttts.model.HuggingFaceDownloader;
import net.talaatharb.stttts.model.HuggingFaceDownloader.RemoteFile;
import net.talaatharb.stttts.model.ModelStore;
import net.talaatharb.stttts.model.ProgressListener;
import net.talaatharb.stttts.service.SpeechRequest;
import net.talaatharb.stttts.service.TranscriptionRequest;
import net.talaatharb.stttts.tts.tinyvoca.CattDiacritizer;
import net.talaatharb.stttts.tts.tinyvoca.TinyVocaTextToSpeechService;

class WhisperSpeechToTextServiceTest {
    @TempDir Path temp;

    @Test
    void rejectsUnsupportedLanguageAndTimestampsBeforeInstallation() {
        var service = new WhisperSpeechToTextService(new ModelStore(temp), new HuggingFaceDownloader());
        AudioClip audio = new AudioClip(new float[16000], 16000);
        assertFalse(service.supportsWordTimestamps());
        assertThrows(IllegalArgumentException.class,
                () -> service.transcribe(audio, new TranscriptionRequest("ar", true), ProgressListener.NONE));
        assertThrows(IllegalArgumentException.class,
                () -> service.openLive(new TranscriptionRequest("fr", false), ProgressListener.NONE));
    }

    @Test
    @EnabledIfSystemProperty(named = "stttts.integration", matches = "true")
    void transcribesArabicAndEnglishInRecordedAndLiveModes() throws Exception {
        ModelStore store = new ModelStore(temp);
        HuggingFaceDownloader downloader = new HuggingFaceDownloader();
        var service = new WhisperSpeechToTextService(store, downloader);
        String oldClassPath = System.getProperty("surefire.test.class.path");
        try {
            if (Boolean.getBoolean("stttts.test.packaged")) {
                System.setProperty("surefire.test.class.path",
                        Path.of("target", "stt-tts-1.0.0-jar-with-dependencies.jar").toAbsolutePath().toString());
            }
            CattDiacritizer catt = new CattDiacritizer(store.directory("tiny-voca").resolve("catt"));
            AudioClip arabic;
            try (TinyVocaTextToSpeechService tts = new TinyVocaTextToSpeechService(store, downloader, catt, false)) {
                arabic = tts.synthesize(new SpeechRequest("مرحبًا بكم في القاهرة.", "a000", "ar", 1f),
                        ProgressListener.NONE);
            }
            var arabicResult = service.transcribe(arabic, new TranscriptionRequest("ar", false), ProgressListener.NONE);
            assertArabic(arabicResult.text());
            assertEquals("ar", arabicResult.language());
            var detected = service.transcribe(arabic, TranscriptionRequest.DEFAULT, ProgressListener.NONE);
            assertArabic(detected.text());
            assertEquals("ar", detected.language());
            assertEquals("", service.transcribe(new AudioClip(new float[32000], 16000),
                    TranscriptionRequest.DEFAULT, ProgressListener.NONE).text());

            Path wav = temp.resolve("english.wav");
            downloader.download(new RemoteFile("csukuangfj/sherpa-onnx-whisper-tiny",
                    "65176e2deb88badc814a94058666cadccc29b61c", "test_wavs/0.wav", wav), ProgressListener.NONE);
            String english = service.transcribe(WavIO.read(wav), new TranscriptionRequest("en", false),
                    ProgressListener.NONE).text().toLowerCase(Locale.ROOT);
            assertTrue(english.contains("night") && english.contains("yellow"), english);

            CountDownLatch partial = new CountDownLatch(1);
            var executor = Executors.newSingleThreadExecutor();
            try (var live = service.openLive(new TranscriptionRequest("ar", false), ProgressListener.NONE)) {
                var result = executor.submit(() -> live.run(ProgressListener.NONE, text -> {
                    if (!text.isBlank()) partial.countDown();
                }));
                try {
                    AudioClip microphoneAudio = AudioClip.concat(16000, 1, List.of(arabic.atSampleRate(16000),
                            arabic.atSampleRate(16000))).atSampleRate(48000);
                    for (int offset = 0; offset < microphoneAudio.samples().length;) {
                        int count = Math.min(2048, microphoneAudio.samples().length - offset);
                        ByteBuffer pcm = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN);
                        for (int i = 0; i < count; i++) {
                            pcm.putShort((short) Math.round(microphoneAudio.samples()[offset + i] * 32767));
                        }
                        live.accept(pcm.array(), microphoneAudio.sampleRate());
                        offset += count;
                    }
                    assertTrue(partial.await(90, TimeUnit.SECONDS), "Expected text while recording");
                } finally {
                    live.finish();
                }
                var liveResult = result.get(120, TimeUnit.SECONDS);
                assertArabic(liveResult.text());
                assertEquals("ar", liveResult.language());
            } finally {
                executor.shutdownNow();
            }
            assertTrue(service.isInstalled());
        } finally {
            if (oldClassPath == null) System.clearProperty("surefire.test.class.path");
            else System.setProperty("surefire.test.class.path", oldClassPath);
        }
    }

    private static void assertArabic(String text) {
        assertTrue(text.contains("القاهرة") || text.contains("القاهره"), text);
    }
}
