package net.talaatharb.stttts.stt.sherpa;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

/** Runs the real worker through the same Maven JavaFX launch configuration as the desktop. */
@EnabledIfSystemProperty(named = "stttts.javafx.integration", matches = "true")
class JavaFxSherpaIntegrationTest {
    @TempDir Path temp;

    @Test
    void mavenLauncherRunsBothSherpaModels() throws Exception {
        String probeClass = PortableSherpaIntegrationTest.class.getName() + "$Probe";
        String classFile = probeClass.replace('.', java.io.File.separatorChar) + ".class";
        Path source = Path.of("target", "test-classes").resolve(classFile);
        Path target = Path.of("target", "classes").resolve(classFile);
        Files.createDirectories(target.getParent());
        Files.copy(source, target);
        try {
            Path result = temp.resolve("success.txt");
            String programArgs = quote(temp.resolve("models")) + " " + quote(temp.resolve("sample.wav"))
                    + " " + quote(result);
            List<String> command = new ArrayList<>();
            boolean windows = System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).startsWith("windows");
            if (windows) {
                command.add(System.getenv("ComSpec"));
                command.add("/c");
                command.add("mvn.cmd");
            } else {
                command.add("mvn");
            }
            command.add("javafx:run");
            command.add("-Djavafx.mainClass=" + probeClass);
            command.add("-Djavafx.args=" + programArgs);
            Path log = temp.resolve("maven.log");
            Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
            if (!process.waitFor(600, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("Maven JavaFX probe timed out");
            }
            assertEquals(0, process.exitValue(), () -> readLog(log));
            assertEquals("ok", Files.readString(result));
        } finally {
            Files.deleteIfExists(target);
        }
    }

    private static String quote(Path path) {
        return "\"" + path.toAbsolutePath() + "\"";
    }

    private static String readLog(Path log) {
        try {
            return Files.readString(log);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read Maven output", e);
        }
    }
}
