# Proposal: make a fetch by name always use its key

Status: proposed, not built. It needs a decision of its own, because it rebuilds central indexes of every tenant and app.

## Problem

A document fetched, locked or updated by its name should read one row. It can read every document of its DocType instead,
in two cases:

1. **The statistics do not know the tenant.** They are older than its documents, or it was not in the sample. PostgreSQL then
   expects no rows for `(tenant_id, doctype)`, so every index that begins with these two columns seems to lead to one row, and
   the cheapest wins, often a shorter one than the key. It reads all documents of the DocType and compares names afterwards.
2. **A session kept a plan from when the table was tiny.** For 66 documents a sequential scan is cheapest. A prepared statement
   kept it after 20,500 more were added and read all 20,566 rows for one fetch.

Row-level security, generic plans as such, and the age of the indexes are not the cause; each was checked.

## Measurements

PostgreSQL 16 in a throwaway test database on one laptop, warm cache, one session, as the application's role.

**One fetch by name** of a tenant with 5,000 shifts that the statistics do not know, at seven sizes of the table:

| | Index | Rows thrown away |
| --- | --- | --- |
| Today, up to about 10,000 more documents of others per step | `astra_doc_created_idx` | 4,999 |
| Today, 30,000 more in the last step | `astra_doc_owner_idx`, read over the whole DocType | not shown by the plan |
| Today, after ANALYZE | the unique key | 0 |
| With this proposal, without ANALYZE | the unique key | 0 |

**A new shop beside 500,000 documents of five others**, rows read in all tables and median time of five calls:

| | Statistics older than the shop, 1,000 documents | The same, 5,000 documents | 5,000 documents, analyzed 1,000 before |
| --- | --- | --- | --- |
| A sale | 3,666 rows, 17.6 ms | 17,680 rows, 23.3 ms | 26 rows, 18.8 ms |
| A late sale | 3,675 rows, 26.4 ms | 17,689 rows, 29.0 ms | 35 rows, 24.7 ms |
| Counting and closing a shift | 2,156 rows, 15.8 ms | 10,192 rows, 15.4 ms | 62 rows, 12.2 ms |
| Opening a shift | 1,069 rows, 8.6 ms | 5,087 rows, 10.4 ms | 22 rows, 9.1 ms |

The time differs little here, by about 5 ms for a sale, because everything was in memory and nobody else was working. Reads from disk
and many tills at once were not measured.

## What was done already

`astra_doc` and the months of `astra_doc_txn` are analyzed after 1,000 changes instead of 50 plus 2 % (the months: 10 %) of the
table, and a table is analyzed at start when it got an index. One ANALYZE of 500,000 documents took about 0.9 s. Autovacuum did
it 42 s after 1,230 new documents.

What stays slow: the first 1,000 or so documents of a new tenant, and up to a minute more, as in the first column above. In a
much larger table a small tenant can also be missing from the sample of about 30,000 rows; that was not measured.

## Proposal

Give the list, created and owner indexes the predicate `WHERE docstatus >= 0`. It is true for every document. Every query that
is a list says `AND docstatus >= 0`. A fetch by name does not, so PostgreSQL may not use these indexes for it, whatever the
statistics say. The indexes on projected fields already have a predicate that a fetch by name does not meet.

It does not prevent the kept sequential scan of case 2; the ANALYZE above ends that, because it discards kept plans. Nor does it make
lists good for an unknown tenant: a list of 20 still read all 5,000 documents in most steps.

## Cost

- Three indexes are built anew on `astra_doc`, and the same on `astra_doc_txn` and each month. Until the old ones are dropped both
  need space, and every write maintains both.
- Every list query of the store has to say the predicate. One that forgets it falls back to the unique key and sorts all
  documents of the DocType. A test over the queries has to guard that.

## Transition

1. Release A builds the new indexes online under new names and says the predicate in its lists. The old indexes stay, so servers of
   the version before keep working. Fetches by name can still go wrong, because the old indexes are still there.
2. Release B drops the old indexes, once no server from before release A runs.

Going back from B to a version before A needs the old indexes again first.

## Open points

- How long the build takes and how much space it needs on a table of production size.
- The effect with a cold cache and with many tills at once, which decides whether this is worth its cost.
- Whether a fetch over several months of `astra_doc_txn` chooses the key in each of them; only `astra_doc` was measured.
- `astra_idempotency` or the stock tables show the same pattern: a sale of an unknown tenant also read 2,461 rows outside the
  document table. Their settings were not changed.
