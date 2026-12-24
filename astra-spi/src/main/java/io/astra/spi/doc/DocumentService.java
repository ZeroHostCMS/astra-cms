package io.astra.spi.doc;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Document access for app code (hooks, jobs). Every call runs in the current tenant scope; when it
 * is made from inside a lifecycle hook it joins the caller's transaction, so a hook that writes
 * other documents either commits with the triggering operation or rolls back with it.
 */
public interface DocumentService {

    Optional<Document> get(String doctype, String name);

    /** The documents with these names, by name, read at once; names without a document are left out. */
    Map<String, Document> getAll(String doctype, Collection<String> names);

    /** Documents whose fields equal the given values (or {@code docstatus}), newest first. */
    List<Document> find(String doctype, Map<String, String> filters, int limit);

    Document insert(String doctype, Map<String, Object> data, String owner);

    Optional<Document> update(String doctype, String name, Map<String, Object> patch);

    /**
     * Draft → Submitted, running the DocType's {@code onSubmit} hooks. Called on behalf of a signed-in user,
     * the user's submit permission (and segregation of duties) is checked exactly as for the REST submit,
     * so a hook cannot submit a document its caller could not. Empty when the document does not exist.
     */
    Optional<Document> submit(String doctype, String name);

    /** Submitted → Cancelled, running {@code onCancel} hooks, under the same caller permission check as the REST cancel. */
    Optional<Document> cancel(String doctype, String name);

    /**
     * Sets read-only fields (the ones the system maintains, such as an e-invoice number written by a background job)
     * of a document in any state, submitted included, without running hooks, provided the document is still at
     * {@code version}. Empty when the document is gone or changed since: two pods claiming the same document by
     * moving it from one status to the next cannot both win. Fields that are not declared read-only are refused.
     */
    Optional<Document> updateSystemFields(String doctype, String name, int version, Map<String, Object> fields);

    /** How {@link #lock} holds a document: together with other {@code SHARED} holders, or alone. */
    enum LockMode { SHARED, EXCLUSIVE }

    /**
     * Holds a document until the current transaction ends, waiting for transactions that hold it in a conflicting way.
     * Any number of transactions may hold it {@code SHARED}, and as long as one does, nobody else can change the
     * document or hold it {@code EXCLUSIVE}. An {@code EXCLUSIVE} holder is alone. For example, a hook that adds to a
     * batch takes the batch {@code SHARED} and the one that closes it takes it {@code EXCLUSIVE}: every addition is then
     * either complete before the closing hook reads the batch, or finds it closed.
     *
     * <p>Lock first and read the document afterwards: what was read before may have changed while waiting. Plain reads
     * ({@link #get}, {@link #find}) never wait for a lock.
     *
     * <p>Take the strongest mode you will need at once. Two transactions that both hold a document {@code SHARED} and
     * then both ask for {@code EXCLUSIVE}, or both change it, wait for each other; PostgreSQL ends one of them with an
     * error and rolls it back. The same happens to transactions that lock several documents in different orders.
     * {@code SHARED} holders do not queue behind a waiting {@code EXCLUSIVE} one, so an unbroken stream of them delays it.
     *
     * @throws IllegalStateException  outside a transaction, where the lock would end at once; a lifecycle hook always
     *                                runs inside one
     * @throws DocValidationException when the document does not exist in the current tenant
     */
    void lock(String doctype, String name, LockMode mode);
}
