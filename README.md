# ClamAV-CLJ

Clojure client for the ClamAV `clamd` daemon. Supports streaming scans, TCP and
Unix sockets, reusable sessions, parallel batches and Ring upload middleware.
Requires **JDK 17+** and **Clojure 1.12**. No additional runtime dependencies.

## Installation and tests

Add the repository as a local dependency:

```clojure
{:deps {local/clj-clamav {:local/root "/path/to/calmav-clj"}}}
```

```sh
clojure -M:test                                         # unit and socket tests
clj-kondo --lint src test dev                           # optional lint

docker compose -f docker/docker-compose.yml up -d --wait
clojure -M:integration                                  # requires a running daemon
```

Integration tests accept `CLAMAV_HOST`, `CLAMAV_PORT` or `CLAMAV_SOCKET`.
The Docker service binds localhost and retains its signature database.

## Clojure API

```clojure
(require '[clj-clamav.core :as clam])

(def av (clam/client {:host "127.0.0.1" :port 3310 :timeout-ms 60000}))

(clam/ping! {:client av})                          ; => true
(clam/scan! "document.pdf" {:client av})           ; local file, streamed to clamd
(clam/scan! (.getBytes "hello" "UTF-8") {:client av})
;; => {:status :ok}
;; or {:status :infected :viruses ["Eicar-Test-Signature"]}
;; or {:status :error :message "..."}

(with-open [s (clam/session {:client av})]
  (binding [clam/*client* s]
    (clam/scan! "one.pdf")
    (clam/scan! "two.pdf")))

(clam/scan-many! ["one.pdf" "two.pdf"] {:client av :parallelism 4})
;; => [{:index 0 :result {:status :ok}} ...]
```

`scan!` accepts `File`, `Path`, local path strings, byte arrays, `InputStream`
and custom `Scannable` implementations. Borrowed streams remain open; use
`:close-input? true` to transfer ownership. Transport/local I/O failures throw;
only `:status :ok` is a clean result.

Clients are immutable and safe to share. Sessions reuse one connection and
serialize requests; parallel batches use bounded independent connections and
return results in input order. Batches require finite inputs.

| API | Example |
| --- | --- |
| Stream local content | `(clam/scan! input {:client av})` |
| Scan an absolute path on the daemon host | `(clam/scan-path! "/srv/uploads" {:client av :mode :multiscan})` |
| Ordered parallel scans | `(clam/scan-many! inputs {:client av :parallelism 4})` |
| Reuse a connection | `(clam/session {:client av})` — close with `with-open` |
| Health / version / supported commands | `clam/ping!` / `clam/version!` / `clam/commands!` |
| Diagnostic text | `(clam/stats! {:client av})` |
| Request database reload | `(clam/reload! {:client av})` |
| Database self-check, version-dependent | `(clam/self-check! {:client av})` |
| Explicit daemon shutdown | `(clam/shutdown! {:client av})` |

Path modes: `:scan`, `:contscan` (default), `:multiscan`, `:allmatchscan`.
Sessions support `scan!`, `ping!`, `version!` and `commands!`.

Client defaults: `localhost:3310`, 3 s connect deadline, 60 s request I/O deadline,
64 KiB chunks, 25 MiB upload limit and 4 MiB response limit. Set `:socket-path`
for Unix sockets and `:max-stream-bytes` to match the daemon's `StreamMaxLength`.
Explicit/bound client configuration takes precedence over inline connection options.
DNS, blocking source reads and session lock acquisition are outside the I/O deadline.

## Ring and mocks

```clojure
(require '[clj-clamav.middleware :as av-mw]
         '[clj-clamav.mock :as mock]
         '[ring.middleware.multipart-params :refer [wrap-multipart-params]])

(def app
  (-> handler
      (av-mw/wrap-virus-scan
        {:fields :all :scan-opts {:client av}
         :on-scan-error (fn [_ _] {:status 503 :body "Scanner unavailable"})})
      wrap-multipart-params))

(mock/with-clamav :infected (clam/scan! "not-opened"))
```

Multipart parsing runs before scanning. The synchronous middleware supports
`:tempfile` and `:bytes` stores; default field is `"file"`. Infections return HTTP
400 by default; scan errors throw unless handled. Replayable inputs retry up to
three times; streams are never retried. Mock modes: `:clean`, `:infected`, `:fail`,
`:down` or a result map. Your application supplies Ring.

Clamd controls signatures, archive handling and engine limits. Keep its
unauthenticated TCP endpoint on trusted networks. FILDES and embedded libclamav
are not implemented. See the [API guide](docs/API.md), [audit](docs/AUDIT.md)
and [migration notes](docs/MIGRATION.md). License: EPL-2.0, copyright © 2025.

## Benchmark

Measured 2026-09-07 on macOS arm64, Temurin 21.0.8. Real loopback INSTREAM
transport, **without an antivirus engine**. Seven warmed samples; median
milliseconds per operation. Payload allocation is excluded.

| Payload | Capybara 2.1.2 | ClamAV-CLJ | ClamAV-CLJ session |
| --- | ---: | ---: | ---: |
| 1 KiB | 0.110 ms | 0.127 ms | **0.037 ms** |
| 1 MiB | 0.822 ms | 0.308 ms | **0.239 ms** |
| 8 MiB | 6.910 ms | 1.888 ms | **1.623 ms** |

Standalone transfers are **2.66× / 3.66× faster** at 1 / 8 MiB. At 1 KiB,
standalone calls are approximately 15% slower; sessions are **2.97× faster**
than Capybara. At 8 MiB, sessions reduce measured client-thread allocations by
about **92%**. These local measurements do not measure virus-scanning throughput.

```sh
clojure -M:bench                 # current client
clojure -M:bench:legacy-bench    # include Capybara comparison
```

See [methodology and allocation results](docs/PERFORMANCE.md) and
[raw measurements](docs/benchmark.edn).
