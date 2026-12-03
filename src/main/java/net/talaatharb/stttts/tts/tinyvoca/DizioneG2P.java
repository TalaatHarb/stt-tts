package net.talaatharb.stttts.tts.tinyvoca;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipInputStream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import net.talaatharb.stttts.tts.pocket.NumpyArray;

/** Portable Java inference for the small CMUdict-derived G2P bundled with the code-switching model. */
final class DizioneG2P {
    private static final Map<String, String> PHONE_MAP = Map.ofEntries(Map.entry("AA", "ɑː"), Map.entry("AE", "æ"),
            Map.entry("AH", "ə"), Map.entry("AO", "ɔː"), Map.entry("AW", "aʊ"), Map.entry("AY", "aɪ"),
            Map.entry("B", "b"), Map.entry("CH", "tʃ"), Map.entry("D", "d"), Map.entry("DH", "ð"),
            Map.entry("EH", "ɛ"), Map.entry("ER", "ɚ"), Map.entry("EY", "eɪ"), Map.entry("F", "f"),
            Map.entry("G", "ɡ"), Map.entry("HH", "h"), Map.entry("IH", "ɪ"), Map.entry("IY", "iː"),
            Map.entry("JH", "dʒ"), Map.entry("K", "k"), Map.entry("L", "l"), Map.entry("M", "m"),
            Map.entry("N", "n"), Map.entry("NG", "ŋ"), Map.entry("OW", "oʊ"), Map.entry("OY", "ɔɪ"),
            Map.entry("P", "p"), Map.entry("R", "ɹ"), Map.entry("S", "s"), Map.entry("SH", "ʃ"),
            Map.entry("T", "t"), Map.entry("TH", "θ"), Map.entry("UH", "ʊ"), Map.entry("UW", "uː"),
            Map.entry("V", "v"), Map.entry("W", "w"), Map.entry("Y", "j"), Map.entry("Z", "z"),
            Map.entry("ZH", "ʒ"));

    private final Map<String, Tensor> weights;
    private final String[] symbols;
    private final int slots;
    private final int layers;

    private DizioneG2P(Map<String, Tensor> weights, String[] symbols, int slots, int layers) {
        this.weights = weights;
        this.symbols = symbols;
        this.slots = slots;
        this.layers = layers;
    }

