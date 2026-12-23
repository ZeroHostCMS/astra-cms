package io.astra.kernel.rules;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.i18n.Message;
import io.astra.spi.pricing.PricingEngine;
import io.astra.spi.pricing.QuoteLines;
import io.astra.spi.pricing.QuoteRequest;
import io.astra.spi.pricing.RuleQuote;
import io.astra.spi.release.Releases;
import io.astra.spi.script.ScriptException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.drools.kiesession.rulebase.InternalKnowledgeBase;
import org.drools.kiesession.rulebase.KnowledgeBaseFactory;
import org.jboss.logging.Logger;
import org.kie.api.KieBase;
import org.kie.api.event.rule.BeforeMatchFiredEvent;
import org.kie.api.event.rule.DefaultAgendaEventListener;
import org.kie.api.io.ResourceType;
import org.kie.api.runtime.KieSession;
import org.kie.internal.builder.KnowledgeBuilder;
import org.kie.internal.builder.KnowledgeBuilderError;
import org.kie.internal.builder.KnowledgeBuilderFactory;
import org.kie.internal.io.ResourceFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.time.LocalDate;
import java.util.Currency;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Drools (Apache KIE 10.1.0) as the Tier 0 price rule engine. A rule set is DRL text: checked by
 * {@link RuleValidator}, compiled once per SHA-256 into a {@link KieBase} (a small LRU keeps the recent ones; a
 * replaced base is dropped and collected), and run per quote in a fresh session on a virtual thread with a deadline
 * and a cap on fired rules. A rule set that fails at run time does not price the order: the caller keeps the
 * previous layer's answer and the release's health counts the failure.
 */
@ApplicationScoped
public class RuleEngine implements PricingEngine {

    private static final Logger LOG = Logger.getLogger(RuleEngine.class);
    /**
     * Wall-clock budget of one quote. Not the safety boundary (the validator admits no loops and {@link #MAX_FIRED}
     * caps the rules fired), so it is sized for the worst stop-the-world GC pause of a busy pod: measured up to 40 ms
     * on a 2 GB heap under full load (docs/benchmark.md), where a 50 ms budget dropped orders to the fallback tariff.
     */
    static final long DEFAULT_DEADLINE_MS = 200;

    @ConfigProperty(name = "astra.rules.deadline-ms", defaultValue = "200")
    long deadlineMs = DEFAULT_DEADLINE_MS;
    /** First fire of a new KieBase builds its network memories; done once at compile time, off the deadline. */
    static final long WARMUP_DEADLINE_MS = 5_000;
    private static final QuoteRequest WARMUP = new QuoteRequest("Remote", "Express", 2.5, 40, 30, 30, 500_000,
            Currency.getInstance("VND"), null, null, LocalDate.of(2026, 1, 15));
    static final int MAX_FIRED = 500;
    private static final int CACHE = 16;
    /** Drafts (backtests, saves) get their own small cache, so they can never push a live rule set out of {@link #bases}. */
    private static final int DRAFT_CACHE = 4;

    static {
        // ECJ ships with drools-engine-classic; the server image is a JRE without javax.tools, so use ECJ everywhere.
        if (System.getProperty("drools.dialect.java.compiler") == null) System.setProperty("drools.dialect.java.compiler", "ECLIPSE");
    }

    @Inject Instance<Releases> releases;

    /**
     * Platform threads, not virtual ones. Drools and MVEL load and initialise classes lazily (a constraint is compiled on
     * its first evaluation); class loading runs through native frames that pin a virtual thread to its carrier. With
     * many quotes at once right after a pod starts, every carrier ended up pinned waiting for a class-loading lock held
     * by a virtual thread that had no carrier left to run on: the JVM hung and held its database connections
     * (docs/benchmark.md). Threads idle for a minute are retired.
     */
    private final ExecutorService threads = Executors.newCachedThreadPool(Thread.ofPlatform().name("rules-", 0).daemon().factory());
    /** One compile per SHA-256 at a time: concurrent quotes of a rule set not yet compiled wait for the same build. */
    private final Map<String, java.util.concurrent.CompletableFuture<Compiled>> building = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Compiled> bases = lru(CACHE);
    private final Map<String, Compiled> drafts = lru(DRAFT_CACHE);

