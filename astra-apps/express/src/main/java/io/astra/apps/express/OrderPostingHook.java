package io.astra.apps.express;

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

import java.util.List;

/** Submitting an order bills its shipping fee (Dr 131 / Cr 511); cancelling it posts the reversal. */
@ApplicationScoped
public class OrderPostingHook implements DocLifecycleHook {

    @Inject GeneralLedger ledger;
    @Inject Messages messages;
    @Inject TenantProfile tenant;
    @Inject BusinessClock clock;

    @Override
    public String doctype() { return "CustomerOrder"; }

    @Override
    public void onSubmit(Document order) {
        Money fee = Numbers.money(order, "shipping_fee");
        String customer = order.getString("customer");
        ledger.post("CustomerOrder", order.name(), clock.today(), List.of(
                Entry.debit(Accounts.RECEIVABLE, customer, fee),
                Entry.credit(Accounts.REVENUE, customer, fee)), messages.text(Message.of("express.ledger.shipping-fee", "order", order.name()), tenant.defaultLocale()));
    }

    @Override
    public void onCancel(Document order) {
        ledger.reverse("CustomerOrder", order.name());
    }
}
