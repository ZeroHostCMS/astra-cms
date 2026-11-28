-- Backstops for the application roles. Idempotent; run as the superuser (scripts/db-setup.sh).
--
-- A kernel transaction never sits idle: it runs its statements and commits within one request or job tick. A session
-- idle in a transaction for a minute belongs to a process that hung or lost track of the connection, and while it
-- waits it keeps row locks every other pod may need (a stuck credit row once blocked the BMS connections of both
-- pods, see docs/benchmark.md). Closing such sessions frees the locks; the hung request has already failed anyway.
-- BMS statements (Seata AT branches) also give up waiting for a row lock after 5 seconds instead of forever, so a
-- contended customer row fails one order with a clear error rather than holding a pool connection indefinitely.
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'astra_app') THEN
        ALTER ROLE astra_app SET idle_in_transaction_session_timeout = '60s';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'astra_bms') THEN
        ALTER ROLE astra_bms SET idle_in_transaction_session_timeout = '60s';
        ALTER ROLE astra_bms SET lock_timeout = '5s';
    END IF;
END $$;
