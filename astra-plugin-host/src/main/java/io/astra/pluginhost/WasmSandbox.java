package io.astra.pluginhost;

import com.dylibso.chicory.runtime.Instance;
import com.dylibso.chicory.runtime.Memory;
import com.dylibso.chicory.wasm.ChicoryException;
import com.dylibso.chicory.wasm.Parser;
import com.dylibso.chicory.wasm.WasmModule;
import com.dylibso.chicory.wasm.types.MemoryLimits;
import io.astra.spi.i18n.Message;
import io.astra.spi.script.ScriptException;
import io.astra.spi.script.ScriptRuntime;
import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Tier 2 sandbox on Chicory, a pure-Java WebAssembly runtime: no native code, no JNI, nothing the
 * module can reach outside its own linear memory. Each call gets a fresh instance (no state survives
 * between calls or leaks between tenants), memory is capped at {@code astra.scripts.max-memory-pages}
 * (64 KiB each), host imports are refused, and the call runs on its own virtual thread that is
 * interrupted at the deadline. Chicory has no instruction metering, so the deadline is the CPU control.
 */
@ApplicationScoped
public class WasmSandbox implements ScriptRuntime {

    private static final Logger LOG = Logger.getLogger(WasmSandbox.class);

    @ConfigProperty(name = "astra.scripts.max-memory-pages", defaultValue = "16")
    int maxPages;

