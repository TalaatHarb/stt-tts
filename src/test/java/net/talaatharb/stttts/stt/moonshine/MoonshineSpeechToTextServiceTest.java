package net.talaatharb.stttts.stt.moonshine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.nio.file.Files;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import net.talaatharb.stttts.audio.AudioClip;
import net.talaatharb.stttts.audio.WavIO;
import net.talaatharb.stttts.model.HuggingFaceDownloader;
import net.talaatharb.stttts.model.HuggingFaceDownloader.RemoteFile;
import net.talaatharb.stttts.model.ModelStore;
import net.talaatharb.stttts.model.Onnx;
import net.talaatharb.stttts.model.ProgressListener;
import net.talaatharb.stttts.service.TranscriptionRequest;

class MoonshineSpeechToTextServiceTest {
    @TempDir Path temp;
    private String previousClassPath;
    private boolean classPathChanged;

    @AfterEach
    void restoreClassPath() {
        if (classPathChanged) {
            if (previousClassPath == null) System.clearProperty("surefire.test.class.path");
            else System.setProperty("surefire.test.class.path", previousClassPath);
        }
    }

    @Test
    void selectsSupportedNativePlatforms() {
        assertEquals("win-x64", MoonshineSpeechToTextService.platform("Windows 11", "amd64"));
        assertEquals("osx-aarch64", MoonshineSpeechToTextService.platform("Darwin", "aarch64"));
        assertEquals("linux-x64", MoonshineSpeechToTextService.platform("Linux", "x86_64"));
        assertThrows(UnsupportedOperationException.class,
                () -> MoonshineSpeechToTextService.platform("Linux", "riscv64"));
    }

    @Test
    @EnabledIfSystemProperty(named = "stttts.integration", matches = "true")
    void transcribesSpeechAndIgnoresSilence() throws Exception {
        HuggingFaceDownloader downloader = new HuggingFaceDownloader();
        MoonshineSpeechToTextService service = new MoonshineSpeechToTextService(new ModelStore(temp), downloader);
        Onnx.env();
        if (Boolean.getBoolean("stttts.test.packaged")) {
            previousClassPath = System.getProperty("surefire.test.class.path");
            classPathChanged = true;
            System.setProperty("surefire.test.class.path",
                    Path.of("target", "stt-tts-1.0.0-jar-with-dependencies.jar").toAbsolutePath().toString());
        }
        Path wav = temp.resolve("sample.wav");
        downloader.download(new RemoteFile("csukuangfj/sherpa-onnx-moonshine-tiny-en-int8",
                "bf2b762c076d8ea61e2af0b3851c9564fb77552e", "test_wavs/0.wav", wav), ProgressListener.NONE);
        AudioClip audio = WavIO.read(wav).atSampleRate(16000);
        String text = service.transcribe(audio, new TranscriptionRequest("en", false),
                ProgressListener.NONE).text().toLowerCase(Locale.ROOT);
        assertTrue(service.isInstalled());
        assertTrue(text.contains("night") && text.contains("yellow"), text);
        assertEquals("", service.transcribe(new AudioClip(new float[32000], 16000),
                new TranscriptionRequest("en", false), ProgressListener.NONE).text());
        assertThrows(IllegalArgumentException.class, () -> service.transcribe(WavIO.read(wav),
                new TranscriptionRequest("en", true), ProgressListener.NONE));
        CountDownLatch partial = new CountDownLatch(1);
        var executor = Executors.newSingleThreadExecutor();
        try (var live = service.openLive(new TranscriptionRequest("en", false), ProgressListener.NONE)) {
            var result = executor.submit(() -> live.run(ProgressListener.NONE, value -> {
                if (!value.isBlank()) partial.countDown();
            }));
            try {
                AudioClip microphoneAudio = AudioClip.concat(16000, 1, List.of(audio, audio)).atSampleRate(48000);
                for (int offset = 0; offset < microphoneAudio.samples().length;) {
                    int count = Math.min(2048, microphoneAudio.samples().length - offset);
                    ByteBuffer pcm = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN);
                    for (int i = 0; i < count; i++) {
                        pcm.putShort((short) Math.round(microphoneAudio.samples()[offset + i] * 32767));
                    }
                    live.accept(pcm.array(), microphoneAudio.sampleRate());
                    offset += count;
                }
                assertTrue(partial.await(45, TimeUnit.SECONDS), "Expected text while recording");
            } finally {
                live.finish();
                result.get(45, TimeUnit.SECONDS);
            }
            String streamed = result.get().text().toLowerCase(Locale.ROOT);
            assertEquals(2, streamed.split("yellow", -1).length - 1, streamed);
        } finally {
            executor.shutdownNow();
        }
        Path nativeLibrary = temp.resolve("moonshine-tiny-en").resolve("runtime-2.0.1").resolve("native")
                .resolve(System.mapLibraryName("sherpa-onnx-jni"));
        Files.writeString(nativeLibrary, "corrupt");
        IOException error = assertThrows(IOException.class, () -> service.install(ProgressListener.NONE));
        assertTrue(error.getMessage().contains("Checksum mismatch"));
    }
}
