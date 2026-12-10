package net.talaatharb.stttts.stt.sherpa;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import net.talaatharb.stttts.audio.AudioClip;
import net.talaatharb.stttts.audio.WavIO;
import net.talaatharb.stttts.model.HuggingFaceDownloader;
import net.talaatharb.stttts.model.HuggingFaceDownloader.RemoteFile;
import net.talaatharb.stttts.model.ModelStore;
import net.talaatharb.stttts.model.ProgressListener;
import net.talaatharb.stttts.service.LiveSpeechToTextService;
import net.talaatharb.stttts.service.TranscriptionRequest;
import net.talaatharb.stttts.stt.moonshine.MoonshineSpeechToTextService;
import net.talaatharb.stttts.stt.whisper.WhisperSpeechToTextService;

/** Exercises workers from a jpackage launcher, rather than a Maven test JVM. */
@EnabledOnOs(OS.WINDOWS)
@EnabledIfSystemProperty(named = "stttts.portable.integration", matches = "true")
class PortableSherpaIntegrationTest {
    @TempDir Path temp;

    @Test
    void portableLauncherRunsBothSherpaModels() throws Exception {
        Path input = Files.createDirectories(temp.resolve("input"));
        Path jar = input.resolve("app.jar");
        Files.copy(Path.of("target", "stt-tts-1.0.0-jar-with-dependencies.jar"), jar,
                StandardCopyOption.REPLACE_EXISTING);
        Path testClasses = Path.of("target", "test-classes").toAbsolutePath();
        String probeClass = PortableSherpaIntegrationTest.class.getName() + "$Probe";
        String probeFile = probeClass.replace('.', java.io.File.separatorChar) + ".class";
        command(List.of(tool("jar"), "uf", jar.toString(), "-C", testClasses.toString(), probeFile), 60);
        Path output = Files.createDirectories(temp.resolve("output"));
        command(List.of(tool("jpackage"), "--type", "app-image", "--input", input.toString(),
                "--name", "SherpaProbe", "--main-jar", "app.jar", "--main-class", probeClass,
                "--win-console", "--jlink-options", "--strip-debug --no-header-files --no-man-pages",
                "--dest", output.toString()), 180);
        Path app = output.resolve("SherpaProbe");
        assertTrue(Files.isRegularFile(app.resolve("runtime").resolve("bin").resolve("java.exe")));
        Path result = temp.resolve("success.txt");
        command(List.of(app.resolve("SherpaProbe.exe").toString(), temp.resolve("models").toString(),
                temp.resolve("sample.wav").toString(), result.toString()), 600);
        assertEquals("ok", Files.readString(result));
    }

    private static String tool(String name) {
        return Path.of(System.getProperty("java.home"), "bin", name + ".exe").toString();
    }

    private void command(List<String> args, int timeoutSeconds) throws Exception {
        Path log = Files.createTempFile(temp, "command-", ".log");
        Process process = new ProcessBuilder(args).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IOException("Timed out: " + args.get(0));
        }
        assertEquals(0, process.exitValue(), () -> args.get(0) + ": " + readLog(log));
    }

    private static String readLog(Path log) {
        try {
            return Files.readString(log);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read process output", e);
        }
    }

    public static final class Probe {
        public static void main(String[] args) throws Exception {
            ModelStore store = new ModelStore(Path.of(args[0]));
            HuggingFaceDownloader downloader = new HuggingFaceDownloader();
            Path wav = Path.of(args[1]);
            downloader.download(new RemoteFile("csukuangfj/sherpa-onnx-whisper-tiny",
                    "65176e2deb88badc814a94058666cadccc29b61c", "test_wavs/0.wav", wav), ProgressListener.NONE);
            AudioClip audio = WavIO.read(wav).atSampleRate(16000);
            for (LiveSpeechToTextService service : List.of(
                    new MoonshineSpeechToTextService(store, downloader),
                    new WhisperSpeechToTextService(store, downloader))) {
                TranscriptionRequest request = new TranscriptionRequest("en", false);
                check(service.transcribe(audio, request, ProgressListener.NONE).text());
                try (var live = service.openLive(request, ProgressListener.NONE)) {
                    float[] samples = audio.samples();
                    for (int offset = 0; offset < samples.length;) {
                        int count = Math.min(16000, samples.length - offset);
                        ByteBuffer pcm = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN);
                        for (int i = 0; i < count; i++) {
                            pcm.putShort((short) Math.round(samples[offset + i] * 32767));
                        }
                        live.accept(pcm.array(), 16000);
                        offset += count;
                    }
                    live.finish();
                    check(live.run(ProgressListener.NONE, text -> { }).text());
                }
            }
            Files.writeString(Path.of(args[2]), "ok");
        }

        private static void check(String text) {
            String lower = text.toLowerCase(Locale.ROOT);
            if (!lower.contains("night") || !lower.contains("yellow")) {
                throw new IllegalStateException("Unexpected transcription: " + text);
            }
        }
    }
}
