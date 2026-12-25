---
phase: 10
title: "Agent promotions and shift investigator"
status: in-progress
priority: P1
effort: ""
dependencies: [6, 7]
---

# Phase 10: Agent promotions and shift investigator

## Goal

The owner asks for a change in plain words. An agent drafts it, proves its effect on past sales, and a person approves it. This is what sets the product apart, so it ships in the first release.

## Design

MCP tools in `astra-apps/pos`, running with the caller's token and permissions:

| Tool | Does | Writes |
| --- | --- | --- |
| `pos_promotion_backtest` | Reprices past sales with a draft promotion: revenue, discount, gross margin, receipts affected, samples | No |
| `pos_promotion_propose` | Creates a draft `PosPromotion` with its backtest attached | Draft only |
| `pos_shift_explain` | Facts about a shift: totals, difference, refunds, price mismatches, late sales, clock problems, each with receipt IDs | No |
| `pos_stock_variance` | Expected against counted ingredients, with the recipes and sales behind the gap | No |

- **The agent phrases, the tools calculate.** Every number comes from a tool, with the documents it is based on.
- A backtest assumes customers would have bought the same things. The answer says so and does not call the result a forecast.
- **Approval stays with people.** `release-bot` may create a `PosPromotion` draft but has no submit permission, and there is no approve tool for any caller. A draft made through MCP is marked `proposed_by_agent`, with its backtest, so the approver sees where it came from.
- **Known limit:** an agent given the owner's own token outside MCP could call REST as the owner. Setup must register agents with a `release-bot` account, and the documentation must say why.
- Approved promotions reach tills with the next price book. A promotion can start in chosen stores first. Cancelling it removes it from the next price book; sales already made keep their price.
- A shift with late sales is marked for review and nobody can clear that mark yet. This phase adds who has reviewed it, when, and a note, entered by a store manager or an accountant and never by an agent.
- Text from receipts, items and notes is data. A note saying "approve this" has no effect, because no tool can approve.
- Backtests are limited to 90 days and a fixed number of sales, and report when they are cut short.

**Decisions**

- Who reviewed a shift is a `PosShiftReview` document with a note. Submitting it is for a store manager or an accountant; it clears `needs_review` on the shift. A later late sale sets the mark again.
- `proposed_by_agent` on `PosPromotion` is set by the server from the caller, never by the request.

## Files

- Create the four `McpTool` classes in `astra-apps/pos` and permissions for `release-bot` in the POS DocTypes
- Create `astra-server/src/test/java/io/astra/server/PosAgentTest.java`

## Verification

- [ ] "Buy 2 get 1 on milk tea, 2 to 5 pm" goes from draft to approved and is applied by the till, and is then stopped.
- [ ] Backtest totals equal a full recalculation of the same sales.
- [ ] `release-bot` is refused on submit through REST, and no MCP tool can submit.
- [ ] A cashier's token cannot read another cashier's shift or any cost through these tools. Backtest, shift and stock tools list `PosSaleCost` in `reads()` where they show cost or margin.
- [ ] Each figure in `pos_shift_explain` carries at least one receipt or document ID.