    private static Map<String, Compiled> lru(int max) {
        return new LinkedHashMap<>(max, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Compiled> eldest) { return size() > max; }
        };
    }

    private record Compiled(KieBase base, int rules) { }

    @Override
    public Optional<RuleQuote> quote(QuoteRequest request) {
        if (!releases.isResolvable()) return Optional.empty();
        Optional<Releases.Artifact> ruleset = releases.get().artifact(SLOT, request.getCustomer());
        if (ruleset.isEmpty()) return Optional.empty();
        Releases.Artifact a = ruleset.get();
        long started = System.nanoTime();
        try {
            RuleQuote q = run(compiled(a.bytes(), bases), request, a.app() + "@" + a.version(), deadlineMs);
            releases.get().record(a, true, System.nanoTime() - started);
            return Optional.of(q);
        } catch (RuntimeException e) {
            releases.get().record(a, false, System.nanoTime() - started);
            throw e;
        }
    }

    @Override
    public RuleQuote quote(byte[] drl, QuoteRequest request) {
        return run(compiled(drl, draftCache(drl)), request, "draft", deadlineMs);
    }

    @Override
    public int validate(byte[] drl) {
        return compiled(drl, draftCache(drl)).rules();
    }

    /** A draft that is already live is served from the live cache; any other draft only ever enters the draft cache. */
    private Map<String, Compiled> draftCache(byte[] drl) {
        synchronized (bases) {
            return bases.containsKey(sha256(drl)) ? bases : drafts;
        }
    }

    private Compiled compiled(byte[] drl, Map<String, Compiled> cache) {
        String sha = sha256(drl);
        synchronized (cache) {
            Compiled c = cache.get(sha);
            if (c != null) return c;
        }
        if (cache == bases) {
            // A release just approved was compiled (and warmed up) when its draft was saved: move it, do not rebuild.
            Compiled draft;
            synchronized (drafts) {
                draft = drafts.remove(sha);
            }
            if (draft != null) {
                synchronized (bases) {
                    bases.put(sha, draft);
                }
                return draft;
            }
        }
        java.util.concurrent.CompletableFuture<Compiled> mine = new java.util.concurrent.CompletableFuture<>();
        java.util.concurrent.CompletableFuture<Compiled> other = building.putIfAbsent(sha, mine);
        if (other != null) return await(other);
        try {
            // Compile on a platform thread too: the knowledge builder loads the Java compiler and MVEL on first use.
            Compiled c = await(java.util.concurrent.CompletableFuture.supplyAsync(() -> build(drl, sha), threads));
            synchronized (cache) {
                cache.put(sha, c);
            }
            mine.complete(c);
            return c;
        } catch (RuntimeException e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            building.remove(sha, mine);
        }
    }

    private static Compiled await(java.util.concurrent.CompletableFuture<Compiled> build) {
        try {
            return build.get(WARMUP_DEADLINE_MS * 6, TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException re) throw re;
            throw new ScriptException("trap", Message.of("rules.compile-failed", "cause", e.getCause()), e.getCause());
        } catch (TimeoutException e) {
            throw new ScriptException("timeout", Message.of("rules.compile-timeout", "millis", WARMUP_DEADLINE_MS * 6), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ScriptException("timeout", Message.of("script.interrupted"), e);
        }
    }

    private Compiled build(byte[] drl, String sha) {
        String text = new String(drl, StandardCharsets.UTF_8);
        int rules = RuleValidator.check(text);
        KnowledgeBuilder builder = KnowledgeBuilderFactory.newKnowledgeBuilder();
        builder.add(ResourceFactory.newByteArrayResource(drl), ResourceType.DRL);
        if (builder.hasErrors()) {
            List<Message> errors = new ArrayList<>();
            for (KnowledgeBuilderError e : builder.getErrors()) {
                if (e.getMessage().contains("Parser returned a null Package")) continue;   // follows every syntax error
                String detail = e.getMessage().strip().lines().findFirst().orElse("");   // the compiler speaks English only
                errors.add(e.getLines().length > 0 ? Message.of("rules.compile-error-at", "line", e.getLines()[0], "detail", detail)
                        : Message.of("rules.compile-error", "detail", detail));
            }
            throw DocValidationException.of(errors);
        }
        InternalKnowledgeBase base = KnowledgeBaseFactory.newKnowledgeBase();
        base.addPackages(builder.getKnowledgePackages());
        Compiled c = new Compiled(base, rules);
        run(c, WARMUP, "warm-up", WARMUP_DEADLINE_MS);
        LOG.infof("rule set %s compiled: %d rules", sha.substring(0, 12), rules);
        return c;
    }

    /** A rule set that touches every kind of constraint the allowlist admits, compiled once at boot. */
    private static final String BOOT_DRL = """
            package astra.boot
            import io.astra.spi.pricing.QuoteRequest
            global io.astra.spi.pricing.QuoteLines lines
            rule "boot"
            when
                QuoteRequest(zone in ("Remote", "Domestic"), express == true, $kg : weightKg, codAmount > 0)
            then
                lines.add("base", "boot", 1000 + (long) Math.ceil(Math.max(0, $kg - 1) / 0.5));
            end
            """;

    /**
     * Loads Drools, MVEL and the Java compiler before the pod takes traffic (readiness waits for startup), so the
     * first orders after a rolling update do not all pay for, and contend on, lazy class initialisation.
     */
    void warmUp(@jakarta.enterprise.event.Observes io.quarkus.runtime.StartupEvent event) {
        long started = System.nanoTime();
        try {
            quote(BOOT_DRL.getBytes(StandardCharsets.UTF_8), WARMUP);
            LOG.infof("rule engine warmed up in %d ms", (System.nanoTime() - started) / 1_000_000);
        } catch (RuntimeException e) {
            LOG.warnf("rule engine warm-up failed (rule sets compile on first use instead): %s", e.toString());
        }
    }

    private RuleQuote run(Compiled c, QuoteRequest request, String ruleset, long deadlineMs) {
        QuoteLines lines = new QuoteLines(request.getCurrency());
        int[] fired = {0};
        Future<?> call = threads.submit(() -> {
            KieSession session = c.base().newKieSession();
            try {
                session.setGlobal("lines", lines);
                session.addEventListener(new DefaultAgendaEventListener() {
                    @Override
                    public void beforeMatchFired(BeforeMatchFiredEvent event) {
                        lines.currentRule(event.getMatch().getRule().getName());
                    }
                });
                session.insert(request);
                fired[0] = session.fireAllRules(MAX_FIRED);
            } finally {
                session.dispose();
            }
        });
        try {
            call.get(deadlineMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            call.cancel(true);
            throw new ScriptException("timeout", Message.of("rules.timeout", "ruleset", ruleset, "millis", deadlineMs), e);
        } catch (ExecutionException e) {
            throw new ScriptException("trap", Message.of("rules.failed", "ruleset", ruleset, "cause", e.getCause().getMessage()), e.getCause());
        } catch (InterruptedException e) {
            call.cancel(true);
            Thread.currentThread().interrupt();
            throw new ScriptException("timeout", Message.of("script.interrupted"), e);
        }
        if (fired[0] >= MAX_FIRED) throw new ScriptException("trap", Message.of("rules.too-many-fired", "ruleset", ruleset, "max", MAX_FIRED), null);
        return new RuleQuote(lines.lines(), lines.getFloor(), ruleset, fired[0]);
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
