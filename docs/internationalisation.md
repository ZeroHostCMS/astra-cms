# Languages, time zones and currencies

<p><b>English</b> · <a href="internationalisation.vi.md">Tiếng Việt</a></p>

One deployment serves tenants that speak different languages, live in different time zones and keep their books in different currencies. This page describes what runs today and its limits. The Desk's own interface is not translated.

## Tenant settings

Each tenant has at most one `TenantSettings` document, written by its admin. Without one, the defaults below apply.

| Field | Meaning | Default |
| --- | --- | --- |
| `default_locale` | Language of answers when the caller asks for none, and the language of the plain `data` values | `en` |
| `locales` | Languages the tenant offers, for example `["vi", "en"]` | The platform's languages, `en` and `vi` |
| `time_zone` | IANA zone that decides the tenant's business dates | `astra.tenancy.default-time-zone` (`UTC`) |
| `base_currency` | ISO 4217 code of the currency the ledger is kept in | `astra.tenancy.default-currency` (`VND`) |

```bash
curl -X POST "$BASE/api/doc/TenantSettings" -H "Authorization: Bearer $TOKEN" -H "X-Astra-Tenant: hanoi-express" \
  -H "Content-Type: application/json" \
  -d '{"default_locale":"vi","time_zone":"Asia/Ho_Chi_Minh","base_currency":"VND"}'
```

Two settings lock once data depends on them. `base_currency` cannot change after the first entry in the general or the stock ledger (`tenant.currency.in-use`), and `default_locale` cannot change after a document has a translation (`tenant.locale.in-use`).

## Language

### How the language is chosen

1. `Accept-Language`, matched against the languages the tenant offers (`vi-VN` finds `vi`).
2. The tenant's `default_locale`.
3. English, for requests that have no tenant.

A malformed header is ignored. The answer says which language it is in with `Content-Language`, and carries `Vary: Accept-Language, X-Astra-Timezone`.

### Errors

The sentence is for people and changes with the language. `code` and `params` are for programs and never do.

```json
{ "error": "không có tỷ giá …", "code": "money.rate.missing", "params": { "from": "USD", "to": "VND", "date": "2026-12-23" } }
```

A rejected document (HTTP 422) keeps the older shape and adds `details`:

```json
{
  "error": "validation",
  "code": "validation.failed",
  "errors": ["field 'title' is required"],
  "details": [{ "code": "doctype.field.required", "field": "title", "message": "field 'title' is required" }]
}
```

Match on `code`, not on the sentence. Two answers come from the framework before any of Astra's code runs and have no code: 401 without a valid token, and 404 for an unknown URL.

### Messages in code

Every sentence lives in `META-INF/astra/i18n/messages.properties` (English, the reference) and `messages_vi.properties` of the module that owns it. `Catalog` reads them all at start; the same code in two modules stops the server.

```java
throw DocValidationException.of("money.rate.missing", "from", "USD", "to", "VND", "date", date);
```

Placeholders are named: `{field}`, `{n,number}`, `{day,date}`. `MessageCatalogCompletenessTest` fails when a code lacks a translation or when the placeholders of two languages differ. To add a language to the platform, add `messages_<locale>.properties` to every module and the language to `Catalog.SYSTEM_LOCALES`.

### DocType labels

A DocType carries its own translations. Stored values stay as they are: a Select stores `Published` in every language, and only its label changes.

```yaml
translations:
  vi:
    label: Bài viết
    fields:  { title: Tiêu đề }
    options: { status: { Published: Đã xuất bản } }
```

`GET /api/doctype` answers in the caller's language. A tenant overlay can override these texts with its own `translations` block. A translation for a field or option that does not exist is refused.

### Content

A field marked `translatable: true` holds one text per language.

| To do this | Send |
| --- | --- |
| Write one language | `Content-Language: vi` and the usual body |
| Write several at once | `"translations": { "vi": { "title": "…" } }` in the body |
| Remove a translation | An empty text in that language |
| Read in a language | `Accept-Language: vi`; a field without that translation comes in the default language |
| Read every language | `?locale=all` on one document |

`data.<field>` always stores the default language, so indexes, filters, hooks and replicas see that text only. **Filtering on a translatable field searches the default language.**

## Time

- Instants are stored in UTC. The tenant's `time_zone` decides every business date: posting dates, dated naming series, tariff days and rate days.
- A `Datetime` sent without an offset is read in the tenant's zone. A `Datetime` filter without an offset is too.
- `X-Astra-Timezone: Europe/Paris` changes only how date-times are shown in that answer. It never changes a business date. An unknown zone is refused with 400 `request.timezone.invalid`.
- App code asks `BusinessClock` in the SPI for `today()` and `now()`, not `LocalDate.now()`.
- Monthly partitions of the general and the stock ledger are created by UTC month.

