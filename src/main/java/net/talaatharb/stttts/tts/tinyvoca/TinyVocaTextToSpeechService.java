package net.talaatharb.stttts.tts.tinyvoca;

import java.io.IOException;
import java.nio.FloatBuffer;
import java.nio.LongBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import net.talaatharb.stttts.audio.AudioClip;
import net.talaatharb.stttts.model.HuggingFaceDownloader;
import net.talaatharb.stttts.model.HuggingFaceDownloader.RemoteFile;
import net.talaatharb.stttts.model.ModelStore;
import net.talaatharb.stttts.model.Onnx;
import net.talaatharb.stttts.model.ProgressListener;
import net.talaatharb.stttts.service.Language;
import net.talaatharb.stttts.service.SpeechRequest;
import net.talaatharb.stttts.service.SpeechServiceException;
import net.talaatharb.stttts.service.TextToSpeechService;
import net.talaatharb.stttts.service.Voice;

/** Java/ONNX Runtime TTS for the oddadmix Tiny-Voca models. */
public final class TinyVocaTextToSpeechService implements TextToSpeechService {
    public enum Model { ARABIC, CODE_SWITCHING, ENGLISH }
    private static final String ARABIC_REPO = "oddadmix/tiny-voca-arabic";
    private static final String ARABIC_REVISION = "a0123ed20dacf837d3fbfe686523bf563f4c5d84";
    private static final String CODE_SWITCH_REPO = "oddadmix/tiny-voca-arabic-code-switching";
    private static final String CODE_SWITCH_REVISION = "3b44d63ef4e4c81ba412dbeb81afed1ea909e807";
    private static final String ENGLISH_REPO = "oddadmix/tiny-voca-english";
    private static final String ENGLISH_REVISION = "fdc1245c29917d7fc71192ebf7103370ca2a3195";
    private static final int SAMPLE_RATE = 24_000;
    private static final int MAX_CHARS_PER_CHUNK = 120;
    private static final Language ARABIC = new Language("ar", "Arabic (Modern Standard)");
    private static final Language ENGLISH = new Language("en", "English");
    private static final Pattern SENTENCE_SPLIT = Pattern.compile("(?<=[.!?؟…])\\s+");

    private final Model model;
    private final Path directory;
    private final Path cattDirectory;
    private final Path lexiconFile;
    private final Path g2pConfig;
    private final Path g2pWeights;
    private final HuggingFaceDownloader downloader;
    private final CattDiacritizer catt;
    private final ObjectMapper json = new ObjectMapper();
    private OrtSession session;
    private TinyVocaFrontend frontend;
    private List<String> symbols;
    private List<String> modelVoices;

    public TinyVocaTextToSpeechService(ModelStore store, HuggingFaceDownloader downloader, CattDiacritizer catt,
            boolean codeSwitching) {
        this(store, downloader, catt, codeSwitching ? Model.CODE_SWITCHING : Model.ARABIC);
    }

    public TinyVocaTextToSpeechService(ModelStore store, HuggingFaceDownloader downloader, CattDiacritizer catt,
            Model model) {
        this.model = java.util.Objects.requireNonNull(model);
        this.downloader = downloader;
        this.catt = catt;
        this.directory = store.directory(id());
        this.cattDirectory = store.directory("tiny-voca").resolve("catt");
        Path phonemizer = store.directory("tiny-voca-arabic-code-switching").resolve("phonemizer");
        this.lexiconFile = phonemizer.resolve("lexicon.tsv");
        this.g2pConfig = phonemizer.resolve("g2p.json");
        this.g2pWeights = phonemizer.resolve("g2p.npz");
    }

    @Override
    public String id() {
        return switch (model) {
            case ARABIC -> "tiny-voca-arabic";
            case CODE_SWITCHING -> "tiny-voca-arabic-code-switching";
            case ENGLISH -> "tiny-voca-english";
        };
    }

    @Override
    public String displayName() {
        return switch (model) {
            case ARABIC -> "Tiny-Voca Arabic (MSA)";
            case CODE_SWITCHING -> "Tiny-Voca Arabic + English (code-switching)";
            case ENGLISH -> "Tiny-Voca English";
        };
    }

