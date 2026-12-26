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

    /**
     * One list for {@link #findTogether}.
     *
     * @param filters as in {@link #find}
     * @param fields  the declared fields to read; every other one is absent from the documents, as if it were empty, except
     *                those that say which currency an amount asked for is in, also an amount in the rows of a Table field
     * @param limit   how many documents at most
     */
    record Selection(String doctype, Map<String, String> filters, List<String> fields, int limit) {
        /** @throws IllegalArgumentException when {@code limit} is negative */
        public Selection {
            if (limit < 0) throw new IllegalArgumentException("the limit for " + doctype + " must not be negative: " + limit);
            filters = Map.copyOf(filters);
            fields = List.copyOf(fields);
        }
    }

    /**
     * Several lists as they were at one and the same moment, each newest first and in the order asked for. Calls of
     * {@link #find} one after the other may see a change of somebody else in one list and not in another.
     *
     * <p>Only the fields asked for leave the database, so a list of documents with large attachments stays small. The
     * documents carry no translations. They are for reading: to change one, {@link #update} it with the changed fields.
     * Like {@link #find}, this reads the current tenant only, leaves the caller's permissions to the app, and returns
     * {@code pii} fields as they are.
     *
     * @throws IllegalArgumentException when a DocType does not declare a field asked for
     */
    List<List<Document>> findTogether(List<Selection> selections);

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
     * {@code SHARED} holders do not queue behind a waiting {@code EXCLUSIVE} one, so an unbroken stream of them delays it;
     * where that can happen, call {@link #takeTurn} first.
     *
     * @throws IllegalStateException  outside a transaction, where the lock would end at once; a lifecycle hook always
     *                                runs inside one
     * @throws DocValidationException when the document does not exist in the current tenant
     */
    void lock(String doctype, String name, LockMode mode);

    /**
     * Waits for a turn at a document, in the order in which transactions asked: whoever asks {@code SHARED} after somebody
     * who waits for {@code EXCLUSIVE} waits behind them. {@code SHARED} turns next to each other go together. The turn lasts
     * until the current transaction ends, and belongs to the current tenant. So an {@code EXCLUSIVE} turn waits only for
     * those who asked before it, however many come later. Everybody behind it waits until its transaction ends: do nothing
     * long in one, and call nobody outside the database.
     *
     * <p>For documents that a steady stream of transactions holds {@code SHARED}. Today these are the shifts of the point of
     * sale, which its sales hold; elsewhere {@link #lock} alone is enough.
     *
     * <p>It is no replacement for {@link #lock}. It holds back only those who take turns too, not somebody who changes the
     * document, and it does not say whether the document exists. Everybody who locks or changes the document has to take a
     * turn just before; whoever does not still passes those who wait.
     *
     * <p>A transaction takes a turn at one document, in the strongest mode it will need. With a turn at another one, or a
     * stronger one at the same, two transactions could wait for each other, so that is refused. Asking again for what the
     * transaction already has changes nothing.
     *
     * @throws IllegalStateException outside a transaction, without a tenant, or when this transaction has taken another turn
     */
    void takeTurn(String doctype, String name, LockMode mode);
}
