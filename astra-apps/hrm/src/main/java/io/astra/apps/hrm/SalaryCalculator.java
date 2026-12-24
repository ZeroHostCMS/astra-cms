package io.astra.apps.hrm;

import io.astra.apps.hrm.PayrollInputs.SalaryInput;
import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.i18n.Message;
import io.astra.spi.money.ExchangeRates;
import io.astra.spi.money.Money;
import io.astra.spi.script.ScriptException;
import io.astra.spi.script.ScriptRuntime;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Currency;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Turns a {@link SalaryInput} into the computed fields of a salary slip.
 *
 * <p>Payment days = working days of the period (Monday–Saturday) − working days outside the employment
 * − Absent − ½ × Half Day − Leave Without Pay. Unmarked working days count as worked. Components flagged
 * {@code depends_on_payment_days} are prorated by payment days ÷ working days; amounts are in the currency
 * of the assignment, which component amounts in another one are converted to at the rate of the period's last day.
 * Earnings come first, then deductions, which may depend on the gross; net = gross − deductions.
 */
@ApplicationScoped
public class SalaryCalculator {

    static final String KPI_FUNCTION = "kpi";

    @Inject ScriptRuntime scripts;
    @Inject ExchangeRates rates;

    /**
     * Computes a payroll batch with one virtual thread per slip. Inputs, currencies and exchange rates are read
     * first, on this thread: the others have neither the tenant nor the transaction, so they only calculate (the Wasm
     * formulas dominate). Results keep the input order.
     */
    List<Map<String, Object>> computeAll(List<SalaryInput> inputs) {
        List<Priced> priced = inputs.stream().map(this::price).toList();
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Map<String, Object>>> futures = priced.stream().map(p -> threads.submit(() -> compute(p))).toList();
            List<Map<String, Object>> out = new ArrayList<>(futures.size());
            for (Future<Map<String, Object>> f : futures) {
                try {
                    out.add(f.get());
                } catch (ExecutionException e) {
                    if (e.getCause() instanceof RuntimeException re) throw re;
                    throw new IllegalStateException("salary calculation failed", e.getCause());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("payroll batch interrupted", e);
                }
            }
            return out;
        }
    }

    Map<String, Object> compute(SalaryInput in) { return compute(price(in)); }

    /** What a component's amounts are worth in the slip's currency: the rate is read once, before calculating. */
    private record Rate(Currency from, Currency to, BigDecimal rate) {
        Money of(Object amount) { return of(Values.money(amount, from)); }

        Money of(Money m) { return from.equals(to) ? m : Money.rounded(m.amount().multiply(rate), to); }
    }

    /** An input with everything about money settled that needs the tenant or the database. */
    private record Priced(SalaryInput in, Money base, Map<String, Rate> rates, Map<String, Money> additional) { }

    private Priced price(SalaryInput in) {
        Money base = Values.money(in.assignment(), "base");
        Map<String, Rate> byComponent = new HashMap<>();
        in.components().forEach((code, c) -> {
            Currency own = c.currencyOf("amount");
            boolean needed = switch (c.getString("calculation")) {
                case "Percent of Base" -> Values.money(c.get("base_cap"), own).signum() != 0;
                case "Percent of Gross" -> false;
                default -> true;
            };
            byComponent.put(code, new Rate(own, base.currency(), needed ? rates.rate(own, base.currency(), in.end()) : BigDecimal.ZERO));
        });
        Map<String, Money> additional = new HashMap<>();
        for (Document ads : in.additional()) additional.put(ads.name(), rates.convert(Values.money(ads, "amount"), base.currency(), in.end()));
        return new Priced(in, base, byComponent, additional);
    }

    private Map<String, Object> compute(Priced priced) {
        SalaryInput in = priced.in();
        Document employee = in.employee();
        LocalDate joined = Values.date(employee, "date_of_joining");
        LocalDate relieved = Values.date(employee, "relieving_date");
        LocalDate from = joined != null && joined.isAfter(in.start()) ? joined : in.start();
        LocalDate to = relieved != null && relieved.isBefore(in.end()) ? relieved : in.end();

        int working = Values.workingDays(in.start(), in.end());
        double outside = working - (from.isAfter(to) ? 0 : Values.workingDays(from, to));
        double lost = 0;
        long pieces = 0;
        for (Document att : in.attendance()) {
            LocalDate day = Values.requireDate(att, "attendance_date");
            double delivered = Values.number(att.get("delivered_pieces"));
            if (Double.isFinite(delivered)) pieces += Math.round(delivered);   // an infinite count would overflow the sum
            if (!Values.workingDay(day) || day.isBefore(from) || day.isAfter(to)) continue;
            lost += switch (att.getString("status")) {
                case "Absent" -> 1;
                case "Half Day" -> 0.5;
                case "On Leave" -> "Leave Without Pay".equals(att.getString("leave_type")) ? 1 : 0;
                default -> 0;
            };
        }
        double paymentDays = Math.max(0, working - outside - lost);
        Context ctx = new Context(priced.base(), working, paymentDays, pieces, priced.rates());

        List<Map<String, Object>> earnings = new ArrayList<>();
        for (Map<String, Object> row : Values.rows(in.structure(), "earnings")) {
            earnings.add(line(in.components().get(row.get("component").toString()), row.get("amount"), ctx, null));
        }
        additional(priced, "Earning", earnings);
        Money gross = total(earnings, ctx.currency());

        List<Map<String, Object>> deductions = new ArrayList<>();
        for (Map<String, Object> row : Values.rows(in.structure(), "deductions")) {
            deductions.add(line(in.components().get(row.get("component").toString()), row.get("amount"), ctx, gross));
        }
        additional(priced, "Deduction", deductions);
        Money deducted = total(deductions, ctx.currency());
        Money net = gross.minus(deducted);
        if (net.signum() < 0) {
            throw DocValidationException.of("hrm.slip.deductions-exceed-gross", "employee", employee.name(), "deductions", Values.plain(deducted), "gross", Values.plain(gross));
        }

        Map<String, Object> slip = new LinkedHashMap<>();
        slip.put("employee_name", employee.getString("employee_name"));
        slip.put("designation", employee.getString("designation"));
        slip.put("salary_structure", in.structure().name());
        slip.put("currency", ctx.currency().getCurrencyCode());
        slip.put("base", Values.json(ctx.base()));
        slip.put("working_days", working);
        slip.put("payment_days", paymentDays);
        slip.put("delivered_pieces", pieces);
        slip.put("earnings", earnings);
        slip.put("deductions", deductions);
        slip.put("gross_pay", Values.json(gross));
        slip.put("total_deduction", Values.json(deducted));
        slip.put("net_pay", Values.json(net));
        return slip;
    }

    /** {@code kpi(pieces, payment_days × 10, working_days)} of a Wasm component, under the component's deadline. */
    static long kpi(ScriptRuntime scripts, Document component, long pieces, long paymentDaysX10, long workingDays) {
        byte[] module = Base64.getDecoder().decode(component.getString("module_wasm"));
        long timeout = Math.round(Values.number(component.get("timeout_ms")));
        return scripts.callLong(module, KPI_FUNCTION, timeout <= 0 ? 50 : timeout, pieces, paymentDaysX10, workingDays);
    }

    private record Context(Money base, int workingDays, double paymentDays, long pieces, Map<String, Rate> rates) {
        Currency currency() { return base.currency(); }
    }

    private Map<String, Object> line(Document c, Object override, Context ctx, Money gross) {
        BigDecimal amount;
        String basis;
        Rate worth = ctx.rates().get(c.name());
        switch (c.getString("calculation")) {
            case "Percent of Base" -> {
                Money base = ctx.base();
                Money cap = worth.of(c.get("base_cap"));
                BigDecimal rate = rate(c);
                boolean capped = cap.signum() > 0 && base.minus(cap).signum() > 0;
                if (capped) base = cap;
                amount = base.amount().multiply(rate).divide(BigDecimal.valueOf(100));
                basis = Values.plain(rate) + "% of " + Values.plain(base) + (capped ? " (capped base)" : " (base)");
            }
            case "Percent of Gross" -> {
                if (gross == null) throw DocValidationException.of("hrm.component.percent-of-gross-earning", "component", c.name());
                BigDecimal rate = rate(c);
                amount = gross.amount().multiply(rate).divide(BigDecimal.valueOf(100));
                basis = Values.plain(rate) + "% of gross " + Values.plain(gross);
            }
            case "Wasm" -> {
                long v;
                try {
                    v = kpi(scripts, c, ctx.pieces(), Math.round(ctx.paymentDays() * 10), ctx.workingDays());
                } catch (ScriptException e) {
                    throw DocValidationException.of("hrm.component.formula-failed", "component", c.name(), "reason", e.reason(), "cause", Message.of(e));
                }
                if (v < 0) throw DocValidationException.of("hrm.component.formula-negative", "component", c.name(), "value", v);
                amount = worth.of(Money.ofMinor(v, worth.from())).amount();
                basis = "Wasm kpi(" + ctx.pieces() + " pieces, " + Values.plain(ctx.paymentDays()) + "/" + ctx.workingDays() + " days)";
            }
            default -> {
                amount = worth.of(override != null ? override : c.get("amount")).amount();
                basis = "fixed";
            }
        }
        if (Boolean.parseBoolean(String.valueOf(c.get("depends_on_payment_days"))) && ctx.paymentDays() < ctx.workingDays()) {
            amount = ctx.workingDays() == 0 ? BigDecimal.ZERO
                    : amount.multiply(BigDecimal.valueOf(ctx.paymentDays())).divide(BigDecimal.valueOf(ctx.workingDays()), 6, RoundingMode.HALF_UP);
            basis += " × " + Values.plain(ctx.paymentDays()) + "/" + ctx.workingDays() + " days";
        }
        return row(c, Money.rounded(amount, ctx.currency()), basis);
    }

    /** The rate of a percentage component, which its hook keeps between 0 and 100; others may hold anything there. */
    private static BigDecimal rate(Document c) { return BigDecimal.valueOf(Values.number(c.get("rate"))); }

    private void additional(Priced priced, String type, List<Map<String, Object>> rows) {
        SalaryInput in = priced.in();
        for (Document ads : in.additional()) {
            Document c = in.components().get(ads.getString("salary_component"));
            if (!type.equals(c.getString("component_type"))) continue;
            rows.add(row(c, priced.additional().get(ads.name()), "additional salary " + ads.name()
                    + (ads.getString("reason") == null ? "" : ": " + ads.getString("reason"))));
        }
    }

    private static Map<String, Object> row(Document c, Money amount, String basis) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("component", c.name());
        r.put("component_name", c.getString("component_name"));
        r.put("account", c.getString("account"));
        r.put("amount", Values.json(amount));
        r.put("basis", basis);
        return r;
    }

    private static Money total(List<Map<String, Object>> rows, Currency currency) {
        return rows.stream().map(r -> Values.money(r.get("amount"), currency)).reduce(Money.zero(currency), Money::plus);
    }
}
