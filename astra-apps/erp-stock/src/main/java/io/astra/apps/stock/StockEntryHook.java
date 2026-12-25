package io.astra.apps.stock;

import io.astra.apps.stock.StockDocuments.Line;
import io.astra.apps.stock.StockDocuments.Voucher;
import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.i18n.Message;
import io.astra.spi.money.Money;
import io.astra.spi.stock.StockLedger;
import io.astra.spi.stock.StockLedger.Kind;
import io.astra.spi.stock.StockLedger.Movement;
import io.astra.spi.stock.StockLedger.Posted;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Currency;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Goods received, issued or transferred: checked when saved and again when submitted, which posts them to both ledgers. */
@ApplicationScoped
public class StockEntryHook implements DocLifecycleHook {

    static final String DOCTYPE = "StockEntry";

    /** Decimals of a cost per unit; the line it makes is rounded to the currency. */
    private static final int COST_DECIMALS = 6;

    private static final List<String> PURPOSES = List.of("Receipt", "Issue", "Transfer");

    /** The purpose a field belongs to; the others belong to all. */
    private static final Map<String, String> PURPOSE_OF = Map.of("supplier_name", "Receipt", "reference_number", "Receipt", "target_warehouse", "Transfer");

    @Inject DocumentService docs;
    @Inject StockDocuments documents;
    @Inject StockLedger stock;

    @Override
    public String doctype() { return DOCTYPE; }

    @Override
    public void beforeSave(Document entry) {
        // An amendment starts as a copy, with the date its original was posted on. The original was taken back on the day it
        // was cancelled, so the same date again would count it twice in that month. A date entered later stays.
        if (entry.amendedFrom() != null && docs.get(DOCTYPE, entry.name()).isEmpty()) entry.data().remove("posting_date");
        for (Line line : check(entry)) {
            line.row().set("stock_qty", StockDocuments.shown(line.stockQty()));
        }
    }

    @Override
    public void onSubmit(Document entry) {
        List<Line> lines = check(entry);
        InventoryAccounts accounts = documents.accounts();
        Currency currency = documents.currency();
        String purpose = entry.getString("purpose");
        String warehouse = entry.getString("warehouse");
        String target = entry.getString("target_warehouse");
        String opposite = switch (purpose) {
            case "Receipt" -> account(entry, "counterpart_account", accounts.receiptCounterpart(), accounts);
            case "Issue" -> account(entry, "expense_account", accounts.issueExpense(), accounts);
            default -> null;
        };
        LocalDate date = documents.dateToPost(entry);

        List<Movement> movements = new ArrayList<>();
        for (Line l : lines) {
            String row = l.row().id();
            switch (purpose) {
                case "Receipt" -> movements.add(Movement.purchased(row, l.item(), warehouse, l.stockQty(), l.unit(), cost(l, currency)));
                case "Issue" -> movements.add(Movement.issued(row, l.item(), warehouse, l.stockQty(), l.unit()));
                default -> {
                    movements.add(Movement.issued(row, l.item(), warehouse, l.stockQty(), l.unit()));
                    movements.add(Movement.transferred(row + "/in", l.item(), target, l.stockQty(), l.unit(), row));
                }
            }
        }
        Voucher voucher = new Voucher();
        Map<String, BigDecimal> values = new HashMap<>();
        for (Posted p : stock.post(DOCTYPE, entry.name(), date, movements)) {
            String inventory = accounts.of(p.warehouse());
            if (p.kind() == Kind.REVALUATION) {
                voucher.move(inventory, accounts.costOfGoodsSold(), p.value());
                entry.set("revaluation_account", accounts.costOfGoodsSold());
                continue;
            }
            values.putIfAbsent(p.row(), p.value().abs());
            // The two halves of a transfer are opposite each other: each warehouse against the account of the first.
            voucher.move(inventory, opposite != null ? opposite : accounts.of(warehouse), p.value());
        }
        for (Line l : lines) {
            l.row().set("stock_qty", StockDocuments.shown(l.stockQty()));
            l.row().set("value", StockDocuments.amount(values.get(l.row().id()), currency));
        }
        entry.set("inventory_account", accounts.of(warehouse));
        if (target != null) entry.set("target_inventory_account", accounts.of(target));
        boolean explained = !StockDocuments.blank(entry.get("reason"));
        documents.post(entry, date, voucher, Message.of("stock.ledger." + purpose.toLowerCase(Locale.ROOT) + (explained ? "-for" : ""),
                "warehouse", warehouse, "target", target, "reason", entry.getString("reason")));
    }

