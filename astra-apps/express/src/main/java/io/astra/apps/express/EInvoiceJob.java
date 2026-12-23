package io.astra.apps.express;

import io.astra.spi.app.PluginException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.integration.EInvoiceProvider;
import io.astra.spi.integration.EInvoiceProvider.InvoiceRequest;
import io.astra.spi.integration.EInvoiceProvider.IssuedInvoice;
import io.astra.spi.integration.EInvoiceProvider.Line;
import io.astra.spi.job.TenantJob;
import io.astra.spi.money.Money;
import io.astra.spi.release.Releases;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Issues the electronic invoices of submitted orders with the tenant's country plugin ({@code einvoice.issue}, pinned
 * per tenant). Without a plugin the order stays {@code Pending (no provider)} and is picked up as soon as one is
 * approved and pinned: adding a country is adding a module, with no restart.
 */
@ApplicationScoped
public class EInvoiceJob implements TenantJob {

    static final String SLOT = "einvoice.issue";
    static final String NO_PROVIDER = "Pending (no provider)";
    /** The provider cannot invoice this order as it is, for example in its currency; another release may, so it is tried again then. */
    static final String REFUSED = "Refused";

    @Inject DocumentService docs;
    @Inject Releases releases;

    @Override
    public String name() { return "einvoice"; }

    @Override
    public void run() {
        List<Document> waiting = new ArrayList<>(docs.find("CustomerOrder", Map.of("einvoice_status", "Pending", "docstatus", "1"), CarrierBookingJob.BATCH));
        Optional<Releases.Bound<EInvoiceProvider>> provider = releases.plugin(SLOT, null, EInvoiceProvider.class);
        if (provider.isPresent()) {
            waiting.addAll(docs.find("CustomerOrder", Map.of("einvoice_status", NO_PROVIDER, "docstatus", "1"), CarrierBookingJob.BATCH));
            // An order left "Issuing" by a pod that died mid-call is retried after a grace period (a successful issue
            // moves it to "Issued"). The retry is safe only because the request carries the order name and the tax
            // service is idempotent on it (it answers a repeat with the first invoice); a provider plugin for a service
            // that is not idempotent must look the order up before issuing again.
            docs.find("CustomerOrder", Map.of("einvoice_status", "Issuing", "docstatus", "1"), CarrierBookingJob.BATCH).stream()
                    .filter(o -> o.modifiedAt().isBefore(java.time.Instant.now().minus(java.time.Duration.ofSeconds(30))))
                    .forEach(waiting::add);
        }
        if (provider.isEmpty()) {
            for (Document order : waiting) SystemFields.claim(docs, order, Map.of("einvoice_status", NO_PROVIDER));
            return;
        }
        docs.find("CustomerOrder", Map.of("einvoice_status", REFUSED, "docstatus", "1"), CarrierBookingJob.BATCH).stream()
                .filter(o -> !String.valueOf(o.getString("einvoice_by")).startsWith(release(provider.get())))
                .forEach(waiting::add);
        JobBatches.forEach(JobBatches.share(waiting, releases), CarrierBookingJob.PARALLEL,
                order -> SystemFields.claim(docs, order, Map.of("einvoice_status", "Issuing")).ifPresent(o -> issue(o, provider.get())));
    }

    private void issue(Document order, Releases.Bound<EInvoiceProvider> provider) {
        Document customer = docs.get("Customer", order.getString("customer")).orElse(null);
        Money fee = Numbers.money(order, "shipping_fee");
        InvoiceRequest request = new InvoiceRequest(order.name(),
                customer == null ? order.getString("customer") : customer.getString("customer_name"),
                "", fee.currency().getCurrencyCode(),           // the demo customers carry no tax code
                List.of(new Line("Cước vận chuyển " + order.getString("zone") + " / " + order.getString("service"), 1, fee.minorUnits())));
        try {
            IssuedInvoice inv = provider.target().issue(request);
            SystemFields.write(docs, "CustomerOrder", order.name(), Map.of("einvoice_status", "Issued",
                    "einvoice_no", inv.number(), "einvoice_lookup", inv.lookupCode(),
                    "einvoice_by", provider.label() + " · " + Money.ofMinor(inv.total(), Money.currency(inv.currency()))));
        } catch (PluginException e) {
            boolean refused = "refused".equals(e.reason());
            SystemFields.write(docs, "CustomerOrder", order.name(), Map.of("einvoice_status", refused ? REFUSED : "Pending",
                    "einvoice_by", refused ? release(provider) + e.getMessage() : provider.label() + " failed: " + e.reason()));
        }
    }

    /** What a refusal is recorded under: the release, on whichever pod. */
    private static String release(Releases.Bound<?> provider) { return provider.app() + "@" + provider.version() + ": "; }
}
