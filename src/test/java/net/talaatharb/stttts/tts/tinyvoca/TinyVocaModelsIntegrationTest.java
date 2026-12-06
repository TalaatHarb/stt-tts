package net.talaatharb.stttts.tts.tinyvoca;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.junit.jupiter.api.Test;

import net.talaatharb.stttts.audio.AudioClip;
import net.talaatharb.stttts.model.HuggingFaceDownloader;
import net.talaatharb.stttts.model.ModelStore;
import net.talaatharb.stttts.model.ProgressListener;
import net.talaatharb.stttts.service.SpeechRequest;

class TinyVocaModelsIntegrationTest {
    @Test
    void synthesizesEnglishWithBothVoicesAndNoCatt() throws Exception {
        assumeTrue(Boolean.getBoolean("stttts.integration"), "integration tests disabled");
        ModelStore store = new ModelStore(ModelStore.defaultRoot());
        CattDiacritizer catt = new CattDiacritizer(store.directory("tiny-voca").resolve("catt"));
        try (TinyVocaTextToSpeechService english = new TinyVocaTextToSpeechService(store,
                new HuggingFaceDownloader(), catt, TinyVocaTextToSpeechService.Model.ENGLISH)) {
            String text = "Hello world, we have 42 apples.";
            AudioClip first = english.synthesize(new SpeechRequest(text, "a000", "en", 1f), ProgressListener.NONE);
            AudioClip second = english.synthesize(new SpeechRequest(text, "pm2", "en", 1f), ProgressListener.NONE);
            for (AudioClip audio : java.util.List.of(first, second)) {
                assertTrue(audio.sampleRate() == 24_000 && audio.samples().length > 1000);
                double peak = 0;
                for (float sample : audio.samples()) {
                    assertTrue(Float.isFinite(sample));
                    peak = Math.max(peak, Math.abs(sample));
                }
                assertTrue(peak > 0.001);
            }
            assertTrue(!java.util.Arrays.equals(first.samples(), second.samples()), "Voices must produce different audio");
            java.nio.file.Path dir = store.directory("tiny-voca-arabic-code-switching").resolve("phonemizer");
            var metadata = new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                    store.directory("tiny-voca-english").resolve("onnx").resolve("model.json").toFile());
            java.util.List<String> symbols = new java.util.ArrayList<>();
            metadata.path("symbols").forEach(s -> symbols.add(s.asText()));
            TinyVocaFrontend frontend = new TinyVocaFrontend(catt, symbols, dir.resolve("lexicon.tsv"),
                    dir.resolve("g2p.json"), dir.resolve("g2p.npz"), TinyVocaTextToSpeechService.Model.ENGLISH);
            assertArrayEquals(frontend.phonemize("42", ProgressListener.NONE).tokens(),
                    frontend.phonemize("forty two", ProgressListener.NONE).tokens());
            assertThrows(IllegalArgumentException.class, () -> frontend.phonemize("?!", ProgressListener.NONE));
        }
    }

    @Test
    void synthesizesArabicAndArabicEnglishTextWithThePublishedOnnxModels() throws Exception {
        assumeTrue(Boolean.getBoolean("stttts.integration"), "integration tests disabled");
        ModelStore store = new ModelStore(ModelStore.defaultRoot());
        HuggingFaceDownloader downloader = new HuggingFaceDownloader();
        CattDiacritizer catt = new CattDiacritizer(store.directory("tiny-voca").resolve("catt"));
        try (TinyVocaTextToSpeechService arabic = new TinyVocaTextToSpeechService(store, downloader, catt, false);
                TinyVocaTextToSpeechService codeSwitching = new TinyVocaTextToSpeechService(store, downloader, catt,
                        true)) {
            AudioClip msa = arabic.synthesize(new SpeechRequest("مرحبًا بكم في القاهرة.", "a000", "ar", 1f),
                    ProgressListener.NONE);
            assertTrue(msa.sampleRate() == 24_000 && msa.samples().length > 1_000);
            AudioClip mixed = codeSwitching.synthesize(
                    new SpeechRequest("اجتماع الـ team على Zoom، موعدنا الساعة 5G.", "arcs_female", "ar", 1f),
                    ProgressListener.NONE);
            assertTrue(mixed.sampleRate() == 24_000 && mixed.samples().length > 1_000);
            DizioneG2P g2p = DizioneG2P.load(
                    store.directory("tiny-voca-arabic-code-switching").resolve("phonemizer/g2p.json"),
                    store.directory("tiny-voca-arabic-code-switching").resolve("phonemizer/g2p.npz"));
            assertTrue(!g2p.phonemize("qzxv").isEmpty());
        }
    }
}
