package io.astra.doctype.store;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.tenant.TenantContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * The {@code Idempotency-Key}s of create requests, in {@code astra_idempotency}. A key belongs to one tenant and one
 * DocType. It is claimed and completed in the transaction that creates the document, so it exists exactly when the
 * document does.
 */
@ApplicationScoped
public class IdempotencyStore {

    /** How long a key is kept; {@link IdempotencyCleanup} deletes older ones. */
    static final int KEEP_DAYS = 90;
    static final int MAX_KEY_LENGTH = 200;

    /**
     * How long a request waits for a key that another pod is working on. It holds a connection meanwhile, so this is
     * short; within a pod, {@link KeyTurns} makes requests wait without one.
     */
    private static final String CLAIM_TIMEOUT = "2s";
    private static final String LOCK_NOT_AVAILABLE = "55P03";

    /** Visible ASCII without the comma, with which a proxy joins two headers of one name. */
    private static final Pattern KEY = Pattern.compile("[\\x21-\\x7E&&[^,]]{1," + MAX_KEY_LENGTH + "}");

    /** What an earlier request stored under a key. */
    record Held(byte[] requestHash, String documentName) { }

    @Inject TenantTransactions tx;

    static void requireValid(String key) {
        if (!KEY.matcher(key).matches()) throw DocValidationException.of("doc.idempotency.key-invalid", "max", MAX_KEY_LENGTH);
    }

    /**
     * Takes the key for this transaction, or returns what an earlier request stored under it. While another transaction
     * holds the key uncommitted, the insert waits: if that one commits, its row is returned; if it rolls back, the key
     * is this transaction's. If neither happens soon, this fails with
     * {@link KeyBusyException} and the caller must let the transaction roll back. Reading the row in a second statement relies on READ COMMITTED, PostgreSQL's default and
     * the level the kernel runs at; a stricter level would make the insert fail with a serialization error instead.
     */
    Optional<Held> claim(Connection conn, String doctype, String key, byte[] requestHash) throws SQLException {
        String before = limitLockWait(conn);
        Optional<Held> held;
        try {
            held = insertOrRead(conn, doctype, key, requestHash);
        } catch (SQLException e) {
            if (LOCK_NOT_AVAILABLE.equals(e.getSQLState())) throw new KeyBusyException();
            throw e;
        }
        // Hooks wait for their locks as they always did. After an error the rollback restores the setting.
        try (PreparedStatement ps = conn.prepareStatement("SELECT set_config('lock_timeout', ?, true)")) {
            ps.setString(1, before);
            ps.execute();
        }
        return held;
    }

    /** Sets the limit for this transaction and returns the one before; the CTE is read before the setting changes. */
    private static String limitLockWait(Connection conn) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("WITH old AS MATERIALIZED (SELECT current_setting('lock_timeout') AS value) "
                + "SELECT value, set_config('lock_timeout', ?, true) FROM old")) {
            ps.setString(1, CLAIM_TIMEOUT);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        }
    }

    private static Optional<Held> insertOrRead(Connection conn, String doctype, String key, byte[] requestHash) throws SQLException {
        while (true) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO astra_idempotency (tenant_id, doctype, key, request_hash) VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING")) {
                ps.setString(1, TenantContext.require());
                ps.setString(2, doctype);
                ps.setString(3, key);
                ps.setBytes(4, requestHash);
                if (ps.executeUpdate() == 1) return Optional.empty();
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT request_hash, document_name FROM astra_idempotency WHERE doctype = ? AND key = ?")) {
                ps.setString(1, doctype);
                ps.setString(2, key);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return Optional.of(new Held(rs.getBytes(1), rs.getString(2)));
                }
            }
            // The cleanup deleted the row between the two statements: the key is free again.
        }
    }

    /** Stores the name of the document that the claimed key stands for. */
    void complete(Connection conn, String doctype, String key, String documentName) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE astra_idempotency SET document_name = ? WHERE doctype = ? AND key = ?")) {
            ps.setString(1, documentName);
            ps.setString(2, doctype);
            ps.setString(3, key);
            if (ps.executeUpdate() != 1) throw new IllegalStateException("idempotency key was not claimed in this transaction");
        }
    }

    /**
     * Deletes up to {@code limit} of the current tenant's expired keys, oldest first, and returns how many. Rows that
     * another pod is deleting are skipped, so two pods share the work instead of waiting for each other.
     */
    public int deleteExpired(int limit) {
        return tx.inTenantTx(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM astra_idempotency WHERE ctid = ANY (ARRAY(SELECT ctid FROM astra_idempotency "
                            + "WHERE created_at < now() - make_interval(days => ?) ORDER BY created_at LIMIT ? FOR UPDATE SKIP LOCKED))")) {
                ps.setInt(1, KEEP_DAYS);
                ps.setInt(2, limit);
                return ps.executeUpdate();
            }
        });
    }

    /**
     * Fingerprint of everything in a create request that decides what is saved. The order of an object's keys does not
     * count, and numbers count by value: 5, 5.0 and 5e0 are the same, as they are to a client that re-encodes its
     * request. Everything else must be the same: a missing field differs from null, the number 5 from the text "5", and
     * the order of a list matters.
     */
    static byte[] hash(Map<String, Object> body, String contentLanguage, boolean submit) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            add(digest, submit);
            add(digest, contentLanguage == null || contentLanguage.isBlank() ? null
                    : Locale.forLanguageTag(contentLanguage.trim()).toLanguageTag());
            add(digest, body);
            return digest.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);   // every Java platform has SHA-256
        }
    }

    /**
     * Each value goes in as its kind, its length and its content, so different bodies feed the digest different bytes.
     * Text goes in as its UTF-16 units: encoding it would turn every unpaired surrogate into the same replacement.
     */
    private static void add(MessageDigest digest, Object value) {
        switch (value) {
            case null -> add(digest, '0', "");
            case Boolean b -> add(digest, 'b', b.toString());
            case Number n -> add(digest, 'n', canonical(n));
            case List<?> list -> {
                add(digest, 'l', String.valueOf(list.size()));
                list.forEach(item -> add(digest, item));
            }
            case Map<?, ?> map -> {
                Map<String, Object> sorted = new TreeMap<>();
                map.forEach((k, v) -> sorted.put(String.valueOf(k), v));
                add(digest, 'm', String.valueOf(sorted.size()));
                sorted.forEach((k, v) -> {
                    add(digest, 's', k);
                    add(digest, v);
                });
            }
            default -> add(digest, 's', value.toString());
        }
    }

    private static void add(MessageDigest digest, char kind, String text) {
        ByteBuffer bytes = ByteBuffer.allocate(1 + Integer.BYTES + Character.BYTES * text.length());
        bytes.put((byte) kind).putInt(text.length());
        bytes.asCharBuffer().put(text);
        digest.update(bytes.rewind());
    }

    private static String canonical(Number n) {
        if (n instanceof Double d && !Double.isFinite(d)) return d.toString();   // 1e400 is read as infinity
        // Never toPlainString: a short number such as 1e60000000 is huge written out.
        BigDecimal value = new BigDecimal(n.toString());
        return value.signum() == 0 ? "0" : value.stripTrailingZeros().toString();
    }
}
