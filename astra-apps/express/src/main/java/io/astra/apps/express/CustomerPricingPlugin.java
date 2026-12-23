package io.astra.apps.express;

import io.astra.spi.i18n.Localized;
import io.astra.spi.i18n.Message;
import io.astra.spi.pricing.PriceLine;
import io.astra.spi.pricing.QuoteRequest;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Currency;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The host side of slot {@code pricing.customer}: encodes the rule layer's lines for the customer's Wasm plugin
 * (astra-pricing-pdk wire format) and applies the operations it answers. The plugin inherits the rule price and
 * declares only its differences; the host enforces the guardrails: no change to a locked line, no unknown code, no
 * second line with an existing code, factors between 0 and 2, no negative amounts, the total not under the rule
 * layer's floor. One bad operation drops the plugin's whole answer and the rule price stands.
 */
final class CustomerPricingPlugin {

    static final String SLOT = "pricing.customer";
    static final String FUNCTION = "adjust";
    static final long TIMEOUT_MS = 50;

    private CustomerPricingPlugin() { }

    /** The plugin refused to price, with why; the caller keeps the rule layer's lines. */
    static final class Rejected extends RuntimeException implements Localized {
        private final Message message;

        Rejected(Message message) {
            super(message.english());
            this.message = message;
        }

        @Override public Message localized() { return message; }
    }

    static byte[] encode(QuoteRequest q, long monthlyOrders, double returnRate, long floor, List<PriceLine> lines) {
        StringBuilder in = new StringBuilder("ctx");
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("zone", q.getZone());
        ctx.put("service", q.getService());
        ctx.put("weight_g", Math.round(q.getWeightKg() * 1000));
        ctx.put("volumetric_g", Math.round(q.getVolumetricKg() * 1000));
        ctx.put("cod", q.getCodAmount());
        ctx.put("currency", q.getCurrency().getCurrencyCode());
        ctx.put("month", q.getMonth());
        ctx.put("day", q.getDay());
        ctx.put("monthly_orders", monthlyOrders);
        ctx.put("return_rate_bp", Math.round(returnRate * 10_000));
        ctx.put("floor", floor);
        ctx.forEach((k, v) -> in.append('\t').append(k).append('=').append(clean(String.valueOf(v))));
        in.append('\n');
        for (PriceLine l : lines) {
            in.append("line\t").append(l.code()).append('\t').append(l.amount()).append('\t').append(l.locked() ? 1 : 0)
                    .append('\t').append(clean(l.source())).append('\t').append(clean(l.label())).append('\n');
        }
        return in.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** Applies the plugin's answer; every line it touches records the operation, {@code source} and the reason. */
    static List<PriceLine> apply(byte[] answer, List<PriceLine> lines, long floor, String source) {
        Map<String, PriceLine> byCode = new LinkedHashMap<>();
        Currency currency = lines.isEmpty() ? TariffLines.CURRENCY : lines.getFirst().currency();
        lines.forEach(l -> byCode.put(l.code(), l));
        for (String row : new String(answer, StandardCharsets.UTF_8).split("\n")) {
            if (row.isBlank()) continue;
            String[] f = row.split("\t", -1);
            String op = f[0];
            String code = f.length > 1 ? f[1] : "";
            switch (op) {
                case "scale" -> {
                    PriceLine l = existing(byCode, code, op);
                    long permille = number(f, 2, row);
                    if (permille < 0 || permille > 2_000) throw new Rejected(Message.of("express.pricing.scale-range", "line", code, "permille", permille));
                    byCode.put(code, l.with(capped(code, Math.round(l.amount() * permille / 1000.0)), "scale " + permille / 1000.0 + " by " + source, text(f, 3)));
                }
                case "set" -> {
                    PriceLine l = existing(byCode, code, op);
                    byCode.put(code, l.with(capped(code, number(f, 2, row)), "set by " + source, text(f, 3)));
                }
                case "remove" -> {
                    PriceLine l = existing(byCode, code, op);
                    byCode.put(code, l.with(0, "remove by " + source, text(f, 2)));
                }
                case "add" -> {
                    if (byCode.containsKey(code)) throw new Rejected(Message.of("express.pricing.line-exists", "line", code));
                    if (!code.matches("[a-z][a-z0-9_]{0,31}")) throw new Rejected(Message.of("express.pricing.line-code", "line", code));
                    byCode.put(code, new PriceLine(code, text(f, 3), capped(code, number(f, 2, row)), source, false, "add by " + source, 0, text(f, 4), currency));
                }
                case "error" -> throw new Rejected(refusal(f));
                default -> throw new Rejected(Message.of("express.pricing.operation-unknown", "operation", op));
            }
        }
        List<PriceLine> out = new ArrayList<>(byCode.values());
        long total = 0;
        for (PriceLine l : out) total = Math.addExact(total, l.amount());   // capped lines cannot overflow, but be explicit
        if (total < floor) throw new Rejected(Message.of("express.pricing.under-floor", "total", total, "floor", floor));
        return out;
    }

    /**
     * The module's own reason not to price, {@code error <TAB> code <TAB> name=value…}: a code its release has a
     * sentence for in each language. With an empty code the rest is a sentence of its own, passed on as it is.
     */
    private static Message refusal(String[] f) {
        if (text(f, 1).isBlank()) return Message.of("plugin.custom", "text", text(f, 2));
        Map<String, Object> params = new LinkedHashMap<>();
        for (int i = 2; i < f.length; i++) {
            int eq = f[i].indexOf('=');
            if (eq > 0) params.put(f[i].substring(0, eq), f[i].substring(eq + 1));
        }
        return new Message(f[1], params);
    }

    /** One price line is at most 1 billion of the currency's smallest unit (đồng, cents), far above any real shipping fee; so a line is never negative and the
     * sum of the lines on one parcel cannot overflow a long and slip under the floor check. */
    static final long MAX_LINE = 1_000_000_000L;

    private static long capped(String code, long amount) {
        if (amount < 0) throw new Rejected(Message.of("express.pricing.line-negative", "line", code, "amount", amount));
        if (amount > MAX_LINE) throw new Rejected(Message.of("express.pricing.line-over-cap", "line", code, "amount", amount, "max", MAX_LINE));
        return amount;
    }

    private static PriceLine existing(Map<String, PriceLine> byCode, String code, String op) {
        PriceLine l = byCode.get(code);
        if (l == null) throw new Rejected(Message.of("express.pricing.line-unknown", "operation", op, "line", code));
        if (l.locked()) throw new Rejected(Message.of("express.pricing.line-locked", "operation", op, "line", code, "source", l.source()));
        return l;
    }

    private static long number(String[] f, int i, String row) {
        try {
            return Long.parseLong(f[i].trim());
        } catch (RuntimeException e) {
            throw new Rejected(Message.of("express.pricing.not-a-number", "row", row));
        }
    }

    private static String text(String[] f, int i) {
        return f.length > i ? f[i] : "";
    }

    private static String clean(String s) {
        return s == null ? "" : s.replace('\t', ' ').replace('\n', ' ');
    }
}
