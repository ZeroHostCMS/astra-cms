package io.astra.pluginhost.jvm;

import io.astra.spi.app.AstraPlugin;
import io.astra.spi.app.PluginContext;
import io.astra.spi.app.PluginException;
import io.astra.spi.i18n.InvalidArgumentException;
import io.astra.spi.i18n.Localized;
import io.astra.spi.i18n.Message;
import io.astra.spi.i18n.Messages;
import io.astra.spi.i18n.RequestLocale;
import io.astra.spi.i18n.RetryLaterException;
import io.astra.spi.integration.CapabilityDeniedException;
import io.astra.spi.integration.PartnerHttp;
import io.astra.spi.tenant.TenantContext;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One loaded version of a Tier 1 plugin. The SPI methods are bound as {@link MethodHandle}s once, at load; every call
 * then goes through the bulkhead: a {@link Semaphore} of {@code max-concurrency} permits (a full bulkhead rejects at
 * once instead of queueing), a circuit breaker on the failure rate in the manifest's window, and a deadline enforced
 * on a virtual thread that is interrupted when it passes. The plugin's identity is bound as a {@link ScopedValue}.
 *
 * <p>The bulkhead and the breaker belong to each view returned by {@link #as} (the rollout keeps one view per tenant
 * and release), not to the loaded jar: one tenant filling the permits or opening the breaker never rejects another
 * tenant's calls, nor counts against that tenant's release health. The plugin instance itself is shared by every view
 * of the same jar, so a plugin must not keep per-tenant state in fields.
 */
public final class LoadedPlugin {

    /** Reasons that say something about the request or the moment, not about the plugin. */
    private static final Set<String> NO_FAULT = Set.of("refused", "later");

    private final PluginManifest manifest;
    private final String sha256;
    private final Class<?> spi;
    private volatile Object instance; // dropped on unload with the handles and the loader
    private volatile Map<Method, MethodHandle> handles; // immutable; replaced by an empty map on unload
    private final ExecutorService threads;
    private final PartnerSettings settings;
    private final AtomicInteger inFlight = new AtomicInteger();
    private volatile ClassLoader loader; // dropped on unload so only the WeakReference in the host remains

    LoadedPlugin(PluginManifest manifest, String sha256, PluginClassLoader loader, ExecutorService threads, PartnerSettings settings) {
        this.manifest = manifest;
        this.sha256 = sha256;
        this.loader = loader;
        this.threads = threads;
        this.settings = settings;
        try {
            this.spi = Class.forName(manifest.spi(), false, loader);
            if (!spi.isInterface() || !spi.getName().startsWith(PluginClassLoader.SPI_PACKAGE)) {
                throw new InvalidArgumentException(Message.of("plugin.spi.not-an-interface", "spi", manifest.spi()));
            }
            Class<?> entry = Class.forName(manifest.entrypoint(), true, loader);
            if (!spi.isAssignableFrom(entry)) {
                throw new InvalidArgumentException(Message.of("plugin.entrypoint.wrong-type", "entrypoint", manifest.entrypoint(), "spi", manifest.spi()));
            }
            this.instance = entry.getConstructor().newInstance();
            MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            Map<Method, MethodHandle> bound = new HashMap<>();
            for (Method m : spi.getMethods()) {
                if (java.lang.reflect.Modifier.isStatic(m.getModifiers())) continue;
                bound.put(m, lookup.unreflect(m).bindTo(instance));
            }
            this.handles = Map.copyOf(bound);
        } catch (ReflectiveOperationException | LinkageError e) {
            throw new InvalidArgumentException(Message.of("plugin.load-failed", "plugin", manifest.identity(), "cause", e), e);
        }
        if (this.instance instanceof AstraPlugin plugin) {
            PartnerHttp http = new GrantedPartnerHttp(manifest);
            PluginContext context = new Context(manifest, http);
            onPluginLoader(loader, () -> ScopedValue.where(ScopedPluginIdentity.CURRENT, manifest.identity()).run(() -> plugin.start(context)));
        }
    }

    /** Runs {@code body} with the plugin's class loader as the context class loader, then restores it. */
    private static void onPluginLoader(ClassLoader pluginLoader, Runnable body) {
        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        thread.setContextClassLoader(pluginLoader);
        try {
            body.run();
        } finally {
            thread.setContextClassLoader(previous);
        }
    }

    public PluginManifest manifest() { return manifest; }

