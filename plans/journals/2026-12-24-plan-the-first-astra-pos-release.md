---
title: Plan the first Astra POS release
date: 2026-12-24
---

# Plan the first Astra POS release

Planned the first POS release for cafés in Vietnam: plans/261224-0255-astra-pos-first-release. No code was changed.

What scouting showed:
- Child tables are declared but not implemented, and PII masking does not look inside rows.
- Create and submit are separate transactions, so an offline till needs one atomic, retry-safe request.
- Reads are all or nothing per DocType. The first draft assumed cashiers could be limited; the plan now adds `read: own` and keeps costs in a separate DocType.
- Drools runs only on the server, so promotions are declarative data evaluated the same way on the till and the server.
- Segregation of duties on promotions was dropped: an agent using the owner's token drafts as the owner, who could then never approve.

Open: Vietnamese tax and invoice rules need confirmation by an accountant, and a real e-invoice provider must be chosen before a shop goes live.

> Historical work record — not durable authority. Prefer docs/specs/ADRs for current decisions.
