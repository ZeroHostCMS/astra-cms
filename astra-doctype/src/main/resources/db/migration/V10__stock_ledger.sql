-- Stock ledger: quantity and value of every item in every warehouse, append-only and partitioned by posting month like
-- astra_ledger. Quantities are in the item's stock unit, values in the tenant's base currency. A trigger refuses UPDATE
-- and DELETE for every role, so a correction is always a new row.

CREATE TABLE astra_stock_ledger (
    id            bigint GENERATED ALWAYS AS IDENTITY,   -- rises in posting order within one item and warehouse
    tenant_id     text           NOT NULL,
    posting_date  date           NOT NULL,
    item          text           NOT NULL,
    warehouse     text           NOT NULL,
    kind          text           NOT NULL,
    qty           numeric(18, 6) NOT NULL,   -- above zero into the warehouse, below zero out of it
    rate          numeric(18, 6),            -- value of one stock unit, rounded for reading; value is what counts
    value         numeric(18, 4) NOT NULL,
    balance_qty   numeric(18, 6) NOT NULL,   -- of the item in the warehouse after this row
    balance_value numeric(18, 4) NOT NULL,
    voucher_type  text           NOT NULL,
    voucher_no    text           NOT NULL,
    voucher_row   text           NOT NULL,
    posted_by     text           NOT NULL,
    posted_at     timestamptz    NOT NULL DEFAULT now(),
    PRIMARY KEY (id, posting_date),
    CONSTRAINT astra_stock_ledger_kind CHECK (CASE kind
        WHEN 'Movement'    THEN qty <> 0 AND qty * value >= 0 AND rate IS NOT NULL
        WHEN 'Revaluation' THEN qty = 0 AND value <> 0
        ELSE kind = 'Reversal' END)
) PARTITION BY RANGE (posting_date);

-- Rows outside the monthly partitions land here; the kernel creates the month before it posts, so normally there are none.
CREATE TABLE astra_stock_ledger_default PARTITION OF astra_stock_ledger DEFAULT;

CREATE INDEX astra_stock_ledger_voucher_idx ON astra_stock_ledger (tenant_id, voucher_type, voucher_no);
CREATE INDEX astra_stock_ledger_item_idx    ON astra_stock_ledger (tenant_id, item, warehouse, id);

-- What each voucher row has posted. A unique key on the ledger itself would have to include the posting date, and so
-- would let a voucher post again on another day; this table is not partitioned.
CREATE TABLE astra_stock_voucher_row (
    tenant_id    text NOT NULL,
    voucher_type text NOT NULL,
    voucher_no   text NOT NULL,
    voucher_row  text NOT NULL,
    kind         text NOT NULL CHECK (kind IN ('Movement', 'Reversal')),
    PRIMARY KEY (tenant_id, voucher_type, voucher_no, voucher_row, kind)
);

-- A cache of the ledger that can be rebuilt from it, and the row that postings of one item and warehouse queue on.
-- No stock has no value, and quantity and value are never on opposite sides of zero.
CREATE TABLE astra_stock_balance (
    tenant_id text           NOT NULL,
    item      text           NOT NULL,
    warehouse text           NOT NULL,
    qty       numeric(18, 6) NOT NULL DEFAULT 0,
    value     numeric(18, 4) NOT NULL DEFAULT 0,
    last_rate numeric(18, 6),   -- of the latest receipt that was not reversed; NULL before the first
    PRIMARY KEY (tenant_id, item, warehouse),
    CONSTRAINT astra_stock_balance_sides CHECK (qty * value >= 0 AND (qty <> 0 OR value = 0))
);

CREATE INDEX astra_stock_balance_warehouse_idx ON astra_stock_balance (tenant_id, warehouse, item);

CREATE FUNCTION astra_stock_append_only() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is append-only: post a reversal instead of %', TG_TABLE_NAME, TG_OP
        USING ERRCODE = 'insufficient_privilege';
END $$;

CREATE TRIGGER astra_stock_ledger_no_update_delete
    BEFORE UPDATE OR DELETE ON astra_stock_ledger
    FOR EACH ROW EXECUTE FUNCTION astra_stock_append_only();

CREATE TRIGGER astra_stock_voucher_row_no_update_delete
    BEFORE UPDATE OR DELETE ON astra_stock_voucher_row
    FOR EACH ROW EXECUTE FUNCTION astra_stock_append_only();

-- Creates the monthly partition holding `d`, with row-level security on the partition itself so that querying a
-- partition directly is as isolated as querying the parent. The advisory lock makes a second transaction that needs the
-- same new month wait for the first instead of failing on a table that exists by then.
CREATE FUNCTION astra_stock_ledger_ensure_partition(d date) RETURNS text LANGUAGE plpgsql AS $$
DECLARE
    first_day date := date_trunc('month', d)::date;
    part text := 'astra_stock_ledger_' || to_char(first_day, 'YYYY_MM');
BEGIN
    IF to_regclass(part) IS NOT NULL THEN RETURN part; END IF;
    PERFORM pg_advisory_xact_lock(hashtext('astra_stock_ledger_partitions'));
    -- Asked of the catalog table: to_regclass may still answer from what this session cached before it waited.
    IF NOT EXISTS (SELECT 1 FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid
                   WHERE i.inhparent = 'astra_stock_ledger'::regclass AND c.relname = part) THEN
        EXECUTE format('CREATE TABLE %I PARTITION OF astra_stock_ledger FOR VALUES FROM (%L) TO (%L)',
                       part, first_day, (first_day + interval '1 month')::date);
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', part);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', part);
        EXECUTE format('CREATE POLICY %I ON %I USING (tenant_id = current_setting(''astra.tenant'', true)) '
                       || 'WITH CHECK (tenant_id = current_setting(''astra.tenant'', true))', part || '_tenant', part);
    END IF;
    RETURN part;
END $$;

ALTER TABLE astra_stock_ledger ENABLE ROW LEVEL SECURITY;
ALTER TABLE astra_stock_ledger FORCE ROW LEVEL SECURITY;
CREATE POLICY astra_stock_ledger_tenant_isolation ON astra_stock_ledger
    USING      (tenant_id = current_setting('astra.tenant', true))
    WITH CHECK (tenant_id = current_setting('astra.tenant', true));

ALTER TABLE astra_stock_ledger_default ENABLE ROW LEVEL SECURITY;
ALTER TABLE astra_stock_ledger_default FORCE ROW LEVEL SECURITY;
CREATE POLICY astra_stock_ledger_default_tenant ON astra_stock_ledger_default
    USING      (tenant_id = current_setting('astra.tenant', true))
    WITH CHECK (tenant_id = current_setting('astra.tenant', true));

ALTER TABLE astra_stock_voucher_row ENABLE ROW LEVEL SECURITY;
ALTER TABLE astra_stock_voucher_row FORCE ROW LEVEL SECURITY;
CREATE POLICY astra_stock_voucher_row_tenant ON astra_stock_voucher_row
    USING      (tenant_id = current_setting('astra.tenant', true))
    WITH CHECK (tenant_id = current_setting('astra.tenant', true));

ALTER TABLE astra_stock_balance ENABLE ROW LEVEL SECURITY;
ALTER TABLE astra_stock_balance FORCE ROW LEVEL SECURITY;
CREATE POLICY astra_stock_balance_tenant ON astra_stock_balance
    USING      (tenant_id = current_setting('astra.tenant', true))
    WITH CHECK (tenant_id = current_setting('astra.tenant', true));
