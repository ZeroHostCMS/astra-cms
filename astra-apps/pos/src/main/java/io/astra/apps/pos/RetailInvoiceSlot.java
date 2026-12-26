package io.astra.apps.pos;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.integration.RetailInvoiceProvider;
import io.astra.spi.integration.RetailInvoiceProvider.Earlier;
import io.astra.spi.integration.RetailInvoiceProvider.Invoice;
import io.astra.spi.integration.RetailInvoiceProvider.Line;
import io.astra.spi.integration.RetailInvoiceProvider.Original;
import io.astra.spi.integration.RetailInvoiceProvider.Payment;
import io.astra.spi.integration.RetailInvoiceProvider.Receipt;
import io.astra.spi.integration.RetailInvoiceProvider.Seller;
import io.astra.spi.integration.RetailInvoiceProvider.Status;
import io.astra.spi.integration.RetailInvoiceProvider.Store;
import io.astra.spi.release.SlotContract;
import io.astra.spi.tenant.TenantProfile;
import io.astra.spi.time.BusinessClock;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.math.BigDecimal;
import java.time.Duration;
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

    /** For the trial as a whole. The admin who approves waits for it. */
    private static final Duration LONGEST = Duration.ofSeconds(30);
    private static final Duration LONGEST_PAUSE = Duration.ofSeconds(3);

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
        long until = System.nanoTime() + LONGEST.toNanos();
        Receipt sale = sample(seller, "TRIAL-1");
        Invoice first = issued(one, sale, null, one.issue(sale), until);
        requireSame(first, repeated(another, sale, null, until));
        Receipt second = sample(seller, "TRIAL-2");
        requireDifferent(first, issued(another, second, null, another.issue(second), until));
        Receipt back = sample(seller, "TRIAL-3");
        Original original = new Original(sale.id(), sale.number(), first, 1);
        Invoice correction = issued(one, back, original, one.correct(back, original), until);
        requireSame(correction, repeated(another, back, original, until));
        requireDifferent(first, correction);
        return Optional.of("tried with trial receipts: a repeated sale and a repeated return each gave one invoice (" + one.country() + ")");
    }

    /** As a pod asks that only knows that another one asked before it and died. */
    private Invoice repeated(RetailInvoiceProvider provider, Receipt receipt, Original original, long until) {
        return issued(provider, receipt, original, provider.resume(receipt, original, new Earlier(null, now())), until);
    }

    /** Follows a service up that issues in the background. */
    private static Invoice issued(RetailInvoiceProvider provider, Receipt receipt, Original original, Invoice answer, long until) {
        Duration pause = Duration.ofMillis(200);
        while (answer != null && answer.status() == Status.PROCESSING) {
            if (System.nanoTime() + pause.toNanos() > until) throw DocValidationException.of("pos.invoice.trial-too-slow", "seconds", LONGEST.toSeconds());
            try {
                Thread.sleep(pause);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw DocValidationException.of("pos.invoice.trial-incomplete");
            }
            answer = provider.resume(receipt, original, new Earlier(answer.tracking(), null));
            pause = pause.multipliedBy(2).compareTo(LONGEST_PAUSE) > 0 ? LONGEST_PAUSE : pause.multipliedBy(2);
        }
        if (answer == null || answer.status() != Status.ISSUED || Pos.blank(answer.number()) || answer.issuedAt() == null) {
            throw DocValidationException.of("pos.invoice.trial-incomplete");
        }
        return answer;
    }

    private OffsetDateTime now() { return OffsetDateTime.parse(Pos.text(clock.now())); }

    /** One piece without VAT: something every provider can invoice, whatever its rates and its currency are. */
    private Receipt sample(Seller seller, String number) {
        return new Receipt(UUID.randomUUID().toString(), number, now(), null, seller, new Store("TRIAL", "Trial", seller.address()), "TRIAL", null,
                tenant.baseCurrency().getCurrencyCode(), receipts.taxMethod(), List.of(new Line("TRIAL", "Trial", BigDecimal.ONE, null, AMOUNT, 0, AMOUNT, null, 0)),
                0, AMOUNT, 0, List.of(new Payment(SaleForm.CASH, AMOUNT)), true, null);
    }

    private static void requireSame(Invoice first, Invoice repeated) {
        if (!same(first, repeated)) {
            throw DocValidationException.of("pos.invoice.trial-second-invoice", "first", first.number(), "second", repeated.number());
        }
    }

    private static void requireDifferent(Invoice first, Invoice other) {
        if (same(first, other)) throw DocValidationException.of("pos.invoice.trial-number-used-twice", "number", first.number());
    }

    private static boolean same(Invoice a, Invoice b) { return a.number().equals(b.number()) && Objects.equals(a.series(), b.series()); }
}
