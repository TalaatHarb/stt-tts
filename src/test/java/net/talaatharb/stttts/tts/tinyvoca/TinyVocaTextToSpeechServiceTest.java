package net.talaatharb.stttts.tts.tinyvoca;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.talaatharb.stttts.model.HuggingFaceDownloader;
import net.talaatharb.stttts.model.ModelStore;
import net.talaatharb.stttts.model.ProgressListener;
import net.talaatharb.stttts.service.Language;
import net.talaatharb.stttts.service.TextToSpeechService;

class TinyVocaTextToSpeechServiceTest {
    @TempDir Path temp;

    @Test
    void registersBothArabicModelsAndInstallsTheirCompleteRuntimeAssets() throws Exception {
        ModelStore store = new ModelStore(temp);
        HuggingFaceDownloader downloader = new HuggingFaceDownloader() {
            @Override
            public void download(RemoteFile file, ProgressListener progress) throws IOException {
                Files.createDirectories(file.target().getParent());
                if (file.path().endsWith(".zip")) {
                    try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(file.target()))) {
                        for (String name : List.of("encoder.onnx", "decoder.onnx")) {
                            zip.putNextEntry(new ZipEntry(name));
                            zip.write(new byte[] {1, 2, 3});
                            zip.closeEntry();
                        }

                    }
                } else {
                    Files.writeString(file.target(), "test asset");
                }
            }
        };
        CattDiacritizer catt = new CattDiacritizer(store.directory("tiny-voca").resolve("catt"));
        try (TextToSpeechService arabic = new TinyVocaTextToSpeechService(store, downloader, catt, false);
                TextToSpeechService codeSwitching = new TinyVocaTextToSpeechService(store, downloader, catt, true)) {
            assertEquals("tiny-voca-arabic", arabic.id());
            assertEquals(List.of("ar"), arabic.languages().stream().map(Language::code).toList());
            assertEquals(List.of("a000"), arabic.voices().stream().map(v -> v.id()).toList());
            assertEquals("tiny-voca-arabic-code-switching", codeSwitching.id());
            assertEquals(List.of("ar", "en"), codeSwitching.languages().stream().map(Language::code).toList());
            assertEquals(List.of("arcs_female", "arcs_male"),
                    codeSwitching.voices().stream().map(v -> v.id()).toList());

            assertFalse(arabic.isInstalled());
            assertFalse(codeSwitching.isInstalled());
            arabic.install(ProgressListener.NONE);
            codeSwitching.install(ProgressListener.NONE);
            assertTrue(arabic.isInstalled());
            assertTrue(codeSwitching.isInstalled());
        }
    }

    @Test
    void englishModelInstallsWithoutCattAndSharesEnglishAssets() throws Exception {
        ModelStore store = new ModelStore(temp);
        HuggingFaceDownloader downloader = new HuggingFaceDownloader() {
            @Override
            public void download(RemoteFile file, ProgressListener progress) throws IOException {
                assertNotNull(file.repo(), "English must not download CATT");
                Files.createDirectories(file.target().getParent());
                Files.writeString(file.target(), "asset");
            }
        };
        CattDiacritizer catt = new CattDiacritizer(store.directory("tiny-voca").resolve("catt"));
        try (TextToSpeechService english = new TinyVocaTextToSpeechService(store, downloader, catt,
                TinyVocaTextToSpeechService.Model.ENGLISH);
                TextToSpeechService mixed = new TinyVocaTextToSpeechService(store, downloader, catt, true)) {
            assertFalse(english.isInstalled());
            english.install(ProgressListener.NONE);
            assertTrue(english.isInstalled());
            assertEquals(List.of("a000", "am6", "nf2", "nm2", "sf1", "sm3", "pf4", "pm2"),
                    english.voices().stream().map(v -> v.id()).toList());
            assertEquals(List.of("en"), english.languages().stream().map(Language::code).toList());
            assertTrue(Files.isRegularFile(store.directory("tiny-voca-arabic-code-switching")
                    .resolve("phonemizer").resolve("g2p.npz")));
            assertFalse(mixed.isInstalled());
        }
    }

    @Test
    void normalizesEnglishNumbersBeforePhonemization() {
        assertEquals("Costs twenty one dollars and three point five percent.",
                TinyVocaFrontend.normalizeEnglish("Costs $21 & 3.5%."));
        assertEquals("The twenty second of May", TinyVocaFrontend.normalizeEnglish("The 22nd of May"));
    }
}
