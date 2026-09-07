# Migration from the original wrapper

The previous implementation exposed `xyz.capybara.clamav.ClamavClient` directly. The new implementation owns the protocol and requires JDK 17+.

- `scan!` and `ping!` keep their existing arities and normal result shapes. Existing options maps and `*client*` bindings continue to work when created with `clam/client`.
- `client` now returns immutable Clojure configuration, not a Java `ClamavClient`. Replace direct Java method calls with the public functions. Externally constructed Capybara clients are rejected. Capybara/Kotlin/logging dependencies are removed from runtime; the optional `:legacy-bench` alias retains the old client for comparisons only.
- A borrowed `InputStream` stays open. For the previous ownership behavior, pass `:close-input? true`; the stream is still consumed. Files, paths, byte arrays, and streams opened by custom `Scannable` implementations close automatically.
- String inputs are strictly local paths. Pass an explicitly opened `InputStream` if the application wants to scan fetched content.
- Network operations now have finite deadlines and response/command/upload limits. Set `:max-stream-bytes` to match your daemon when files exceed 25 MiB. The library reports failure instead of hanging indefinitely.
- Invalid port/time/size values throw at client construction. Unknown mock modes throw instead of silently producing clean scans.
- Middleware accepts only explicit valid clean/infected results. Unknown statuses, malformed uploads, and malformed detection vectors invoke the scan-error path. Streams are not replayed on retry; use files or byte arrays if retry is required.
- The default field remains `"file"`. Adopt `:fields :all` when every uploaded file needs scanning. Missing fields remain optional.
- `-M:test` no longer silently attempts/skips integration tests. `-M:integration` explicitly requires a running daemon and fails if it is absent.

Configuration belongs to the explicit/bound client. `{:client av :timeout-ms 50}` uses the timeout already stored in `av`; create a separately configured client to change it. Per-operation options such as `:close-input?`, `:mode`, and `:parallelism` remain effective.