    @Override
    public void onCancel(Document entry) {
        Map<String, String> posted = new HashMap<>();
        posted.put(entry.getString("warehouse"), entry.getString("inventory_account"));
        if (!StockDocuments.blank(entry.get("target_warehouse"))) posted.put(entry.getString("target_warehouse"), entry.getString("target_inventory_account"));
        documents.cancel(entry, posted, List.of("counterpart_account", "expense_account", "revaluation_account"));
    }

    /**
     * The account of the document's reason or the usual one, written down. An inventory account opposite itself would lose
     * the value. Saving a reason or the settings refuses that, unless both are saved for the first time at one moment.
     */
    private String account(Document entry, String field, String usual, InventoryAccounts accounts) {
        Document reason = StockDocuments.blank(entry.get("reason")) ? null : docs.get(StockReasonHook.DOCTYPE, entry.getString("reason")).orElseThrow();
        String account = reason == null ? usual : reason.getString("account");
        if (accounts.holdsStock(account)) {
            throw DocValidationException.of("stock.accounts.inventory-elsewhere", "field", reason == null ? field : "reason", "account", account);
        }
        entry.set(field, account);
        return account;
    }

    /** The supplier's line: quantity times price as entered, rounded once, to what the currency can pay. */
    private static BigDecimal cost(Line line, Currency currency) {
        return Money.rounded(line.qty().multiply(StockDocuments.number(line.row().get("unit_cost"))), currency).amount();
    }

    private List<Line> check(Document entry) {
        String purpose = entry.getString("purpose");
        // An overlay may add an option, but nothing would know what to post for it.
        if (purpose == null || !PURPOSES.contains(purpose)) throw DocValidationException.of("stock.entry.purpose-unknown", "field", "purpose", "value", purpose);
        List<Message> errors = new ArrayList<>();
        documents.checkDate(entry, errors);
        PURPOSE_OF.keySet().stream().sorted().forEach(field -> refuse(entry.get(field), field, PURPOSE_OF.get(field), purpose, errors));
        if (StockDocuments.blank(entry.get("warehouse"))) errors.add(Message.of("doctype.field.required", "field", "warehouse"));
        checkReason(entry, purpose, errors);
        if (purpose.equals("Transfer")) {
            String target = entry.getString("target_warehouse");
            if (StockDocuments.blank(target)) errors.add(Message.of("doctype.field.required", "field", "target_warehouse"));
            else if (target.equals(entry.getString("warehouse"))) errors.add(Message.of("stock.entry.same-warehouse", "field", "target_warehouse", "warehouse", target));
        }
        List<Line> lines = documents.lines(entry, "qty", false, errors);
        int i = 0;
        for (Document.Row row : entry.rows("items")) {
            String field = "items[" + i++ + "].unit_cost";
            Object cost = row.get("unit_cost");
            refuse(cost, field, "Receipt", purpose, errors);
            if (!purpose.equals("Receipt")) continue;
            if (StockDocuments.blank(cost)) {
                errors.add(Message.of("doctype.field.required", "field", field));   // free goods say so: 0
            } else if (StockDocuments.number(cost).signum() < 0 || StockDocuments.decimals(StockDocuments.number(cost)) > COST_DECIMALS) {
                errors.add(Message.of("stock.entry.cost-invalid", "field", field, "digits", COST_DECIMALS));
            }
        }
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
        return lines;
    }

    private void checkReason(Document entry, String purpose, List<Message> errors) {
        if (StockDocuments.blank(entry.get("reason"))) return;
        String name = entry.getString("reason");
        docs.get(StockReasonHook.DOCTYPE, name).ifPresentOrElse(reason -> {
            String belongsTo = reason.getString("purpose");
            if (!purpose.equals(belongsTo)) {
                errors.add(Message.of("stock.entry.reason-of-another-purpose", "field", "reason", "reason", name, "purpose", purposeName(purpose), "belongs", purposeName(belongsTo)));
            }
        }, () -> errors.add(Message.of("doc.link.not-found", "field", "reason", "doctype", StockReasonHook.DOCTYPE, "target", name)));
    }

    /** What belongs to another purpose is a mistake in one of the two fields: which one is not for us to guess. */
    private static void refuse(Object value, String field, String belongsTo, String purpose, List<Message> errors) {
        if (purpose.equals(belongsTo) || StockDocuments.blank(value)) return;
        errors.add(Message.of("stock.entry.field-of-another-purpose", "field", field, "purpose", purposeName(purpose), "belongs", purposeName(belongsTo)));
    }

    private static Message purposeName(String purpose) { return Message.of("stock.entry.purpose." + purpose.toLowerCase(Locale.ROOT)); }
}
