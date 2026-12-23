package io.astra.apps.express;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.i18n.Message;
import io.astra.spi.i18n.Messages;
import io.astra.spi.ledger.GeneralLedger;
import io.astra.spi.ledger.GeneralLedger.Entry;
import io.astra.spi.money.Money;
import io.astra.spi.tenant.TenantProfile;
import io.astra.spi.time.BusinessClock;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Currency;
import java.util.List;

/**
 * Paying collected COD out to a shop. The amount may not exceed what the ledger says is owed (credit
 * balance of 3388 for that customer); submitting posts Dr 3388 / Cr 112, cancelling reverses it.
 */
@ApplicationScoped
public class RemittanceHook implements DocLifecycleHook {

    @Inject GeneralLedger ledger;
    @Inject Messages messages;
    @Inject TenantProfile tenant;
    @Inject BusinessClock clock;

    @Override
    public String doctype() { return "CODRemittance"; }

    @Override
    public void beforeSave(Document doc) {
        doc.set("outstanding", Numbers.json(outstanding(doc)));
        check(doc);
    }

    @Override
    public void onSubmit(Document doc) {
        check(doc);
        Money amount = Numbers.money(doc, "amount");
        String customer = doc.getString("customer");
        ledger.post("CODRemittance", doc.name(), clock.today(), List.of(
                Entry.debit(Accounts.COD_PAYABLE, customer, amount),
                Entry.credit(Accounts.BANK, null, amount)), messages.text(Message.of("express.ledger.cod-payout", "customer", customer), tenant.defaultLocale()));
    }

    @Override
    public void onCancel(Document doc) {
        ledger.reverse("CODRemittance", doc.name());
    }

    private static String plain(Money v) {
        return v.amount().stripTrailingZeros().toPlainString();
    }

    /** COD still owed to the shop in the payout's currency: each currency is collected and paid out on its own. */
    private Money outstanding(Document doc) {
        String customer = doc.getString("customer");
        Currency currency = doc.currencyOf("amount");
        return customer == null ? Money.zero(currency) : Money.rounded(ledger.balance(Accounts.COD_PAYABLE, customer, currency).negate(), currency);
    }

    private void check(Document doc) {
        Money amount = Numbers.money(doc, "amount");
        Money owed = outstanding(doc);
        if (amount.signum() <= 0) throw DocValidationException.of("express.remittance.amount-not-positive");
        if (amount.minus(owed).signum() > 0) {
            throw DocValidationException.of("express.remittance.exceeds-owed", "amount", plain(amount), "customer", doc.getString("customer"), "owed", plain(owed));
        }
    }
}
