-- The general ledger creates its months like the stock ledger: a table is finished on its own and then attached, without
-- a default partition. Until now the first posting of a month locked every tenant out of the ledger until its document
-- committed, and rows that had once landed in the default partition stopped their month from ever being created. The
-- ledger also refuses TRUNCATE now, which knows no tenant.
--
-- BACK UP THE DATABASE FIRST. The rows of the default partition move to tables of their own and that partition is dropped.
-- No row changes. When a moved row is not the same in every column, the ledger does not add up to the same per tenant, or
-- anything else goes wrong, everything is rolled back and the kernel does not start.
--
-- Locks: ACCESS EXCLUSIVE on astra_ledger and all its partitions until the migration commits. It waits for open
-- transactions that have used the ledger, a pg_dump included, and every posting and report of every tenant waits behind
-- it. With an empty default partition it reads no rows. Otherwise it adds up the whole ledger twice, writes the rows of
-- the default partition once and compares them. Every month it creates takes several locks at once: with far more than a
-- few hundred months in the default partition, max_locks_per_transaction has to be raised first.
--
-- Pods of the old version may keep running: astra_ledger_ensure_partition keeps its name, arguments and answer. A pod
-- that remembers a month whose creation was rolled back now fails to post in that month, instead of filling the default
-- partition; it does so until it is replaced. One that is already inside the old function while this migration waits or
-- runs finishes it afterwards, and its month then has row-level security but no trigger against TRUNCATE. New pods look
-- for such months every minute and add the trigger (LedgerPartitions).

LOCK TABLE astra_ledger IN ACCESS EXCLUSIVE MODE;

-- Row-level security holds for the owner too, and without a tenant it would show this migration no row at all: the default
-- partition would look empty and be dropped with everything in it. So it is lifted for the owner until the end of this
-- file. Nobody sees that: the lock above keeps every other session out until the commit, which restores it as well.
-- With row_security off, a query that would still be filtered fails instead of leaving rows out.
SET LOCAL row_security = off;
ALTER TABLE astra_ledger         NO FORCE ROW LEVEL SECURITY;
ALTER TABLE astra_ledger_default NO FORCE ROW LEVEL SECURITY;

-- Creates the monthly partition holding `d`, with row-level security on the partition itself so that querying a
-- partition directly is as isolated as querying the parent. The table is finished before it is attached: it is never
-- part of the ledger without its protection, and ATTACH, unlike CREATE TABLE ... PARTITION OF, lets everybody else read
-- and post while this transaction is open. That holds only without a default partition, which ATTACH would lock. ATTACH
-- adds the parent's indexes and row triggers; PostgreSQL does not copy a statement trigger, so each partition gets its
-- own against TRUNCATE. The advisory lock makes a second transaction that needs a new month wait for the first instead
-- of failing on a table that exists by then.
-- Months must stay attached: a table with a month's name counts as that month, so after somebody detaches one, postings
-- dated in it fail until it is attached again or renamed.
CREATE OR REPLACE FUNCTION astra_ledger_ensure_partition(d date) RETURNS text LANGUAGE plpgsql AS $$
DECLARE
    first_day date := date_trunc('month', d)::date;
    part text := 'astra_ledger_' || to_char(first_day, 'YYYY_MM');
BEGIN
    IF to_regclass(part) IS NOT NULL THEN RETURN part; END IF;
    PERFORM pg_advisory_xact_lock(hashtext('astra_ledger_partitions'));
    -- Asked of the catalog table: to_regclass may still answer from what this session cached before it waited.
    IF NOT EXISTS (SELECT 1 FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid
                   WHERE i.inhparent = 'astra_ledger'::regclass AND c.relname = part) THEN
        EXECUTE format('CREATE TABLE %I (LIKE astra_ledger INCLUDING DEFAULTS INCLUDING CONSTRAINTS)', part);
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', part);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', part);
        EXECUTE format('CREATE POLICY %I ON %I USING (tenant_id = current_setting(''astra.tenant'', true)) '
                       || 'WITH CHECK (tenant_id = current_setting(''astra.tenant'', true))', part || '_tenant', part);
        EXECUTE format('CREATE TRIGGER astra_ledger_no_truncate BEFORE TRUNCATE ON %I '
                       || 'FOR EACH STATEMENT EXECUTE FUNCTION astra_ledger_append_only()', part);
        EXECUTE format('ALTER TABLE astra_ledger ATTACH PARTITION %I FOR VALUES FROM (%L) TO (%L)',
                       part, first_day, (first_day + interval '1 month')::date);
    END IF;
    RETURN part;
