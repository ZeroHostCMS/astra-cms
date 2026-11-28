package io.astra.pluginhost;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

/** The boot warm-up module is a valid module that runs: a typo in its bytes would only log a warning at startup. */
class WasmSandboxBootTest {

    @Test
    void theBootModuleRuns() {
        WasmSandbox wasm = new WasmSandbox();
        wasm.maxPages = 16;
        wasm.maxTimeoutMillis = 200;
        assertDoesNotThrow(() -> {
            if (wasm.callLong(WasmSandbox.BOOT_MODULE, "f", 100) != 42) throw new AssertionError("not 42");
        });
    }
}
