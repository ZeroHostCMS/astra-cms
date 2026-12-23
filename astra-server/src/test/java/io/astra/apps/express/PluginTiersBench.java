package io.astra.apps.express;

import io.astra.kernel.rules.RuleEngine;
import io.astra.kernel.rules.RuleValidator;
import io.astra.pluginhost.WasmSandbox;
import io.astra.pluginhost.jvm.IsolatedJvmHost;
import io.astra.pluginhost.jvm.LoadedPlugin;
import io.astra.pluginhost.jvm.TestPlugins;
import io.astra.spi.app.PluginException;
import io.astra.spi.integration.CarrierAdapter;
import io.astra.spi.integration.CarrierAdapter.Booking;
import io.astra.spi.integration.CarrierAdapter.Shipment;
import io.astra.spi.pricing.PriceLine;
import io.astra.spi.pricing.QuoteRequest;
import io.astra.spi.script.ScriptException;
import io.quarkus.bootstrap.logging.InitialConfigurator;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * In-process benchmark of the plugin tiers and the layered pricing they serve. Not part of the regular build (no
 * {@code *Test} suffix); run it with {@code scripts/bench/plugin-tiers/run-jvm.sh}, which saves the output next to the
 * machine description. Every number comes from the same code the server runs: the real Drools engine with the
 * shipped {@code standard-tariff.drl}, the real Chicory sandbox with the shipped Wasm modules, the real Tier 1 host with
 * a compiled plugin jar. Results are printed as Markdown tables so they can be pasted into docs/benchmark.md as is.
 */
class PluginTiersBench {

    private static final int WARMUP = Integer.getInteger("bench.warmup", 20_000);
    private static final int CALLS = Integer.getInteger("bench.calls", 50_000);
    private static final long THROUGHPUT_MS = Long.getLong("bench.throughputMs", 5_000);
    private static final int THREADS = Runtime.getRuntime().availableProcessors();
    private static final Path WASM = Path.of("../astra-apps/express/wasm/modules");

    /** A spread of real orders: every zone, both services, light to heavy, with and without COD. */
    private static final List<QuoteRequest> ORDERS = orders();

    private static List<QuoteRequest> orders() {
        List<QuoteRequest> out = new ArrayList<>();
        String[] zones = {"Same city", "Domestic", "Remote", "Domestic"};
        String[] services = {"Standard", "Standard", "Express"};
        double[] kgs = {0.5, 1.2, 2.5, 4.75, 12};
        long[] cods = {0, 0, 350_000, 1_250_000};
        int i = 0;
        for (String z : zones) for (String s : services) for (double kg : kgs) for (long cod : cods) {
            out.add(new QuoteRequest(z, s, kg, 30, 20, 15, cod, java.util.Currency.getInstance("VND"), "ABC", "Retail", java.time.LocalDate.of(2026, 11, ++i % 28 + 1)));
        }
        return List.copyOf(out);
    }

    private static final Shipment PARCEL = new Shipment("WB-1", "ORD-1", "C001", "Domestic", "Standard", 1.5, 0);

    @Test
    void run() throws Exception {
        InitialConfigurator.DELAYED_HANDLER.setHandlers(new java.util.logging.Handler[] {new java.util.logging.ConsoleHandler()});
        java.util.logging.Logger.getLogger("").setLevel(java.util.logging.Level.WARNING);
        System.out.println();
        System.out.printf(Locale.ROOT, "# Plugin tiers benchmark%n%njava %s · %d cpus · max heap %d MB · warm-up %,d · measured %,d calls · %d ms per throughput run%n",
                Runtime.version(), THREADS, Runtime.getRuntime().maxMemory() >> 20, WARMUP, CALLS, THROUGHPUT_MS);
        pricingLayers();
        tierDispatch();
        tier1UnderConcurrency();
        hotSwapAndLeaks();
        compileAndColdStart();
        safetyBounds();
    }

    // ---------------------------------------------------------------- 1. layered pricing, layer by layer

