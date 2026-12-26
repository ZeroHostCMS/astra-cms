package io.astra.apps.pos;

import io.astra.apps.pos.Promotion.Kind;
import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.i18n.LocalizedException;
import io.astra.spi.i18n.Message;
import io.astra.spi.security.Caller;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * A promotion says everything that its kind needs and nothing that it ignores, so that whoever approves it does not read
 * a limit into it that a till would not apply. Who may submit is a matter of the DocType's permissions, except that an
 * agent never may, even one whose token was given a manager's role as well.
 *
 * <p>Whether an agent drafted it is decided once, when it is created, by who is calling and never by what they send. The
 * backtest beside it belongs to the offer as it was then: when somebody edits the offer, the draft says that it is outdated.
 */
@ApplicationScoped
public class PosPromotionHook implements DocLifecycleHook {

    static final String DOCTYPE = "PosPromotion";

    private static final Map<Kind, Set<String>> NEEDS = new EnumMap<>(Map.of(
            Kind.PercentOff, Set.of("percent"), Kind.AmountOff, Set.of("amount_off"),
            Kind.BuyGet, Set.of("buy_qty", "get_qty"), Kind.Combo, Set.of("combo_price", "combo")));
    private static final Pattern TIME = Pattern.compile("([01][0-9]|2[0-3]):[0-5][0-9]");
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final int PERCENT_DECIMALS = 2;
    private static final int MAX_PIECES = 100;
    private static final int MAX_PRIORITY = 1000;

    /** The backtest of the draft that an MCP tool is creating right now. No request can bind it, so nobody can make one up. */
    static final ScopedValue<Map<String, Object>> PROPOSED_WITH = ScopedValue.newInstance();

    private static final String BY_AGENT = "proposed_by_agent";
    private static final String BACKTEST = "backtest";
    private static final String OUTDATED = "backtest_outdated";

    @Inject DocumentService docs;
    @Inject Caller caller;

    @Override
    public String doctype() { return DOCTYPE; }

    @Override
    public void beforeSave(Document promotion) {
        check(promotion);
        // Always set when new, whatever is there: a tenant may give any field a default, and it is filled in before this.
        if (promotion.name() == null || docs.get(DOCTYPE, promotion.name()).isEmpty()) {
            promotion.set(BY_AGENT, PROPOSED_WITH.isBound() || Pos.isAgent(caller) || revisesOneOfAnAgent(promotion));
            promotion.set(BACKTEST, PROPOSED_WITH.isBound() ? PROPOSED_WITH.get() : null);
            promotion.set(OUTDATED, false);
        }
        if (promotion.get(BACKTEST) instanceof Map<?, ?> backtest) {
            promotion.set(OUTDATED, !PromotionBacktest.digest(promotion).equals(backtest.get(PromotionBacktest.DIGEST)));
        }
    }

    @Override
    public void onSubmit(Document promotion) {
        if (Pos.isAgent(caller)) throw new LocalizedException(403, Message.of("pos.promotion.agent-approves"));
        check(promotion);   // a draft from before a rule was added
    }

    @Override
    public void onCancel(Document promotion) { Pos.requirePerson(caller, "pos.promotion.agent-cancels"); }

    /** A revision is a copy of the cancelled offer, so it still came from the agent. */
    private boolean revisesOneOfAnAgent(Document promotion) {
        return promotion.amendedFrom() != null && docs.get(DOCTYPE, promotion.amendedFrom()).filter(p -> Pos.yes(p.get(BY_AGENT))).isPresent();
    }

    static void check(Document p) {
        List<Message> errors = new ArrayList<>();
        Kind kind = kind(p.getString("kind"), errors);
        if (kind != null) checkFields(p, kind, errors);
        BigDecimal percent = MenuTargets.number(p.get("percent"));
        if (percent != null && (percent.signum() <= 0 || percent.compareTo(HUNDRED) > 0 || percent.stripTrailingZeros().scale() > PERCENT_DECIMALS)) {
            errors.add(Message.of("pos.promotion.percent-invalid", "field", "percent", "value", p.get("percent"), "digits", PERCENT_DECIMALS));
        }
        for (String field : List.of("amount_off", "combo_price")) {
            if (!MenuTargets.blank(p.get(field)) && p.money(field).signum() <= 0) errors.add(Message.of("pos.promotion.amount-invalid", "field", field, "value", p.get(field)));
        }
        for (String field : List.of("buy_qty", "get_qty")) checkPieces(field, p.get(field), errors);
        MenuTargets.check(p, "applies_to", errors);
        checkCombo(p, errors);
        long priority = priority(p);
        if (priority < 0 || priority > MAX_PRIORITY) errors.add(Message.of("pos.promotion.priority-invalid", "field", "priority", "value", priority, "max", MAX_PRIORITY));
        Set<String> stores = new HashSet<>();
        int i = 0;
        for (Document.Row row : p.rows("stores")) {
            String at = "stores[" + i++ + "].store";
            if (!stores.add(row.getString("store"))) errors.add(Message.of("pos.menu.repeated", "field", at, "value", row.getString("store")));
        }
        checkDates(p, errors);
        checkTimes(p, errors);
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
    }