    @Override
    public String description() {
        return switch (model) {
            case ARABIC -> "Compact 24 kHz Modern Standard Arabic TTS; one synthetic voice. Apache-2.0.";
            case CODE_SWITCHING -> "Compact 24 kHz Arabic/English code-switching TTS; synthetic male and female voices. Apache-2.0.";
            case ENGLISH -> "Compact 24 kHz English TTS; eight synthetic voices. Apache-2.0.";
        };
    }

    @Override
    public List<Language> languages() {
        return switch (model) {
            case ARABIC -> List.of(ARABIC);
            case CODE_SWITCHING -> List.of(ARABIC, ENGLISH);
            case ENGLISH -> List.of(ENGLISH);
        };
    }

    @Override
    public List<Voice> voices() {
        return switch (model) {
            case ARABIC -> List.of(new Voice("a000", "MSA synthetic voice", "ar", null));
            case CODE_SWITCHING -> List.of(new Voice("arcs_female", "Female", null, "F"),
                    new Voice("arcs_male", "Male", null, "M"));
            case ENGLISH -> List.of(new Voice("a000", "Assistant (female)", "en", "F"),
                    new Voice("am6", "Assistant (male)", "en", "M"),
                    new Voice("nf2", "News (female)", "en", "F"), new Voice("nm2", "News (male)", "en", "M"),
                    new Voice("sf1", "Story (female)", "en", "F"), new Voice("sm3", "Story (male)", "en", "M"),
                    new Voice("pf4", "Promo (female)", "en", "F"), new Voice("pm2", "Promo (male)", "en", "M"));
        };
    }

    private List<RemoteFile> modelFiles() {
        String repo = switch (model) {
            case ARABIC -> ARABIC_REPO;
            case CODE_SWITCHING -> CODE_SWITCH_REPO;
            case ENGLISH -> ENGLISH_REPO;
        };
        String revision = switch (model) {
            case ARABIC -> ARABIC_REVISION;
            case CODE_SWITCHING -> CODE_SWITCH_REVISION;
            case ENGLISH -> ENGLISH_REVISION;
        };
        List<RemoteFile> files = new ArrayList<>();
        files.add(new RemoteFile(repo, revision, "onnx/model.onnx", directory.resolve("onnx").resolve("model.onnx")));
        files.add(new RemoteFile(repo, revision, "onnx/model.json", directory.resolve("onnx").resolve("model.json")));
        if (model != Model.ARABIC) {
            files.add(new RemoteFile(repo, revision, "phonemizer/lexicon.tsv", lexiconFile));
            files.add(new RemoteFile(repo, revision, "phonemizer/g2p.json", g2pConfig));
            files.add(new RemoteFile(repo, revision, "phonemizer/g2p.npz", g2pWeights));
        }
        return files;
    }

    @Override
    public boolean isInstalled() {
        return HuggingFaceDownloader.allPresent(modelFiles())
                && (model == Model.ENGLISH || CattDiacritizer.isInstalled(cattDirectory));
    }

    @Override
    public void install(ProgressListener progress) throws IOException {
        downloader.ensure(modelFiles(), progress.slice(0, model == Model.ENGLISH ? 1 : 0.35));
        if (model != Model.ENGLISH) {
            catt.install(downloader, progress.slice(0.35, 1));
        }
    }

    @Override
    public synchronized AudioClip synthesize(SpeechRequest request, ProgressListener progress) {
        String voice = request.voiceId() == null ? defaultVoice() : request.voiceId();
        if (voices().stream().noneMatch(v -> v.id().equals(voice))) {
            throw new IllegalArgumentException("Unknown Tiny-Voca voice '" + voice + "'");
        }
        try {
            install(progress.slice(0, 0.3));
            load();
            int voiceIndex = modelVoices.indexOf(voice);
            if (voiceIndex < 0) {
                throw new IOException("Model metadata does not contain voice '" + voice + "'");
            }
            List<AudioClip> clips = new ArrayList<>();
            List<String> chunks = chunks(request.text());
            for (int i = 0; i < chunks.size(); i++) {
                progress.checkCancelled();
                progress.update(String.format("Preparing Tiny-Voca part %d of %d", i + 1, chunks.size()),
                        0.3 + 0.2 * i / chunks.size());
                TinyVocaFrontend.Sequence sequence = frontend.phonemize(chunks.get(i),
                        progress.slice(0.3 + 0.2 * i / chunks.size(), 0.5 + 0.2 * i / chunks.size()));
                progress.update(String.format("Synthesizing Tiny-Voca part %d of %d", i + 1, chunks.size()),
                        0.5 + 0.5 * i / chunks.size());
                clips.add(infer(sequence, voiceIndex, request.speed()));
            }
            progress.update("Done", 1);
            return AudioClip.concat(SAMPLE_RATE, 0.12, clips);
        } catch (IOException | OrtException e) {
            throw new SpeechServiceException("Tiny-Voca synthesis failed: " + e.getMessage(), e);
        }
    }