## Money

### Amounts

Every `Currency` field knows its ISO 4217 code: from another field (`currency-field: currency`, a field of type `CurrencyCode`), from a fixed `currency: USD`, or from the tenant's base currency.

```yaml
- { name: currency,   type: CurrencyCode }
- { name: cod_amount, type: Currency, currency-field: currency }
```

An amount may not have more decimals than its currency: VND refuses `1000.5`, USD accepts two decimals and KWD three. Codes without a defined number of decimals (`XXX`, `XAU`) are refused. In Java, `Money` pairs an amount with its currency and refuses to add two different ones.

A range filter compares numbers, not values: `cod_amount__gt=100` finds 101 USD and 101 VND alike. Add `currency=USD` to the filter when a tenant uses several.

### Exchange rates

An `ExchangeRate` document says what one unit of `from_currency` is worth in `to_currency` from `effective_date` on. The latest rate that is in force on the document's date applies. When only the opposite direction is declared, its inverse is used. Without either, the operation stops with `money.rate.missing`; nothing assumes a rate.

### The ledger

The books are kept in the base currency: `debit`, `credit`, the trial balance and `GeneralLedger.balance(account, party)` are always in it. An entry made in another currency also keeps `currency`, `txn_debit`, `txn_credit` and `exchange_rate`; those four are empty on a base-currency entry.

The stock ledger is kept in the base currency too. Its values are rounded to the decimals of that currency when they are posted, so the general ledger can carry the same amounts; what rounding leaves over stays with the goods in stock.

- A voucher is in one currency and balances in both. What is left over from rounding each entry is added to the largest entry of the smaller side.
- Reversing a voucher uses the voucher's own rate, so both amounts return to zero.

### Astra Express and HRM

- The standard tariff and the COD cap are written in đồng. A tenant with another base currency therefore needs a VND exchange rate before it can price an order.
- An order has one currency for its COD and its shipping fee. Price rules and pricing plugins work in the base currency; the fee is converted to the order's currency at the end.
- An electronic invoice the country's provider cannot issue in the order's currency ends as `Refused`, and is tried again when another release of the provider is live.
- For an order in đồng of a tenant with another base currency, the fee passes through that currency, so it may differ from the tariff by a few đồng to a few hundred đồng.
- A payroll entry pays the employees whose salary is assigned in the entry's currency. Run one entry per currency.
- An amount in an MCP tool's answer has its currency in its name, for example `_vnd` or `_usd`.

## Limits

- An equality filter on a `Datetime` finds the text as it was stored; the same moment written with another offset does not match.
- Open foreign-currency balances are not revalued, and there is no gain or loss posting for a rate that moved.
- Rates are entered by hand or through the API. Nothing fetches them.
- Filters and indexes see the default language of translatable fields only.
- The Desk's interface is in English, and it saves a document in the language it read it in.
- `Waybill` has no currency field because it holds no amount; the amounts are on its order.
- Partner carriers take COD in đồng, so an order in another currency is converted when it is booked, and waits if there is no rate.

## Upgrading a running system

**Back up the database first.** These notes are for an upgrade from version 0.1.0, which ran the migrations up to `V8`; a later build of the main branch has some of these changes already. On 26 December 2026, an installation of 0.1.0 with the demo data (about 4,700 documents) was upgraded on Docker Compose. All documents, overlays, users and ledger entries were kept, and releases approved before went on working. Nobody has upgraded real data yet, so try it on a copy of yours. Not tried: a large database, Kubernetes, several pods during the upgrade, another version of Keycloak, the CDC worker, Seata, amounts in a second currency, and tabs of the old Desk that stay open.

The steps. That run did 2 to 6 in this order, with the demo form of step 4; the form for a real installation was tried on its own:

