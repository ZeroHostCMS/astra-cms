package io.astra.kernel.rules;

import io.astra.spi.pricing.PriceLine;
import io.astra.spi.pricing.QuoteRequest;
import io.quarkus.bootstrap.logging.InitialConfigurator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Many requests quoting a rule set nobody compiled yet, all at once, from virtual threads: what the first orders after a
 * rolling update do. Every quote must answer (one shared compile, no deadline miss), and none may hang.
 */
class RuleEngineConcurrencyTest {

    private static final String DRL = """
            package astra.test
            import io.astra.spi.pricing.QuoteRequest
            global io.astra.spi.pricing.QuoteLines lines
            rule "base"
            when
                QuoteRequest(zone == "Remote", $kg : weightKg)
            then
                lines.add("base", "Cước nền vùng xa", 45000 + 7000 * (long) Math.ceil(Math.max(0, $kg - 1) / 0.5));
            end
            rule "cod"
            when
                QuoteRequest(codAmount > 0, $cod : codAmount)
            then
                lines.add("cod_fee", "COD", Math.max(5000, (long) Math.ceil($cod * 0.01)));
            end
            """;

    @BeforeAll
    static void startLogging() {
        InitialConfigurator.DELAYED_HANDLER.setHandlers(new java.util.logging.Handler[] {new java.util.logging.ConsoleHandler()});
    }

    @Test
    void manyFirstQuotesAtOnceAllAnswer() throws Exception {
        RuleEngine engine = new RuleEngine();
        byte[] drl = DRL.getBytes(StandardCharsets.UTF_8);
        QuoteRequest q = new QuoteRequest("Remote", "Standard", 2, 0, 0, 0, 1_000_000, java.util.Currency.getInstance("VND"), null, null, java.time.LocalDate.of(2026, 1, 15));
        List<Future<Long>> quotes = new ArrayList<>();
        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 200; i++) {
                quotes.add(callers.submit(() -> engine.quote(drl, q).lines().stream().mapToLong(PriceLine::amount).sum()));
            }
            for (Future<Long> f : quotes) assertEquals(45_000 + 2 * 7_000 + 10_000, f.get(60, TimeUnit.SECONDS));
        }
    }
}
