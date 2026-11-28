| Change | Release | Final stage | Approve → final | Calls | Errors | p99 (ms) | Why |
| --- | --- | --- | ---: | ---: | ---: | ---: | --- |
| Rule set (Tier 0 data, order path) | standard-tariff@bench.135819 | Live | 6.0 s | 79 | 0 | 0.57 | 79 calls, 0 errors on every pod |
| Carrier plugin fastship 1.0.0 (Tier 1) | fastship@1.0.0 | Live | 6.0 s | 60 | 0 | 91.17 | 60 calls, 0 errors on every pod |
| Carrier plugin fastship 1.1.0 (Tier 1) | fastship@1.1.0 | Live | 5.6 s | 59 | 0 | 82.27 | 59 calls, 0 errors on every pod |
| Bad carrier build 1.2.0-bad (Tier 1) | fastship@1.2.0-bad | Rolled back | 6.1 s | 49 | 29 | 91.5 | error rate 59.2% (29 of 49 calls) exceeded budget 5.0% |
| Rolling restart of both kernel pods (Tier 0 code) | astra-server | rolled | 15.4 s | | | | readiness + preStop drain |

| Traffic during the whole rollout | Orders ok | Failed | Dropped | Orders/s | Requests/s | create p50 (ms) | create p99 (ms) | submit p50 (ms) | submit p99 (ms) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| rollout-traffic | 1690 | 0 | 0 | 20 | 39.9 | 7.6 | 72.7 | 20.2 | 241.4 |

| Waybills (last 2,000) by carrier status and booking plugin | Count |
| --- | ---: |
| Booked · fastship@1.1.0 | 200 |
