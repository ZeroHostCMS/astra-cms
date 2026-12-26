package io.astra.apps.pos;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * What a till calls itself. It makes up a random code, sends it when it is bound and when it opens a shift, and nobody else
 * needs to know it: whoever does can open a shift at that register and so keep others from it. Every cashier reads
 * registers, so only a fingerprint of the code is stored. A till finds its own register by comparing fingerprints. That of
 * a code which somebody made up by hand can be guessed; that of a random one cannot.
 */
final class DeviceCode {

    /** What a till sends has 36 characters. */
    static final int MOST_TEXT = 100;

    private static final String KIND = "sha256:";
    private static final Pattern FINGERPRINT = Pattern.compile(KIND + "[0-9a-f]{64}");

    private DeviceCode() { }

    /** {@code sha256:} and the SHA-256 of the code in UTF-8, as 64 hexadecimal digits in lower case. Tills calculate the same. */
    static String fingerprint(String code) {
        try {
            return KIND + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(code.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);   // every Java platform has it
        }
    }

    /** Whether this is stored as it should be; registers that were bound before fingerprints hold the code itself. */
    static boolean isFingerprint(String stored) { return stored != null && FINGERPRINT.matcher(stored).matches(); }

    /** Whether a register that stores {@code stored} is bound to the device that calls itself {@code code}. */
    static boolean matches(String stored, String code) {
        if (Pos.blank(stored) || Pos.blank(code)) return false;
        return stored.equals(isFingerprint(stored) ? fingerprint(code) : code);
    }
}
