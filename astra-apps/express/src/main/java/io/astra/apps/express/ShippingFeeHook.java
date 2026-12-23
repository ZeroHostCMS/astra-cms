package io.astra.apps.express;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.i18n.Message;
import io.astra.spi.money.ExchangeRates;
import io.astra.spi.money.Money;
import io.astra.spi.pricing.QuoteRequest;
import io.astra.spi.tenant.TenantProfile;
import io.astra.spi.time.BusinessClock;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.List;
import java.time.LocalDate;
import java.util.Optional;

/**
 * Business rules for an order draft: receiver phone format, weight and COD limits, and the shipping fee, which
 * {@link LayeredPricing} computes in layers (rules, the tenant's PricingRule, the customer's own pricing plugin).
 * The fee is the sum of {@code price_breakdown}; {@code priced_by} names the layers that priced it.
 */
@ApplicationScoped
public class ShippingFeeHook implements DocLifecycleHook {

    static final double MAX_WEIGHT_KG = 30;
    /** The most a courier may collect on one parcel, in đồng whatever the order's currency. */
    static final long MAX_COD = 50_000_000;

    @Inject DocumentService docs;
    @Inject LayeredPricing pricing;
    @Inject TenantProfile tenant;
    @Inject BusinessClock clock;
    @Inject ExchangeRates rates;

    @Override
    public String doctype() { return "CustomerOrder"; }

    @Override
    public void beforeSave(Document doc) {
        List<Message> errors = new ArrayList<>();
        String phone = doc.getString("receiver_phone");
        if (phone != null && !phone.matches("0\\d{9}")) errors.add(Message.of("express.order.phone"));
        double weight = Numbers.toDouble(doc.get("weight_kg"));
        if (weight <= 0 || weight > MAX_WEIGHT_KG) errors.add(Message.of("express.order.weight", "max", (int) MAX_WEIGHT_KG));
        Money cod = Numbers.money(doc, "cod_amount");
        LocalDate date = date(doc);
        if (cod.signum() < 0 || rates.convert(cod, TariffLines.CURRENCY, date).minorUnits() > MAX_COD) {
            errors.add(Message.of("express.order.cod", "max", MAX_COD));
        }
        if (!errors.isEmpty()) throw DocValidationException.of(errors);

        String code = doc.getString("customer");
        Optional<Document> customer = code == null ? Optional.empty() : docs.get("Customer", code);
        LayeredPricing.Priced priced = pricing.in(
                pricing.price(quote(doc, customer.map(c -> c.getString("segment")).orElse(null)), customer), cod.currency(), date);
        doc.set("shipping_fee", Numbers.json(priced.money(cod.currency())));
        doc.set("price_breakdown", LayeredPricing.breakdown(priced.lines()));
        doc.set("priced_by", priced.pricedBy());
    }

    /** The business date an order is priced for: the day it was created, today for a new one. */
    LocalDate date(Document order) {
        return order.createdAt() == null ? clock.today() : clock.dateOf(order.createdAt());
    }

    /** What the pricing layers see: the order in the tenant's base currency, which rules and modules are written in. */
    QuoteRequest quote(Document doc, String segment) {
        LocalDate date = date(doc);
        Money cod = rates.convert(Numbers.money(doc, "cod_amount"), tenant.baseCurrency(), date);
        return new QuoteRequest(doc.getString("zone"), doc.getString("service"), Numbers.toDouble(doc.get("weight_kg")),
                Numbers.toDouble(doc.get("length_cm")), Numbers.toDouble(doc.get("width_cm")), Numbers.toDouble(doc.get("height_cm")),
                cod.minorUnits(), cod.currency(), doc.getString("customer"), segment, date);
    }

    /** The old hard-coded fee: the standard tariff summed and rounded, kept for the tests that pin the rules to it. */
    static long fee(String zone, String service, double weightKg, long cod) {
        QuoteRequest q = new QuoteRequest(zone, service, weightKg, 0, 0, 0, cod, TariffLines.CURRENCY, null, null, LocalDate.of(2026, 1, 15));
        return TariffLines.roundUp(TariffLines.of(q)).stream().mapToLong(io.astra.spi.pricing.PriceLine::amount).sum();
    }
}
