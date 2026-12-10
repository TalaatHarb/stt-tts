package net.talaatharb.stttts.stt.sherpa;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import net.talaatharb.stttts.model.ProgressListener;

class SherpaLiveSessionTest {
    @Test
    void reportsWorkerFailureWithDiagnostic() throws Exception {
        try (SherpaLiveSession live = new SherpaLiveSession(worker("fail"), "Test")) {
            IOException error = assertThrows(IOException.class, () -> live.run(ProgressListener.NONE, text -> { }));
            assertTrue(error.getMessage().contains("fake worker failure"), error.getMessage());
        }
    }

    @Test
    void cancellationStopsWorkerEvenIfItDoesNotReadAudio() throws Exception {
        AtomicBoolean cancelled = new AtomicBoolean();
        ProgressListener progress = new ProgressListener() {
            @Override public void update(String message, double fraction) { }
            @Override public boolean isCancelled() { return cancelled.get(); }
        };
        var executor = Executors.newSingleThreadExecutor();
        try (SherpaLiveSession live = new SherpaLiveSession(worker("wait"), "Test")) {
            live.accept(new byte[32000], 16000);
            var task = executor.submit(() -> live.run(progress, text -> { }));
            Thread.sleep(500);
            cancelled.set(true);
            ExecutionException error = assertThrows(ExecutionException.class, () -> task.get(5, TimeUnit.SECONDS));
            assertInstanceOf(CancellationException.class, error.getCause());
        } finally {
            executor.shutdownNow();
        }
    }

    private static Process worker(String mode) throws IOException {
        String executable = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows") ? "java.exe" : "java")
                .toString();
        return new ProcessBuilder(executable, "-cp", System.getProperty("surefire.test.class.path"),
                FakeWorker.class.getName(), mode).start();
    }

    public static final class FakeWorker {
        public static void main(String[] args) throws Exception {
            if ("fail".equals(args[0])) {
                System.err.println("fake worker failure");
                System.exit(7);
            }
            Thread.sleep(30000);
        }
    }
}