    private void pricingLayers() throws Exception {
        RuleEngine engine = new RuleEngine();
        byte[] drl = resource("standard-tariff.drl");
        WasmSandbox wasm = sandbox();
        byte[] tet = Files.readAllBytes(WASM.resolve("tet-promo.wasm"));
        byte[] shopAbc = Files.readAllBytes(WASM.resolve("khaigia-shopabc-1.0.0.wasm"));
        engine.validate(drl);   // compile + warm-up once, as on save

        int[] k = {0};
        List<Row> rows = new ArrayList<>();
        rows.add(measure("Hard-coded tariff (`ShippingFeeHook.fee`, before)", () -> {
            QuoteRequest q = next(k);
            return ShippingFeeHook.fee(q.getZone(), q.getService(), q.getWeightKg(), q.getCodAmount());
        }));
        rows.add(measure("Tariff as price lines (`TariffLines`, fallback)", () -> total(TariffLines.roundUp(TariffLines.of(next(k))))));
        rows.add(measure("Rules: Drools `standard-tariff.drl`", () -> total(TariffLines.roundUp(engine.quote(drl, next(k)).lines()))));
        rows.add(measure("Rules + PricingRule (Wasm `fee` replaces base)", () -> {
            QuoteRequest q = next(k);
            List<PriceLine> lines = engine.quote(drl, q).lines();
            long fee = wasm.callLong(tet, "fee", 50, Math.round(q.getWeightKg() * 1000), 1, q.isExpress() ? 1 : 0, q.getCodAmount());
            return total(lines) - lines.getFirst().amount() + fee;
        }));
        rows.add(measure("Rules + PricingRule + customer plugin (Wasm `adjust`)", () -> {
            QuoteRequest q = next(k);
            List<PriceLine> lines = engine.quote(drl, q).lines();
            long fee = wasm.callLong(tet, "fee", 50, Math.round(q.getWeightKg() * 1000), 1, q.isExpress() ? 1 : 0, q.getCodAmount());
            lines = new ArrayList<>(lines);
            PriceLine b = lines.getFirst();
            lines.set(0, new PriceLine("base", b.label(), fee, "pricing-rule:tet", false, "replace", b.amount(), "R-1", java.util.Currency.getInstance("VND")));
            byte[] answer = wasm.callBytes(shopAbc, CustomerPricingPlugin.FUNCTION, CustomerPricingPlugin.TIMEOUT_MS,
                    CustomerPricingPlugin.encode(q, 12_000, 0.02, 0, lines));
            return total(TariffLines.roundUp(CustomerPricingPlugin.apply(answer, lines, 0, "wasm:khaigia-shopabc@1.0.0")));
        }));
        table("1. Pricing one order, layer by layer (single thread)", rows);
    }

    // ---------------------------------------------------------------- 2. dispatch cost per tier

    /** The Tier 0 equivalent of the plugin below: a class compiled into the image, called directly. */
    static final class CompiledIn implements CarrierAdapter {
        @Override public Booking book(Shipment s) { return new Booking("fastship", s.waybill(), 30_000, "STD", ""); }
    }

    private void tierDispatch() throws Exception {
        CarrierAdapter direct = new CompiledIn();
        LoadedPlugin loaded = new IsolatedJvmHost().load(TestPlugins.carrier("1.0.0", "", "1s", 1024,
                "return new Booking(\"fastship\", s.waybill(), 30000, \"STD\", \"\");"));
        CarrierAdapter isolated = loaded.as(CarrierAdapter.class, LoadedPlugin.Outcome.NONE);
        WasmSandbox wasm = sandbox();
        byte[] tet = Files.readAllBytes(WASM.resolve("tet-promo.wasm"));
        List<Row> rows = new ArrayList<>();
        rows.add(measure("Tier 0: direct call (compiled into the image)", () -> direct.book(PARCEL).fee()));
        rows.add(measure("Tier 1: isolated class loader, bulkhead, deadline", () -> isolated.book(PARCEL).fee()));
        rows.add(measure("Tier 2: Wasm sandbox (Chicory, module cached)", () -> wasm.callLong(tet, "fee", 50, 1_500, 1, 0, 0)));
        table("2. Cost of one call per tier (same trivial work in every tier)", rows);
    }

    // ---------------------------------------------------------------- 3. Tier 1 under concurrent I/O-bound load

