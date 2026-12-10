package net.talaatharb.stttts.stt.vosk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import net.talaatharb.stttts.audio.WavIO;
import net.talaatharb.stttts.audio.AudioClip;
import net.talaatharb.stttts.model.HuggingFaceDownloader;
import net.talaatharb.stttts.model.HuggingFaceDownloader.RemoteFile;
import net.talaatharb.stttts.model.ModelStore;
import net.talaatharb.stttts.model.ProgressListener;
import net.talaatharb.stttts.service.Transcription;
import net.talaatharb.stttts.service.TranscriptionRequest;

class VoskSpeechToTextServiceTest {
    @TempDir Path temp;

    @Test
    void accumulatesSegmentsAndWordTimes() throws Exception {
        StringBuilder text = new StringBuilder();
        List<Transcription.WordTiming> words = new ArrayList<>();
        VoskSpeechToTextService.appendResult(
                "{\"text\":\"one two\",\"result\":[{\"word\":\"one\",\"start\":0.2,\"end\":0.4,\"conf\":0.9}]}",
                text, words);
        VoskSpeechToTextService.appendResult("{\"text\":\"three\"}", text, words);
        assertEquals("one two three", text.toString());
        assertEquals(List.of(new Transcription.WordTiming("one", 0.2, 0.4, 0.9)), words);
        assertThrows(java.io.IOException.class,
                () -> VoskSpeechToTextService.appendResult("{}", text, words));
    }

    @Test
    @EnabledIfSystemProperty(named = "stttts.integration", matches = "true")
    void downloadsAndTranscribesWithWordTimes() throws Exception {
        HuggingFaceDownloader downloader = new HuggingFaceDownloader();
        Path wav = temp.resolve("test.wav");
        downloader.download(RemoteFile.url(
                "https://raw.githubusercontent.com/alphacep/vosk-api/master/python/example/test.wav", wav),
                ProgressListener.NONE);
        VoskSpeechToTextService service = new VoskSpeechToTextService(new ModelStore(temp), downloader);
        AudioClip audio = WavIO.read(wav).atSampleRate(16000);
        Transcription result = service.transcribe(audio, new TranscriptionRequest("en", true),
                ProgressListener.NONE);
        assertTrue(service.isInstalled());
        assertTrue(result.text().contains("one"), result.text());
        assertTrue(result.text().contains("zero"), result.text());
        assertTrue(!result.words().isEmpty());
        CountDownLatch partial = new CountDownLatch(1);
        var executor = Executors.newSingleThreadExecutor();
        try (VoskSpeechToTextService.LiveSession live = service.openLive(new TranscriptionRequest("en", true),
                ProgressListener.NONE)) {
            var streamedResult = executor.submit(() -> live.run(ProgressListener.NONE, value -> {
                if (!value.isBlank()) partial.countDown();
            }));
            try {
                float[] samples = audio.samples();
                for (int offset = 0; offset < samples.length;) {
                    int count = Math.min(2048, samples.length - offset);
                    ByteBuffer pcm = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN);
                    for (int i = 0; i < count; i++) {
                        pcm.putShort((short) Math.round(samples[offset + i] * 32767));
                    }
                    live.accept(pcm.array(), audio.sampleRate());
                    offset += count;
                }
                assertTrue(partial.await(30, TimeUnit.SECONDS), "Expected partial text before recording stops");
            } finally {
                live.finish();
                streamedResult.get(30, TimeUnit.SECONDS);
            }
            Transcription streamed = streamedResult.get(30, TimeUnit.SECONDS);
            assertEquals(result.text(), streamed.text());
            assertTrue(!streamed.words().isEmpty());
        } finally {
            executor.shutdownNow();
        }
    }
}
