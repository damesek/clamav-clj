# Transport performance

Measured 2026-09-07 on macOS arm64, Temurin 21.0.8, using `clojure -M:bench:legacy-bench`. The server consumes and checksums the complete INSTREAM payload over a real loopback socket, then returns a clean protocol reply. **No antivirus engine runs in this benchmark.** These numbers measure client/protocol overhead, not malware-scanning throughput.

Each case has 15 warmup operations, then seven samples of 100 operations (1 KiB) or 12 operations (1/8 MiB). Values below are median milliseconds per operation. Byte arrays are allocated before timing. Legacy means `xyz.capybara/clamav-client` 2.1.2, the original backend. Measurements run serially on the same JVM; they are indicative local measurements, not statistically controlled JMH results or service latency guarantees.

| Payload | Legacy, new connection | New client, new connection | New client, reused session |
| --- | ---: | ---: | ---: |
| 1 KiB | 0.110 ms | 0.127 ms | 0.037 ms |
| 1 MiB | 0.822 ms | 0.308 ms | 0.239 ms |
| 8 MiB | 6.910 ms | 1.888 ms | 1.623 ms |

The new standalone transport was **2.66× faster at 1 MiB** and **3.66× faster at 8 MiB**. At 1 KiB, its deadline/selector setup made it approximately **15% slower** than the old client. A reused session was approximately **2.97× faster** than the legacy client at 1 KiB and **4.26× faster** at 8 MiB. Small independent one-shot requests therefore do not improve universally.

Current-thread allocations (not whole-process memory, daemon memory, or retained heap) for the median timing sample:

| Payload | Legacy | New standalone | Reused session |
| --- | ---: | ---: | ---: |
| 1 KiB | 6.6 KiB/op | 15.3 KiB/op | 4.8 KiB/op |
| 1 MiB | 34.5 KiB/op | 80.3 KiB/op | 6.7 KiB/op |
| 8 MiB | 230.4 KiB/op | 93.5 KiB/op | 19.0 KiB/op |

Sessions avoid repeatedly allocating upload/read buffers; at 8 MiB, measured client-thread allocations fell by about 92% compared with the original backend. Standalone scans deliberately pay for their own connection, selector, and buffers. The complete machine-readable output is in [benchmark.edn](benchmark.edn).

## Why the behavior changed

The old backend sends separate 4-byte headers and 2 KiB payloads with unchecked single `SocketChannel.write` calls. A short write can corrupt the transmitted stream. The new transport reuses a combined header/payload buffer, defaults to 64 KiB chunks, and loops until each frame is fully written. It drains early daemon replies during upload and uses nonblocking I/O with deadlines.

Response buffers are reused; UTF-8 is decoded only after a complete bounded response is assembled. Byte arrays are read directly without an extra `BufferedInputStream`. Files remain streamed. Buffer space is O(chunk size + response limit) per active connection; request count does not multiply it inside a session. Batch submission is bounded, and each completed scan immediately schedules another input instead of waiting for an entire fixed batch window.

## Choosing an API

Use `scan!` for simple isolated calls and share a `client` value. Use a `with-open` session for sequential small files, especially when connection setup/latency is material. Use `scan-many!` for parallel independent scans, increasing `:parallelism` only after measuring the real daemon. Use `scan-path! :mode :multiscan` when the daemon already has the directory: transferring file contents adds avoidable I/O in that deployment.

Align `:max-stream-bytes` with the server's `StreamMaxLength`; choose an I/O deadline that covers the largest accepted payload and scan time. The client limit bounds uploaded bytes, not the expanded content of archives. Re-run the benchmark on representative hardware, then measure end-to-end throughput with real formats, databases, signatures, concurrency, and network latency before tuning production limits.
