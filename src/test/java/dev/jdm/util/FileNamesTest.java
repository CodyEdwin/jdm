package dev.jdm.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileNamesTest {

    @Test
    void derivesNamesFromUrls() {
        assertEquals("report final.pdf", FileNames.fromUrl("https://example.com/files/report%20final.pdf?token=abc#top"));
        assertEquals("archive.tar.gz", FileNames.fromUrl("https://example.com/archive.tar.gz"));
        assertEquals("download", FileNames.fromUrl("https://example.com/"));
        assertEquals("download", FileNames.fromUrl("https://example.com"));
        assertEquals("café.txt", FileNames.fromUrl("https://example.com/caf%C3%A9.txt"));
        assertEquals("a+b.txt", FileNames.fromUrl("https://example.com/a+b.txt"));
        assertEquals("report.pdf", FileNames.fromUrl("not a valid url/report.pdf?x=1"));
    }

    @Test
    void sanitizesTraversalAndForbiddenCharacters() {
        assertEquals("_.._evil.txt", FileNames.sanitize("..\\..\\evil.txt", "fallback"));
        assertFalse(FileNames.sanitize("../../etc/passwd", "fallback").contains("/"));
        assertEquals("a_b_c_d_e_f.txt", FileNames.sanitize("a<b>c:d\"e|f.txt", "fallback"));
        assertEquals("CON.txt".equals(FileNames.sanitize("CON.txt", "fallback")) ? "unexpected" : "_CON.txt",
                FileNames.sanitize("CON.txt", "fallback"));
        assertEquals("_nul", FileNames.sanitize("nul", "fallback"));
        assertEquals("bashrc", FileNames.sanitize(".bashrc", "fallback"));
        assertEquals("name", FileNames.sanitize("  name...  ", "fallback"));
        assertEquals("fallback", FileNames.sanitize("...", "fallback"));
        assertEquals("fallback", FileNames.sanitize("", "fallback"));
        assertEquals("fallback", FileNames.sanitize(null, "fallback"));
        assertEquals("___", FileNames.sanitize("///", null));
        assertEquals("download", FileNames.sanitize(null, " "));
        assertEquals("a__b.txt", FileNames.sanitize("a\n\tb.txt", "fallback"));
        assertEquals("café.txt", FileNames.sanitize("cafe\u0301.txt", "fallback"));
    }

    @Test
    void truncatesLongNamesPreservingExtension() {
        String longName = "x".repeat(400) + ".tar.gz";
        String sanitized = FileNames.sanitize(longName, "fallback");
        assertTrue(sanitized.length() <= 180);
        assertTrue(sanitized.endsWith(".gz"));
        assertTrue(sanitized.startsWith("xxx"));
    }

    @Test
    void extractsBaseAndExtensions() {
        assertEquals("photo.jpg", FileNames.baseName("/home/user/photo.jpg"));
        assertEquals("photo.jpg", FileNames.baseName("C:\\Users\\me\\photo.jpg"));
        assertEquals("", FileNames.baseName(null));
        assertEquals(".jpg", FileNames.extensionWithDot("photo.jpg"));
        assertEquals("jpg", FileNames.extensionOf("photo.JPG"));
        assertEquals("", FileNames.extensionWithDot(".profile"));
        assertEquals("photo", FileNames.removeExtension("photo.jpg"));
        assertEquals("archive.tar", FileNames.removeExtension("archive.tar.gz"));
    }

    @Test
    void picksUniquePathsWithoutOverwriting(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("file.zip"), "one");
        Files.writeString(dir.resolve("file (1).zip"), "two");
        Path unique = FileNames.unique(dir, "file.zip");
        assertEquals("file (2).zip", unique.getFileName().toString());
        assertEquals("fresh.txt", FileNames.unique(dir, "fresh.txt").getFileName().toString());
        Path nested = FileNames.unique(dir, "../escape.txt");
        assertEquals(dir.toAbsolutePath().normalize(), nested.getParent().toAbsolutePath().normalize());
    }
}
