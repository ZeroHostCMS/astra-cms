package io.astra.apps.pos;

import io.astra.spi.ai.McpTool;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.security.Caller;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MCP tool: drafts a promotion and keeps its backtest with it, so that whoever approves sees both. Approval is a separate
 * submit by a person; there is deliberately no MCP tool for it.
 */
@ApplicationScoped
public class PosPromotionProposeTool implements McpTool {

    @Inject DocumentService docs;
    @Inject PromotionDraft drafts;
    @Inject PromotionBacktest backtest;
    @Inject Caller caller;

    @Override public String name() { return "pos_promotion_propose"; }

    @Override public String description() {
        return "Propose a promotion for the point of sale, as a draft that a store manager or an admin must approve on the Desk. The server backtests it on past sales and keeps the "
                + "result with the draft, marked as made by an agent. No till applies it before it is approved. You cannot approve it yourself. "
                + "Run pos_promotion_backtest first and agree on the offer with the person who asked.";
    }

    @Override public Map<String, Object> inputSchema() {
        return Map.of("type", "object", "properties", Map.of("draft", PromotionDraft.schema(), "days", PosPromotionBacktestTool.DAYS), "required", List.of("draft"));
    }

    @Override public List<String> reads() { return PosPromotionBacktestTool.READS; }

    @Override public List<String> creates() { return List.of(PosPromotionHook.DOCTYPE); }

    @Override public boolean writes() { return true; }

    @Override public Object call(Map<String, Object> args) {
        int days = PromotionBacktest.days(args.get("days"));
        Document offer = drafts.of(args.get("draft"));
        // Whoever made it: the draft is read by agents too, so what is kept with it tells no cost.
        Map<String, Object> effect = backtest.run(offer, days, false);
        Document saved = ScopedValue.where(PosPromotionHook.PROPOSED_WITH, effect).call(() -> docs.insert(PosPromotionHook.DOCTYPE, offer.data(), caller.userId()));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("promotion", saved.name());
        out.put("state", "draft");
        out.put("proposed_by_agent", saved.get("proposed_by_agent"));
        out.put("backtest", effect);
        out.put("next", "A store manager or an admin approves it on the Desk (PosPromotion " + saved.name() + " → Submit). Tills apply it with their next price book.");
        return out;
    }
}
