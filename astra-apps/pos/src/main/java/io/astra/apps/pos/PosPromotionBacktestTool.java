package io.astra.apps.pos;

import io.astra.spi.ai.McpTool;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.i18n.InvalidArgumentException;
import io.astra.spi.i18n.Message;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;

/** MCP tool: prices past sales again with an offer that is a draft, or only an idea. Nothing is saved. */
@ApplicationScoped
public class PosPromotionBacktestTool implements McpTool {

    /** What the figures are made of. Margin tells what goods cost, so whoever may not read costs gets no backtest at all. */
    static final List<String> READS = List.of(PosPromotionHook.DOCTYPE, PosPriceBookHook.DOCTYPE, Pos.SHIFT, Pos.SALE, Pos.COST, "Item", "ItemGroup");

    static final Map<String, Object> DAYS = Map.of("type", "integer", "minimum", 1, "maximum", PromotionBacktest.MOST_DAYS,
            "description", "business days back from today, today included (default " + PromotionBacktest.USUAL_DAYS + ")");

    @Inject DocumentService docs;
    @Inject PromotionDraft drafts;
    @Inject PromotionBacktest backtest;

    @Override public String name() { return "pos_promotion_backtest"; }

    @Override public String description() {
        return "Price past point-of-sale receipts again with a promotion added: give either the name of a draft PosPromotion or the offer itself. Each sale is priced with the "
                + "price book its till used, before and with the offer. Returns revenue, discount and margin, the receipts affected, samples, and the sales that could not be priced. "
                + "It assumes the same purchases and is no forecast; say so when you report it. At most " + PromotionBacktest.MOST_DAYS + " days and " + PromotionBacktest.MOST_SALES
                + " sales; cut_short tells whether some were left out. Nothing is saved.";
    }

    @Override public Map<String, Object> inputSchema() {
        return Map.of("type", "object", "properties", Map.of(
                "promotion", Map.of("type", "string", "description", "name of a draft PosPromotion, e.g. PRM-00012"),
                "draft", PromotionDraft.schema(),
                "days", DAYS));
    }

    @Override public List<String> reads() { return READS; }

    @Override public Object call(Map<String, Object> args) {
        int days = PromotionBacktest.days(args.get("days"));
        boolean named = !Pos.blank(args.get("promotion"));
        if (named == (args.get("draft") != null)) throw new InvalidArgumentException(Message.of("pos.agent.draft-or-name"));
        return backtest.run(named ? draft(args.get("promotion").toString()) : drafts.of(args.get("draft")), days);
    }

    private Document draft(String name) {
        Document promotion = docs.get(PosPromotionHook.DOCTYPE, name)
                .orElseThrow(() -> new InvalidArgumentException(Message.of("doc.not-found", "doctype", PosPromotionHook.DOCTYPE, "name", name)));
        // One that is or was approved is in the books of the sales made since, and would be counted twice.
        if (promotion.docstatus() != 0) throw new InvalidArgumentException(Message.of("pos.agent.not-a-draft", "name", name));
        PosPromotionHook.check(promotion);   // it may be from before a rule was added
        return promotion;
    }
}
