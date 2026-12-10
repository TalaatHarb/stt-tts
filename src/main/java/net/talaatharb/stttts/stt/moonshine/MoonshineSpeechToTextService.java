package net.talaatharb.stttts.stt.moonshine;

import java.util.List;

import com.google.inject.Inject;
import com.google.inject.Singleton;

import net.talaatharb.stttts.model.HuggingFaceDownloader;
import net.talaatharb.stttts.model.ModelStore;
import net.talaatharb.stttts.service.Language;
import net.talaatharb.stttts.stt.sherpa.SherpaSpeechToTextService;

/** Moonshine Tiny English, using an isolated Sherpa-ONNX CPU runtime. */
@Singleton
public class MoonshineSpeechToTextService extends SherpaSpeechToTextService {
    @Inject
    public MoonshineSpeechToTextService(ModelStore store, HuggingFaceDownloader downloader) {
        super(store, downloader, "moonshine-tiny-en", "csukuangfj/sherpa-onnx-moonshine-tiny-en-int8",
                "bf2b762c076d8ea61e2af0b3851c9564fb77552e", "moonshine",
                List.of("preprocess.onnx", "encode.int8.onnx", "cached_decode.int8.onnx",
                        "uncached_decode.int8.onnx", "tokens.txt"));
    }

    @Override public String id() { return "moonshine-tiny-en"; }
    @Override public String displayName() { return "Moonshine Tiny (English)"; }
    @Override public String description() {
        return "English Moonshine Tiny int8, about 125 MB plus a platform runtime; MIT. CPU only.";
    }
    @Override public List<Language> languages() { return List.of(new Language("en", "English")); }
}
