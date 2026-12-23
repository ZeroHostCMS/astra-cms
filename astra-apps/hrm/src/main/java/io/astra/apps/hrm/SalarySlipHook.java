package io.astra.apps.hrm;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.i18n.Message;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.LocalDate;
import java.util.Currency;
import java.util.Map;

/**
 * Computes a slip on every save of a draft. A slip does not post to the ledger itself: its payroll entry
 * accrues all of its slips in one voucher on submit (see {@link PayrollEntryHook}), and the slip records that
 * voucher. While the entry stays submitted, its slips can only be cancelled by cancelling the entry, which
 * reverses the voucher once. One submitted slip per employee and period start.
 */
@ApplicationScoped
public class SalarySlipHook implements DocLifecycleHook {

    /**
     * Slips a payroll batch has already computed, by employee, bound only while {@link PayrollEntryHook} writes
     * them; the binding is in-process, so a client cannot supply computed values.
     */
    static final ScopedValue<Map<String, Map<String, Object>>> PRECOMPUTED = ScopedValue.newInstance();

    /** Bound to the entry's name while {@link PayrollEntryHook} cancels its own slips. */
    static final ScopedValue<String> CANCELLING_ENTRY = ScopedValue.newInstance();

    @Inject DocumentService docs;
    @Inject PayrollInputs inputs;
    @Inject SalaryCalculator calculator;

    @Override
    public String doctype() { return "SalarySlip"; }

    @Override
    public void beforeSave(Document slip) {
        LocalDate start = Values.requireDate(slip, "start_date");
        LocalDate end = Values.requireDate(slip, "end_date");
        if (end.isBefore(start)) throw DocValidationException.of("hrm.period.reversed");
        if (Values.date(slip, "posting_date") == null) slip.set("posting_date", end.toString());
        String entryName = slip.getString("payroll_entry");
        Currency entryCurrency = null;
        if (entryName != null && !entryName.isBlank()) {
            Document entry = docs.get("PayrollEntry", entryName)
                    .orElseThrow(() -> DocValidationException.of("hrm.slip.payroll-not-found", "entry", entryName));
            if (entry.docstatus() != 0) {
                throw DocValidationException.of("hrm.slip.payroll-closed", "entry", entryName, "state", entry.docstatus() == 1 ? Message.of("hrm.state.submitted") : Message.of("hrm.state.cancelled"));
            }
            if (!start.equals(Values.date(entry, "start_date")) || !end.equals(Values.date(entry, "end_date"))) {
                throw DocValidationException.of("hrm.slip.period-mismatch", "entry", entryName);
            }
            entryCurrency = entry.currencyOf("total_net");
        }
        requireNoOtherSubmitted(slip);
        String employee = slip.getString("employee");
        Map<String, Object> computed = PRECOMPUTED.isBound() && PRECOMPUTED.get().containsKey(employee)
                ? PRECOMPUTED.get().get(employee)
                : calculator.compute(inputs.load(EmployeeHook.require(docs, slip), start, end)
                        .orElseThrow(() -> DocValidationException.of("hrm.assignment.missing", "employee", employee, "date", end)));
        computed.forEach(slip::set);
        Currency paidIn = slip.currencyOf("net_pay");
        if (entryCurrency != null && !entryCurrency.equals(paidIn)) {
            throw DocValidationException.of("hrm.slip.currency-mismatch", "employee", employee, "currency", paidIn.getCurrencyCode(),
                    "entry", entryName, "expected", entryCurrency.getCurrencyCode());
        }
    }

    @Override
    public void onSubmit(Document slip) {
        requireNoOtherSubmitted(slip);
        String entry = slip.getString("payroll_entry");
        if (entry != null && !entry.isBlank()) slip.set("accrual_voucher", entry);
    }

    @Override
    public void onCancel(Document slip) {
        String entryName = slip.getString("payroll_entry");
        if (entryName == null || entryName.isBlank()) return;
        if (CANCELLING_ENTRY.isBound() && CANCELLING_ENTRY.get().equals(entryName)) return;
        docs.get("PayrollEntry", entryName).filter(e -> e.docstatus() == 1).ifPresent(e -> {
            throw DocValidationException.of("hrm.slip.accrued", "slip", slip.name(), "entry", entryName);
        });
    }

    private void requireNoOtherSubmitted(Document slip) {
        docs.find("SalarySlip", Map.of("employee", slip.getString("employee"), "start_date", slip.getString("start_date"),
                        "docstatus", "1"), 5).stream()
                .filter(other -> !other.name().equals(slip.name()))
                .findFirst()
                .ifPresent(other -> {
                    throw DocValidationException.of("hrm.slip.duplicate", "employee", slip.getString("employee"), "slip", other.name(), "start", slip.getString("start_date"));
                });
    }
}
