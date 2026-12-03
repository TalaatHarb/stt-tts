package net.talaatharb.stttts.tts.tinyvoca;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.junit.jupiter.api.Test;

import net.talaatharb.stttts.audio.AudioClip;
import net.talaatharb.stttts.model.HuggingFaceDownloader;
import net.talaatharb.stttts.model.ModelStore;
import net.talaatharb.stttts.model.ProgressListener;
import net.talaatharb.stttts.service.SpeechRequest;

class TinyVocaModelsIntegrationTest {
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
