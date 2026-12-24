---
phase: 1
title: "Child tables"
status: completed
priority: P1
effort: ""
dependencies: []
---

# Phase 1: Child tables

## Goal

A DocType can hold validated rows of another DocType, so receipts, recipes and stock entries can have lines.

## Current state

`FieldType.TABLE` exists but is never validated, Desk has no control for it, and no DocType uses it. `PiiMasking.java:60` reads only top-level fields, so personal data inside rows would reach an AI model unmasked.

## Design

- A row DocType declares `kind: child`. It has no permissions, naming or submit lifecycle, and is not served at `/api/doc/{doctype}`. Whoever may read the parent may read its rows.
- Rows are stored in the parent's JSONB as an array. Each row has a kernel-assigned `row_id`, kept across updates.
- Rows get the checks fields get today: unknown field, required, default, Select, Link, money precision, Datetime. `currency-field` is looked up in the row first, then in the parent.
- A caller may send back a read-only cell unchanged for the same `row_id`. Changing or inventing one is refused, so clients can write back what they read.
- Limits: 500 rows per table, no table inside a child, no `projected` or `translatable` field in a child. The registry refuses these at startup.
- A write replaces the whole array. Overlays may add fields to a child DocType.
- Row Links join the existing single-statement link check, with repeated targets checked once.

## Files

- Modify `astra-spi/.../doctype/DocTypeDefinition.java`, `astra-spi/.../doc/Document.java` (typed `rows(field)` accessor)
- Modify `astra-doctype/.../registry/DocTypeLoader.java`, the registry and `Overlays.java`
- Create `astra-doctype/.../store/ChildRows.java`; modify `DocumentValidator.java`, `DocumentStore.java` (insert, update, submit, amend, links), `Datetimes.java`
- Modify `astra-doctype/.../api/DocView.java`, the DocType metadata resource, `astra-ai/.../PiiMasking.java`, `McpServer.java` (schemas for rows)
- Modify `astra-server/src/main/resources/META-INF/resources/desk/desk.js`, `desk.css`: editable grid with add and remove
- Create test DocTypes and `astra-server/src/test/java/io/astra/server/ChildTableTest.java`

## Steps

1. Write failing tests for validation, read-only cells, links, amend and masking.
2. Load and check child definitions at startup.
3. Implement row validation and `row_id`, then the read and MCP paths.
4. Add the Desk grid.

## Verification

- [x] An error in the third row names `lines[2].<field>` in English and Vietnamese.
- [x] A Link to another tenant's document in a row is refused.
- [x] A `pii` field in a row is masked through MCP.
- [x] Amending clears read-only cells so hooks recompute them.
- [x] A child DocType cannot be listed, created or read on its own.
- [x] `./mvnw -pl astra-server -am test` passes (run on 2026-12-24 in three parallel parts, 261 tests with the other modules).

## Risks

Rewriting an array can lose a concurrent edit; the existing `version` check refuses only a second writer that overlaps the first. A client that read earlier must name the version it read (`If-Match` on `PUT`), as Desk does. Test both cases.
