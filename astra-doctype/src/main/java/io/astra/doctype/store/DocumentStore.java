package io.astra.doctype.store;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.astra.doctype.permission.DocPermissions;
import io.astra.doctype.permission.DocPermissions.Action;
import io.astra.doctype.registry.DocTypeOverlays;
import io.astra.kernel.extension.HookRegistry;
import io.astra.kernel.tenant.TenantRequest;
import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.doctype.DocTypeDefinition;
import io.astra.spi.doctype.FieldDefinition;
import io.astra.spi.doctype.FieldType;
import io.astra.spi.i18n.LocalizedException;
import io.astra.spi.i18n.Message;
import io.astra.spi.tenant.TenantContext;
import io.astra.spi.tenant.TenantProfile;
import io.astra.spi.time.BusinessClock;
import io.quarkus.arc.Arc;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * JSONB document store. Every operation runs in one transaction that first binds the current
 * tenant into a transaction-local PostgreSQL setting; row-level security does the rest.
 * The tenant is never a parameter: it is read from {@link TenantContext}.
 *
 * <p>Calls made while a transaction is open (for example from a lifecycle hook through
 * {@link DocumentService} or the general ledger) join that transaction, so side effects are atomic.
 */
@ApplicationScoped
public class DocumentStore implements DocumentService {

    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() { };
    private static final Pattern AMEND_SUFFIX = Pattern.compile("^(.*)-(\\d+)$");

    @Inject TenantTransactions tx;
    @Inject Instance<GlobalTransactionCoordinator> coordinator;
    @Inject ObjectMapper json;
    @Inject DocTypeOverlays overlays;
    @Inject HookRegistry hooks;
    @Inject SeriesService series;
    @Inject DocPermissions permissions;
    @Inject MaterialisedProjections materialised;
    @Inject TenantProfile profile;
    @Inject BusinessClock clock;
    @Inject IdempotencyStore idempotency;
    @Inject KeyTurns turns;

    /**
     * Lists documents, newest first. {@code filters} match declared fields by equality (the generated
     * expression is the one projected fields are indexed on) or the core {@code docstatus} column.
     */
    public List<Document> list(String doctype, Map<String, String> filters, int limit, int offset) {
        return page(doctype, filters, limit, offset, null, Optional.empty()).docs();
    }

    /** One page of a list and the cursor of the page after it ({@code null} when this page is the last). */
    public record Page(List<Document> docs, String next) { }

