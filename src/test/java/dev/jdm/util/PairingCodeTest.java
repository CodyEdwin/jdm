package dev.jdm.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class PairingCodeTest {

    @Test
    void roundTripsPortAndToken() {
        String token = "AbCdEfGhIjKlMnOpQrStUvWx";
        String code = PairingCode.encode(7380, token);
        assertTrue(code.startsWith("JDM1."));
        PairingCode.PairingInfo info = PairingCode.decode("  " + code + "\n");
        assertEquals(7380, info.port());
        assertEquals(token, info.token());
    }

    @Test
    void rejectsMalformedCodes() {
        assertThrows(IllegalArgumentException.class, () -> PairingCode.decode(null));
        assertThrows(IllegalArgumentException.class, () -> PairingCode.decode(""));
        assertThrows(IllegalArgumentException.class, () -> PairingCode.decode("JDM2.abc"));
        assertThrows(IllegalArgumentException.class, () -> PairingCode.decode("JDM1.***"));
        assertThrows(IllegalArgumentException.class, () -> PairingCode.decode("JDM1."
                + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("{\"v\":2,\"port\":1,\"token\":\"abcdefghijklmnop\"}".getBytes())));
        assertThrows(IllegalArgumentException.class, () -> PairingCode.encode(0, "abcdefghijklmnop"));
        assertThrows(IllegalArgumentException.class, () -> PairingCode.encode(7380, "short"));
    }
}