END $$;

-- TRUNCATE fires no row trigger and knows no row-level security: it would empty the ledger for all tenants. The months
-- created below get their trigger from the function above.
CREATE TRIGGER astra_ledger_no_truncate
    BEFORE TRUNCATE ON astra_ledger
    FOR EACH STATEMENT EXECUTE FUNCTION astra_ledger_append_only();

DO $$
DECLARE
    part regclass;
BEGIN
    FOR part IN SELECT inhrelid::regclass FROM pg_inherits
                WHERE inhparent = 'astra_ledger'::regclass AND inhrelid <> 'astra_ledger_default'::regclass LOOP
        EXECUTE format('CREATE TRIGGER astra_ledger_no_truncate BEFORE TRUNCATE ON %s '
                       || 'FOR EACH STATEMENT EXECUTE FUNCTION astra_ledger_append_only()', part);
    END LOOP;
END $$;

DO $$
DECLARE
    totals text := 'SELECT coalesce(jsonb_object_agg(tenant_id, jsonb_build_array(n, debit, credit)), ''{}'') FROM '
                   || '(SELECT tenant_id, count(*) AS n, sum(debit) AS debit, sum(credit) AS credit FROM astra_ledger GROUP BY tenant_id) t';
    totals_before jsonb;
    totals_after  jsonb;
    month   date;
    part    text;
    changed record;
BEGIN
    IF NOT EXISTS (SELECT 1 FROM astra_ledger_default) THEN
        ALTER TABLE astra_ledger DETACH PARTITION astra_ledger_default;
        RETURN;
    END IF;
    -- The start of the month or of the next one would be no timestamp. Infinite dates are outside, too.
    SELECT posting_date INTO month FROM astra_ledger_default
        WHERE posting_date < '4713-01-01 BC' OR posting_date >= '294276-12-01' LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'astra_ledger_default holds an entry dated %, a date no month can be created for; nothing was changed', month;
    END IF;
    EXECUTE totals INTO totals_before;
    ALTER TABLE astra_ledger DETACH PARTITION astra_ledger_default;
    FOR month IN SELECT DISTINCT date_trunc('month', posting_date)::date FROM astra_ledger_default ORDER BY 1 LOOP
        -- A month with rows in the default partition had no partition, so a table with its name is something else.
        part := 'astra_ledger_' || to_char(month, 'YYYY_MM');
        IF to_regclass(part) IS NOT NULL THEN
            RAISE EXCEPTION 'the month that starts on % needs a table named %, and another one has that name: a detached month, or the same month before or after the year 1; nothing was changed',
                to_char(month, 'YYYY-MM-DD BC'), part;
        END IF;
        PERFORM astra_ledger_ensure_partition(month);
    END LOOP;
    INSERT INTO astra_ledger (id, tenant_id, ledger, posting_date, account, party, debit, credit, voucher_type, voucher_no,
                              is_reversal, remarks, posted_by, posted_at, currency, txn_debit, txn_credit, exchange_rate)
        OVERRIDING SYSTEM VALUE
        SELECT id, tenant_id, ledger, posting_date, account, party, debit, credit, voucher_type, voucher_no,
               is_reversal, remarks, posted_by, posted_at, currency, txn_debit, txn_credit, exchange_rate
        FROM astra_ledger_default ORDER BY id;
    -- Whole rows, byte by byte, so that a column this file does not know stops it as well.
    SELECT d.id, d.posting_date INTO changed
        FROM astra_ledger_default d LEFT JOIN astra_ledger l ON l.id = d.id AND l.posting_date = d.posting_date
        WHERE l.id IS NULL OR d::record OPERATOR(pg_catalog.*<>) l::record LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'entry % of % is not the same after moving it out of astra_ledger_default; nothing was changed', changed.id, changed.posting_date;
    END IF;
    EXECUTE totals INTO totals_after;
    IF totals_after IS DISTINCT FROM totals_before THEN
        RAISE EXCEPTION 'astra_ledger does not add up to the same after moving the default partition; nothing was changed';
    END IF;
EXCEPTION WHEN out_of_memory THEN
    RAISE EXCEPTION 'cannot create all months of astra_ledger_default at once (stopped at the month that starts on %): %. Raise max_locks_per_transaction, now %, and restart PostgreSQL; nothing was changed',
        month, SQLERRM, current_setting('max_locks_per_transaction') USING ERRCODE = 'out_of_memory';
END $$;

DROP TABLE astra_ledger_default;
ALTER TABLE astra_ledger FORCE ROW LEVEL SECURITY;
