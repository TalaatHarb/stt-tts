package net.talaatharb.stttts.stt.sherpa;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarFile;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import net.talaatharb.stttts.audio.AudioClip;
import net.talaatharb.stttts.audio.WavIO;
import net.talaatharb.stttts.model.HuggingFaceDownloader;
import net.talaatharb.stttts.model.HuggingFaceDownloader.RemoteFile;
import net.talaatharb.stttts.model.ModelStore;
import net.talaatharb.stttts.model.ProgressListener;
import net.talaatharb.stttts.service.Language;
import net.talaatharb.stttts.service.LiveSpeechToTextService;
import net.talaatharb.stttts.service.SpeechServiceException;
import net.talaatharb.stttts.service.Transcription;
import net.talaatharb.stttts.service.TranscriptionRequest;

/** Shared isolated Sherpa-ONNX worker, VAD and runtime installation. */
public abstract class SherpaSpeechToTextService implements LiveSpeechToTextService {
    private static final String VERSION = "2.0.1";
    private static final String VAD_SHA256 = "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6";
    private static final Map<String, String> RUNTIME_SHA256 = Map.of(
            "linux-aarch64", "c09d51e7190f5b8bcc20cf0d25bcb2e66324737ace5ce9d678ae37b8c79d6c2f",
            "linux-x64", "744330a68a7024d9412f029c23b06f847b8444787c94e5118e0fdaf1b4b2cb3f",
            "osx-aarch64", "718a4ea4799341146ef9a0cc15daa70e6622ae4a16911952604035f396703499",
            "osx-x64", "617a6263b4793495ea6a5f882cfc5dbf9e57cf4ad1e126104bddf8cf90846f72",
            "win-arm64", "95a2a4fe4a368fb4d9f458f68fd8ed179f9f2c07bc448185633bc199066a38bb",
            "win-x64", "536f1c09025996a780b22f972b2e56e0e8b2064e1ceb534456ea7eba0a6ae4cd");
    private final Path directory;
    private final HuggingFaceDownloader downloader;
    private final String repo;
    private final String revision;
    private final String modelKind;
    private final List<String> modelFiles;

    protected SherpaSpeechToTextService(ModelStore store, HuggingFaceDownloader downloader, String id,
            String repo, String revision, String modelKind, List<String> modelFiles) {
        this.directory = store.directory(id);
        this.downloader = downloader;
        this.repo = repo;
        this.revision = revision;
        this.modelKind = modelKind;
        this.modelFiles = List.copyOf(modelFiles);
    }

    @Override public boolean supportsWordTimestamps() { return false; }

    public static String platform(String osName, String osArch) {
        String os = osName.toLowerCase(Locale.ROOT);
        String arch = osArch.toLowerCase(Locale.ROOT);
        String system = os.contains("mac") || os.contains("darwin") ? "osx" : os.contains("win") ? "win"
                : os.contains("linux") ? "linux" : null;
        String cpu = arch.equals("amd64") || arch.equals("x86_64") ? "x64"
                : arch.equals("aarch64") || arch.equals("arm64") ? ("win".equals(system) ? "arm64" : "aarch64")
                : null;
        if (system == null || cpu == null) {
            throw new UnsupportedOperationException("Sherpa runtime is unavailable for " + osName + " / " + osArch);
        }
        return system + "-" + cpu;
    }

    private Path nativeJar() {
        return directory.resolve("runtime-" + VERSION).resolve("sherpa-onnx-native-lib-"
                + platform(System.getProperty("os.name", ""), System.getProperty("os.arch", ""))
                + "-" + VERSION + ".jar");
    }

    private Path nativeDirectory() {
        return nativeJar().getParent().resolve("native");
    }

    private List<String> nativeLibraries() {
        return List.of(System.mapLibraryName("onnxruntime"), System.mapLibraryName("sherpa-onnx-jni"));
    }

    private List<RemoteFile> files() {
        List<RemoteFile> files = new ArrayList<>();
        for (String file : modelFiles) {
            files.add(new RemoteFile(repo, revision, file, directory.resolve(file)));
        }
        files.add(RemoteFile.url("https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/"
                + "silero_vad.onnx", directory.resolve("silero_vad.onnx")));
        Path nativeJar = nativeJar();
        files.add(RemoteFile.url("https://github.com/k2-fsa/sherpa-onnx/releases/download/v" + VERSION + "/"
                + nativeJar.getFileName(), nativeJar));
        return files;
    }

    @Override
    public boolean isInstalled() {
        try {
            return HuggingFaceDownloader.allPresent(files())
                    && nativeLibraries().stream().allMatch(name -> Files.isRegularFile(nativeDirectory().resolve(name)));
        } catch (UnsupportedOperationException e) {
            return false;
        }
    }

    @Override
    public void install(ProgressListener progress) throws IOException {
        try {
            downloader.ensure(files(), progress);
            verifyDigest(directory.resolve("silero_vad.onnx"), VAD_SHA256);
            verifyDigest(nativeJar(), RUNTIME_SHA256.get(platform(
                    System.getProperty("os.name", ""), System.getProperty("os.arch", ""))));
            extractNativeLibraries();
        } catch (UnsupportedOperationException e) {
            throw new IOException(e.getMessage(), e);
        }
    }