    private void tier1UnderConcurrency() throws Exception {
        int concurrency = 200;
        String body = "Thread.sleep(2); return new Booking(\"fastship\", s.waybill(), 30000, \"STD\", \"\");";
        CarrierAdapter direct = s -> {
            try { Thread.sleep(2); } catch (InterruptedException e) { throw new IllegalStateException(e); }
            return new Booking("fastship", s.waybill(), 30_000, "STD", "");
        };
        LoadedPlugin loaded = new IsolatedJvmHost().load(TestPlugins.carrier("1.0.0", "", "1s", concurrency, body));
        CarrierAdapter isolated = loaded.as(CarrierAdapter.class, LoadedPlugin.Outcome.NONE);
        System.out.printf(Locale.ROOT, "%n## 3. Tier 1 under load: %d concurrent callers, each call waits 2 ms (a partner round trip)%n%n", concurrency);
        System.out.println("| Path | Calls/s | p50 (ms) | p99 (ms) | Errors |");
        System.out.println("| --- | ---: | ---: | ---: | ---: |");
        concurrent("Tier 0 direct (same 2 ms wait)", direct, concurrency);
        concurrent("Tier 1 plugin (bulkhead " + concurrency + " permits)", isolated, concurrency);
    }

    private void concurrent(String name, CarrierAdapter target, int concurrency) throws Exception {
        long until = System.nanoTime() + THROUGHPUT_MS * 1_000_000;
        AtomicLong errors = new AtomicLong();
        List<long[]> perThread = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<long[]>> futures = new ArrayList<>();
            for (int t = 0; t < concurrency; t++) {
                futures.add(pool.submit(() -> {
                    long[] lat = new long[200_000];
                    int n = 0;
                    while (System.nanoTime() < until && n < lat.length) {
                        long s = System.nanoTime();
                        try { target.book(PARCEL); } catch (PluginException e) { errors.incrementAndGet(); }
                        lat[n++] = System.nanoTime() - s;
                    }
                    return Arrays.copyOf(lat, n);
                }));
            }
            for (Future<long[]> f : futures) perThread.add(f.get());
        }
        long[] all = perThread.stream().flatMapToLong(Arrays::stream).sorted().toArray();
        System.out.printf(Locale.ROOT, "| %s | %,.0f | %.2f | %.2f | %d |%n", name, all.length * 1000.0 / THROUGHPUT_MS,
                all[all.length / 2] / 1e6, all[(int) (all.length * 0.99)] / 1e6, errors.get());
    }

    // ---------------------------------------------------------------- 4. hot swap, unload, leaks

    private void hotSwapAndLeaks() throws Exception {
        int versions = Integer.getInteger("bench.swaps", 300);
        List<byte[]> jars = new ArrayList<>();
        for (int i = 0; i < versions; i++) {
            jars.add(TestPlugins.carrier("1." + i + ".0", "", "300ms", 32,
                    "return new Booking(\"fastship\", \"v" + i + "\", 1000, s.service(), \"\");"));
        }
        IsolatedJvmHost host = new IsolatedJvmHost();
        // one cycle first so the JDK's own classes (proxies, MethodHandles) are not counted as plugin growth
        swap(host, TestPlugins.carrier("0.0.1", "", "300ms", 32, "return new Booking(\"x\", \"w\", 0, \"\", \"\");"));
        settle(host);
        long metaBefore = metaspaceUsed();
        long classesBefore = ManagementFactory.getClassLoadingMXBean().getLoadedClassCount();
        long[] loadNanos = new long[versions];
        long[] unloadNanos = new long[versions];
        for (int i = 0; i < versions; i++) {
            long[] t = swap(host, jars.get(i));
            loadNanos[i] = t[0];
            unloadNanos[i] = t[1];
        }
        jars.clear();
        long collectStarted = System.nanoTime();
        int leaked = settle(host);
        long collectMs = (System.nanoTime() - collectStarted) / 1_000_000;
        long metaAfter = metaspaceUsed();
        long classesAfter = ManagementFactory.getClassLoadingMXBean().getLoadedClassCount();
        Arrays.sort(loadNanos);
        Arrays.sort(unloadNanos);
        System.out.printf(Locale.ROOT, "%n## 4. Tier 1 hot swap: %d versions loaded, called, drained and unloaded one after another%n%n", versions);
        System.out.println("| Measure | Value |");
        System.out.println("| --- | ---: |");
        System.out.printf(Locale.ROOT, "| Load a new version and serve its first call, p50 / p99 | %.2f ms / %.2f ms |%n", loadNanos[versions / 2] / 1e6, loadNanos[(int) (versions * 0.99)] / 1e6);
        System.out.printf(Locale.ROOT, "| Drain and unload the old version, p50 / p99 | %.2f ms / %.2f ms |%n", unloadNanos[versions / 2] / 1e6, unloadNanos[(int) (versions * 0.99)] / 1e6);
        System.out.printf(Locale.ROOT, "| Class loaders still reachable after GC | %d of %d |%n", leaked, versions);
        System.out.printf(Locale.ROOT, "| Time for the GC to collect them all | %d ms |%n", collectMs);
        System.out.printf(Locale.ROOT, "| Metaspace before → after %d swaps | %.1f MB → %.1f MB (%+.2f MB) |%n", versions, metaBefore / 1048576.0,
                metaAfter / 1048576.0, (metaAfter - metaBefore) / 1048576.0);
        System.out.printf(Locale.ROOT, "| Loaded classes before → after | %,d → %,d (%+d) |%n", classesBefore, classesAfter, classesAfter - classesBefore);
    }

    /** Loads a jar, calls it once, then unloads it: returns {load+first call, drain+unload} in nanoseconds. */
    private static long[] swap(IsolatedJvmHost host, byte[] jar) {
        long s = System.nanoTime();
        LoadedPlugin p = host.load(jar);
        p.as(CarrierAdapter.class, LoadedPlugin.Outcome.NONE).book(PARCEL);
        long loaded = System.nanoTime() - s;
        s = System.nanoTime();
        host.unload(p, Duration.ofSeconds(1));
        return new long[] {loaded, System.nanoTime() - s};
    }

    /** GCs until every unloaded loader is collected (or 10 s pass); returns how many are still reachable. */
    private static int settle(IsolatedJvmHost host) throws InterruptedException {
        List<String> alive = host.leakCheck();
        for (int i = 0; i < 200 && !alive.isEmpty(); i++) {
            System.gc();
            Thread.sleep(50);
            alive = host.leakCheck();
        }
        System.gc();
        return alive.size();
    }

    private static long metaspaceUsed() {
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getName().equals("Metaspace")) return pool.getUsage().getUsed();
        }
        return -1;
    }

    // ---------------------------------------------------------------- 5. compile and cold start

    private void compileAndColdStart() throws Exception {
        byte[] drl = resource("standard-tariff.drl");
        String text = new String(drl, StandardCharsets.UTF_8);
        System.out.printf(Locale.ROOT, "%n## 5. Publishing a change: validate, compile, first call%n%n");
        System.out.println("| Step | Time |");
        System.out.println("| --- | ---: |");
        long s = System.nanoTime();
        int rules = 0;
        for (int i = 0; i < 1_000; i++) rules = RuleValidator.check(text);
        System.out.printf(Locale.ROOT, "| Validate a rule set (%d rules, allowlist check), average of 1,000 | %.3f ms |%n", rules, (System.nanoTime() - s) / 1e9);
        long[] compile = new long[6];
        for (int i = 0; i < compile.length; i++) {
            // a different SHA each time (a trailing comment), so every round compiles and warms up a new KieBase
            byte[] variant = (text + "\n// variant " + i + " " + System.nanoTime() + "\n").getBytes(StandardCharsets.UTF_8);
            RuleEngine fresh = new RuleEngine();
            s = System.nanoTime();
            fresh.validate(variant);
            compile[i] = System.nanoTime() - s;
        }
        System.out.printf(Locale.ROOT, "| Compile + warm up a rule set, first in this JVM | %.0f ms |%n", compile[0] / 1e6);
        long[] later = Arrays.copyOfRange(compile, 1, compile.length);
        Arrays.sort(later);
        System.out.printf(Locale.ROOT, "| Compile + warm up a rule set, next ones (median of %d) | %.0f ms |%n", later.length, later[later.length / 2] / 1e6);

        byte[] shopAbc = Files.readAllBytes(WASM.resolve("khaigia-shopabc-1.1.0.wasm"));
        WasmSandbox cold = sandbox();
        QuoteRequest q = ORDERS.get(7);
        byte[] input = CustomerPricingPlugin.encode(q, 12_000, 0.02, 0, TariffLines.of(q));
        s = System.nanoTime();
        cold.callBytes(shopAbc, CustomerPricingPlugin.FUNCTION, 200, input);
        long first = System.nanoTime() - s;
        s = System.nanoTime();
        cold.callBytes(shopAbc, CustomerPricingPlugin.FUNCTION, 200, input);
        long second = System.nanoTime() - s;
        System.out.printf(Locale.ROOT, "| Wasm customer plugin (%,d bytes): first call, parse included | %.2f ms |%n", shopAbc.length, first / 1e6);
        System.out.printf(Locale.ROOT, "| Wasm customer plugin: next call | %.3f ms |%n", second / 1e6);
        byte[] fastship = TestPlugins.carrier("9.0.0", "", "300ms", 32, "return new Booking(\"x\", \"t\", 0, \"\", \"\");");
        s = System.nanoTime();
        new IsolatedJvmHost().manifestOf(fastship);
        System.out.printf(Locale.ROOT, "| Tier 1 jar vetted on save (manifest only, no code runs), %,d bytes | %.2f ms |%n", fastship.length, (System.nanoTime() - s) / 1e6);
    }

    // ---------------------------------------------------------------- 6. what a bad plugin costs the host

    private void safetyBounds() throws Exception {
        System.out.printf(Locale.ROOT, "%n## 6. A bad plugin: how fast the host stops it%n%n");
        System.out.println("| Fault | Budget | Caller gets an answer after | Outcome |");
        System.out.println("| --- | ---: | ---: | --- |");
        WasmSandbox wasm = sandbox();
        byte[] runaway = Files.readAllBytes(WASM.resolve("runaway.wasm"));
        long[] t = new long[20];
        String reason = "";
        for (int i = 0; i < t.length; i++) {
            long s = System.nanoTime();
            try {
                wasm.callLong(runaway, "fee", 50, 1_000, 1, 0, 0);
            } catch (ScriptException e) {
                reason = e.reason();
            }
            t[i] = System.nanoTime() - s;
        }
        Arrays.sort(t);
        System.out.printf(Locale.ROOT, "| Wasm infinite loop (`runaway.wasm`) | 50 ms | %.1f ms (p50 of 20), %.1f ms max | `%s`, rule price kept |%n", t[10] / 1e6, t[19] / 1e6, reason);

        LoadedPlugin slow = new IsolatedJvmHost().load(TestPlugins.carrier("1.0.0", "", "50ms", 4, "Thread.sleep(5_000); return null;"));
        CarrierAdapter view = slow.as(CarrierAdapter.class, LoadedPlugin.Outcome.NONE);
        long s = System.nanoTime();
        try { view.book(PARCEL); } catch (PluginException e) { reason = e.reason(); }
        System.out.printf(Locale.ROOT, "| Tier 1 plugin hangs on a partner call | 50 ms | %.1f ms | `%s`, waybill stays Pending for retry |%n", (System.nanoTime() - s) / 1e6, reason);

        LoadedPlugin failing = new IsolatedJvmHost().load(TestPlugins.carrier("1.2.0-bad", "", "300ms", 4,
                "throw new IllegalStateException(\"no route\");"));
        CarrierAdapter bad = failing.as(CarrierAdapter.class, LoadedPlugin.Outcome.NONE);
        int failedBeforeOpen = 0;
        for (int i = 0; i < 50; i++) {
            try { bad.book(PARCEL); } catch (PluginException e) { if (e.reason().equals("open")) break; failedBeforeOpen++; }
        }
        s = System.nanoTime();
        try { bad.book(PARCEL); } catch (PluginException e) { reason = e.reason(); }
        System.out.printf(Locale.ROOT, "| Tier 1 plugin throws on every call | breaker 50 %% / 30 s | %.3f ms once open (after %d failures) | `%s`, calls fail fast |%n",
                (System.nanoTime() - s) / 1e6, failedBeforeOpen, reason);

        RuleEngine engine = new RuleEngine();
        String loop = "package p\nimport io.astra.spi.pricing.QuoteRequest\nglobal io.astra.spi.pricing.QuoteLines lines\n"
                + "rule \"r\" when QuoteRequest() then lines.floor('\"');long $i=0; while($i>=0){ $i=$i+1; } lines.floor('\"'); end\n";
        s = System.nanoTime();
        try {
            engine.validate(loop.getBytes(StandardCharsets.UTF_8));
            reason = "accepted";
        } catch (io.astra.spi.doc.DocValidationException e) {
            reason = "refused on save";
        }
        System.out.printf(Locale.ROOT, "| Rule set hiding a `while` loop (the reviewed RCE/DoS shape) | refused before compile | %.2f ms | %s, nothing compiled or run |%n",
                (System.nanoTime() - s) / 1e6, reason);
    }

    // ---------------------------------------------------------------- helpers

    record Row(String name, double p50, double p99, double p999, double opsSingle, double opsAll, long misses, long calls) { }

    private static Row measure(String name, LongSupplier call) throws Exception {
        long sink = 0;
        AtomicLong misses = new AtomicLong();
        LongSupplier guarded = () -> {
            try {
                return call.getAsLong();
            } catch (ScriptException e) {   // a deadline miss: in the server the layer is skipped and the order still prices
                misses.incrementAndGet();
                return 0;
            }
        };
        for (int i = 0; i < WARMUP; i++) sink += guarded.getAsLong();
        misses.set(0);
        long[] nanos = new long[CALLS];
        for (int i = 0; i < CALLS; i++) {
            long t = System.nanoTime();
            sink += guarded.getAsLong();
            nanos[i] = System.nanoTime() - t;
        }
        Arrays.sort(nanos);
        double single = 1e9 / Arrays.stream(nanos).average().orElse(1);
        long[] all = throughput(guarded);
        if (sink == 42) System.out.print("");
        return new Row(name, nanos[CALLS / 2] / 1000.0, nanos[(int) (CALLS * 0.99)] / 1000.0, nanos[(int) (CALLS * 0.999)] / 1000.0, single,
                all[0] * 1000.0 / THROUGHPUT_MS, misses.get(), CALLS + all[0]);
    }

    /** Calls per second with one platform thread per CPU, all calling at once for {@link #THROUGHPUT_MS}. */
    private static long[] throughput(LongSupplier call) throws Exception {
        long until = System.nanoTime() + THROUGHPUT_MS * 1_000_000;
        AtomicLong done = new AtomicLong();
        try (ExecutorService pool = Executors.newFixedThreadPool(THREADS)) {
            List<Future<?>> fs = new ArrayList<>();
            for (int t = 0; t < THREADS; t++) {
                fs.add(pool.submit(() -> {
                    long n = 0;
                    while (System.nanoTime() < until) { call.getAsLong(); n++; }
                    done.addAndGet(n);
                }));
            }
            for (Future<?> f : fs) f.get();
        }
        return new long[] {done.get()};
    }

    private static void table(String title, List<Row> rows) {
        System.out.printf(Locale.ROOT, "%n## %s%n%n", title);
        System.out.printf(Locale.ROOT, "| Path | p50 (µs) | p99 (µs) | p99.9 (µs) | Calls/s, 1 thread | Calls/s, %d threads | Deadline misses |%n", THREADS);
        System.out.println("| --- | ---: | ---: | ---: | ---: | ---: | ---: |");
        for (Row r : rows) {
            System.out.printf(Locale.ROOT, "| %s | %.2f | %.2f | %.2f | %,.0f | %,.0f | %s |%n", r.name(), r.p50(), r.p99(), r.p999(), r.opsSingle(), r.opsAll(),
                    r.misses() == 0 ? "0" : String.format(Locale.ROOT, "%,d of %,d (%.3f %%)", r.misses(), r.calls(), 100.0 * r.misses() / r.calls()));
        }
    }

    private static QuoteRequest next(int[] k) {
        return ORDERS.get(k[0]++ % ORDERS.size());
    }

    private static long total(List<PriceLine> lines) {
        long t = 0;
        for (PriceLine l : lines) t += l.amount();
        return t;
    }

    private static byte[] resource(String name) throws IOException {
        try (InputStream in = PluginTiersBench.class.getClassLoader().getResourceAsStream("META-INF/astra/rules/" + name)) {
            return in.readAllBytes();
        }
    }

    /** The sandbox with the server's defaults (16 pages, 200 ms ceiling); the fields are injected config in the server. */
    private static WasmSandbox sandbox() throws ReflectiveOperationException {
        WasmSandbox wasm = new WasmSandbox();
        var pages = WasmSandbox.class.getDeclaredField("maxPages");
        pages.setAccessible(true);
        pages.setInt(wasm, 16);
        var timeout = WasmSandbox.class.getDeclaredField("maxTimeoutMillis");
        timeout.setAccessible(true);
        timeout.setLong(wasm, 200);
        return wasm;
    }
}
