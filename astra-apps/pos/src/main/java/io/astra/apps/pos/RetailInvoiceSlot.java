package io.astra.apps.pos;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.integration.RetailInvoiceProvider;
import io.astra.spi.integration.RetailInvoiceProvider.Invoice;
import io.astra.spi.integration.RetailInvoiceProvider.Line;
import io.astra.spi.integration.RetailInvoiceProvider.Original;
import io.astra.spi.integration.RetailInvoiceProvider.Payment;
import io.astra.spi.integration.RetailInvoiceProvider.Receipt;
import io.astra.spi.integration.RetailInvoiceProvider.Seller;
import io.astra.spi.integration.RetailInvoiceProvider.Status;
import io.astra.spi.integration.RetailInvoiceProvider.Store;
import io.astra.spi.integration.RetailInvoiceProvider.TaxMethod;
import io.astra.spi.release.SlotContract;
import io.astra.spi.tenant.TenantProfile;
import io.astra.spi.time.BusinessClock;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * {@code einvoice.retail}: the country plugin that issues the invoices of a tenant's receipts. Before one may serve, it has
 * to show on trial receipts that asking twice, as two pods might, gives one invoice.
 */
@ApplicationScoped
public class RetailInvoiceSlot implements SlotContract {

    static final String SLOT = "einvoice.retail";

    private static final long AMOUNT = 10_000;

    @Inject InvoiceReceipts receipts;
    @Inject TenantProfile tenant;
    @Inject BusinessClock clock;

    @Override
    public String slot() { return SLOT; }

    @Override
    public String tier() { return "isolated-jvm"; }

    @Override
    public Class<?> spi() { return RetailInvoiceProvider.class; }

    @Override
    public Optional<String> trial(Supplier<Object> copies) {
        Seller seller = receipts.seller().orElseThrow(() -> DocValidationException.of("pos.invoice.no-company"));
        RetailInvoiceProvider one = (RetailInvoiceProvider) copies.get();
        RetailInvoiceProvider another = (RetailInvoiceProvider) copies.get();   // remembers nothing of what the first was asked
        Receipt sale = sample(seller, "TRIAL-1");
        Invoice first = complete(one.issue(sale));
        requireSame(first, another.issue(sale));
        requireDifferent(first, complete(another.issue(sample(seller, "TRIAL-2"))));
        Receipt back = sample(seller, "TRIAL-3");
        Original original = new Original(sale.id(), sale.number(), first, 1);
        Invoice correction = complete(one.correct(back, original));
        requireSame(correction, another.correct(back, original));
        requireDifferent(first, correction);
        return Optional.of("tried with trial receipts: a repeated sale and a repeated return each gave one invoice (" + one.country() + ")");
    }

    /** One piece without VAT: something every provider can invoice, whatever its rates and its currency are. */
    private Receipt sample(Seller seller, String number) {
        return new Receipt(UUID.randomUUID().toString(), number, OffsetDateTime.parse(Pos.text(clock.now())), seller, new Store("TRIAL", "Trial", seller.address()), "TRIAL", null,
                tenant.baseCurrency().getCurrencyCode(), TaxMethod.DEDUCTION, List.of(new Line("TRIAL", "Trial", BigDecimal.ONE, null, AMOUNT, 0, AMOUNT, null, 0)),
                0, AMOUNT, 0, List.of(new Payment(SaleForm.CASH, AMOUNT)), true);
    }

    private static Invoice complete(Invoice answer) {
        if (answer == null || answer.status() != Status.ISSUED || Pos.blank(answer.number()) || answer.issuedAt() == null) {
            throw DocValidationException.of("pos.invoice.trial-incomplete");
        }
        return answer;
    }

    private static void requireSame(Invoice first, Invoice repeated) {
        if (!same(first, complete(repeated))) {
            throw DocValidationException.of("pos.invoice.trial-second-invoice", "first", first.number(), "second", repeated.number());
        }
    }

    private static void requireDifferent(Invoice first, Invoice other) {
        if (same(first, other)) throw DocValidationException.of("pos.invoice.trial-number-used-twice", "number", first.number());
    }

    private static boolean same(Invoice a, Invoice b) { return a.number().equals(b.number()) && Objects.equals(a.series(), b.series()); }
}