    @ConfigProperty(name = "astra.scripts.max-timeout-ms", defaultValue = "200")
    long maxTimeoutMillis;

    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    // Parsed modules by content hash, bounded: a backtest or a draft release feeds arbitrary modules through here, so an
    // unbounded cache would grow without limit. Oldest eviction; re-parsing an evicted module is cheap.
    private static final int MAX_PARSED = 256;
    private final Map<String, WasmModule> parsed = java.util.Collections.synchronizedMap(
            new java.util.LinkedHashMap<>(MAX_PARSED + 1, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, WasmModule> eldest) { return size() > MAX_PARSED; }
            });

    @Override
    public long callLong(byte[] module, String function, long timeoutMillis, long... args) {
        WasmModule wasm = parse(module);
        long deadline = Math.min(Math.max(timeoutMillis, 1), maxTimeoutMillis);
        long started = System.nanoTime();
        Future<long[]> call = threads.submit(() -> instantiate(wasm).export(function).apply(args));
        try {
            long[] result = call.get(deadline, TimeUnit.MILLISECONDS);
            if (result == null || result.length != 1) {
                throw new ScriptException("invalid", Message.of("script.function.result-i64", "function", function), null);
            }
            return result[0];
        } catch (TimeoutException e) {
            call.cancel(true); // interrupts the interpreter loop, which stops at its next check
            LOG.warnf("Wasm script stopped after %d ms (deadline %d ms)", (System.nanoTime() - started) / 1_000_000, deadline);
            throw new ScriptException("timeout", Message.of("script.timeout", "millis", deadline), e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof ScriptException se) throw se;
            throw new ScriptException("trap", Message.of("script.failed", "cause", cause.getMessage()), cause);
        } catch (InterruptedException e) {
            call.cancel(true);
            Thread.currentThread().interrupt();
            throw new ScriptException("timeout", Message.of("script.interrupted"), e);
        }
    }

    /** Largest input and answer {@link #callBytes} moves through a module's memory. */
    static final int MAX_OUTPUT = 64 * 1024;

    @Override
    public byte[] callBytes(byte[] module, String function, long timeoutMillis, byte[] input) {
        if (input.length > MAX_OUTPUT) throw new ScriptException("invalid", Message.of("script.input.too-large", "bytes", input.length, "max", MAX_OUTPUT), null);
        WasmModule wasm = parse(module);
        long deadline = Math.min(Math.max(timeoutMillis, 1), maxTimeoutMillis);
        Future<byte[]> call = threads.submit(() -> {
            Instance instance = instantiate(wasm);
            Memory memory = instance.memory();
            if (memory == null) throw new ScriptException("invalid", Message.of("script.memory.not-exported"), null);
            int ptr = (int) single(instance.export("alloc").apply(input.length), "alloc");
            checkBounds(memory, ptr, input.length, "alloc returned");
            memory.write(ptr, input);
            long packed = single(instance.export(function).apply(ptr, input.length), function);
            int outPtr = (int) (packed >>> 32);
            int outLen = (int) (packed & 0xffffffffL);
            if (outLen < 0 || outLen > MAX_OUTPUT) {
                throw new ScriptException("invalid", Message.of("script.answer.too-large", "function", function, "bytes", Integer.toUnsignedString(outLen), "max", MAX_OUTPUT), null);
            }
            checkBounds(memory, outPtr, outLen, function + " answered");
            return memory.readBytes(outPtr, outLen);
        });
        long started = System.nanoTime();
        try {
            return call.get(deadline, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            call.cancel(true);
            LOG.warnf("Wasm script stopped after %d ms (deadline %d ms)", (System.nanoTime() - started) / 1_000_000, deadline);
            throw new ScriptException("timeout", Message.of("script.timeout", "millis", deadline), e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof ScriptException se) throw se;
            throw new ScriptException("trap", Message.of("script.failed", "cause", cause.getMessage()), cause);
        } catch (InterruptedException e) {
            call.cancel(true);
            Thread.currentThread().interrupt();
            throw new ScriptException("timeout", Message.of("script.interrupted"), e);
        }
    }

    /** {@code (module (func (export "f") (result i64) i64.const 42))}: the smallest module that runs code. */
    static final byte[] BOOT_MODULE = {0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00,
            0x01, 0x05, 0x01, 0x60, 0x00, 0x01, 0x7e,
            0x03, 0x02, 0x01, 0x00,
            0x07, 0x05, 0x01, 0x01, 0x66, 0x00, 0x00,
            0x0a, 0x06, 0x01, 0x04, 0x00, 0x42, 0x2a, 0x0b};

    /**
     * Loads Chicory's parser, runtime and interpreter before the pod takes traffic, one call at a time, so the first
     * Wasm calls after a rolling update do not initialise those classes concurrently on virtual threads (class
     * initialisation pins the carrier; see RuleEngine for the hang that caused).
     */
    void warmUp(@jakarta.enterprise.event.Observes io.quarkus.runtime.StartupEvent event) {
        try {
            if (callLong(BOOT_MODULE, "f", 1_000) != 42) LOG.warn("Wasm sandbox warm-up returned an unexpected value");
        } catch (RuntimeException e) {
            LOG.warnf("Wasm sandbox warm-up failed (loaded on first use instead): %s", e.toString());
        }
    }

    private static long single(long[] result, String function) {
        if (result == null || result.length != 1) throw new ScriptException("invalid", Message.of("script.function.result-count", "function", function), null);
        return result[0];
    }

    private static void checkBounds(Memory memory, int ptr, int len, String what) {
        long size = (long) memory.pages() * 65_536;
        if (ptr < 0 || len < 0 || (long) ptr + len > size) {
            throw new ScriptException("invalid", Message.of("script.memory.out-of-bounds", "what", what, "offset", Integer.toUnsignedString(ptr), "length", len, "size", size), null);
        }
    }

    private Instance instantiate(WasmModule wasm) {
        int declaredInitial = wasm.memorySection()
                .filter(s -> s.memoryCount() > 0)
                .map(s -> s.getMemory(0).limits().initialPages())
                .orElse(0);
        return Instance.builder(wasm)
                .withMemoryLimits(new MemoryLimits(declaredInitial, maxPages))
                .build();
    }

    /** Parses and vets a module once per content hash. */
    private WasmModule parse(byte[] module) {
        if (module == null || module.length == 0) throw new ScriptException("invalid", Message.of("script.module.empty"), null);
        return parsed.computeIfAbsent(sha256(module), k -> {
            WasmModule wasm;
            try {
                wasm = Parser.parse(module);
            } catch (ChicoryException | IllegalArgumentException e) {
                throw new ScriptException("invalid", Message.of("script.module.not-wasm", "cause", e.getMessage()), e);
            }
            if (wasm.importSection().importCount() > 0) {
                throw new ScriptException("invalid", Message.of("script.module.imports"), null);
            }
            int initial = wasm.memorySection().filter(s -> s.memoryCount() > 0)
                    .map(s -> s.getMemory(0).limits().initialPages()).orElse(0);
            if (initial > maxPages) {
                throw new ScriptException("invalid", Message.of("script.memory.too-many-pages", "pages", initial, "max", maxPages), null);
            }
            return wasm;
        });
    }

    public static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