    public String identity() { return manifest.identity(); }

    public String sha256() { return sha256; }

    public int inFlight() { return inFlight.get(); }

    /** True once {@link #stop()} has run: its MethodHandles are cleared, so a cached view must be rebuilt. */
    public boolean stopped() { return loader == null; }

    ClassLoader loader() { return loader; }

    /**
     * A view of the plugin as its SPI interface, for kernel and app code, with its own bulkhead and circuit breaker.
     * Each call on the view goes through {@link #invoke}; {@code onOutcome} sees every call's result for health
     * accounting.
     */
    public <T> T as(Class<T> type, Outcome onOutcome) {
        if (!type.getName().equals(spi.getName())) throw new IllegalArgumentException(identity() + " implements " + spi.getName());
        Guard guard = new Guard(manifest);
        InvocationHandler handler = (proxy, method, args) -> {
            if (method.getDeclaringClass() == Object.class) return method.invoke(this, args);
            long started = System.nanoTime();
            try {
                Object result = invoke(guard, method, args == null ? new Object[0] : args);
                onOutcome.record(this, true, null, System.nanoTime() - started);
                return result;
            } catch (PluginException e) {
                // These neither spoil nor earn a rollout.
                if (!NO_FAULT.contains(e.reason())) onOutcome.record(this, false, e.reason(), System.nanoTime() - started);
                throw e;
            }
        };
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
    }

