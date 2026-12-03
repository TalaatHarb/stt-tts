package net.talaatharb.stttts.tts.tinyvoca;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.LongBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import ai.onnxruntime.OnnxJavaType;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import com.google.inject.Singleton;
import net.talaatharb.stttts.model.HuggingFaceDownloader;
import net.talaatharb.stttts.model.HuggingFaceDownloader.RemoteFile;
import net.talaatharb.stttts.model.Onnx;
import net.talaatharb.stttts.model.ProgressListener;

/** Java/ONNX Runtime inference for CATT's Apache-2.0 Arabic diacritizer. */
@Singleton
public final class CattDiacritizer implements AutoCloseable {
    private static final String MODEL_ZIP =
            "https://github.com/abjadai/catt/releases/download/v2/ed_model_onnx.zip";
    private static final List<String> LETTERS = List.of("<PAD>", "<BOS>", "<EOS>", " ", "$", "&", "'", "*", "<",
            ">", "A", "D", "E", "H", "S", "T", "Y", "Z", "b", "d", "f", "g", "h", "j", "k", "l", "m", "n",
            "p", "q", "r", "s", "t", "v", "w", "x", "y", "z", "|", "}", "<MASK>");
    private static final List<String> TAGS = List.of("<PAD>", "<BOS>", "<EOS>", "<NT>", "<SD>", "<SDD>", "<SF>",
            "<SFF>", "<SK>", "<SKK>", "F", "K", "N", "a", "i", "o", "u", "~");
    private static final Map<Integer, Integer> ARABIC_TO_BUCKWALTER = arabicToBuckwalter();
    private static final Map<Integer, Integer> BUCKWALTER_TO_ARABIC = buckwalterToArabic();
    private static final String[] MARKS = {"", "", "", "", "ُّ", "ٌّ", "َّ", "ًّ", "ّ", "ٍّ", "ً", "ٍ", "ٌ",
            "َ", "ِ", "ْ", "ُ", "ّ"};

    private final Path directory;
    private OrtSession encoder;
    private OrtSession decoder;

    public CattDiacritizer(Path directory) {
        this.directory = directory;
    }

    static List<RemoteFile> files(Path directory) {
        return List.of(RemoteFile.url(MODEL_ZIP, directory.resolve("ed_model_onnx.zip")));
    }

    static boolean isInstalled(Path directory) {
        return Files.isRegularFile(directory.resolve("encoder.onnx"))
                && Files.isRegularFile(directory.resolve("decoder.onnx"));
    }

    void install(HuggingFaceDownloader downloader, ProgressListener progress) throws IOException {
        if (isInstalled(directory)) {
            return;
        }
        RemoteFile archive = files(directory).get(0);
        downloader.ensure(List.of(archive), progress.slice(0, 0.85));
        Files.createDirectories(directory);
        try (InputStream input = Files.newInputStream(archive.target()); ZipInputStream zip = new ZipInputStream(input)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String name = Path.of(entry.getName()).getFileName().toString();
                if (entry.isDirectory() || !(name.equals("encoder.onnx") || name.equals("decoder.onnx"))) {
                    continue;
                }
                Files.copy(zip, directory.resolve(name), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                zip.closeEntry();
            }
        } catch (IOException e) {
            Files.deleteIfExists(directory.resolve("encoder.onnx"));
            Files.deleteIfExists(directory.resolve("decoder.onnx"));
            throw new IOException("Could not extract the CATT diacritizer models", e);
        }
        Files.deleteIfExists(archive.target());
        if (!isInstalled(directory)) {
            throw new IOException("The CATT model archive did not contain encoder.onnx and decoder.onnx");
        }
        progress.update("Arabic diacritizer ready", 1);
    }

    synchronized String diacritize(String text, ProgressListener progress) throws OrtException, IOException {
        String cleaned = clean(text);
        if (cleaned.isEmpty()) {
            return "";
        }
        load();
        int[] source = encode(cleaned);
        int length = source.length;
        long[] sourceIds = new long[length];
        for (int i = 0; i < length; i++) {
            sourceIds[i] = source[i];
        }
        boolean[] sourceMask = new boolean[length * length];
        java.util.Arrays.fill(sourceMask, true);
        long[] targets = {1};
        try (OnnxTensor src = OnnxTensor.createTensor(Onnx.env(), LongBuffer.wrap(sourceIds), new long[] {1, length});
                OnnxTensor srcMask = boolTensor(sourceMask, new long[] {1, 1, length, length});
                OrtSession.Result encoded = encoder.run(Map.of("src", src, "src_mask", srcMask))) {
            OnnxTensor encodedSource = (OnnxTensor) encoded.get(0);
            for (int position = 1; position < length; position++) {
                progress.checkCancelled();
                int targetLength = targets.length;
                boolean[] cross = new boolean[targetLength * length];
                boolean[] targetMask = new boolean[targetLength * targetLength];
                for (int row = 0; row < targetLength; row++) {
                    for (int col = 0; col < length; col++) {
                        cross[row * length + col] = source[col] != 0;
                    }
                    for (int col = 0; col <= row; col++) {
                        targetMask[row * targetLength + col] = true;
                    }
                }
                try (OnnxTensor trg = OnnxTensor.createTensor(Onnx.env(), LongBuffer.wrap(targets),
                        new long[] {1, targetLength});
                        OnnxTensor trgMask = boolTensor(targetMask, new long[] {1, 1, targetLength, targetLength});
                        OnnxTensor crossMask = boolTensor(cross, new long[] {1, 1, targetLength, length});
                        OrtSession.Result result = decoder.run(Map.of("trg", trg, "enc_src", encodedSource,
                                "trg_mask", trgMask, "src_trg_mask", crossMask))) {
                    if (source[position] == LETTERS.indexOf(" ")) {
                        targets = append(targets, 3);
                    } else {
                        var tensor = (OnnxTensor) result.get(0);
                        var logitsBuffer = tensor.getFloatBuffer();
                        float[] logits = new float[logitsBuffer.remaining()];
                        logitsBuffer.get(logits);
                        int vocabSize = (int) tensor.getInfo().getShape()[2];
                        int offset = (targetLength - 1) * vocabSize;
                        int best = 0;
                        for (int i = 1; i < vocabSize; i++) {
                            if (logits[offset + i] > logits[offset + best]) {
                                best = i;
                            }
                        }
                        targets = append(targets, best);
                    }
                }
            }
        }
        return decode(source, targets);
    }

