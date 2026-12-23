package io.astra.apps.express;

import io.astra.spi.doc.Document;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.money.ExchangeRates;
import io.astra.spi.money.Money;
import io.astra.spi.tenant.TenantProfile;
import io.astra.spi.time.BusinessClock;
import io.astra.spi.tx.GlobalTransactions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.math.BigDecimal;
import java.util.Map;

/**
 * Submitting an order is one global transaction (CustomerOrder is {@code transaction: global}): BMS
 * reserves the shipping fee against the customer's credit limit (Seata AT, in BMS's schema) and OPS
 * reserves a pickup slot for today (Seata TCC, in Redis). If BMS refuses, or anything else in the
 * submit fails, Seata undoes the credit and cancels the slot, and the kernel rolls back its own writes.
 * Without a coordinator the checks are skipped and the order commits locally.
 */
@ApplicationScoped
public class OrderCreditHook implements DocLifecycleHook {

    static final int DAILY_PICKUP_CAPACITY = 200;

    @Inject Instance<GlobalTransactions> transactions;
    @Inject BusinessClock clock;
    @Inject ExchangeRates rates;
    @Inject TenantProfile tenant;
    @Inject ShippingFeeHook pricing;

    @Override
    public String doctype() { return "CustomerOrder"; }

    @Override
    public void onSubmit(Document order) {
        GlobalTransactions tx = coordinator();
        BigDecimal fee = tx == null ? BigDecimal.ZERO : fee(order);
        order.set("credit_used", fee);
        if (tx == null) return;
        CreditLimits.use(tx, order.getString("customer"), fee);
        tx.tcc(PickupCapacity.NAME, clock.today().toString(), Map.of("capacity", DAILY_PICKUP_CAPACITY, "order", order.name()));
    }

    @Override
    public void onCancel(Document order) {
        GlobalTransactions tx = coordinator();
        if (tx == null) return;
        // What the submit took, whatever the rate has become since; orders from before it was noted were in the base currency.
        BigDecimal used = order.get("credit_used") == null ? fee(order) : new BigDecimal(order.getString("credit_used"));
        if (used.signum() > 0) CreditLimits.release(tx, order.getString("customer"), used);
    }

    private GlobalTransactions coordinator() {
        return transactions.isResolvable() && transactions.get().available() ? transactions.get() : null;
    }

    /** In the base currency, which credit limits are in, at the rate of the order's own day. */
    private BigDecimal fee(Document order) {
        Money fee = rates.convert(Numbers.money(order, "shipping_fee"), tenant.baseCurrency(), pricing.date(order));
        return fee.amount().setScale(Math.max(2, fee.amount().scale()));
    }
}