    private void extractNativeLibraries() throws IOException {
        String prefix = "sherpa-onnx/native/" + platform(
                System.getProperty("os.name", ""), System.getProperty("os.arch", "")) + "/";
        Files.createDirectories(nativeDirectory());
        try (JarFile jar = new JarFile(nativeJar().toFile())) {
            for (String name : nativeLibraries()) {
                var entry = jar.getJarEntry(prefix + name);
                if (entry == null) throw new IOException("Missing " + name + " in " + nativeJar());
                String expected;
                try (InputStream source = jar.getInputStream(entry)) {
                    expected = digest(source);
                }
                Path target = nativeDirectory().resolve(name);
                if (!Files.isRegularFile(target)) {
                    Path partial = target.resolveSibling(target.getFileName() + ".part");
                    try (InputStream source = jar.getInputStream(entry)) {
                        Files.copy(source, partial, StandardCopyOption.REPLACE_EXISTING);
                        Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING);
                    } catch (IOException e) {
                        Files.deleteIfExists(partial);
                        throw e;
                    }
                }
                verifyDigest(target, expected);
            }
        }
    }

    private static void verifyDigest(Path file, String expected) throws IOException {
        try (InputStream input = Files.newInputStream(file)) {
            if (!digest(input).equals(expected)) {
                throw new IOException("Checksum mismatch for " + file + "; remove the file and retry the download");
            }
        }
    }

    private static String digest(InputStream source) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream input = new DigestInputStream(source, digest)) {
                byte[] buffer = new byte[65536];
                while (input.read(buffer) != -1) { }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    @Override
    public Transcription transcribe(AudioClip audio, TranscriptionRequest request, ProgressListener progress) {
        if (audio.isEmpty()) throw new IllegalArgumentException("The recording is empty");
        String language = validateRequest(request);
        long start = System.nanoTime();
        try {
            install(progress.slice(0, 0.2));
            progress.update("Transcribing with " + displayName() + "...", -1);
            Path wav = Files.createTempFile("sherpa-stt-", ".wav");
            try {
                WavIO.write(audio.atSampleRate(16000), wav);
                String result = run(wav, language, progress);
                JsonNode json = new ObjectMapper().readTree(result.trim());
                if (json == null || !json.path("text").isTextual() || !json.path("language").isTextual()) {
                    throw new IOException("Unexpected " + displayName() + " output: " + result);
                }
                progress.update("Done", 1);
                String detected = json.path("language").asText("");
                return new Transcription(json.path("text").asText().strip(), detected.isEmpty() ? null : detected, List.of(),
                        Duration.ofNanos(System.nanoTime() - start));
            } finally {
                Files.deleteIfExists(wav);
            }
        } catch (IOException e) {
            throw new SpeechServiceException(displayName() + " transcription failed: " + e.getMessage(), e);
        }
    }

    @Override
    public LiveSession openLive(TranscriptionRequest request, ProgressListener progress) throws IOException {
        String language = validateRequest(request);
        install(progress);
        return new SherpaLiveSession(startWorker("--stream", language), displayName());
    }

    private String validateRequest(TranscriptionRequest request) {
        if (request.wordTimestamps()) {
            throw new IllegalArgumentException(displayName() + " does not provide word timestamps");
        }
        if (request.autoDetect()) {
            return languages().contains(Language.AUTO) ? "" : languages().get(0).code();
        }
        if (languages().stream().noneMatch(language -> language.code().equals(request.language()))) {
            throw new IllegalArgumentException(displayName() + " does not support language " + request.language());
        }
        return request.language();
    }

    private Process startWorker(String input, String language) throws IOException {
        Path javaExecutable = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows") ? "java.exe" : "java");
        if (!Files.isRegularFile(javaExecutable)) {
            throw new IOException("Java launcher not found at " + javaExecutable
                    + ". The bundled runtime must include the Java launcher for " + displayName() + ".");
        }
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"))
                + java.io.File.pathSeparator + nativeJar().toAbsolutePath();
        String apiJar = System.getProperty("stttts.sherpa.api.jar");
        if (apiJar != null && !apiJar.isBlank()) {
            Path api = Path.of(apiJar);
            if (!Files.isRegularFile(api)) {
                throw new IOException("Sherpa Java API not found at " + api);
            }
            classpath += java.io.File.pathSeparator + api.toAbsolutePath();
        }
        return new ProcessBuilder(javaExecutable.toString(), "-Dfile.encoding=UTF-8",
                "-Dsherpa_onnx.native.path=" + nativeDirectory().toAbsolutePath(),
                "-cp", classpath, SherpaWorker.class.getName(),
                directory.toAbsolutePath().toString(), modelKind, language, input).start();
    }

    private String run(Path wav, String language, ProgressListener progress) throws IOException {
        Process process = startWorker(wav.toAbsolutePath().toString(), language);
        CompletableFuture<String> out = read(process.getInputStream());
        CompletableFuture<String> err = read(process.getErrorStream());
        try {
            while (!process.waitFor(100, TimeUnit.MILLISECONDS)) {
                progress.checkCancelled();
            }
            String output = out.join();
            String error = err.join();
            if (process.exitValue() != 0) {
                throw new IOException(displayName() + " worker exited with code " + process.exitValue() + ": " + error.strip());
            }
            return output;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new java.util.concurrent.CancellationException(displayName() + " transcription interrupted");
        } catch (CompletionException e) {
            throw new IOException("Could not read " + displayName() + " worker output", e.getCause());
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private static CompletableFuture<String> read(InputStream input) {
        return CompletableFuture.supplyAsync(() -> {
            try (input) {
                return new String(input.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new CompletionException(e);
            }
        });
    }
}
