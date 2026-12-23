# Languages, time zones and currencies: implementation report

All nine phases of `plans/261223-0246-i18n-timezone-currency` are implemented on `feat/i18n-timezone-currency`. Nothing is committed.

## Checks

| Check | Result |
| --- | --- |
| `./mvnw test` | 246 tests, no failures, none skipped |
| Sample plugins (separate Maven build) | 4 tests, no failures |
| Upgrade of a database seeded by the old version | Trial balances and `cod_amount` filters of two tenants identical before and after |
| `V9__ledger_currency.sql` | 4.8 s for one million synthetic ledger rows (185 MB with indexes), laptop, PostgreSQL 16 in Docker |
| Old version on the upgraded database | Starts only with `QUARKUS_FLYWAY_IGNORE_MIGRATION_PATTERNS=*:future`; then reads and posts correctly |
| Demo reset, seed, history, and the express, HRM and STMS walkthroughs | Pass on a throwaway Compose stack |
| CDC worker (existing image, new routes) | Replicates `currency` and decimal amounts |

Not run: the k3d demo (port 8080 is used by another container), `demo-tiers.sh`, `demo-iam.sh`, `demo-sso.sh`, and a click-through of the Desk (syntax check only).

## Review

A separate read-only review found one critical and twelve important problems. They are fixed, and `OlderDocumentsTest` and additions to `SeataTest` and `IsolatedJvmHostTest` cover the main ones. The fixes themselves have not had a second review.

## Differences from the plan

- Message values are named (`{field}`) rather than positional MessageFormat arguments.
- A 401, and a 404 for an unknown path, come from the framework and carry no `code`.
- Materialised amounts get a new column, `m4_<field>`, beside the old one, so the old version keeps reading correct numbers. No migration rewrites the old column, and the ledger migration is therefore V9 rather than V10.
- `exchange_rate` is `numeric(28,14)` rather than `(20,10)`.
- A payroll run pays in one currency; employees paid in another need their own run.
- An invoice that the provider refuses ends as `Refused`. A refusal no longer counts as a plugin failure, for the circuit breaker or for a canary rollout.
- The copilot answers in English when no language is sent. Two STMS tests now send `Accept-Language: vi`.

## Known limits

- `RuleEngineConcurrencyTest` can miss its 200 ms deadline on a busy machine. It did so in two earlier full runs and passed in the last two. The rule engine's deadline predates this work.
- Upgrade notes, including the default time zone and the SPI changes that need a recompile, are in `docs/internationalisation.md`.
