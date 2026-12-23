package io.astra.apps.hrm;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.i18n.Message;
import io.astra.spi.money.Money;
import io.astra.spi.script.ScriptException;
import io.astra.spi.script.ScriptRuntime;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;

/**
 * Keeps a component computable: percentages need a rate, Percent of Gross is for deductions, and a Wasm
 * formula must load in the sandbox, export {@code kpi} and price a full month of 1,000 pieces sanely within
 * its deadline before any payroll can use it.
 */
@ApplicationScoped
public class SalaryComponentHook implements DocLifecycleHook {

    private static final List<String> PERCENT = List.of("Percent of Base", "Percent of Gross");

    @Inject ScriptRuntime scripts;

    @Override
    public String doctype() { return "SalaryComponent"; }

    @Override
    public void beforeSave(Document c) {
        String abbr = c.getString("abbr");
        if (abbr != null && !abbr.matches("[A-Z][A-Z0-9_]{1,19}")) {
            throw DocValidationException.of("hrm.component.abbr-invalid");
        }
        String calculation = c.getString("calculation");
        double rate = Values.number(c.get("rate"));
        if (PERCENT.contains(calculation) && !(rate > 0 && rate <= 100)) {
            throw DocValidationException.of("hrm.component.rate-out-of-range", "calculation", calculation);
        }
        if ("Percent of Gross".equals(calculation) && !"Deduction".equals(c.getString("component_type"))) {
            throw DocValidationException.of("hrm.component.gross-deduction-only");
        }
        if (Values.number(c.get("amount")) < 0 || Values.number(c.get("base_cap")) < 0) {
            throw DocValidationException.of("hrm.component.negative");
        }
        String wasm = c.getString("module_wasm");
        if (!"Wasm".equals(calculation)) {
            if (wasm != null && !wasm.isBlank()) throw DocValidationException.of("hrm.component.wasm-unused");
            c.set("module_sha256", null).set("self_test", null);
            return;
        }
        if (wasm == null || wasm.isBlank()) throw DocValidationException.of("hrm.component.wasm-required");
        byte[] module = Base64.getDecoder().decode(wasm);
        c.set("module_sha256", sha256(module));
        long started = System.nanoTime();
        long bonus;
        try {
            bonus = SalaryCalculator.kpi(scripts, c, 1_000, 260, 26);
        } catch (ScriptException e) {
            throw DocValidationException.of("hrm.component.module-rejected", "reason", e.reason(), "cause", Message.of(e));
        }
        if (bonus < 0 || bonus > 1_000_000_000L) throw DocValidationException.of("hrm.component.module-out-of-range", "bonus", bonus);
        long micros = (System.nanoTime() - started) / 1_000;
        c.set("self_test", "kpi(1000 pieces, 26/26 days) = " + Money.ofMinor(bonus, c.currencyOf("amount")) + " in " + micros + " µs");
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
