-- The ledger keeps a voucher's own currency next to the tenant's base currency. debit and credit stay what they were:
-- amounts in the base currency. The new columns are NULL on every entry made in the base currency, which every existing
-- entry is, so no row is updated and the append-only rule holds. Changing the scale rewrites the table under an
-- exclusive lock.
ALTER TABLE astra_ledger
    ALTER COLUMN debit  TYPE numeric(20, 4),
    ALTER COLUMN credit TYPE numeric(20, 4),
    ADD COLUMN currency      text,
    ADD COLUMN txn_debit     numeric(20, 4),
    ADD COLUMN txn_credit    numeric(20, 4),
    ADD COLUMN exchange_rate numeric(28, 14);

-- One side only, in the currency the entry was made in. Its base amount can round to nothing (one đồng in dollars).
ALTER TABLE astra_ledger DROP CONSTRAINT astra_ledger_one_side;
ALTER TABLE astra_ledger ADD CONSTRAINT astra_ledger_one_side CHECK (
    debit >= 0 AND credit >= 0 AND (debit = 0 OR credit = 0)
    AND CASE WHEN currency IS NULL
        THEN (debit = 0) <> (credit = 0) AND txn_debit IS NULL AND txn_credit IS NULL AND exchange_rate IS NULL
        ELSE txn_debit IS NOT NULL AND txn_credit IS NOT NULL AND exchange_rate IS NOT NULL AND exchange_rate > 0
             AND txn_debit >= 0 AND txn_credit >= 0 AND (txn_debit = 0) <> (txn_credit = 0)
             AND (txn_debit > 0 OR debit = 0) AND (txn_credit > 0 OR credit = 0)
    END);

-- The read replica of orders shows amounts in any currency too.
ALTER TABLE replica_order
    ALTER COLUMN cod_amount   TYPE numeric(20, 4),
    ALTER COLUMN shipping_fee TYPE numeric(20, 4),
    ADD COLUMN currency text;
