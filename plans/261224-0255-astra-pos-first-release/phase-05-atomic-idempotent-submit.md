---
phase: 5
title: "Atomic, retry-safe submit"
status: completed
priority: P1
effort: ""
dependencies: [1]
---

# Phase 5: Atomic, retry-safe submit

## Goal

A client can create and submit a document in one request and repeat that request safely after a lost connection.

## Current state

Create and submit are two requests in two transactions. A dropped connection between them leaves a draft sale. A repeat is refused as `doc.already-exists`, which does not tell the client whether its sale was completed.

## Design

- `POST /api/doc/{doctype}?submit=true` checks create and submit permission, then inserts and submits in one tenant transaction. Without the parameter nothing changes.
- `Idempotency-Key` is optional and works with or without `submit=true`. The kernel stores tenant, DocType, key, SHA-256 of the canonical body and the resulting name, in the same transaction as the document.
- Same key and same body: 200 with the current document and `Idempotent-Replay: true`. Same key and another body: 409 `doc.idempotency.conflict`.
- A replay is answered only if the caller may read the document, so a key cannot be used to probe for others' data.
- Two simultaneous requests with one key: the unique index makes the second wait, then answer as a replay.
- Keys are kept 90 days and removed by a tenant job. A field-named DocType still refuses a duplicate after that.
- DocTypes with `transaction: global` refuse `submit=true` for now, because a Seata branch cannot be replayed this way.
- SPI addition: `DocumentService.lock(doctype, name, SHARED | EXCLUSIVE)`, valid until the transaction ends. Phase 7 needs it so that a sale cannot slip into a shift while it closes.

## Files

- Create `V11__idempotency.sql` (forced row-level security), `astra-doctype/.../store/IdempotencyStore.java`
- Modify `DocResource.java`, `DocumentStore.java`, `astra-spi/.../doc/DocumentService.java`, both message files
- Create `astra-server/src/test/java/io/astra/server/IdempotentSubmitTest.java`

## Verification

- [x] A failing `onSubmit` hook leaves neither the document nor the key.
- [x] 20 parallel requests with one key create one document and run hooks once.
- [x] The same key in two tenants gives two independent documents.
- [x] A caller without read permission gets 403, not the document.
- [x] Segregation of duties still applies: a DocType that forbids submitting your own draft refuses `submit=true`.
