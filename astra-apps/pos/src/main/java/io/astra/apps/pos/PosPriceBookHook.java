package io.astra.apps.pos;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.doc.DocumentService.LockMode;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.i18n.LocalizedException;
import io.astra.spi.i18n.Message;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Whoever creates a price book only asks for the current one: the server writes its content, whatever the request says.
 * The book is named by a digest of that content, so equal content is one document and a version can stand for nothing
 * else. Books are made when a till asks and not when the menu changes, so a menu edited a hundred times in a morning
 * leaves one book, and saving an item does not wait for others who save theirs.
 */
@ApplicationScoped
public class PosPriceBookHook implements DocLifecycleHook {

    static final String DOCTYPE = "PosPriceBook";

    private static final String COMPANY = "company";
    private static final int DIGEST_BYTES = 16;

    @Inject DocumentService docs;
    @Inject PriceBookContent menu;

    @Override
    public String doctype() { return DOCTYPE; }

    @Override
    public void beforeSave(Document book) {
        if (book.name() != null) throw DocValidationException.of("pos.price-book.fixed", "name", book.name());
        if (docs.get("Company", COMPANY).isEmpty()) throw DocValidationException.of("pos.price-book.no-company");
        // Tills that ask at the same moment take turns, so the second finds the book of the first.
        docs.lock("Company", COMPANY, LockMode.EXCLUSIVE);
        Map<String, Object> content = menu.compose(docs.get("Company", COMPANY).orElseThrow());
        String version = digest(content);
        if (docs.get(DOCTYPE, version).isPresent()) {
            throw new LocalizedException(409, Message.of("pos.price-book.unchanged", "version", version));
        }
        book.data().clear();
        book.set("digest", version).set("content", content);
    }

    static String digest(Object content) {
        StringBuilder text = new StringBuilder();
        write(content, text);
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, DIGEST_BYTES);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);   // every Java platform has it
        }
    }

    /** Writes a value in one way only: fields in alphabetical order, text in quotes that it cannot end itself. */
    private static void write(Object value, StringBuilder out) {
        switch (value) {
            case Map<?, ?> fields -> {
                out.append('{');
                Map<String, Object> ordered = new TreeMap<>();
                fields.forEach((k, v) -> ordered.put(k.toString(), v));
                ordered.forEach((k, v) -> {
                    write(k, out);
                    out.append(':');
                    write(v, out);
                    out.append(',');
                });
                out.append('}');
            }
            case List<?> values -> {
                out.append('[');
                for (Object v : values) {
                    write(v, out);
                    out.append(',');
                }
                out.append(']');
            }
            case String text -> out.append('"').append(text.replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
            default -> out.append(value);
        }
    }
}
