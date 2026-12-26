package io.astra.pluginhost.jvm;

import org.junit.jupiter.api.Test;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A value that a plugin was given does not leave a call in the forms that requests and answers write it in. */
class SecretsTest {

    private static final String SECRET = "p\"a\\s/s +wörd?~7f3a";
    private final Secrets secrets = new Secrets(List.of("client-17", SECRET));

    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }

    @Test
    void escapedFormsAreHidden() {
        String url = URLEncoder.encode(SECRET, StandardCharsets.UTF_8);
        for (String form : List.of(SECRET, "p\\\"a\\\\s/s +wörd?~7f3a", "p\\\"a\\\\s\\/s +wörd?~7f3a", "p\\\"a\\\\s/s +w\\u00f6rd?~7f3a", url, url.replace("+", "%20"),
                "p%22a%5cs%2fs+%2bw%c3%b6rd%3f%7e7f3a")) {
            assertEquals("a=***&b", secrets.hide("a=" + form + "&b"), form);
        }
    }

    @Test
    void base64IsHiddenWhateverStandsAroundTheValue() {
        for (int before = 0; before < 7; before++) {
            for (int after = 0; after < 7; after++) {
                byte[] all = bytes("i".repeat(before) + SECRET + "z".repeat(after));
                for (Base64.Encoder encoder : List.of(Base64.getEncoder(), Base64.getEncoder().withoutPadding(), Base64.getUrlEncoder())) {
                    assertEquals("Basic ***, twice ***.", secrets.hide("Basic " + encoder.encodeToString(all) + ", twice " + encoder.encodeToString(all) + "."), before + " " + after);
                }
            }
        }
        assertEquals("Basic ***", secrets.hide("Basic " + Base64.getEncoder().encodeToString(bytes("client-17:" + SECRET))));
    }

    @Test
    void whatIsNoSecretStaysReadable() {
        String said = "SePay answered HTTP 500 for K1-261225-0007, eyJhIjoxfQ== and https://partner.example/v1/token?x=%22";
        assertEquals(said, secrets.hide(said));
        assertEquals(said, Secrets.NONE.hide(said));
        assertTrue(Secrets.NONE.isEmpty());
    }
}
