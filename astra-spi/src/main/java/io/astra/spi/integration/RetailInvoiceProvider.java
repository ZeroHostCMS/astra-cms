package io.astra.spi.integration;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * Tier 1 extension point (slot {@code einvoice.retail}): turns the receipts of a shop into electronic invoices with one
 * country's service. Each country is its own plugin. It says nothing about whether an invoice satisfies the law there.
 *
 * <p><b>One receipt, one invoice.</b> The platform cannot know how a call ended that timed out or whose pod died, so it
 * asks again, perhaps from another pod and with a newer version of the plugin. {@link #issue} and {@link #correct} must
 * therefore answer a repeat, recognised by {@link Receipt#id}, with the invoice that the first call made. A plugin whose
 * service does not promise that looks the receipt up at the service before it issues; remembering it in memory is not
 * enough. Before a release may serve, the slot tries this with {@link Receipt#trial} receipts and refuses a plugin that
 * answers a repeat with another invoice.
 *
 * <p><b>Answering later.</b> A service that only accepts a receipt and issues in the background is answered for with
 * {@link Invoice#processing}, never by waiting for it. The platform keeps {@link Invoice#tracking} and calls
 * {@link #resume} with it after a pause, as often as needed. A plugin whose service answers at once ignores all this.
 *
 * <p><b>Not knowing.</b> When the service itself cannot tell whether an invoice exists, or says something the plugin does not
 * know, the answer is {@link Invoice#unclear}. A person then has to look, and the platform sends nothing until they have.
 * Only what is known to have made no invoice may be refused: a plugin lists those cases, and takes every other one as unclear.
 *
 * <p><b>Refusing.</b> An {@link io.astra.spi.i18n.InvalidArgumentException} says that no invoice exists for the receipt
 * and that asking again is useless until something is corrected; its message is shown to the store manager, so it should
 * not repeat personal data of the buyer. The corrected receipt comes with the same id. When an earlier call may have made an
 * invoice, the platform takes the refusal to speak of this call only and leaves the receipt to a person. A
 * {@link io.astra.spi.i18n.RetryLaterException} says that this call sent nothing that could make an invoice, and that
 * asking again soon may succeed. Every other exception, and a call that ran out of time, means that nobody knows, and the
 * platform asks again later.
 *
 * <p>All amounts are whole numbers in the currency's smallest unit (a dong, a cent), above zero for sales and returns
 * alike, include VAT, and are those of the receipt. They are to be passed on and not calculated again.
 */
public interface RetailInvoiceProvider {

    /** ISO 3166-1 alpha-2 country code, for example {@code VN}. */
    String country();

    /**
     * Where the calls for the running tenant go at this moment. The platform asks before it calls, writes the answer down with
     * each invoice, and passes its ID on in {@link Receipt#destination}. An invoice that was asked for at one destination is
     * never asked for at another one, where not finding it would prove nothing. Nothing is sent for this.
     *
     * <p>A plugin with only one real service and no accounts needs none of this. One that can also reach a test environment
     * must say so here, or invoices that count for nothing would look like real ones.
     *
     * @throws io.astra.spi.i18n.RetryLaterException when nobody has decided that yet, for example because no environment was
     *         chosen: every invoice waits, with this as its reason. A plugin must not choose one by itself
     */
    default Destination destination() { return new Destination("", false); }

    /**
     * @param id   names the environment and the account there; it changes whenever either does. No secret: people who manage
     *             the shop can read it
     * @param test whether invoices made there count for nothing. The platform marks them, and goes on listing their receipts
     *             as having none
     */
    record Destination(String id, boolean test) { }

    /** The invoice for a sale. */
    Invoice issue(Receipt sale);

    /**
     * What a return does to the invoice of the sale, for example an adjustment of it. A mistake in an invoice is something
     * else and has no operation here. Called only after the original's invoice, and those of all earlier
     * returns of the same sale, were {@link Status#ISSUED}, and all of them for real or all as a {@link Destination#test}.
     *
     * @param givenBack the lines and amounts that this return gives back, not what is left of the sale; above zero, also where
     *                  the country writes them below
     */
    Invoice correct(Receipt givenBack, Original original);

    /**
     * Asks again for a receipt after an earlier call that did not end with an invoice or a refusal. Does the same as the
     * first call unless the plugin knows better, for example because its service has to be asked how far it is. After
     * {@link Invoice#unclear} it must only look, and send nothing, also in every later version of the plugin.
     *
     * @param original null for a sale
     */
    default Invoice resume(Receipt receipt, Original original, Earlier earlier) {
        return original == null ? issue(receipt) : correct(receipt, original);
    }

    /**
     * What is known of the earlier calls for a receipt.
     *
     * @param tracking   as the plugin gave it with its last {@link Status#PROCESSING} or {@link Status#UNCLEAR}; null when it gave none
     * @param unanswered when the last call was made that nobody got the answer of: it may have reached the service, and the
     *                   service may still be working on it. Null when the last call was answered
     */
    record Earlier(String tracking, OffsetDateTime unanswered) { }

    /** How the seller pays VAT. With {@code DIRECT} it is a tax on revenue, and no line has a rate or an amount of it. */
    enum TaxMethod { DEDUCTION, DIRECT }

    /**
     * A sale or a return.
     *
     * @param id       UUID that names the receipt for good; the key that makes a repeat recognisable
     * @param number   as printed for the customer; two receipts may have the same one when one of them arrived late
     * @param time     of the sale or return
     * @param invoiceDate that the invoice is to carry because the accountant has decided so; null for the day of {@code time}
     * @param register the till
     * @param buyer    null when the customer did not ask for an invoice in their name
     * @param currency ISO 4217 code of all amounts
     * @param discount already taken off the lines
     * @param tax      VAT contained in {@code total}
     * @param trial    whether this only tries the plugin out: nothing that counts as an invoice may come of it, for example
     *                 because it goes to the service's test environment. It has to be issued there within half a minute
     * @param destination the ID that {@link #destination} answered just before, and null for a trial. When it would answer
     *                 something else by now, the call has to end with a {@link io.astra.spi.i18n.RetryLaterException}
     */
    record Receipt(String id, String number, OffsetDateTime time, LocalDate invoiceDate, Seller seller, Store store, String register, Buyer buyer, String currency,
                   TaxMethod taxMethod, List<Line> lines, long discount, long total, long tax, List<Payment> payments, boolean trial, String destination) {
        public Receipt {
            lines = List.copyOf(lines);
            payments = List.copyOf(payments);
        }
    }

    record Seller(String name, String taxCode, String address) { }

    record Store(String code, String name, String address) { }

    /** What the customer said about themselves; each value may be null. */
    record Buyer(String name, String taxCode, String address, String email) { }

    /**
     * @param quantity  may have decimals, such as 0.35 of a kilogram
     * @param unit      name of the unit; may be null
     * @param unitPrice of one unit with its options, before the discount
     * @param net       what was paid for the line: price times quantity, less the discount, VAT included
     * @param taxRate   in per cent; null when the line is exempt, and always with {@link TaxMethod#DIRECT}. Zero is a rate
     * @param tax       VAT contained in {@code net}
     */
    record Line(String item, String description, BigDecimal quantity, String unit, long unitPrice, long discount, long net, BigDecimal taxRate, long tax) { }

    /** @param method {@code Cash} or {@code VietQR} */
    record Payment(String method, long amount) { }

    /**
     * The sale that a return belongs to.
     *
     * @param receipt    {@link Receipt#id} of the sale
     * @param number     {@link Receipt#number} of the sale
     * @param invoice    as the provider answered it
     * @param correction 1 for the first return of the sale, 2 for the next
     */
    record Original(String receipt, String number, Invoice invoice, int correction) { }

    enum Status {
        ISSUED,
        /**
         * The service has the receipt and is not done with it. The platform asks again later. People can decide nothing about it
         * until then, so a plugin should end this as {@link #UNCLEAR} when the service has taken longer than it ever should.
         */
        PROCESSING,
        /** An invoice may exist, and only a person can find out. The platform still asks now and then whether it has turned up. */
        UNCLEAR
    }

    /**
     * @param series        the series that {@code number} counts in, with the form in front where a correction has to name it;
     *                      null where there is none
     * @param number        required once it is issued
     * @param authorityCode given by the tax authority; null where there is none
     * @param lookupCode    code or link with which the customer finds the invoice; may be null
     * @param issuedAt      required once it is issued
     * @param tracking      while it is processed or unclear: whatever the plugin needs to follow it up, kept by the platform and handed
     *                      to {@link #resume}. No secret: people who manage the shop can read it
     * @param remark        while it is processed: what is waited for, if there is something to say. When it is unclear: what a
     *                      person has to find out, and null when that has been said before. Once it is issued:
     *                      what the accountant has to look at, for example that it differs from the receipt, and null when
     *                      there is nothing; the platform marks an invoice that was issued with a remark
     */
    record Invoice(Status status, String series, String number, String authorityCode, String lookupCode, OffsetDateTime issuedAt, String tracking, Remark remark) {

        /** One that needs no follow-up. */
        public Invoice(Status status, String series, String number, String authorityCode, String lookupCode, OffsetDateTime issuedAt) {
            this(status, series, number, authorityCode, lookupCode, issuedAt, null, null);
        }

        public static Invoice processing(String tracking, Remark remark) { return new Invoice(Status.PROCESSING, null, null, null, null, null, tracking, remark); }

        /** Nobody can tell whether there is one. */
        public static Invoice unclear(String tracking, Remark remark) { return new Invoice(Status.UNCLEAR, null, null, null, null, null, tracking, remark); }
    }

    /**
     * @param code of the plugin's message, by which people list the invoices that have the same thing to them
     * @param text in the language of the call; it should not repeat personal data of the buyer
     */
    record Remark(String code, String text) { }
}