1. Look for [wrong defaults](#wrong-defaults) in your own apps.
2. Stop the old server.
3. Back up the database, for example with `pg_dump -Fc`.
4. Add the client of the till, `astra-pos`, to Keycloak with `scripts/keycloak-sync-realm.sh`, [without `--demo`](pos.md#for-whoever-installs-it). `make k3d-up` and `make infra-up` do this for the local stacks, demo users included. If you ran the script before on a realm that real people use, [remove the demo users](#demo-users-left-by-the-realm-script).
5. Start the new server. It migrates the database by itself.
6. For the stacks of this repository, run `scripts/db-setup.sh compose` or `scripts/db-setup.sh k3d`.

What changes:

- **Ledger.** `V9__ledger_currency.sql` changes the ledger's amount columns to four decimals and adds the transaction columns. It rewrites the table under an exclusive lock, so postings wait while it runs. No entry changes value. On a laptop (PostgreSQL 16 in Docker) one million entries, 185 MB with indexes, took 4.8 seconds; measure on a copy of your own ledger.
- **Ledger months.** `V12__ledger_months.sql` moves the entries of the ledger's default partition to the month each belongs to and then drops that partition. No entry changes. If a moved entry differs in any column, or the number of entries and the total debit and credit of any tenant are not the same afterwards, the migration rolls back and the kernel does not start. It does the same, and names the date or the table, when an entry has a date no month can be created for or another table already has the name of a month it needs. Every month it creates needs several locks at once: 600 months in the default partition worked with PostgreSQL's default settings and 1,500 did not; raise `max_locks_per_transaction` and restart PostgreSQL if you have that many. It holds an exclusive lock on the whole ledger until it commits, so postings and reports of every tenant wait. It first waits for open transactions that have used the ledger, and everybody else already waits behind it by then: do not start it while a `pg_dump` or a long report is running. On a busy laptop (PostgreSQL 16 in Docker), 100,000 entries in the default partition next to one million in ordinary months took 1.4 to 2.9 seconds; measure on a copy of your own ledger. Pods of the old version keep working after it, except that one which wrongly remembers a month as created cannot post in that month until it is replaced. A month that such a pod was creating during the migration may at first accept `TRUNCATE`; the new pods look for such months every minute (`astra.ledger.check-every`) and add the trigger. From this version a posting dated more than ten years back or one year ahead is refused with `ledger.date.out-of-range`; entries that already have such dates stay and can be reversed.
- **New tables and statistics.** `V10__stock_ledger.sql` and `V11__idempotency.sql` only add tables, for the stock ledger and for the keys of repeated requests. `V13__document_statistics.sql` has PostgreSQL analyze the document tables after a fixed number of changes; it changes no document, and its lock waits for no reader or writer.
- **New tenant roles.** An older tenant has no Keycloak groups yet for `cashier`, `store-manager` and other roles that are new to it. The group of a role is made when somebody is first given that role through `/api/iam/tenants/{tenant}/members`, so nothing has to be done where people are added that way. **A tenant whose people come from an identity provider over SCIM** needs one step: SCIM shows only groups that exist, so give each new role to one person through that address first. Choose somebody who is meant to have that role anyway, because it replaces the role they have in the tenant. After that the identity provider can assign it.
- **Accounts of AI agents.** An account with the role `release-bot` now gets personal fields (`pii`) masked over REST as well, such as the phone and address of a customer, and is refused with `permission.personal-filter` when it filters by one. The role `admin` beside it no longer has any effect. An integration that needs the real values or administers a tenant must use an account without the role `release-bot`.
- **Range filters on amounts.** The kernel adds a new column per materialised Currency field, `m4_<field>`, in ten-thousandths, and fills it in the background. Filters return the same results meanwhile, only slower. The old `m_<field>` column stays and keeps being written, so the old version still reads correct numbers. It can be dropped by a later migration.
- **Rolling back.** Pods of the old version that are already running keep working, but one that starts after the migration stops with "applied migration not resolved locally" and the number of a migration, from 9 on. Set `QUARKUS_FLYWAY_IGNORE_MIGRATION_PATTERNS=*:future` on the old version before the upgrade, or when rolling back. It knows no currencies, so it reads the amounts of orders in a second currency as if they were in the base currency. With that setting, 0.1.0 started on an upgraded database and took new orders. It knows neither the point of sale nor stock: what was entered there stays in the database, but cannot be seen or changed until you upgrade again. Restore the backup only if the data itself is wrong, because everything since then is lost and its numbers are used again, also numbers that carriers or customers already have.
- **Default time zone.** Business dates of a tenant without a `time_zone` now follow `ASTRA_DEFAULT_TIME_ZONE`, which is `UTC` unless set. Prices used to follow Vietnam time in every deployment; `deploy/k8s/base` sets `Asia/Ho_Chi_Minh` to keep that. Set it in your own deployment too.
- **Default currency.** Do not change `ASTRA_DEFAULT_CURRENCY` once tenants without `TenantSettings` have ledger entries: it is their base currency, and only the setting in the document is locked.
- **Older documents.** A document without a currency is in the base currency, in answers and in filters. An amount with more decimals than its currency is rounded when it is read. A `Datetime` without an offset is UTC, and answers now say so. `replica_order.currency` stays empty until the order next changes; empty means the base currency.
- **Values of Int, Float and Check fields** are checked now, in every app. A script that sends `"active": "true"` or `"timeout_ms": "50"` as text gets a 422: send `true` and `50` without quotes. A Float also takes a number written as text. Wrong values that are stored already stay until somebody changes them, and stop nothing.
- <a id="wrong-defaults"></a>**An app of your own with a wrong default stops the server from starting.** The default of an Int, Float or Check field is checked in the same way when the DocType files are read, and the error names the file and the field. Look before the upgrade:

  ```bash
  grep -rniE 'type: *"?(int|check|float)"?.*default:' --include='*.doctype.yaml' path/to/your/apps
  ```

  A Check needs `true` or `false` without quotes, not `"true"` or `1`. An Int needs a whole number without quotes, `3` and not `"3"` or `1.5`. A Float needs a number. The command finds fields that are written on one line, as in this repository; look through the others yourself. A wrong default in a tenant's overlay does not stop the server: the field then has no default from it, and the log says so.
- **Answers of the API.** Documents with amounts now have a `currency`, and errors have `code`, with `params` or `details`. `error` and `errors` are still there.
- **Plugins.** Compiled `CarrierAdapter` and `EInvoiceProvider` jars keep working, but an invoice plugin that ignores `InvoiceRequest.currency` must be rebuilt before its tenant uses a second currency. Code that builds `PriceLine`, `QuoteLines`, `QuoteRequest`, `DocTypeDefinition` or `Releases.Artifact`, or implements `PluginContext` or `GeneralLedger`, must be recompiled against the new SPI.

### Demo users left by the realm script

Until this version `scripts/keycloak-sync-realm.sh` added the demo users of this repository to every realm it was run on, with the public password `Astra@123`. If you ever ran it, or ran it with `--demo`, on a realm that real people use, remove them. The first one, `platform`, administers every tenant.

The script deletes nothing. Without `--demo` it now warns when the realm has the client `astra-dev-cli`, which comes with the demo. No warning does not mean that the users are gone: somebody may have deleted only the client.

Run this in a checkout of this version, with the password of the Keycloak user `admin` in `KC_ADMIN_PASSWORD`. It changes nothing. It lists the users that have the name of a demo user, with their email address and the day they were created:

```bash
KC=https://your-keycloak/auth
TOKEN=$(curl -sf "$KC/realms/master/protocol/openid-connect/token" -d grant_type=password -d client_id=admin-cli \
  -d username=admin --data-urlencode "password=$KC_ADMIN_PASSWORD" | jq -r .access_token)
jq -r '.users[] | select(.serviceAccountClientId == null) | .username' deploy/keycloak/realm/astra-realm.json |
while read -r name; do
  curl -sf -G -H "Authorization: Bearer $TOKEN" "$KC/admin/realms/astra/users" -d exact=true --data-urlencode "username=$name" |
    jq -r '.[] | [.username, .email, (.createdTimestamp / 1000 | floor | todate)] | @tsv'
done
```

**Look before you delete.** The names are common ones such as `lan`, `minh` or `demo`, and one of them may belong to a real person of yours. The script never changed an account that was there before. A demo user has an address ending in `.test` and was created when the script ran. If somebody now works with a demo account, give them an account of their own first.

Then remove, in the realm `astra` of the Keycloak console and in this order:

1. The identity provider `acme-corp` and the whole realm `acme-corp-idp`. Its users have the public password too, and would get a new account at the next sign-in. Accounts that came from there are called `acme-corp.linh` and `acme-corp.bao`; remove them as well.
2. The demo users from the list.
3. The clients `astra-dev-cli`, `scim-acme` and `scim-globex`. The first exchanges a password for a token, and the secrets of the other two are public.
4. The groups `acme`, `globex`, `saigon-express`, `hanoi-express`, `angkor-express` and `demo-cafe` under `tenants`, unless one is a tenant of yours. Look at the members of its role groups first: whoever is in them loses the role.

**Keep the client `astra-server`**, because the server needs it. If its secret is still `astra-server-local-secret`, create a new one, set it as `ASTRA_KEYCLOAK_CLIENT_SECRET` and restart the server.

If others could reach that Keycloak, look for accounts and members you do not know as well: `platform` could create them.
