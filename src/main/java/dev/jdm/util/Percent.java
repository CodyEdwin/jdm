package dev.jdm.util;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;

/** Minimal RFC 3986 percent-decoding that (unlike URLDecoder) does not turn '+' into a space. */
final class Percent {
    private Percent() {}

    static String decode(String encoded, Charset charset) {
        if (encoded == null || encoded.indexOf('%') < 0) {
            return encoded;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(encoded.length());
        for (int i = 0; i < encoded.length(); i++) {
            char c = encoded.charAt(i);
            if (c == '%' && i + 2 < encoded.length()) {
                int hi = Character.digit(encoded.charAt(i + 1), 16);
                int lo = Character.digit(encoded.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    out.write((hi << 4) | lo);
                    i += 2;
                    continue;
                }
            }
            byte[] raw = String.valueOf(c).getBytes(charset);
            out.write(raw, 0, raw.length);
        }
        return out.toString(charset);
    }
}
