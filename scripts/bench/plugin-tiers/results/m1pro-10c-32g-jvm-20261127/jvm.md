<!-- 2026-11-27T14:01:58+07:00 · git 78cb3b7 (working tree has changes) · Apple M1 Pro, 10 cpus -->
# Plugin tiers benchmark

java 25.0.2+10-LTS · 10 cpus · max heap 2048 MB · warm-up 20,000 · measured 50,000 calls · 5000 ms per throughput run

## 1. Pricing one order, layer by layer (single thread)

| Path | p50 (µs) | p99 (µs) | p99.9 (µs) | Calls/s, 1 thread | Calls/s, 10 threads | Deadline misses |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Hard-coded tariff (`ShippingFeeHook.fee`, before) | 0.50 | 1.58 | 4.75 | 1,720,690 | 11,584,041 | 0 |
| Tariff as price lines (`TariffLines`, fallback) | 0.08 | 0.21 | 0.42 | 11,676,249 | 12,737,666 | 0 |
| Rules: Drools `standard-tariff.drl` | 11.00 | 33.46 | 89.79 | 72,687 | 200,466 | 0 |
| Rules + PricingRule (Wasm `fee` replaces base) | 19.92 | 45.67 | 77.42 | 45,587 | 102,140 | 0 |
| Rules + PricingRule + customer plugin (Wasm `adjust`) | 399.88 | 593.96 | 1319.08 | 2,491 | 17,079 | 0 |

## 2. Cost of one call per tier (same trivial work in every tier)

| Path | p50 (µs) | p99 (µs) | p99.9 (µs) | Calls/s, 1 thread | Calls/s, 10 threads | Deadline misses |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Tier 0: direct call (compiled into the image) | 0.04 | 0.08 | 0.17 | 42,345,895 | 17,417,200 | 0 |
| Tier 1: isolated class loader, bulkhead, deadline | 5.33 | 14.83 | 30.63 | 164,876 | 298,626 | 0 |
| Tier 2: Wasm sandbox (Chicory, module cached) | 10.71 | 32.13 | 62.67 | 82,808 | 252,628 | 0 |

## 3. Tier 1 under load: 200 concurrent callers, each call waits 2 ms (a partner round trip)

| Path | Calls/s | p50 (ms) | p99 (ms) | Errors |
| --- | ---: | ---: | ---: | ---: |
| Tier 0 direct (same 2 ms wait) | 65,462 | 2.95 | 7.62 | 0 |
| Tier 1 plugin (bulkhead 200 permits) | 62,627 | 2.93 | 8.28 | 0 |

## 4. Tier 1 hot swap: 300 versions loaded, called, drained and unloaded one after another

| Measure | Value |
| --- | ---: |
| Load a new version and serve its first call, p50 / p99 | 0.26 ms / 0.98 ms |
| Drain and unload the old version, p50 / p99 | 0.05 ms / 0.18 ms |
| Class loaders still reachable after GC | 0 of 300 |
| Time for the GC to collect them all | 105 ms |
| Metaspace before → after 300 swaps | 50.0 MB → 50.4 MB (+0.38 MB) |
| Loaded classes before → after | 9,375 → 9,377 (+2) |

## 5. Publishing a change: validate, compile, first call

| Step | Time |
| --- | ---: |
| Validate a rule set (5 rules, allowlist check), average of 1,000 | 0.062 ms |
| Compile + warm up a rule set, first in this JVM | 43 ms |
| Compile + warm up a rule set, next ones (median of 5) | 29 ms |
| Wasm customer plugin (7,790 bytes): first call, parse included | 8.80 ms |
| Wasm customer plugin: next call | 1.415 ms |
| Tier 1 jar vetted on save (manifest only, no code runs), 1,023 bytes | 0.43 ms |

## 6. A bad plugin: how fast the host stops it

| Fault | Budget | Caller gets an answer after | Outcome |
| --- | ---: | ---: | --- |
| Wasm infinite loop (`runaway.wasm`) | 50 ms | 60.3 ms (p50 of 20), 61.0 ms max | `timeout`, rule price kept |
| Tier 1 plugin hangs on a partner call | 50 ms | 51.4 ms | `timeout`, waybill stays Pending for retry |
| Tier 1 plugin throws on every call | breaker 50 % / 30 s | 0.006 ms once open (after 10 failures) | `open`, calls fail fast |
| Rule set hiding a `while` loop (the reviewed RCE/DoS shape) | refused before compile | 0.39 ms | refused on save, nothing compiled or run |
