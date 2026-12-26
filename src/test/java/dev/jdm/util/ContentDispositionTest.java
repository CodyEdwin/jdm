package dev.jdm.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ContentDispositionTest {

    @Test
    void parsesQuotedPlainFilename() {
        assertEquals("report final.pdf",
                ContentDisposition.parseFilename("attachment; filename=\"report final.pdf\"").orElseThrow());
        assertEquals("semi;colon.txt",
                ContentDisposition.parseFilename("attachment; filename=\"semi;colon.txt\"").orElseThrow());
        assertEquals("quote\"name.txt",
                ContentDisposition.parseFilename("attachment; filename=\"quote\\\"name.txt\"").orElseThrow());
    }

    @Test
    void prefersExtendedUtf8Filename() {
        String header = "attachment; filename=\"fallback.txt\"; filename*=UTF-8''%E2%9C%93%20report%20caf%C3%A9.pdf";
        assertEquals("✓ report café.pdf", ContentDisposition.parseFilename(header).orElseThrow());
        assertEquals("a+b.txt",
                ContentDisposition.parseFilename("attachment; filename*=UTF-8'en'a+b.txt").orElseThrow());
    }

    @Test
    void handlesUnquotedAndCaseInsensitiveParameters() {
        assertEquals("file.bin",
                ContentDisposition.parseFilename("Attachment; FILENAME=file.bin").orElseThrow());
        assertEquals("café.txt",
                ContentDisposition.parseFilename("attachment; filename*=ISO-8859-1''caf%E9.txt").orElseThrow());
    }

    @Test
    void fallsBackToPlainWhenExtendedIsMalformed() {
        assertEquals("plain.bin",
                ContentDisposition.parseFilename("attachment; filename=\"plain.bin\"; filename*=broken").orElseThrow());
        assertTrue(ContentDisposition.parseFilename("inline").isEmpty());
        assertTrue(ContentDisposition.parseFilename("attachment; filename=\"\"").isEmpty());
        assertTrue(ContentDisposition.parseFilename(null).isEmpty());
        assertTrue(ContentDisposition.parseFilename("").isEmpty());
    }
}
