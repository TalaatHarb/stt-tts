package net.talaatharb.stttts.tts.tinyvoca;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import net.talaatharb.stttts.model.ProgressListener;
import net.talaatharb.stttts.tts.kokoro.EnglishG2P;

/** Java text front end for the Arabic and Arabic/English Tiny-Voca exports. */
final class TinyVocaFrontend implements AutoCloseable {
    private static final Pattern SENTENCES = Pattern.compile("(?<=[.!?؟…،؛,:])\\s+");
    private static final Pattern ENGLISH_OR_WORD = Pattern.compile(
            "(?:[وف]?[بك]?(?:ال|لل)ـ(?=\\s*[A-Za-z]))|[A-Za-z][A-Za-z'’]*|[\\p{IsArabic}]+|[0-9]+|[^\\s]");
    private static final String ARABIC_MARKS = "ًٌٍَُِّْٰ";
    private static final Map<Integer, String> ARABIC_CONSONANTS = arabicConsonants();
    record Sequence(long[] tokens, long[] stress) {
    }

    private final CattDiacritizer diacritizer;
    private final Map<String, Integer> ids;
    private final Map<String, String> lexicon = new HashMap<>();
    private final DizioneG2P g2p;
    private final TinyVocaTextToSpeechService.Model model;

    TinyVocaFrontend(CattDiacritizer diacritizer, List<String> symbols, Path lexiconFile, Path g2pConfig,
            Path g2pWeights, TinyVocaTextToSpeechService.Model model) throws IOException {
        this.diacritizer = diacritizer;
        this.model = model;
        this.ids = new LinkedHashMap<>();
        for (int i = 0; i < symbols.size(); i++) {
            ids.put(symbols.get(i), i);
        }
        this.g2p = model != TinyVocaTextToSpeechService.Model.ARABIC
                ? DizioneG2P.load(g2pConfig, g2pWeights) : null;
        if (lexiconFile != null && Files.isRegularFile(lexiconFile)) {
            try (BufferedReader reader = Files.newBufferedReader(lexiconFile, StandardCharsets.UTF_8)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    int tab = line.indexOf('\t');
                    if (tab > 0) {
                        lexicon.putIfAbsent(line.substring(0, tab).toLowerCase(Locale.ROOT), line.substring(tab + 1));
                    }
                }
            } catch (IOException e) {
                throw new IllegalStateException("Could not read the Tiny-Voca English lexicon", e);
            }
        }
    }

    Sequence phonemize(String text, ProgressListener progress) throws IOException, ai.onnxruntime.OrtException {
        if (model == TinyVocaTextToSpeechService.Model.ENGLISH) {
            return phonemizeEnglish(text, progress);
        }
        List<Long> tokens = new ArrayList<>();
        List<Long> stress = new ArrayList<>();
        add(tokens, stress, "<bos>", 0);
        String normalized = normalizeNumbers(text);
        String[] sentences = SENTENCES.split(normalized);
        for (String sentence : sentences) {
            Matcher matcher = ENGLISH_OR_WORD.matcher(sentence);
            List<String> parts = new ArrayList<>();
            int previousEnd = -1;
            while (matcher.find()) {
                String part = matcher.group();
                if (isArabic(part) && !parts.isEmpty() && isArabic(parts.get(parts.size() - 1))
                        && sentence.substring(previousEnd, matcher.start()).isBlank()) {
                    int last = parts.size() - 1;
                    parts.set(last, parts.get(last) + " " + part);
                } else {
                    parts.add(part);
                }
                previousEnd = matcher.end();
            }
            boolean previousWord = false;
            boolean phraseStart = true;
            String pendingArticle = null;
            for (String part : parts) {
                progress.checkCancelled();
                if (part.isBlank()) {
                    continue;
                }
                if (isEnglishArticle(part)) {
                    pendingArticle = part;
                    continue;
                }
                if (isPunctuation(part)) {
                    addPunctuation(tokens, stress, part);
                    previousWord = false;
                    phraseStart = true;
                    pendingArticle = null;
                    continue;
                }
                if (previousWord) {
                    add(tokens, stress, "<sp>", 0);
                }
                if (isArabic(part)) {
                    List<String> phones = arabicPhones(diacritizer.diacritize(part, progress), phraseStart, true);
                    appendPhones(tokens, stress, phones);
                } else if (isEnglish(part)) {
                    if (model == TinyVocaTextToSpeechService.Model.ARABIC) {
                        previousWord = false;
                        continue;
                    }
                    List<String> phones = englishPhones(part);
                    if (pendingArticle != null) {
                        phones = prependEnglishArticle(pendingArticle, phones, phraseStart);
                        pendingArticle = null;
                    }
                    appendPhones(tokens, stress, phones);
                }
                previousWord = true;
                phraseStart = false;
                if (tokens.size() > 500) {
                    throw new IllegalArgumentException("Tiny-Voca can process at most 500 phonemes per request; split the text into shorter sentences");
                }
            }
        }
        add(tokens, stress, "<eos>", 0);
        if (tokens.size() <= 2) {
            throw new IllegalArgumentException("Nothing to synthesize: enter pronounceable Arabic text"
                    + (model == TinyVocaTextToSpeechService.Model.CODE_SWITCHING ? " or English text" : ""));
        }
        return new Sequence(toArray(tokens), toArray(stress));
    }

    private List<String> arabicPhones(String text, boolean phraseStart, boolean phraseEnd) {
        List<String> result = new ArrayList<>();
        String[] words = text.split("\\s+");
        for (int w = 0; w < words.length; w++) {
            String word = words[w];
            List<ArabicLetter> letters = arabicLetters(word);
            if (letters.isEmpty()) {
                continue;
            }
            List<String> wordPhones = new ArrayList<>();
            boolean atStart = phraseStart && w == 0;
            if (letters.size() > 1 && letters.get(0).base == 'ا' && letters.get(1).base == 'ل') {
                char next = letters.size() > 2 ? letters.get(2).base : 0;
                if (atStart) {
                    wordPhones.add("ʔ");
                    wordPhones.add("a");
                }
                if ("تثدذرزسشصضطظلن".indexOf(next) >= 0 && next != 0) {
                    letters.get(2).marks += "ّ";
                } else {
                    wordPhones.add("l");
                }
                letters.remove(1);
                letters.remove(0);
            } else if (letters.get(0).base == 'ا') {
                if (atStart) {
                    wordPhones.add("ʔ");
                    String waslVowel = vowel(letters.get(0).marks);
                    wordPhones.add(waslVowel.isEmpty() ? "i" : waslVowel);
                }
                letters.remove(0);
            }
            if (stripArabicMarks(word).equals("الله") || stripArabicMarks(word).equals("والله")) {
                wordPhones.clear();
                wordPhones.addAll(stripArabicMarks(word).startsWith("و")
                        ? List.of("w", "a", "lˤ", "lˤ", "ɑː", "h")
                        : List.of("ʔ", "a", "lˤ", "lˤ", "ɑː", "h"));
            } else {
                for (int i = 0; i < letters.size(); i++) {
                    ArabicLetter letter = letters.get(i);
                    char c = letter.base;
                    String consonant = ARABIC_CONSONANTS.get((int) c);
                    if (c == 'آ') {
                        wordPhones.addAll(List.of("ʔ", "aː"));
                        continue;
                    }
                    if (c == 'ا' || c == 'ى') {
                        extendOrAddLongVowel(wordPhones, c == 'ى' ? "aː" : "aː");
                        continue;
                    }
                    if ((c == 'و' || c == 'ي') && isLongVowel(letter, wordPhones)) {
                        extendOrAddLongVowel(wordPhones, c == 'و' ? "uː" : "iː");
                        continue;
                    }
                    if (consonant == null) {
                        continue;
                    }
                    if (c == 'ة' && phraseEnd && w == words.length - 1) {
                        continue;
                    }
                    wordPhones.add(consonant);
                    if (letter.marks.indexOf('ّ') >= 0) {
                        wordPhones.add(consonant);
                    }
                    if (letter.marks.indexOf('ٰ') >= 0) {
                        wordPhones.add("aː");
                    }
                    boolean isFinal = i == letters.size() - 1 && w == words.length - 1 && phraseEnd;
                    if (letter.marks.indexOf('ً') >= 0) {
                        if (!isFinal) {
                            wordPhones.addAll(List.of("a", "n"));
                        } else if (c != 'ة') {
                            wordPhones.add("aː");
                        }
                    } else if (letter.marks.indexOf('ٌ') >= 0 || letter.marks.indexOf('ٍ') >= 0) {
                        if (!isFinal) {
                            wordPhones.addAll(letter.marks.indexOf('ٌ') >= 0 ? List.of("u", "n") : List.of("i", "n"));
                        }
                    } else {
                        String vowel = vowel(letter.marks);
                        if (!vowel.isEmpty() && !isFinal) {
                            wordPhones.add(vowel);
                        }
                    }
                }
            }
            if (wordPhones.isEmpty()) {
                continue;
            }
            backVowels(wordPhones);
            int stressed = stressIndex(wordPhones);
            for (int i = 0; i < wordPhones.size(); i++) {
                result.add((i == stressed ? "ˈ" : "") + wordPhones.get(i));
            }
            if (w + 1 < words.length) {
                result.add("<sp>");
            }
        }
        return result;
    }

    private List<String> englishPhones(String word) {
        String key = word.toLowerCase(Locale.ROOT).replace('’', '\'');
        String pronunciation = lexicon.get(key);
        if (pronunciation != null) {
            return List.of(pronunciation.trim().split("\\s+"));
        }
        return g2p.phonemize(key);
    }

    private Sequence phonemizeEnglish(String text, ProgressListener progress) {
        List<Long> tokens = new ArrayList<>();
        List<Long> stress = new ArrayList<>();
        add(tokens, stress, "<bos>", 0);
        Matcher words = Pattern.compile("[A-Za-z]+(?:['’][A-Za-z]+)*|[,\\.?!;:…]").matcher(normalizeEnglish(text));
        boolean previousWord = false;
        boolean spokeWord = false;
        while (words.find()) {
            progress.checkCancelled();
            String part = words.group();
            if (isPunctuation(part)) {
                if (spokeWord) {
                    addPunctuation(tokens, stress, part);
                }
                previousWord = false;
            } else {
                if (previousWord) {
                    add(tokens, stress, "<sp>", 0);
                }
                appendPhones(tokens, stress, englishPhones(part));
                spokeWord = true;
                previousWord = true;
            }
            if (tokens.size() > 500) {
                throw new IllegalArgumentException("Tiny-Voca can process at most 500 phonemes per request");
            }
        }
        if (!spokeWord) {
            throw new IllegalArgumentException("Nothing to synthesize: enter pronounceable English text");
        }
        add(tokens, stress, "<eos>", 0);
        return new Sequence(toArray(tokens), toArray(stress));
    }

    static String normalizeEnglish(String text) {
        String normalized = text.replace('’', '\'').replace("&", " and ").replace("%", " percent");
        normalized = normalized.replaceAll("\\$(\\d+(?:,\\d{3})*(?:\\.\\d+)?)", "$1 dollars");
        Matcher numbers = Pattern.compile("\\d{1,3}(?:,\\d{3})+(?:\\.\\d+)?(?:st|nd|rd|th)?"
                + "|\\d+(?:\\.\\d+)?(?:st|nd|rd|th)?", Pattern.CASE_INSENSITIVE).matcher(normalized);
        StringBuffer result = new StringBuffer();
        while (numbers.find()) {
            numbers.appendReplacement(result, Matcher.quoteReplacement(
                    EnglishG2P.numberToWords(numbers.group().toLowerCase(Locale.ROOT))));
        }
        numbers.appendTail(result);
        return result.toString().replaceAll("\\s+", " ").trim();
    }

    private static boolean isEnglishArticle(String text) {
        return text.length() >= 3 && text.endsWith("ـ")
                && text.codePoints().anyMatch(cp -> cp >= 0x0621 && cp <= 0x064a);
    }

    private static List<String> prependEnglishArticle(String article, List<String> word, boolean phraseStart) {
        List<String> result = new ArrayList<>();
        String prefix = article.substring(0, article.length() - 3);
        for (int cp : prefix.codePoints().toArray()) {
            switch (cp) {
                case 'و' -> result.addAll(List.of("w", "a"));
                case 'ف' -> result.addAll(List.of("f", "a"));
                case 'ب' -> result.addAll(List.of("b", "i"));
                case 'ك' -> result.addAll(List.of("k", "a"));
            }
        }
        if (article.contains("لل")) {
            result.addAll(List.of("l", "i"));
        } else if (prefix.isEmpty()) {
            result.add(phraseStart ? "ʔ" : "a");
            if (phraseStart) {
                result.add("a");
            }
        } else {
            result.add("a");
        }
        String firstPhone = word.isEmpty() ? "" : word.get(0).replace("ˈ", "").replace("ˌ", "");
        if (List.of("t", "d", "s", "z", "n", "l", "ɹ", "ʃ", "θ", "ð").contains(firstPhone)) {
            result.add(firstPhone);
        } else {
            result.add("l");
        }
        result.addAll(word);
        return result;
    }

    private void appendPhones(List<Long> tokens, List<Long> stresses, List<String> phones) {
        for (String value : phones) {
            if ("<sp>".equals(value)) {
                add(tokens, stresses, value, 0);
                continue;
            }
            int stressValue = value.startsWith("ˈ") ? 1 : value.startsWith("ˌ") ? 2 : 0;
            String phone = value.startsWith("ˈ") || value.startsWith("ˌ") ? value.substring(1) : value;
            Integer id = ids.get(phone);
            if (id == null) {
                id = ids.get("<unk>");
            }
            if (id != null) {
                tokens.add(id.longValue());
                stresses.add((long) stressValue);
            }
        }
    }

    private void addPunctuation(List<Long> tokens, List<Long> stress, String punctuation) {
        String symbol = switch (punctuation) {
            case "،", "," -> ",";
            case ".", "۔" -> ".";
            case "؟", "?" -> "?";
            case "!" -> "!";
            case "؛", ";" -> ";";
            case ":" -> ":";
            case "…" -> "…";
            default -> "<sp>";
        };
        add(tokens, stress, symbol, 0);
    }

    private void add(List<Long> tokens, List<Long> stress, String token, long strength) {
        Integer id = ids.get(token);
        if (id != null) {
            tokens.add(id.longValue());
            stress.add(strength);
        }
    }

    private static List<ArabicLetter> arabicLetters(String word) {
        List<ArabicLetter> letters = new ArrayList<>();
        for (int cp : word.codePoints().toArray()) {
            if (ARABIC_MARKS.indexOf(cp) >= 0) {
                if (!letters.isEmpty()) {
                    letters.get(letters.size() - 1).marks += new String(Character.toChars(cp));
                }
            } else if (Character.UnicodeBlock.of(cp) == Character.UnicodeBlock.ARABIC) {
                letters.add(new ArabicLetter((char) cp));
            }
        }
        return letters;
    }

    private static String vowel(String marks) {
        if (marks.indexOf('َ') >= 0 || marks.indexOf('ً') >= 0) {
            return "a";
        }
        if (marks.indexOf('ُ') >= 0 || marks.indexOf('ٌ') >= 0) {
            return "u";
        }
        if (marks.indexOf('ِ') >= 0 || marks.indexOf('ٍ') >= 0) {
            return "i";
        }
        return "";
    }

    private static boolean isLongVowel(ArabicLetter letter, List<String> phones) {
        if (phones.isEmpty()) {
            return true;
        }
        String last = phones.get(phones.size() - 1);
        return (letter.base == 'و' && (last.equals("u") || last.equals("uː")))
                || (letter.base == 'ي' && (last.equals("i") || last.equals("iː")));
    }

    private static void extendOrAddLongVowel(List<String> phones, String longVowel) {
        if (!phones.isEmpty()) {
            String previous = phones.get(phones.size() - 1);
            if (previous.equals("a") && longVowel.startsWith("a")) {
                phones.set(phones.size() - 1, longVowel);
                return;
            }
            if (previous.equals("u") && longVowel.startsWith("u") || previous.equals("i") && longVowel.startsWith("i")) {
                phones.set(phones.size() - 1, longVowel);
                return;
            }
        }
        phones.add(longVowel);
    }

    private static void backVowels(List<String> phones) {
        List<String> emphatic = List.of("sˤ", "dˤ", "tˤ", "ðˤ", "q", "lˤ", "x", "ɣ", "r");
        for (int i = 0; i < phones.size(); i++) {
            String phone = phones.get(i);
            if (!phone.equals("a") && !phone.equals("aː")) {
                continue;
            }
            String previous = i > 0 ? phones.get(i - 1) : "";
            String next = i + 1 < phones.size() ? phones.get(i + 1) : "";
            if (emphatic.contains(previous) || emphatic.contains(next)) {
                phones.set(i, phone.equals("a") ? "ɑ" : "ɑː");
            }
        }
    }

    private static int stressIndex(List<String> phones) {
        List<Integer> vowels = new ArrayList<>();
        for (int i = 0; i < phones.size(); i++) {
            if (isVowel(phones.get(i))) {
                vowels.add(i);
            }
        }
        if (vowels.isEmpty()) {
            return -1;
        }
        if (vowels.size() == 1) {
            return vowels.get(0);
        }
        int last = vowels.size() - 1;
        if (syllableWeight(phones, vowels, last) >= 3) {
            return vowels.get(last);
        }
        if (syllableWeight(phones, vowels, last - 1) >= 2 || vowels.size() == 2) {
            return vowels.get(last - 1);
        }
        return vowels.get(last - 2);
    }

    private static int syllableWeight(List<String> phones, List<Integer> vowels, int syllable) {
        int start = vowels.get(syllable);
        int end = syllable + 1 < vowels.size() ? vowels.get(syllable + 1) - 1 : phones.size();
        int coda = Math.max(0, end - start - 1);
        boolean longVowel = List.of("aː", "iː", "uː", "ɑː").contains(phones.get(start));
        return (longVowel ? 2 : 1) + Math.min(coda, 2);
    }

    private static boolean isVowel(String phone) {
        return List.of("a", "i", "u", "aː", "iː", "uː", "ɑ", "ɑː").contains(phone);
    }

    private String normalizeNumbers(String text) {
        if (model != TinyVocaTextToSpeechService.Model.CODE_SWITCHING) {
            return expandNumbers(text);
        }
        Pattern englishNames = Pattern.compile(
                "(?i)([A-Za-z][A-Za-z'.]*)(?:[ -]?)([0-9]+(?:\\.[0-9]+)?)([A-Za-z]*)|([0-9]+)([A-Za-z]+)");
        Matcher namedNumbers = englishNames.matcher(text);
        StringBuffer protectedText = new StringBuffer();
        while (namedNumbers.find()) {
            String prefix = namedNumbers.group(1);
            String number = prefix == null ? namedNumbers.group(4) : namedNumbers.group(2);
            String suffix = prefix == null ? namedNumbers.group(5) : namedNumbers.group(3);
            String replacement = (prefix == null ? "" : prefix + " ") + englishNumber(number)
                    + (suffix == null || suffix.isEmpty() ? "" : " " + suffix);
            namedNumbers.appendReplacement(protectedText, Matcher.quoteReplacement(replacement));
        }
        namedNumbers.appendTail(protectedText);
        return expandNumbers(protectedText.toString());
    }

    private static String englishNumber(String number) {
        String[] small = {"zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine",
                "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen",
                "eighteen", "nineteen"};
        String[] tens = {"", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety"};
        String[] digits = {"zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine"};
        try {
            long value = Long.parseLong(number);
            if (value >= 0 && value < 20) {
                return small[(int) value];
            }
            if (value < 100) {
                return tens[(int) value / 10] + (value % 10 == 0 ? "" : " " + small[(int) (value % 10)]);
            }
            if (value < 1000) {
                return small[(int) value / 100] + " hundred"
                        + (value % 100 == 0 ? "" : " " + englishNumber(Long.toString(value % 100)));
            }
        } catch (NumberFormatException ignored) {
            // Fall through and spell out long or decimal digits.
        }
        StringBuilder result = new StringBuilder();
        for (char c : number.toCharArray()) {
            String word = c == '.' ? "point" : Character.isDigit(c) ? digits[c - '0'] : "";
            if (!word.isEmpty()) {
                appendArabicPart(result, word);
            }
        }
        return result.toString();
    }

    private static String expandNumbers(String text) {
        Matcher matcher = Pattern.compile(
                "(-?)([0-9٠-٩۰-۹]+(?:[,٬][0-9٠-٩۰-۹]{3})*)(?:[.٫]([0-9٠-٩۰-۹]+))?(?:\\s*([%٪]))?")
                .matcher(text);
        StringBuffer result = new StringBuffer();
        while (matcher.find()) {
            String replacement = (matcher.group(1).isEmpty() ? "" : "سالب ")
                    + arabicNumber(numberValue(matcher.group(2)));
            if (matcher.group(3) != null) {
                replacement += " فاصلة " + arabicNumber(numberValue(matcher.group(3)));
            }
            if (!matcher.group(4).isEmpty()) {
                replacement += " في المائة";
            }
            matcher.appendReplacement(result, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(result);
        return result.toString();
    }

    private static long numberValue(String digits) {
        StringBuilder ascii = new StringBuilder();
        for (int cp : digits.codePoints().toArray()) {
            if (cp != ',' && cp != '٬') {
                ascii.append(Character.digit(cp, 10));
            }
        }
        try {
            return Long.parseLong(ascii.toString());
        } catch (NumberFormatException e) {
            return Long.MAX_VALUE;
        }
    }

    private static String arabicNumber(long n) {
        String[] ones = {"صفر", "واحد", "اثنان", "ثلاثة", "أربعة", "خمسة", "ستة", "سبعة", "ثمانية", "تسعة"};
        String[] teens = {"عشرة", "أحد عشر", "اثنا عشر", "ثلاثة عشر", "أربعة عشر", "خمسة عشر", "ستة عشر",
                "سبعة عشر", "ثمانية عشر", "تسعة عشر"};
        String[] tens = {"", "", "عشرون", "ثلاثون", "أربعون", "خمسون", "ستون", "سبعون", "ثمانون", "تسعون"};
        if (n >= 1_000_000_000_000L) {
            StringBuilder digits = new StringBuilder();
            for (char digit : Long.toString(n).toCharArray()) {
                appendArabicPart(digits, ones[digit - '0']);
            }
            return digits.toString();
        }
        StringBuilder out = new StringBuilder();
        long[] scaleValues = {1_000_000_000L, 1_000_000L, 1000L};
        String[] singular = {"مليار", "مليون", "ألف"};
        String[] dual = {"ملياران", "مليونان", "ألفان"};
        String[] plural = {"مليارات", "ملايين", "آلاف"};
        for (int i = 0; i < scaleValues.length; i++) {
            long group = n / scaleValues[i];
            n %= scaleValues[i];
            if (group == 0) {
                continue;
            }
            String value = group == 1 ? singular[i] : group == 2 ? dual[i]
                    : group <= 10 ? belowThousand((int) group) + " " + plural[i]
                            : belowThousand((int) group) + " " + singular[i];
            appendArabicPart(out, value);
        }
        if (n > 0) {
            appendArabicPart(out, belowThousand((int) n));
        }
        return out.length() == 0 ? ones[0] : out.toString();
    }

    private static String belowThousand(int n) {
        String[] ones = {"صفر", "واحد", "اثنان", "ثلاثة", "أربعة", "خمسة", "ستة", "سبعة", "ثمانية", "تسعة"};
        String[] teens = {"عشرة", "أحد عشر", "اثنا عشر", "ثلاثة عشر", "أربعة عشر", "خمسة عشر", "ستة عشر",
                "سبعة عشر", "ثمانية عشر", "تسعة عشر"};
        String[] tens = {"", "", "عشرون", "ثلاثون", "أربعون", "خمسون", "ستون", "سبعون", "ثمانون", "تسعون"};
        StringBuilder out = new StringBuilder();
        int hundreds = n / 100;
        if (hundreds > 0) {
            appendArabicPart(out, switch (hundreds) {
                case 1 -> "مائة";
                case 2 -> "مئتان";
                default -> ones[hundreds] + "مائة";
            });
        }
        n %= 100;
        if (n > 0 && n < 10) {
            appendArabicPart(out, ones[n]);
        } else if (n >= 10 && n < 20) {
            appendArabicPart(out, teens[n - 10]);
        } else if (n >= 20) {
            int unit = n % 10;
            appendArabicPart(out, unit == 0 ? tens[n / 10] : ones[unit] + " و" + tens[n / 10]);
        }
        return out.toString();
    }

    private static void appendArabicPart(StringBuilder target, String value) {
        if (target.length() > 0) {
            target.append(' ');
        }
        target.append(value);
    }

    private static boolean isArabic(String text) {
        return text.codePoints().anyMatch(cp -> cp >= 0x0600 && cp <= 0x06ff);
    }

    private static boolean isEnglish(String text) {
        return text.codePoints().anyMatch(cp -> cp >= 'A' && cp <= 'Z' || cp >= 'a' && cp <= 'z');
    }

    private static boolean isPunctuation(String text) {
        return text.length() == 1 && "،,.؟?!:;؛…".contains(text);
    }

    private static String stripArabicMarks(String text) {
        StringBuilder out = new StringBuilder();
        text.codePoints().filter(cp -> ARABIC_MARKS.indexOf(cp) < 0).forEach(out::appendCodePoint);
        return out.toString();
    }

    private static long[] toArray(List<Long> values) {
        long[] result = new long[values.size()];
        for (int i = 0; i < result.length; i++) {
            result[i] = values.get(i);
        }
        return result;
    }

    private static Map<Integer, String> arabicConsonants() {
        Map<Integer, String> map = new HashMap<>();
        String letters = "ءأإؤئبتثجحخدذرزسشصضطظعغفقكلمنهوية";
        String[] phones = {"ʔ", "ʔ", "ʔ", "ʔ", "ʔ", "b", "t", "θ", "dʒ", "ħ", "x", "d", "ð", "r", "z", "s",
                "ʃ", "sˤ", "dˤ", "tˤ", "ðˤ", "ʕ", "ɣ", "f", "q", "k", "l", "m", "n", "h", "w", "j", "t"};
        int[] cps = letters.codePoints().toArray();
        for (int i = 0; i < Math.min(cps.length, phones.length); i++) {
            map.put(cps[i], phones[i]);
        }
        return map;
    }

    @Override
    public void close() {
        diacritizer.close();
    }

    private static final class ArabicLetter {
        final char base;
        String marks = "";

        ArabicLetter(char base) {
            this.base = base;
        }
    }
}
