---
phase: 11
title: "Demo, documentation and review"
status: pending
priority: P2
effort: ""
dependencies: [7, 8, 9, 10]
---

# Phase 11: Demo, documentation and review

## Goal

Anyone can run the café demo, and the documents say exactly what works.

## Steps

1. Add a demo tenant: one café company, two stores, about 30 menu items, recipes, opening stock and two weeks of sales, all through the REST API. Use invented names and data.
2. Create `scripts/demo-pos.sh` and a `make demo-pos` target: open shift, sell, sell offline, sync, return, close, propose and approve a promotion.
3. Measure sales per second for one warehouse, price book load time and shift close with 1,000 sales. Record the figures with the machine used.
4. Update, in English and Vietnamese where both exist: `docs/what-runs-today.md`, `docs/roadmap.md`, `docs/blueprint/erp.md`, `docs/README.md`, and the repository maps in `AGENTS.md` and `CONTRIBUTING.md`. Create `docs/pos.md` and `docs/pos.vi.md` with setup, offline behaviour and limits.
5. Security review: tenant isolation, cashier permissions, price tampering, idempotency keys, stored text in the POS screen, token handling, MCP tools.
6. Code review of the whole change, then the full test suite.

## Verification

- [ ] `make demo-pos` runs from a clean cluster.
- [ ] Every claim in the documents has a command or test behind it; limits are listed.
- [ ] No open high-severity finding.
- [ ] Every acceptance criterion in [plan.md](./plan.md) is checked with evidence.
