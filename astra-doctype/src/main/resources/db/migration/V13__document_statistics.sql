-- PostgreSQL picks an index by its statistics. As long as they do not know a tenant, it expects none of its documents and
-- may read all documents of a DocType to find one by its name. A share of the table makes that worse as it grows: with 2 %
-- and a million documents of others, a new shop would write 20,000 before anybody looks. So the document tables are analyzed after a fixed
-- number of changes. ANALYZE reads a sample of fixed size, however large the table is, and autovacuum starts at most one
-- a minute. The settings take a lock that waits for no reader or writer.
ALTER TABLE astra_doc SET (autovacuum_analyze_scale_factor = 0, autovacuum_analyze_threshold = 1000);

-- A partitioned table has no such settings; each partition has its own.
DO $$
DECLARE part regclass;
BEGIN
    FOR part IN SELECT inhrelid::regclass FROM pg_inherits WHERE inhparent = 'astra_doc_txn'::regclass LOOP
        EXECUTE format('ALTER TABLE %s SET (autovacuum_analyze_scale_factor = 0, autovacuum_analyze_threshold = 1000)', part);
    END LOOP;
END $$;

-- As before, and the new month gets the same settings.
CREATE OR REPLACE FUNCTION astra_doc_txn_ensure_partition(d date, tz text) RETURNS text LANGUAGE plpgsql AS $$
DECLARE
    first_day date := date_trunc('month', d)::date;
    part text := 'astra_doc_txn_' || to_char(first_day, 'YYYY_MM');
BEGIN
    IF to_regclass(part) IS NULL THEN
        EXECUTE format('CREATE TABLE %I PARTITION OF astra_doc_txn FOR VALUES FROM (%L) TO (%L)', part,
                       (first_day::timestamp AT TIME ZONE tz), ((first_day + interval '1 month')::timestamp AT TIME ZONE tz));
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', part);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', part);
        EXECUTE format('CREATE POLICY %I ON %I USING (tenant_id = current_setting(''astra.tenant'', true)) '
                       || 'WITH CHECK (tenant_id = current_setting(''astra.tenant'', true))', part || '_tenant', part);
        EXECUTE format('ALTER TABLE %I SET (autovacuum_analyze_scale_factor = 0, autovacuum_analyze_threshold = 1000)', part);
    END IF;
    RETURN part;
END $$;
