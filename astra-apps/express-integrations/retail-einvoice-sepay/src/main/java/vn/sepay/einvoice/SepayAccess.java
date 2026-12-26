package vn.sepay.einvoice;

import io.astra.spi.i18n.LocalizedException;
import io.astra.spi.i18n.RetryLaterException;
import io.astra.spi.integration.CapabilityDeniedException;
import io.astra.spi.integration.PartnerHttp;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * One shop's account at SePay: its token, and what is read rarely and needed for every invoice. Everything here but
 * {@link #send} only asks, so its failures say that nothing was sent; what is set up wrongly at SePay is one of them, because
 * the invoices go on by themselves once it is put right.
 */
final class SepayAccess {

    /** @param account and {@code series} are blank unless the shop has several and chose one */
    record Login(String url, String id, String secret, String account, String series) {
        /** Neither the ID nor the secret, wherever this is printed. */
        @Override public String toString() { return url; }

        /** Tells one access from another without giving the ID away. */
        String fingerprint() {
            try {
                byte[] hash = MessageDigest.getInstance("SHA-256").digest((url + "\n" + id).getBytes(StandardCharsets.UTF_8));
                return HexFormat.of().formatHex(hash, 0, 6);
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);   // every Java has it
            }
        }
    }

    record Answer(int status, Object body) {
        boolean ok() { return status >= 200 && status < 300; }
        String code() { return Json.text(body, "error", "code"); }
        String message() {
            String said = Json.text(body, "error", "message");
            return said == null ? "HTTP " + status : said;
        }
    }

    /** @param stores the ID of each store by its code; an ID is null when the store is switched off */
    record Account(String id, List<Map<String, String>> templates, Map<String, String> stores, String chosenSeries, Instant until) {

        /** The symbol of this year for a form. Symbols are renewed every year, so nothing keeps one. */
        String series(String form, String year) {
            Pattern thisYear = Pattern.compile("[0-9]?[CK]" + year + ".*");
            List<String> usable = templates.stream().filter(t -> form.equals(t.get("form"))).map(t -> t.get("series"))
                    .filter(s -> thisYear.matcher(s).matches()).filter(s -> chosenSeries.isEmpty() || s.equals(chosenSeries)).distinct().toList();
            if (usable.isEmpty()) throw SepayEInvoice.later("no-series", "form", form, "year", "20" + year);
            if (usable.size() > 1) throw SepayEInvoice.later("several-series", "form", form, "series", String.join(", ", usable));
            return usable.getFirst();
        }

        /** Null when the shop has registered no stores at SePay. One that is missing among others is a mistake. */
        String store(String code) {
            if (stores.isEmpty()) return null;
            String id = stores.get(code);
            if (id == null) throw SepayEInvoice.later("store-unknown", "store", code);
            return id;
        }
    }

    /** How long it may go unnoticed that a symbol, a store or the state of the account has changed at SePay. */
    private static final Duration KEEP = Duration.ofMinutes(10);
    private static final Duration EARLY = Duration.ofMinutes(5);
    /** After nobody answered, the other receipts do not try it for so long. */
    private static final Duration SILENCE = Duration.ofSeconds(20);
    /** Above this many invoices left, others who use up the same quota at the same time cannot surprise us. */
    private static final long PLENTY = 100;

    private final Login login;
    private final PartnerHttp http;
    private final Clock clock;
    private String token;
    private Instant tokenUntil = Instant.MIN;
    private volatile Account account;
    private volatile Block block;
    private volatile Instant silentUntil = Instant.MIN;
    private long quota;
    private Instant quotaUntil = Instant.MIN;

    private record Block(RetryLaterException why, Instant until) { }

    SepayAccess(Login login, PartnerHttp http, Clock clock) {
        this.login = login;
        this.http = http;
        this.clock = clock;
    }

    /** The invoice with this reference, or null when SePay has none on record. */
    Object invoice(String reference) { return found("/v1/invoices/" + escaped(reference)); }

    /** How far a request is, or null when SePay does not know it. */
    Object request(String tracking) { return found("/v1/invoices/create/check/" + escaped(tracking)); }

    private Object found(String path) {
        Answer answer = ask(path);
        if (answer.status() == 404) return null;
        return data(answer);
    }

    private Object data(Answer answer) {
        Object data = Json.at(answer.body(), "data");
        if (!answer.ok() || data == null) throw SepayEInvoice.later("not-answered", "status", answer.status(), "cause", answer.code() == null ? "-" : answer.code());
        return data;
    }

    Account account() {
        Account known = account;
        if (known != null && clock.instant().isBefore(known.until())) return known;
        String id = login.account();
        if (id.isEmpty()) {
            List<String> active = Json.list(data(ask("/v1/provider-accounts?page=1&per_page=100")), "items").stream()
                    .filter(a -> Boolean.TRUE.equals(Json.at(a, "active"))).map(a -> Json.text(a, "id")).toList();
            if (active.isEmpty()) throw SepayEInvoice.later("no-account");
            if (active.size() > 1) throw SepayEInvoice.later("several-accounts", "accounts", String.join(", ", active));
            id = active.getFirst();
        }
        List<Map<String, String>> templates = new ArrayList<>();
        for (Object t : Json.list(data(ask("/v1/provider-accounts/" + escaped(id))), "templates")) {
            String form = Json.text(t, "template_code");
            String series = Json.text(t, "invoice_series");
            if (form != null && series != null) templates.add(Map.of("form", form, "series", series));
        }
        Map<String, String> stores = new HashMap<>();
        if (data(ask("/v1/business-locations")) instanceof List<?> all) {
            for (Object s : all) stores.put(Json.text(s, "code"), Boolean.FALSE.equals(Json.at(s, "is_active")) ? null : Json.text(s, "xid"));
        }
        return account = new Account(id, templates, stores, login.series(), clock.instant().plus(KEEP));
    }

    /** What was read about the account may be out of date. */
    void forget() { account = null; }

    /** SePay issues nothing for this account for now. One invoice after the other would only be told the same. */
    RetryLaterException block(RetryLaterException why) {
        block = new Block(why, clock.instant().plus(KEEP));
        return why;
    }

    void requireUnblocked() {
        Block b = block;
        if (b != null && clock.instant().isBefore(b.until())) throw new RetryLaterException(b.why().localized(), 30);
    }

    /** Whether SePay would let a request fail for want of quota. False when it does not say how much there is. */
    synchronized boolean quotaUsedUp() {
        if (quota > PLENTY && clock.instant().isBefore(quotaUntil)) {
            quota--;
            return false;
        }
        return quotaIsUsedUpNow();
    }

    synchronized boolean quotaIsUsedUpNow() {
        String left = Json.text(ask("/v1/usage").body(), "data", "quota_remaining");
        boolean known = left != null && left.matches("-?[0-9]{1,18}");
        quota = known ? Long.parseLong(left) : 0;
        quotaUntil = clock.instant().plus(KEEP);
        return known && quota <= 0;
    }

    private void requireAnswers() {
        if (clock.instant().isBefore(silentUntil)) throw SepayEInvoice.later("unreachable");
    }

    private RetryLaterException silent() {
        silentUntil = clock.instant().plus(SILENCE);
        return SepayEInvoice.later("unreachable");
    }

    private Answer ask(String path) {
        requireAnswers();
        try {
            return authorised(headers -> http.get(login.url() + path, headers));
        } catch (LocalizedException | CapabilityDeniedException e) {
            throw e;
        } catch (RuntimeException e) {
            throw silent();
        }
    }

    /** Once this has left, only an answer tells whether SePay has it. */
    Answer send(String path, String json) {
        bearer();   // so that a failure here is not taken for one of the request
        return authorised(headers -> http.postJson(login.url() + path, json, headers));
    }

    private interface Call { PartnerHttp.Response with(Map<String, String> headers); }

    /** A 401 says that the request was not even looked at, so it is safe to repeat with a new token. */
    private Answer authorised(Call call) {
        String used = bearer();
        PartnerHttp.Response response = call.with(Map.of("Authorization", "Bearer " + used));
        if (response.status() == 401) {
            expire(used);
            response = call.with(Map.of("Authorization", "Bearer " + bearer()));
            if (response.status() == 401) throw SepayEInvoice.later("login-refused");
        }
        return new Answer(response.status(), body(response));
    }

    private synchronized void expire(String used) { if (used.equals(token)) token = null; }

    private synchronized String bearer() {
        if (token != null && clock.instant().isBefore(tokenUntil)) return token;
        requireAnswers();   // whoever waited here for the one before does not wait again
        PartnerHttp.Response response;
        try {
            response = http.postJson(login.url() + "/v1/token", "", Map.of("Authorization",
                    "Basic " + Base64.getEncoder().encodeToString((login.id() + ":" + login.secret()).getBytes(StandardCharsets.UTF_8))));
        } catch (CapabilityDeniedException | RetryLaterException e) {
            throw e;
        } catch (RuntimeException e) {
            throw silent();
        }
        if (response.status() == 400 || response.status() == 401) throw SepayEInvoice.later("login-refused");
        Object body = body(response);
        String given = Json.text(body, "data", "access_token");
        if (!response.ok() || given == null) throw SepayEInvoice.later("not-answered", "status", response.status(), "cause", "token");
        String seconds = Json.text(body, "data", "expires_in");
        Duration valid = Duration.ofSeconds(seconds == null || !seconds.matches("[0-9]{1,9}") ? 3600 : Long.parseLong(seconds));
        tokenUntil = clock.instant().plus(valid).minus(valid.compareTo(EARLY.multipliedBy(2)) > 0 ? EARLY : Duration.ZERO);
        return token = given;
    }

    /** Null when it is no JSON, such as the error page of a gateway. */
    private static Object body(PartnerHttp.Response response) {
        try {
            return Json.read(response.body());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String escaped(String part) { return URLEncoder.encode(part, StandardCharsets.UTF_8); }
}