    static DizioneG2P load(Path configFile, Path weightsFile) throws IOException {
        JsonNode config = new ObjectMapper().readTree(configFile.toFile());
        List<String> symbols = new ArrayList<>();
        config.path("symbols").forEach(value -> symbols.add(value.asText()));
        Map<String, Tensor> weights = new HashMap<>();
        try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(weightsFile))) {
            java.util.zip.ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (!entry.getName().endsWith(".npy")) {
                    continue;
                }
                String name = Path.of(entry.getName()).getFileName().toString();
                name = name.substring(0, name.length() - 4);
                NumpyArray array = NumpyArray.parse(zip.readAllBytes());
                weights.put(name, new Tensor(array.shape(), array.data()));
            }
        }
        return new DizioneG2P(weights, symbols.toArray(String[]::new), config.path("slots").asInt(),
                config.path("layers").asInt());
    }

    List<String> phonemize(String input) {
        String normalized = Normalizer.normalize(input.toLowerCase(java.util.Locale.ROOT), Normalizer.Form.NFKD);
        StringBuilder spelling = new StringBuilder();
        for (int cp : normalized.codePoints().toArray()) {
            if (cp >= 'a' && cp <= 'z' || cp == '\'') {
                spelling.appendCodePoint(cp);
            }
        }
        if (spelling.isEmpty()) {
            return List.of("<unk>");
        }
        Tensor embedding = weights.get("embed__weight");
        Tensor slot = weights.get("slot");
        int width = (int) embedding.shape[1];
        int frameCount = spelling.length() * slots;
        float[][] x = new float[frameCount][width];
        for (int i = 0; i < spelling.length(); i++) {
            int letter = spelling.charAt(i) == '\'' ? 27 : spelling.charAt(i) - 'a' + 1;
            for (int s = 0; s < slots; s++) {
                int frame = i * slots + s;
                for (int j = 0; j < width; j++) {
                    x[frame][j] = embedding.data[letter * width + j] + slot.data[s * width + j];
                }
            }
        }
        for (int layer = 0; layer < layers; layer++) {
            float[][] forward = gru(x, layer, false);
            float[][] reverse = gru(x, layer, true);
            float[][] joined = new float[frameCount][forward[0].length + reverse[0].length];
            for (int t = 0; t < frameCount; t++) {
                System.arraycopy(forward[t], 0, joined[t], 0, forward[t].length);
                System.arraycopy(reverse[t], 0, joined[t], forward[t].length, reverse[t].length);
            }
            x = joined;
        }
        Tensor output = weights.get("out__weight");
        Tensor bias = weights.get("out__bias");
        int labelCount = (int) output.shape[0];
        List<String> phones = new ArrayList<>();
        int previous = 0;
        for (float[] frame : x) {
            int best = 0;
            float score = Float.NEGATIVE_INFINITY;
            for (int label = 0; label < labelCount; label++) {
                float current = bias.data[label];
                int base = label * frame.length;
                for (int i = 0; i < frame.length; i++) {
                    current += output.data[base + i] * frame[i];
                }
                if (current > score) {
                    score = current;
                    best = label;
                }
            }
            if (best != 0 && best != previous && best <= symbols.length) {
                String phone = symbols[best - 1];
                String stress = phone.substring(phone.length() - 1);
                String ipa = PHONE_MAP.get(phone.replaceAll("[012]$", ""));
                if (ipa != null) {
                    phones.add(("1".equals(stress) ? "ˈ" : "2".equals(stress) ? "ˌ" : "") + ipa);
                }
            }
            previous = best;
        }
        return phones.isEmpty() ? List.of("<unk>") : phones;
    }

    private float[][] gru(float[][] input, int layer, boolean reverse) {
        String suffix = reverse ? "_reverse" : "";
        Tensor wih = weights.get("gru__weight_ih_l" + layer + suffix);
        Tensor whh = weights.get("gru__weight_hh_l" + layer + suffix);
        Tensor bih = weights.get("gru__bias_ih_l" + layer + suffix);
        Tensor bhh = weights.get("gru__bias_hh_l" + layer + suffix);
        int hidden = (int) whh.shape[1];
        float[][] projected = new float[input.length][hidden * 3];
        for (int t = 0; t < input.length; t++) {
            for (int row = 0; row < hidden * 3; row++) {
                float value = bih.data[row];
                int base = row * input[t].length;
                for (int j = 0; j < input[t].length; j++) {
                    value += wih.data[base + j] * input[t][j];
                }
                projected[t][row] = value;
            }
        }
        float[][] result = new float[input.length][hidden];
        float[] state = new float[hidden];
        for (int step = 0; step < input.length; step++) {
            int t = reverse ? input.length - step - 1 : step;
            float[] recurrent = new float[hidden * 3];
            for (int row = 0; row < hidden * 3; row++) {
                float value = bhh.data[row];
                int base = row * hidden;
                for (int j = 0; j < hidden; j++) {
                    value += whh.data[base + j] * state[j];
                }
                recurrent[row] = value;
            }
            float[] next = new float[hidden];
            for (int j = 0; j < hidden; j++) {
                float reset = sigmoid(projected[t][j] + recurrent[j]);
                float update = sigmoid(projected[t][hidden + j] + recurrent[hidden + j]);
                float candidate = (float) Math.tanh(projected[t][2 * hidden + j]
                        + reset * recurrent[2 * hidden + j]);
                next[j] = (1 - update) * candidate + update * state[j];
            }
            state = next;
            System.arraycopy(state, 0, result[t], 0, hidden);
        }
        return result;
    }

    private static float sigmoid(float value) {
        return (float) (1.0 / (1.0 + Math.exp(-value)));
    }

    private record Tensor(long[] shape, float[] data) {
    }
}