    /** An overlay may add options that no till knows. */
    private static Kind kind(String name, List<Message> errors) {
        for (Kind kind : Kind.values()) if (kind.name().equals(name)) return kind;
        errors.add(Message.of("pos.promotion.kind-unknown", "field", "kind", "value", name));
        return null;
    }

    private static void checkFields(Document p, Kind kind, List<Message> errors) {
        Set<String> needed = NEEDS.get(kind);
        Set<String> others = new TreeSet<>();
        NEEDS.values().forEach(others::addAll);
        if (kind == Kind.Combo) others.add("applies_to");
        others.removeAll(needed);
        for (String field : new TreeSet<>(needed)) if (MenuTargets.blank(p.get(field))) errors.add(Message.of("pos.promotion.field-missing", "field", field, "kind", kind.name()));
        for (String field : others) if (!MenuTargets.blank(p.get(field))) errors.add(Message.of("pos.promotion.field-unused", "field", field, "kind", kind.name()));
    }

    private static void checkPieces(String field, Object value, List<Message> errors) {
        BigDecimal pieces = MenuTargets.number(value);
        if (pieces != null && (pieces.signum() <= 0 || pieces.compareTo(BigDecimal.valueOf(MAX_PIECES)) > 0)) {
            errors.add(Message.of("pos.promotion.pieces-invalid", "field", field, "value", value, "max", MAX_PIECES));
        }
    }

    private static void checkCombo(Document p, List<Message> errors) {
        if (p.rows("combo").isEmpty()) return;
        MenuTargets.check(p, "combo", errors);
        int i = 0;
        for (Document.Row row : p.rows("combo")) checkPieces("combo[" + i++ + "].qty", row.get("qty"), errors);
        if (i == 1 && pieces(p.rows("combo").getFirst()) == 1) errors.add(Message.of("pos.promotion.combo-too-small", "field", "combo"));
    }

    private static void checkDates(Document p, List<Message> errors) {
        LocalDate start = date(p, "start_date", errors);
        LocalDate end = date(p, "end_date", errors);
        if (start != null && end != null && end.isBefore(start)) errors.add(Message.of("pos.promotion.dates-reversed", "field", "end_date", "start", start, "end", end));
    }

    /** The kernel keeps whatever text a Date field is given. */
    private static LocalDate date(Document p, String field, List<Message> errors) {
        if (MenuTargets.blank(p.get(field))) return null;
        String text = p.getString(field);
        try {
            if (text.length() == 10) return LocalDate.parse(text);   // longer text is a year that no till could compare
        } catch (DateTimeException notADate) {
            // reported below
        }
        errors.add(Message.of("pos.promotion.date-invalid", "field", field, "value", text));
        return null;
    }

    private static void checkTimes(Document p, List<Message> errors) {
        boolean start = !MenuTargets.blank(p.get("start_time"));
        boolean end = !MenuTargets.blank(p.get("end_time"));
        if (start != end) {
            errors.add(Message.of("pos.promotion.time-missing", "field", start ? "end_time" : "start_time"));
            return;
        }
        if (!start) return;
        boolean valid = true;
        for (String field : List.of("start_time", "end_time")) {
            if (TIME.matcher(p.getString(field)).matches()) continue;
            errors.add(Message.of("pos.promotion.time-invalid", "field", field, "value", p.get(field)));
            valid = false;
        }
        if (valid && p.getString("start_time").equals(p.getString("end_time"))) errors.add(Message.of("pos.promotion.times-equal", "field", "end_time"));
    }

    static long priority(Document p) { return MenuTargets.blank(p.get("priority")) ? 0 : MenuTargets.number(p.get("priority")).longValueExact(); }

    static long pieces(Document.Row part) { return MenuTargets.blank(part.get("qty")) ? 1 : MenuTargets.number(part.get("qty")).longValueExact(); }
}
