package net.talaatharb.stttts.stt.whisper;

import java.util.List;

import com.google.inject.Inject;
import com.google.inject.Singleton;

import net.talaatharb.stttts.model.HuggingFaceDownloader;
import net.talaatharb.stttts.model.ModelStore;
import net.talaatharb.stttts.service.Language;
import net.talaatharb.stttts.stt.sherpa.SherpaSpeechToTextService;

/** Multilingual Whisper Tiny int8, using an isolated Sherpa-ONNX CPU runtime. */
@Singleton
public class WhisperSpeechToTextService extends SherpaSpeechToTextService {
    @Inject
    public WhisperSpeechToTextService(ModelStore store, HuggingFaceDownloader downloader) {
        super(store, downloader, "whisper-tiny-multilingual", "csukuangfj/sherpa-onnx-whisper-tiny",
                "65176e2deb88badc814a94058666cadccc29b61c", "whisper",
                List.of("tiny-encoder.int8.onnx", "tiny-decoder.int8.onnx", "tiny-tokens.txt"));
    }

    @Override public String id() { return "whisper-tiny-multilingual"; }
    @Override public String displayName() { return "Whisper Tiny (Arabic & English)"; }
    @Override public String description() {
        return "Multilingual Whisper Tiny int8 for Arabic and English, about 105 MB plus a platform runtime; MIT. CPU only.";
    }
    @Override public List<Language> languages() {
        return List.of(Language.AUTO, new Language("ar", "Arabic"), new Language("en", "English"));
    }
}