    /**
     * Lists documents, newest first, continuing after {@code after} (a cursor from a previous page) when given.
     * A cursor costs the same on page 1 and page 10,000: the query seeks to {@code (modified_at, name)} in the
     * index instead of reading and discarding {@code offset} rows (200 ms at offset 200,000 on 5 million rows,
     * 0.2 ms with a cursor). Ties on {@code modified_at} are broken by {@code name}, unique within a DocType.
     *
     * @param onlyOwner the user whose documents alone are listed, empty for everybody's
     *                  (see {@link DocPermissions#requireReadOwner}); filters narrow it further and cannot lift it
     */
    public Page page(String doctype, Map<String, String> filters, int limit, int offset, String after, Optional<String> onlyOwner) {
        DocTypeDefinition def = overlays.effective(doctype);
        String table = DocTables.of(def);
        StringBuilder sql = new StringBuilder("SELECT * FROM " + table + " WHERE doctype = ?");
        List<Object> params = new ArrayList<>(List.of(doctype));
        onlyOwner.ifPresent(owner -> {
            sql.append(" AND owner = ?");
            params.add(owner);
        });
        boolean range = false;
        for (Map.Entry<String, String> f : filters.entrySet()) {
            range |= appendFilter(def, table, f.getKey(), f.getValue(), sql, params);
        }
        boolean customPlan = range;
        if (after != null && !after.isBlank()) {
            ListCursor cursor = ListCursor.parse(after);
            sql.append(" AND (modified_at, name) < (?, ?)");
            params.add(java.time.OffsetDateTime.ofInstant(cursor.modifiedAt(), java.time.ZoneOffset.UTC));
            params.add(cursor.name());
        }
        sql.append(" ORDER BY modified_at DESC, name DESC LIMIT ? OFFSET ?");
        params.add(limit + 1); // one extra row tells whether another page exists
        params.add(offset);
        return inTenantTx(conn -> {
            List<Document> out = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                // A range's selectivity depends on its value: plan each execution with the value. A generic plan
                // of a server-prepared statement walks the newest-first index and filters (hundreds of ms).
                if (customPlan && ps.isWrapperFor(org.postgresql.PGStatement.class)) {
                    ps.unwrap(org.postgresql.PGStatement.class).setPrepareThreshold(0);
                }
                for (int i = 0; i < params.size(); i++) ps.setObject(i + 1, params.get(i));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) out.add(read(rs));
                }
            }
            if (out.size() <= limit) return new Page(out, null);
            List<Document> docs = out.subList(0, limit);
            Document last = docs.getLast();
            return new Page(List.copyOf(docs), new ListCursor(last.modifiedAt(), last.name()).encode());
        });
    }

    private static final Map<String, String> RANGE = Map.of("gt", ">", "gte", ">=", "lt", "<", "lte", "<=");

    /**
     * One filter: {@code field=value} (equality) or {@code field__gt|__gte|__lt|__lte=value} (range).
     * <ul>
     *   <li>{@code docstatus}: equality on the core column.</li>
     *   <li>{@code created_at}, {@code modified_at}: any comparison on the core columns (ISO date or date-time;
     *       without an offset, the tenant's local time).</li>
     *   <li>A materialised field ({@code projected: materialised}): any comparison on its typed column, which an
     *       index serves under row-level security; until existing rows are backfilled, the same comparison on the
     *       value computed from {@code data}, so results are complete either way.</li>
     *   <li>Any other declared field: equality on {@code astra_field(data, f)}, the projected expression.
     *       Range filters on them are refused: they could not use an index and would scan the tenant.</li>
     * </ul>
     */
    private boolean appendFilter(DocTypeDefinition def, String table, String key, String value, StringBuilder sql, List<Object> params) {
        String name = key;
        String op = "=";
        int split = key.lastIndexOf("__");
        if (split > 0 && RANGE.containsKey(key.substring(split + 2))) {
            name = key.substring(0, split);
            op = RANGE.get(key.substring(split + 2));
        }
        switch (name) {
            case "docstatus" -> {
                if (!op.equals("=")) throw DocValidationException.of("doctype.filter.docstatus-equality");
                sql.append(" AND docstatus = ?");
                params.add(parseDocstatus(value));
            }
            case "created_at", "modified_at" -> {
                sql.append(" AND ").append(name).append(' ').append(op).append(" ?");
                try {
                    params.add(Datetimes.parse(value, clock.zone()));
                } catch (RuntimeException e) {
                    throw DocValidationException.of("doctype.filter.not-a-date", "field", name, "value", value);
                }
            }
            default -> {
                String fieldName = name;
                FieldDefinition field = def.field(fieldName)
                        .orElseThrow(() -> DocValidationException.of("doctype.filter.unknown", "field", key, "doctype", def.name()));
                Optional<MaterialisedProjections.Column> column = field.materialised()
                        ? materialised.column(table, fieldName) : Optional.empty();
                if (column.isPresent()) {
                    MaterialisedProjections.Column c = column.get();
                    sql.append(" AND ").append(materialised.ready(c) ? c.name() : "(" + c.expression("data") + ")")
                            .append(' ').append(op).append(" ?");
                    params.add(c.parse(value, op, clock::zone));
                } else if (op.equals("=") && field.type() == FieldType.DATETIME) {
                    // Stored as written with an offset; text from before that rule matches only as it was written.
                    String e = ProjectionIndexer.expression(field);
                    sql.append(" AND (").append(e).append(" = ? OR ").append(e).append(" = ?)");
                    try {
                        params.add(Datetimes.text(Datetimes.parse(value, clock.zone())));
                    } catch (java.time.DateTimeException notADate) {
                        throw DocValidationException.of("doctype.filter.not-a-date", "field", fieldName, "value", value);
                    }
                    params.add(value);
                } else if (op.equals("=") && field.type() == FieldType.CURRENCY_CODE && value.equals(profile.baseCurrency().getCurrencyCode())) {
                    // A document that names no currency is in the base one, and is shown so.
                    String e = ProjectionIndexer.expression(field);
                    sql.append(" AND (").append(e).append(" = ? OR ").append(e).append(" IS NULL OR ").append(e).append(" = '')");
                    params.add(value);
                } else if (op.equals("=")) {
                    Set<String> spellings = TypedValues.filter(field, value);
                    String equal = ProjectionIndexer.expression(field) + " = ?";
                    sql.append(" AND (").append(String.join(" OR ", Collections.nCopies(spellings.size(), equal))).append(')');
                    params.addAll(spellings);
                } else {
                    throw DocValidationException.of("doctype.filter.range-unsupported", "field", fieldName);
                }
            }
        }
        return !op.equals("=");
    }

    @Override
    public List<Document> find(String doctype, Map<String, String> filters, int limit) {
        return list(doctype, filters, limit, 0);
    }

    /** One statement sees one snapshot, whatever is committed while it runs. */
    @Override
    public List<List<Document>> findTogether(List<Selection> selections) {
        List<List<Document>> out = new ArrayList<>();
        if (selections.isEmpty()) return out;
        StringBuilder sql = new StringBuilder("SELECT * FROM (");
        List<Object> params = new ArrayList<>();
        for (Selection s : selections) {
            DocTypeDefinition def = overlays.effective(s.doctype());
            String table = DocTables.of(def);
            if (!out.isEmpty()) sql.append(" UNION ALL ");
            // Expanding the document once costs one read of a large value; asking for it field by field costs one each.
            sql.append("(SELECT ").append(out.size()).append(" AS part, doctype, name, docstatus, owner, created_at, modified_at, version, amended_from, ")
                    .append("(SELECT coalesce(jsonb_object_agg(f.key, f.value), '{}'::jsonb) FROM jsonb_each(data) f WHERE f.key = ANY (?)) AS data FROM ")
                    .append(table).append(" WHERE doctype = ?");
            params.add(readable(def, s.fields()));
            params.add(s.doctype());
            s.filters().forEach((key, value) -> appendFilter(def, table, key, value, sql, params));
            sql.append(" ORDER BY modified_at DESC, name DESC LIMIT ?)");
            params.add(s.limit());
            out.add(new ArrayList<>());
        }
        sql.append(") selected ORDER BY part, modified_at DESC, name DESC");
        return inTenantTx(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                for (int i = 0; i < params.size(); i++) {
                    if (params.get(i) instanceof String[] names) ps.setArray(i + 1, conn.createArrayOf("text", names));
                    else ps.setObject(i + 1, params.get(i));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) out.get(rs.getInt("part")).add(read(rs));
                }
            }
            return out;
        });
    }

    /**
     * The fields themselves and those that say which currency an amount is in: {@link Document#money} needs them, and so
     * do the rows of a Table field whose currency is a field of the document.
     */
    private String[] readable(DocTypeDefinition def, List<String> fields) {
        Set<String> names = new LinkedHashSet<>();
        for (String name : fields) {
            FieldDefinition field = def.field(name).orElseThrow(() -> new IllegalArgumentException(def.name() + " has no field " + name));
            names.add(name);
            if (field.currencyField() != null) names.add(field.currencyField());
            if (field.type() != FieldType.TABLE) continue;
            DocTypeDefinition child = overlays.effective(field.options().getFirst());
            for (FieldDefinition cell : child.fields()) {
                if (cell.currencyField() != null && child.field(cell.currencyField()).isEmpty()) names.add(cell.currencyField());
            }
        }
        return names.toArray(String[]::new);
    }

    @Override
    public Optional<Document> get(String doctype, String name) {
        DocTypeDefinition def = overlays.effective(doctype);
        String table = DocTables.of(def);
        Optional<java.time.OffsetDateTime> notBefore = createdNotBefore(def, name);
        return inTenantTx(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT * FROM " + table + " WHERE doctype = ? AND name = ?" + (notBefore.isPresent() ? " AND created_at >= ?" : ""))) {
                ps.setString(1, doctype);
                ps.setString(2, name);
                if (notBefore.isPresent()) ps.setObject(3, notBefore.get());
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(read(rs)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public Map<String, Document> getAll(String doctype, Collection<String> names) {
        if (names.isEmpty()) return Map.of();
        String table = DocTables.of(overlays.effective(doctype));
        return inTenantTx(conn -> {
            try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM " + table + " WHERE doctype = ? AND name = ANY (?)")) {
                ps.setString(1, doctype);
                ps.setArray(2, conn.createArrayOf("text", names.stream().distinct().toArray()));
                try (ResultSet rs = ps.executeQuery()) {
                    Map<String, Document> out = new java.util.HashMap<>();
                    while (rs.next()) out.put(rs.getString("name"), read(rs));
                    return out;
                }
            }
        });
    }

    @Override
    public Document insert(String doctype, Map<String, Object> data, String owner) {
        return insert(doctype, data, owner, null);
    }

    /** Creates a document whose translatable fields are written in {@code contentLanguage} (null: the tenant's default). */
    public Document insert(String doctype, Map<String, Object> data, String owner, String contentLanguage) {
        DocTypeDefinition def = overlays.effective(doctype);
        ContentTranslations.Input input = ContentTranslations.split(def, data, contentLanguage, profile);
        ContentTranslations.fillDefaults(input);
        DocumentValidator.rejectReadOnly(def, input.data());
        Datetimes.normalise(def, input.data(), clock::zone);
        ChildRows.accept(def, input.data(), null, overlays::effective, clock::zone, profile::baseCurrency);
        Document doc = new Document(doctype, input.data()).owner(owner);
        ContentTranslations.merge(doc, input.texts());
        return inTenantTx(conn -> persistNew(conn, def, doc, Map.of()));
    }

    /** What {@link #create} answers: the document, and whether an earlier request with the same key made it. */
    public record Created(Document document, boolean replay) { }

    /**
     * {@link #insert(String, Map, String, String)} and, when {@code submit} is set, {@link #submit}, in one transaction:
     * both happen or neither.
     *
     * <p>With a {@code key}, a repeated request returns the document that the first one made, as it is now, and runs
     * nothing. A repeat that arrives while the first is still running waits for it, and does the work itself if the
     * first fails; when the first takes too long, the repeat fails with {@link KeyBusyException}. A caller who may not read that document gets the same 404, naming the key, whether or not the two
     * requests agree: that a key was used cannot be hidden, whose document it stands for and what is in it can.
     *
     * @param key      the client's name for this request, or null
     * @param readable whether the caller may read a document
     */
    public Created create(String doctype, Map<String, Object> data, String owner, String contentLanguage, boolean submit,
                          String key, Predicate<Document> readable) {
        if (submit) requireSubmittableOnCreate(doctype);
        if (key == null) return inTenantTx(conn -> new Created(insertAndSubmit(doctype, data, owner, contentLanguage, submit), false));
        IdempotencyStore.requireValid(key);
        byte[] hash = IdempotencyStore.hash(data, contentLanguage, submit);
        return turns.take(doctype, key, () -> inTenantTx(conn -> {
            // Before any hook runs: a repeat has to wait here, not after it has done the work a second time.
            Optional<IdempotencyStore.Held> held = idempotency.claim(conn, doctype, key, hash);
            if (held.isPresent()) {
                Document existing = get(doctype, held.get().documentName()).filter(readable)
                        .orElseThrow(() -> new LocalizedException(404, Message.of("doc.not-found", "doctype", doctype, "name", key)));
                if (!MessageDigest.isEqual(hash, held.get().requestHash())) {
                    throw new LocalizedException(409, Message.of("doc.idempotency.conflict", "doctype", doctype));
                }
                return new Created(existing, true);
            }
            Document created = insertAndSubmit(doctype, data, owner, contentLanguage, submit);
            idempotency.complete(conn, doctype, key, created.name());
            return new Created(created, false);
        }));
    }

    /** Runs inside the caller's transaction, which both steps join. */
    private Document insertAndSubmit(String doctype, Map<String, Object> data, String owner, String contentLanguage, boolean submit) {
        Document draft = insert(doctype, data, owner, contentLanguage);
        return submit ? submit(doctype, draft.name()).orElseThrow() : draft;
    }

    @Override
    public void lock(String doctype, String name, LockMode mode) {
        if (!TenantTransactions.open()) throw new IllegalStateException("lock needs an open transaction: it would be released at once");
        DocTypeDefinition def = overlays.effective(doctype);
        Optional<java.time.OffsetDateTime> notBefore = createdNotBefore(def, name);
        inTenantTx(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT 1 FROM " + DocTables.of(def) + " WHERE doctype = ? AND name = ?" + (notBefore.isPresent() ? " AND created_at >= ?" : "")
                            + (mode == LockMode.EXCLUSIVE ? " FOR UPDATE" : " FOR SHARE"))) {
                ps.setString(1, doctype);
                ps.setString(2, name);
                if (notBefore.isPresent()) ps.setObject(3, notBefore.get());
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) throw DocValidationException.of("doc.not-found", "doctype", doctype, "name", name);
                }
            }
            return null;
        });
    }

    /**
     * An advisory lock, because PostgreSQL serves those in order of arrival and row locks not. It ends with the transaction,
     * so it also works behind a pooler that hands out connections by transaction. Two documents whose keys have one hash only
     * wait for each other, because a transaction takes a turn at one document only.
     */
    @Override
    public void takeTurn(String doctype, String name, LockMode mode) {
        if (!TenantTransactions.claimTurn(new TenantTransactions.Turn(doctype, name, mode == LockMode.EXCLUSIVE))) return;
        inTenantTx(conn -> {
            try (PreparedStatement ps = conn.prepareStatement("SELECT " + (mode == LockMode.EXCLUSIVE ? "pg_advisory_xact_lock" : "pg_advisory_xact_lock_shared")
                    + "(hashtextextended('astra_turn/' || ? || '/' || ? || '/' || ?, 0))")) {
                ps.setString(1, TenantContext.require());
                ps.setString(2, doctype);
                ps.setString(3, name);
                ps.execute();
            }
            return null;
        });
    }

    @Override
    public Optional<Document> update(String doctype, String name, Map<String, Object> patch) {
        return update(doctype, name, patch, null, existing -> { });
    }

    /**
     * Updates a draft; {@code check} sees the stored document before anything changes (the REST resource
     * evaluates write permission, including if-owner rules, there). Reading, checking and writing happen in
     * one transaction, so a request costs one round of tenant binding and one read, not two.
     * Translatable fields in the patch are in {@code contentLanguage} (null: the tenant's default).
     */
    public Optional<Document> update(String doctype, String name, Map<String, Object> patch, String contentLanguage,
                                     java.util.function.Consumer<Document> check) {
        DocTypeDefinition def = overlays.effective(doctype);
        return inTenantTx(conn -> {
            Optional<Document> existing = get(doctype, name);
            if (existing.isEmpty()) return Optional.empty();
            Document doc = existing.get();
            check.accept(doc);
            Map<String, Object> wrong = TypedValues.wrong(def, doc.data(), overlays::effective);
            ContentTranslations.Input input = ContentTranslations.split(def, patch, contentLanguage, profile);
            DocumentValidator.rejectReadOnly(def, input.data());
            Datetimes.normalise(def, input.data(), clock::zone);
            requireDraft(doc);
            ChildRows.accept(def, input.data(), doc, overlays::effective, clock::zone, profile::baseCurrency);
            input.data().forEach(doc::set);
            ContentTranslations.merge(doc, input.texts());
            DocumentValidator.applyDefaultsAndValidate(def, doc, overlays::effective, profile::baseCurrency, wrong);
            hooks.beforeSave(doc);
            ChildRows.identify(def, doc.data());
            TypedValues.check(def, doc.data(), overlays::effective, () -> wrong);
            validateLinks(conn, def, doc);
            Document saved = write(conn, doc, doc.docstatus());
            hooks.afterSave(saved);
            return Optional.of(saved);
        });
    }

    /**
     * Draft → Submitted. Submitted documents are immutable; {@code onSubmit} hooks run in the same transaction.
     * When a user is signed in, their submit permission is checked here too, so a hook that submits other
     * documents (through {@link DocumentService}) cannot do more than its caller may.
     */
    @Override
    public Optional<Document> submit(String doctype, String name) {
        DocTypeDefinition def = requireSubmittable(doctype);
        return global(def, "submit " + doctype + " " + name, () -> inTenantTx(conn -> {
            Optional<Document> existing = get(doctype, name);
            if (existing.isEmpty()) return Optional.empty();
            Document doc = existing.get();
            requireDraft(doc);
            requireCaller(doc, Action.SUBMIT);
            Map<String, Object> wrong = TypedValues.wrong(def, doc.data(), overlays::effective);
            hooks.onSubmit(doc);
            ChildRows.identify(def, doc.data());
            DocumentValidator.applyDefaultsAndValidate(def, doc, overlays::effective, profile::baseCurrency, wrong);
            validateLinks(conn, def, doc);
            return Optional.of(write(conn, doc, 1));
        }));
    }

    /**
     * Submitted → Cancelled. {@code onCancel} hooks reverse side effects in the same transaction or veto it.
     * A signed-in caller needs cancel permission, also when a hook cancels on their behalf.
     */
    @Override
    public Optional<Document> cancel(String doctype, String name) {
        DocTypeDefinition def = requireSubmittable(doctype);
        return global(def, "cancel " + doctype + " " + name, () -> inTenantTx(conn -> {
            Optional<Document> existing = get(doctype, name);
            if (existing.isEmpty()) return Optional.empty();
            Document doc = existing.get();
            if (doc.docstatus() != 1) throw DocValidationException.of("doc.cancel.not-submitted");
            requireCaller(doc, Action.CANCEL);
            Map<String, Object> wrong = TypedValues.wrong(def, doc.data(), overlays::effective);
            hooks.onCancel(doc);
            ChildRows.identify(def, doc.data());
            TypedValues.check(def, doc.data(), overlays::effective, () -> wrong);
            return Optional.of(write(conn, doc, 2));
        }));
    }

    @Override
    public Optional<Document> updateSystemFields(String doctype, String name, int version, Map<String, Object> fields) {
        DocTypeDefinition def = overlays.effective(doctype);
        for (String f : fields.keySet()) {
            if (def.field(f).filter(FieldDefinition::readOnly).isEmpty()) {
                throw DocValidationException.of("doctype.field.not-system", "field", f, "doctype", doctype);
            }
        }
        Map<String, Object> written = new LinkedHashMap<>(fields);
        ChildRows.identify(def, written);
        TypedValues.check(def, written, overlays::effective,
                () -> get(doctype, name).map(d -> TypedValues.wrong(def, d.data(), overlays::effective)).orElse(Map.of()));
        String table = DocTables.of(def);
        Optional<java.time.OffsetDateTime> notBefore = createdNotBefore(def, name);
        return inTenantTx(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE " + table + " SET data = data || ?::jsonb, modified_at = now(), version = version + 1 "
                            + "WHERE doctype = ? AND name = ? AND version = ?" + (notBefore.isPresent() ? " AND created_at >= ?" : "") + " RETURNING *")) {
                ps.setString(1, toJson(written));
                ps.setString(2, doctype);
                ps.setString(3, name);
                ps.setInt(4, version);
                if (notBefore.isPresent()) ps.setObject(5, notBefore.get());
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(read(rs)) : Optional.<Document>empty();
                }
            }
        });
    }

    /**
     * Runs a submit or cancel inside a global transaction when the DocType asks for one and a coordinator
     * is connected; the kernel's database transaction inside commits last, then the global one.
     */
    private <T> T global(DocTypeDefinition def, String name, Supplier<T> work) {
        if (def.globalTransaction() && coordinator.isResolvable() && coordinator.get().available()) {
            return coordinator.get().inGlobal(name, work);
        }
        return work.get();
    }

    /** Cancelled → new draft revision named {@code <original>-1}, {@code -2}, … linked through {@code amendedFrom}. */
    public Optional<Document> amend(String doctype, String name, String owner) {
        DocTypeDefinition def = requireSubmittable(doctype);
        return inTenantTx(conn -> {
            Optional<Document> existing = get(doctype, name);
            if (existing.isEmpty()) return Optional.empty();
            Document cancelled = existing.get();
            if (cancelled.docstatus() != 2) throw DocValidationException.of("doc.amend.not-cancelled");
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT name, owner FROM " + DocTables.of(def) + " WHERE doctype = ? AND amended_from = ?")) {
                ps.setString(1, doctype);
                ps.setString(2, name);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        // Somebody else may have amended it: the caller learns that it is done, not a name they may not read.
                        if (hiddenFromCaller(new Document(doctype, Map.of()).owner(rs.getString(2)))) throw DocValidationException.of("doc.amend.already-done", "name", name);
                        throw DocValidationException.of("doc.amend.already", "name", name, "amendment", rs.getString(1));
                    }
                }
            }
            // Read-only fields belong to the kernel and hooks; the new revision recomputes them.
            Map<String, Object> copy = new LinkedHashMap<>(cancelled.data());
            def.fields().stream().filter(FieldDefinition::readOnly).forEach(f -> copy.remove(f.name()));
            ChildRows.forgetComputed(def, copy, overlays::effective);
            Document draft = new Document(doctype, copy).owner(owner)
                    .name(amendedName(cancelled)).amendedFrom(name);
            def.fields().stream().filter(FieldDefinition::readOnly).forEach(f -> ContentTranslations.forget(draft, f.name()));
            return Optional.of(persistNew(conn, def, draft, TypedValues.wrong(def, cancelled.data(), overlays::effective)));
        });
    }

    /** @param wrong the wrong values of the document this one is a revision of, which it may keep */
    private Document persistNew(Connection conn, DocTypeDefinition def, Document doc, Map<String, Object> wrong) throws SQLException {
        if (def.child()) throw DocValidationException.of("doctype.child.no-documents", "doctype", def.name());
        withCurrencies(doc);
        DocumentValidator.applyDefaultsAndValidate(def, doc, overlays::effective, profile::baseCurrency, wrong);
        hooks.beforeSave(doc);
        ChildRows.identify(def, doc.data());
        TypedValues.check(def, doc.data(), overlays::effective, () -> wrong);
        validateLinks(conn, def, doc);
        String table = DocTables.of(def);
        boolean chosenName = doc.name() != null || def.naming().byField();   // not from a series or random
        if (doc.name() == null) doc.name(assignName(conn, def, doc));
        if (chosenName && def.partitionedByMonth()) requireUniqueAcrossMonths(conn, table, doc);
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO " + table + " (id, tenant_id, doctype, name, owner, data, amended_from) "
                        + "VALUES (?, ?, ?, ?, ?, ?::jsonb, ?) RETURNING *")) {
            ps.setObject(1, UUID.randomUUID());
            ps.setString(2, TenantContext.require());
            ps.setString(3, doc.doctype());
            ps.setString(4, doc.name());
            ps.setString(5, doc.owner());
            ps.setString(6, toJson(doc.data()));
            ps.setString(7, doc.amendedFrom());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                Document saved = read(rs);
                hooks.afterSave(saved);
                return saved;
            }
        } catch (SQLException e) {
            if ("23505".equals(e.getSQLState())) {
                throw DocValidationException.of("doc.already-exists", "doctype", doc.doctype(), "name", doc.name());
            }
            throw e;
        }
    }

    /**
     * For a month-partitioned DocType named by a dated series, the earliest {@code created_at} its document can have:
     * a name is issued when the document is created (amendments later still), so nothing named on day D was created
     * before D. Given to PostgreSQL as {@code created_at >= ?}, it skips every older month's partition, so a lookup
     * by name reads one or two partitions instead of all. The name is dated in
     * the tenant's time zone, at most 14 hours ahead of UTC, so one day of margin covers every zone.
     */
    static Optional<java.time.OffsetDateTime> createdNotBefore(DocTypeDefinition def, String name) {
        if (!def.partitionedByMonth() || !def.naming().bySeries()) return Optional.empty();
        return SeriesService.dateOf(def.naming().series(), name)
                .map(d -> d.minusDays(1).atStartOfDay().atOffset(java.time.ZoneOffset.UTC));
    }

    /**
     * In a month-partitioned table the unique key also holds {@code created_at}, so PostgreSQL does not reject a
     * duplicate name. A name chosen by the caller (field naming, amendment) is checked across months here, under a
     * transaction-scoped advisory lock on the name so two concurrent creations cannot both pass. Series and random
     * names are unique by construction and skip this.
     *
     * <p>The lock and the look are two statements: one statement sees the data as it was before it waited, and would
     * miss the document whose creation it waited for.
     */
    private static void requireUniqueAcrossMonths(Connection conn, String table, Document doc) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(? || '/' || ? || '/' || ?, 0))")) {
            ps.setString(1, TenantContext.require());
            ps.setString(2, doc.doctype());
            ps.setString(3, doc.name());
            ps.execute();
        }
        try (PreparedStatement ps = conn.prepareStatement("SELECT EXISTS (SELECT 1 FROM " + table + " WHERE doctype = ? AND name = ?)")) {
            ps.setString(1, doc.doctype());
            ps.setString(2, doc.name());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                if (rs.getBoolean(1)) throw DocValidationException.of("doc.already-exists", "doctype", doc.doctype(), "name", doc.name());
            }
        }
    }

    /** Writes data and docstatus with an optimistic version check. */
    private Document write(Connection conn, Document doc, int docstatus) throws SQLException {
        DocTypeDefinition def = overlays.effective(doc.doctype());
        String table = DocTables.of(def);
        Optional<java.time.OffsetDateTime> notBefore = createdNotBefore(def, doc.name());
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE " + table + " SET data = ?::jsonb, docstatus = ?, modified_at = now(), version = version + 1 "
                        + "WHERE doctype = ? AND name = ? AND version = ?" + (notBefore.isPresent() ? " AND created_at >= ?" : "") + " RETURNING *")) {
            ps.setString(1, toJson(doc.data()));
            ps.setInt(2, docstatus);
            ps.setString(3, doc.doctype());
            ps.setString(4, doc.name());
            ps.setInt(5, doc.version());
            if (notBefore.isPresent()) ps.setObject(6, notBefore.get());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw DocValidationException.of("doc.concurrent-modification", "doctype", doc.doctype(), "name", doc.name());
                return read(rs);
            }
        }
    }

    /**
     * The signed-in user's permission for a lifecycle step, evaluated with their roles in the tenant being
     * written (none when that is not the request's tenant). Without a user (startup or background jobs,
     * kernel fixtures) there is no caller to check. The REST resource checks the same rule before calling in,
     * so for a direct request this repeats an identical decision.
     */
    private void requireCaller(Document doc, Action action) {
        TenantRequest request = caller();
        if (request == null) return;
        Set<String> roles = rolesHere(request);
        if (action == Action.SUBMIT) permissions.requireSubmit(doc.doctype(), roles, request.userId(), doc);
        else permissions.require(doc.doctype(), roles, action);
    }

    private boolean hiddenFromCaller(Document doc) {
        TenantRequest request = caller();
        return request != null && permissions.hides(doc.doctype(), rolesHere(request), request.userId(), doc);
    }

    /** The request of a signed-in user, or null. */
    private static TenantRequest caller() {
        TenantRequest request = Arc.container().requestContext().isActive()
                ? Arc.container().instance(TenantRequest.class).get() : null;
        return request == null || request.userId() == null ? null : request;
    }

    private static Set<String> rolesHere(TenantRequest request) {
        return TenantContext.require().equals(request.tenantId()) ? request.roles() : Set.of();
    }

    /** One use of a Link: where it is, for the error, and what it must find. */
    private record LinkUse(String field, Target target) { }

    private record Target(String doctype, String name) { }

    /**
     * Every non-empty Link field, of the document and of its rows, must name an existing document of its target DocType
     * in this tenant. All are checked with one statement (one round trip, however many Links), each target once.
     */
    private void validateLinks(Connection conn, DocTypeDefinition def, Document doc) throws SQLException {
        List<LinkUse> uses = new ArrayList<>();
        collectLinks(def, doc.data(), "", uses);
        for (FieldDefinition table : def.tables()) {
            DocTypeDefinition child = overlays.effective(table.options().getFirst());
            int i = 0;
            for (Document.Row row : doc.rows(table.name())) collectLinks(child, row.data(), ChildRows.at(table, i++), uses);
        }
        if (uses.isEmpty()) return;
        // Targets may live in different tables (a Waybill in astra_doc_txn links an order there and a hub in
        // astra_doc): one SELECT per table, joined with UNION ALL, still one round trip.
        Map<String, List<Target>> byTable = new LinkedHashMap<>();
        Map<Target, java.time.OffsetDateTime> notBefore = new java.util.HashMap<>();
        for (Target target : uses.stream().map(LinkUse::target).distinct().toList()) {
            String table = DocTables.SHARED;   // an unknown target DocType has no documents: reported as not found
            try {
                DocTypeDefinition to = overlays.effective(target.doctype());
                table = DocTables.of(to);
                createdNotBefore(to, target.name()).ifPresent(t -> notBefore.put(target, t));
            } catch (RuntimeException unknownDocType) {
                // reported as not found below
            }
            byTable.computeIfAbsent(table, k -> new ArrayList<>()).add(target);
        }
        StringBuilder sql = new StringBuilder();
        for (Map.Entry<String, List<Target>> e : byTable.entrySet()) {
            if (!sql.isEmpty()) sql.append(" UNION ALL ");
            sql.append("SELECT doctype, name FROM ").append(e.getKey()).append(" WHERE ");
            int k = 0;
            for (Target target : e.getValue()) {
                sql.append(k++ == 0 ? "" : " OR ").append("(doctype = ? AND name = ?")
                        .append(notBefore.containsKey(target) ? " AND created_at >= ?)" : ")");
            }
        }
        Set<Target> found = new java.util.HashSet<>();
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            int p = 1;
            for (List<Target> targets : byTable.values()) {
                for (Target target : targets) {
                    ps.setString(p++, target.doctype());
                    ps.setString(p++, target.name());
                    if (notBefore.containsKey(target)) ps.setObject(p++, notBefore.get(target));
                }
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) found.add(new Target(rs.getString(1), rs.getString(2)));
            }
        }
        List<Message> errors = uses.stream().filter(u -> !found.contains(u.target()))
                .map(u -> Message.of("doc.link.not-found", "field", u.field(), "doctype", u.target().doctype(), "target", u.target().name())).toList();
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
    }

    private static void collectLinks(DocTypeDefinition def, Map<String, Object> data, String at, List<LinkUse> into) {
        for (FieldDefinition f : def.fields()) {
            if (f.type() != FieldType.LINK || f.options().isEmpty()) continue;
            Object target = data.get(f.name());
            if (target == null || target.toString().isBlank()) continue;
            into.add(new LinkUse(at + f.name(), new Target(f.options().getFirst(), target.toString())));
        }
    }

    /** Fails with a validation error when the DocType has no submit lifecycle. */
    public DocTypeDefinition requireSubmittable(String doctype) {
        DocTypeDefinition def = overlays.effective(doctype);
        if (!def.submittable()) throw DocValidationException.of("doctype.not-submittable", "doctype", doctype);
        return def;
    }

    /**
     * Fails when documents of this DocType cannot be created and submitted in one transaction. A global transaction must
     * end after the kernel's own; begun by a submit inside it, it would commit its branches before the document.
     */
    public void requireSubmittableOnCreate(String doctype) {
        if (overlays.effective(doctype).child()) throw DocValidationException.of("doctype.child.no-documents", "doctype", doctype);
        if (requireSubmittable(doctype).globalTransaction()) {
            throw DocValidationException.of("doc.submit.global-transaction", "doctype", doctype);
        }
    }

    private static void requireDraft(Document doc) {
        if (doc.docstatus() == 1) throw DocValidationException.of("doc.submitted-immutable");
        if (doc.docstatus() == 2) throw DocValidationException.of("doc.cancelled-immutable");
    }

    private static String amendedName(Document cancelled) {
        Matcher m = AMEND_SUFFIX.matcher(cancelled.name());
        if (cancelled.amendedFrom() != null && m.matches()) {
            return m.group(1) + "-" + (Integer.parseInt(m.group(2)) + 1);
        }
        return cancelled.name() + "-1";
    }

    private static int parseDocstatus(String v) {
        return switch (v) {
            case "0", "1", "2" -> Integer.parseInt(v);
            default -> throw DocValidationException.of("doctype.filter.docstatus-value");
        };
    }

    private String assignName(Connection conn, DocTypeDefinition def, Document doc) throws SQLException {
        if (def.naming().byField()) {
            String v = doc.getString(def.naming().field());
            if (v == null || v.isBlank()) throw DocValidationException.of("doctype.naming.empty", "field", def.naming().field());
            return v;
        }
        if (def.naming().bySeries()) return series.next(conn, def.naming().series(), def.naming().gapless());
        return UUID.randomUUID().toString();
    }

    private String toJson(Map<String, Object> data) {
        try {
            return json.writeValueAsString(data);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw DocValidationException.of("doc.not-serialisable", "cause", e.getOriginalMessage());
        }
    }

    private Document read(ResultSet rs) throws SQLException {
        try {
            Map<String, Object> data = json.readValue(rs.getString("data"), MAP);
            return withCurrencies(new Document(rs.getString("doctype"), data))
                    .name(rs.getString("name"))
                    .docstatus(rs.getInt("docstatus"))
                    .owner(rs.getString("owner"))
                    .createdAt(rs.getObject("created_at", Timestamp.class).toInstant())
                    .modifiedAt(rs.getObject("modified_at", Timestamp.class).toInstant())
                    .version(rs.getInt("version"))
                    .amendedFrom(rs.getString("amended_from"));
        } catch (java.io.IOException e) {
            throw new SQLException("corrupt JSONB payload", e);
        }
    }

    /** Lets hooks read amounts as money: the DocType says where a field's currency comes from. */
    private Document withCurrencies(Document doc) {
        return doc.currencies(field -> overlays.effective(doc.doctype()).currencyOf(field, doc.data(), profile::baseCurrency))
                .rowCurrencies((table, row, field) -> {
                    DocTypeDefinition child = overlays.effective(overlays.effective(doc.doctype()).field(table).orElseThrow().options().getFirst());
                    String code = child.field(field).map(FieldDefinition::currencyField).orElse(null);
                    return child.currencyOf(field, code == null || child.field(code).isPresent() ? row : doc.data(), profile::baseCurrency);
                });
    }

    private <T> T inTenantTx(TenantTransactions.SqlWork<T> work) {
        return tx.inTenantTx(work);
    }
}
