-- Keys that clients send with a create request, so that repeating it after a lost connection answers with the document
-- the first one made. A row is written in the transaction that creates its document: it commits or rolls back with it.
-- The primary key makes a second request with the same key wait for the first. document_name is NULL only inside the
-- creating transaction, before the document has its name.
CREATE TABLE astra_idempotency (
    tenant_id     text        NOT NULL,
    doctype       text        NOT NULL,
    key           text        NOT NULL,
    request_hash  bytea       NOT NULL,
    document_name text,
    created_at    timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, doctype, key)
);

-- Finds a tenant's oldest keys for the cleanup.
CREATE INDEX astra_idempotency_age_idx ON astra_idempotency (tenant_id, created_at);

ALTER TABLE astra_idempotency ENABLE ROW LEVEL SECURITY;
ALTER TABLE astra_idempotency FORCE ROW LEVEL SECURITY;

CREATE POLICY astra_idempotency_tenant_isolation ON astra_idempotency
    USING      (tenant_id = current_setting('astra.tenant', true))
    WITH CHECK (tenant_id = current_setting('astra.tenant', true));