    /** Calls an SPI method through the view's bulkhead. */
    Object invoke(Guard guard, Method method, Object[] args) {
        MethodHandle handle = handles.get(method);
        if (handle == null) throw new PluginException("failed", Message.of("plugin.method.unknown", "plugin", identity(), "method", method.getName()), null);
        CircuitBreaker breaker = guard.breaker;
        Semaphore permits = guard.permits;
        if (!breaker.allows()) throw new PluginException("open", Message.of("plugin.circuit-open", "plugin", identity()), null);
        if (!permits.tryAcquire()) {
            throw new PluginException("rejected", Message.of("plugin.bulkhead-full", "plugin", identity(), "max", manifest.maxConcurrency()), null);
        }
        inFlight.incrementAndGet();
        Duration timeout = manifest.timeout();
        ClassLoader pluginLoader = loader;
        Locale locale = RequestLocale.locale();   // the call runs on another thread, where scoped values are not bound
        ZoneId zone = RequestLocale.displayZone().orElse(null);
        PluginCall self = new PluginCall(manifest, TenantContext.current().orElse(null), settings);
        Future<Object> call;
        try {
            // The permit and in-flight count are released by the task itself (below), not by this caller: a call that
            // times out keeps holding its slot while its thread is still running, so the bulkhead bounds running work,
            // not waiting callers, and a drain before unload sees it as still in flight.
            call = threads.submit(() -> {
                Thread thread = Thread.currentThread();
                ClassLoader previous = thread.getContextClassLoader();
                thread.setContextClassLoader(pluginLoader);   // plugin code (ServiceLoader, Jackson) sees only its own loader
                try {
                    return RequestLocale.call(locale, zone, () ->
                            ScopedValue.where(ScopedPluginIdentity.CURRENT, identity()).where(PluginCall.CURRENT, self).call(() -> invokeHandle(handle, args)));
                } finally {
                    thread.setContextClassLoader(previous);
                    inFlight.decrementAndGet();
                    permits.release();
                }
            });
        } catch (RejectedExecutionException e) {
            inFlight.decrementAndGet();
            permits.release();
            throw new PluginException("rejected", Message.of("plugin.host-stopping", "plugin", identity()), e);
        }
        try {
            Object result = call.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            breaker.record(true);
            return result;
        } catch (TimeoutException e) {
            call.cancel(true);
            breaker.record(false);
            throw new PluginException("timeout", Message.of("plugin.timeout", "plugin", identity(), "millis", timeout.toMillis()), e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            Throwable shown = self.clean(cause);
            if (cause instanceof CapabilityDeniedException denied) {
                breaker.record(false);
                throw new PluginException("denied", self.clean(denied.localized()), shown);
            }
            if (cause instanceof InvalidArgumentException) {
                breaker.record(true);   // it answered
                throw new PluginException("refused", self.clean(failure(cause)), shown);
            }
            if (cause instanceof RetryLaterException) {
                breaker.record(true);
                throw new PluginException("later", self.clean(failure(cause)), shown);
            }
            breaker.record(false);
            throw new PluginException("failed", self.clean(failure(cause)), shown);
        } catch (InterruptedException e) {
            call.cancel(true);
            Thread.currentThread().interrupt();
            throw new PluginException("timeout", Message.of("plugin.interrupted", "plugin", identity()), e);
        }
    }

    /**
     * What to tell the caller about an exception of the plugin. A message of its own is written out here, in every
     * language the plugin ships, because its catalog belongs to this version only: two versions may word a code
     * differently, and nothing outside this class may keep a reference into an unloaded plugin.
     */
    private Message failure(Throwable cause) {
        if (!(cause instanceof Localized l)) return Message.of("plugin.failed", "plugin", identity(), "cause", cause.toString());
        Message said = l.localized();
        if (cause instanceof GrantedPartnerHttp.NoTimeLeft) return said;   // the host's own sentence
        return Message.of("plugin.refused", "plugin", identity(), "code", said.code(), "cause",
                Message.CUSTOM.equals(said.code()) ? said : manifest.messages().translations(said));
    }

    private static Object invokeHandle(MethodHandle handle, Object[] args) throws Exception {
        try {
            return handle.invokeWithArguments(args);
        } catch (Exception | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
    }

    /** Stops the plugin and forgets its classes; the caller has already drained in-flight calls. */
    void stop() {
        ClassLoader pluginLoader = loader;
        if (instance instanceof AstraPlugin plugin && pluginLoader != null) {
            try {
                onPluginLoader(pluginLoader, () -> ScopedValue.where(ScopedPluginIdentity.CURRENT, identity()).run(plugin::stop));
            } catch (RuntimeException e) {
                // a plugin that fails to stop is unloaded anyway
                System.getLogger(LoadedPlugin.class.getName()).log(System.Logger.Level.WARNING,
                        "plugin " + identity() + " failed to stop; unloading it anyway: " + e);
            }
        }
        handles = Map.of();
        instance = null;
        loader = null;
    }

    /** Health accounting hook: one record per call through {@link #as}. */
    @FunctionalInterface
    public interface Outcome {
        Outcome NONE = (plugin, ok, reason, nanos) -> { };

        void record(LoadedPlugin plugin, boolean ok, String reason, long nanos);
    }

    private record Context(PluginManifest manifest, PartnerHttp http) implements PluginContext {
        @Override public String identity() { return manifest.identity(); }
        @Override public Map<String, String> config() { return manifest.config(); }
        @Override public Map<String, String> settings() { return PluginCall.CURRENT.isBound() ? PluginCall.CURRENT.get().settings() : Map.of(); }
        @Override public Messages messages() { return manifest.messages()::format; }
        @Override public System.Logger log() { return new PluginCall.Log(System.getLogger("plugin." + manifest.id())); }
    }

    /** The bulkhead and breaker of one view: separate per tenant, so one tenant's load cannot reject another's calls. */
    static final class Guard {
        final Semaphore permits;
        final CircuitBreaker breaker;

        Guard(PluginManifest manifest) {
            this.permits = new Semaphore(Math.max(1, manifest.maxConcurrency()));
            this.breaker = new CircuitBreaker(manifest.failureRate(), manifest.failureWindow());
        }
    }

    /** Opens when the failure rate in the current window reaches the threshold (after at least 10 calls), for one window. */
    static final class CircuitBreaker {
        private static final int MIN_CALLS = 10;
        private final double failureRate;
        private final long windowNanos;
        private final AtomicLong windowStart = new AtomicLong(System.nanoTime());
        private final AtomicInteger calls = new AtomicInteger();
        private final AtomicInteger failures = new AtomicInteger();
        private volatile long openUntil = System.nanoTime();

        CircuitBreaker(double failureRate, Duration window) {
            this.failureRate = failureRate;
            this.windowNanos = window.toNanos();
        }

        boolean allows() {
            return System.nanoTime() - openUntil >= 0;
        }

        void record(boolean ok) {
            long now = System.nanoTime();
            long start = windowStart.get();
            if (now - start > windowNanos && windowStart.compareAndSet(start, now)) {
                calls.set(0);
                failures.set(0);
            }
            int c = calls.incrementAndGet();
            int f = ok ? failures.get() : failures.incrementAndGet();
            if (c >= MIN_CALLS && (double) f / c >= failureRate) {
                openUntil = now + windowNanos;
                calls.set(0);
                failures.set(0);
            }
        }
    }
}