    private void load() throws IOException, OrtException {
        if (session != null) {
            return;
        }
        JsonNode metadata = json.readTree(directory.resolve("onnx").resolve("model.json").toFile());
        JsonNode symbolNodes = metadata.path("symbols");
        symbols = new ArrayList<>(symbolNodes.size());
        symbolNodes.forEach(item -> symbols.add(item.asText()));
        modelVoices = new ArrayList<>();
        metadata.path("voices").forEach(item -> modelVoices.add(item.asText()));
        int sampleRate = metadata.path("sample_rate").asInt();
        if (sampleRate != SAMPLE_RATE || symbols.isEmpty() || modelVoices.isEmpty()) {
            throw new IOException("Unexpected Tiny-Voca ONNX metadata");
        }
        OrtSession loaded = Onnx.open(directory.resolve("onnx").resolve("model.onnx"));
        try {
            frontend = new TinyVocaFrontend(catt, symbols, model == Model.ARABIC ? null : lexiconFile, g2pConfig,
                    g2pWeights, model);
        } catch (IOException | RuntimeException e) {
            Onnx.closeQuietly(loaded);
            throw e;
        }
        session = loaded;
    }

    private AudioClip infer(TinyVocaFrontend.Sequence sequence, int voice, float speed) throws OrtException {
        try (OnnxTensor tokens = OnnxTensor.createTensor(Onnx.env(), LongBuffer.wrap(sequence.tokens()),
                new long[] {1, sequence.tokens().length});
                OnnxTensor stress = OnnxTensor.createTensor(Onnx.env(), LongBuffer.wrap(sequence.stress()),
                        new long[] {1, sequence.stress().length});
                OnnxTensor voiceTensor = OnnxTensor.createTensor(Onnx.env(), new long[] {voice});
                OnnxTensor speedTensor = OnnxTensor.createTensor(Onnx.env(), new float[] {speed});
                OnnxTensor pitchShift = OnnxTensor.createTensor(Onnx.env(), new float[] {0});
                OnnxTensor pitchRange = OnnxTensor.createTensor(Onnx.env(), new float[] {1});
                OrtSession.Result result = session.run(Map.of("tokens", tokens, "stress", stress, "voice", voiceTensor,
                        "speed", speedTensor, "pitch_shift", pitchShift, "pitch_range", pitchRange))) {
            FloatBuffer buffer = ((OnnxTensor) result.get(0)).getFloatBuffer();
            float[] samples = new float[buffer.remaining()];
            buffer.get(samples);
            return new AudioClip(samples, SAMPLE_RATE);
        }
    }

    private static List<String> chunks(String text) {
        List<String> chunks = new ArrayList<>();
        for (String sentence : SENTENCE_SPLIT.split(text.trim())) {
            String remaining = sentence.trim();
            while (remaining.length() > MAX_CHARS_PER_CHUNK) {
                int split = remaining.lastIndexOf(' ', MAX_CHARS_PER_CHUNK);
                if (split < MAX_CHARS_PER_CHUNK / 2) {
                    split = MAX_CHARS_PER_CHUNK;
                }
                chunks.add(remaining.substring(0, split).trim());
                remaining = remaining.substring(split).trim();
            }
            if (!remaining.isEmpty()) {
                chunks.add(remaining);
            }
        }
        if (chunks.isEmpty()) {
            throw new IllegalArgumentException("Enter some text to speak");
        }
        return chunks;
    }

    private String defaultVoice() {
        return model == Model.CODE_SWITCHING ? "arcs_female" : "a000";
    }

    @Override
    public synchronized void close() {
        Onnx.closeQuietly(session);
        session = null;
        frontend = null;
        symbols = null;
        modelVoices = null;
        if (model != Model.ENGLISH) {
            catt.close();
        }
    }
}
