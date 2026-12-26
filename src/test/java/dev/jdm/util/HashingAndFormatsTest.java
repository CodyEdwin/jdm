package dev.jdm.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HashingAndFormatsTest {

    @Test
    void computesStandardSha256() throws Exception {
        // Known vector: sha256("abc")
        String expected = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
        assertEquals(expected, Hashing.sha256("abc".getBytes(StandardCharsets.UTF_8)));
        assertEquals(expected, Hashing.sha256(new java.io.ByteArrayInputStream("abc".getBytes(StandardCharsets.UTF_8))));
        assertEquals(expected, Hashing.normalizeOptional("  BA7816BF8F01CFEA414140DE5DAE2223B00361A396177A9CB410FF61F20015AD "));
        assertTrue(Hashing.matches(expected.toUpperCase(), expected));
        assertFalse(Hashing.matches(expected, "0".repeat(64)));
        assertFalse(Hashing.matches(null, expected));
        assertNull(Hashing.normalizeOptional("  "));
        assertThrows(IllegalArgumentException.class, () -> Hashing.normalizeOptional("not-a-hash"));
    }

    @Test
    void hashesFiles(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("data.bin");
        Files.write(file, "abc".getBytes(StandardCharsets.UTF_8));
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", Hashing.sha256(file));
    }

    @Test
    void formatsBytesSpeedsEtaAndPercent() {
        assertEquals("0 B", Formats.bytes(0));
        assertEquals("512 B", Formats.bytes(512));
        assertEquals("1.0 KB", Formats.bytes(1024));
        assertEquals("1.5 MB", Formats.bytes(1024 * 1024 + 512 * 1024));
        assertEquals("—", Formats.bytes(-1));
        assertEquals("—", Formats.speed(0));
        assertEquals("2.0 KB/s", Formats.speed(2048));
        assertEquals("—", Formats.eta(-1));
        assertEquals("0s", Formats.eta(0));
        assertEquals("59s", Formats.eta(59));
        assertEquals("2m 05s", Formats.eta(125));
        assertEquals("1h 01m", Formats.eta(3661));
        assertEquals("42%", Formats.percent(0.42));
        assertEquals("…", Formats.percent(-1));
        assertEquals("—", Formats.dateTime(0));
    }
}