    private void load() throws IOException, OrtException {
        if (encoder == null || decoder == null) {
            close();
            OrtSession newEncoder = Onnx.open(directory.resolve("encoder.onnx"));
            try {
                decoder = Onnx.open(directory.resolve("decoder.onnx"));
            } catch (OrtException | RuntimeException e) {
                Onnx.closeQuietly(newEncoder);
                throw e;
            }
            encoder = newEncoder;
        }
    }

    private static OnnxTensor boolTensor(boolean[] values, long[] shape) throws OrtException {
        ByteBuffer data = ByteBuffer.allocateDirect(values.length).order(ByteOrder.nativeOrder());
        for (boolean value : values) {
            data.put((byte) (value ? 1 : 0));
        }
        data.flip();
        return OnnxTensor.createTensor(Onnx.env(), data, shape, OnnxJavaType.BOOL);
    }

    private static String clean(String text) {
        StringBuilder out = new StringBuilder();
        boolean space = true;
        for (int cp : text.codePoints().toArray()) {
            if (cp == 0x0640 || cp == 0x0671) {
                if (cp == 0x0671) {
                    out.appendCodePoint(0x0627);
                    space = false;
                }
            } else if (cp >= 0x0621 && cp <= 0x063a || cp >= 0x0641 && cp <= 0x064a || cp == ' ') {
                if (cp == ' ') {
                    if (!space) {
                        out.append(' ');
                    }
                    space = true;
                } else {
                    out.appendCodePoint(cp);
                    space = false;
                }
            } else if (isHaraka(cp)) {
                continue;
            } else if (!space) {
                out.append(' ');
                space = true;
            }
        }
        return out.toString().trim();
    }

    private static int[] encode(String text) throws IOException {
        Map<Integer, Integer> ids = new HashMap<>();
        for (int i = 0; i < LETTERS.size(); i++) {
            ids.put((int) LETTERS.get(i).charAt(0), i);
        }
        List<Integer> encoded = new ArrayList<>();
        encoded.add(1);
        for (int cp : text.codePoints().toArray()) {
            Integer bw = cp == ' ' ? (int) ' ' : ARABIC_TO_BUCKWALTER.get(cp);
            if (bw == null) {
                throw new IOException("Unsupported Arabic character for CATT: U+" + Integer.toHexString(cp));
            }
            Integer token = ids.get(bw);
            if (token == null) {
                throw new IOException("Unsupported CATT token: " + (char) bw.intValue());
            }
            encoded.add(token);
        }
        encoded.add(2);
        return encoded.stream().mapToInt(Integer::intValue).toArray();
    }

    private static boolean isHaraka(int cp) {
        return cp >= 0x064b && cp <= 0x0652 || cp == 0x0670;
    }

    private static String decode(int[] source, long[] target) {
        StringBuilder out = new StringBuilder();
        for (int i = 1; i < source.length - 1 && i < target.length; i++) {
            int bw = LETTERS.get(source[i]).charAt(0);
            int cp = BUCKWALTER_TO_ARABIC.getOrDefault(bw, bw);
            out.appendCodePoint(cp);
            int tag = (int) target[i];
            if (tag >= 0 && tag < MARKS.length) {
                out.append(MARKS[tag]);
            }
        }
        return out.toString();
    }

    private static long[] append(long[] values, long value) {
        long[] result = java.util.Arrays.copyOf(values, values.length + 1);
        result[values.length] = value;
        return result;
    }

    private static Map<Integer, Integer> arabicToBuckwalter() {
        Map<Integer, Integer> map = new HashMap<>();
        String arabic = "ءآأؤإئابةتثجحخدذرزسشصضطظعغـفقكلمنهوىيًٌٍَُِّْٰٱ";
        String buck = "'|>&<}AbptvjHxd*rzs$SDTZEg_fqklmnhwYyFNKaiu~o`{";
        int[] letters = arabic.codePoints().toArray();
        int[] symbols = buck.codePoints().toArray();
        for (int i = 0; i < Math.min(letters.length, symbols.length); i++) {
            map.put(letters[i], symbols[i]);
        }
        return map;
    }

    private static Map<Integer, Integer> buckwalterToArabic() {
        Map<Integer, Integer> map = new HashMap<>();
        arabicToBuckwalter().forEach((arabic, buck) -> map.put(buck, arabic));
        return map;
    }

    @Override
    public synchronized void close() {
        Onnx.closeQuietly(encoder, decoder);
        encoder = null;
        decoder = null;
    }
}
