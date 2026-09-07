# API guide

Requires JDK 17+, Clojure 1.12, and a running ClamAV daemon.

## Scanning local content

```clojure
(require '[clj-clamav.core :as clam])

(def av (clam/client {:host "127.0.0.1" :port 3310
                      :timeout-ms 60000 :max-stream-bytes (* 25 1024 1024)}))

(clam/ping! {:client av})                     ; => true or false
(clam/scan! "document.pdf" {:client av})      ; local file uploaded with INSTREAM
(clam/scan! (.getBytes "hello" "UTF-8") {:client av})
;; => {:status :ok}
;; or {:status :infected :viruses ["Eicar-Test-Signature"]}
;; or {:status :error :message "..."}
```

`scan!` accepts `File`, `java.nio.file.Path`, local path strings, byte arrays, `InputStream`, and custom implementations of `clj-clamav.protocol/Scannable`. Strings are always local file paths, never URLs. Content is streamed without loading an entire file into memory.

Internally opened streams always close. A caller-supplied `InputStream` remains open by default, consumed to EOF on success; use `:close-input? true` to transfer ownership. On failure a stream may be partially consumed: do not retry it without reopening the original data. Do not scan the same mutable stream concurrently.

Transport and local I/O failures **throw**. Daemon scan errors and unexpected scan replies return `:status :error`. Only `:status :ok` means the scan completed without a reported detection; an error is never a clean result. An empty or truncated response cannot become `:ok`.

## Client configuration

`client` opens no connection and is safe to share between threads. Supply it using `:client`, bind `clam/*client*`, or pass connection options directly to an operation. Precedence: explicit `:client`, then `*client*`, then a client made from operation options. Connection options alongside an explicit/bound client do not override that client's configuration.

| Option | Default | Meaning |
| --- | --- | --- |
| `:host` / `:port` | `"localhost"` / `3310` | TCP destination |
| `:socket-path` | absent | Unix socket path; takes precedence over TCP |
| `:connect-timeout-ms` | `3000` | Connection deadline |
| `:timeout-ms` | `60000` | Total request I/O deadline, including upload and response |
| `:chunk-size` | `65536` | Stream payload bytes per frame; maximum 16 MiB |
| `:max-stream-bytes` | `26214400` | Maximum uploaded content (25 MiB); match your daemon's `StreamMaxLength` |
| `:max-response-bytes` | `4194304` | Aggregate response limit (4 MiB), including all directory results |
| `:max-command-bytes` | `4096` | UTF-8 command limit, including framing |

Limits must be positive integers; there is no unlimited-timeout setting. Deadline failures carry `{:type :timeout :phase :connect/:write/:read/:input}` in `ex-data`. Other structured errors include `:stream-too-large`, `:response-too-large`, `:command-too-large`, `:invalid-response`, `:incomplete-request`, and `:interrupted`. Java I/O exceptions retain their original types.

The request deadline bounds socket I/O and is checked between source reads. The JVM's DNS lookup, arbitrary blocking user-provided `InputStream.read`, and waiting to acquire a shared session's lock cannot be interrupted by that deadline. Give externally backed streams their own timeout and prefer a numeric address when DNS latency matters.

## Daemon paths and commands

```clojure
;; These paths are opened ON THE DAEMON HOST, not on the client.
(clam/scan-path! "/srv/uploads" {:client av :mode :multiscan})
;; => {:status :ok :results [{:status :ok :path "/srv/uploads"}]}

(clam/version! {:client av})          ; daemon/database version string
(clam/commands! {:client av})         ; {:version "..." :commands #{"SCAN" "INSTREAM" ...}}
(clam/stats! {:client av})            ; raw diagnostic text
(clam/reload! {:client av})           ; true: reload requested, not necessarily completed
(clam/self-check! {:client av})       ; :up-to-date or :reloading; version-dependent
;; Explicit administration only: (clam/shutdown! {:client av})
```

`scan-path!` requires an absolute POSIX, Windows drive, or UNC path. Its modes are `:scan` (stop on a detection), `:contscan` (default; continue through a directory), `:multiscan` (daemon worker threads), and `:allmatchscan` (multiple signatures within a file). It preserves per-record results and all distinct signatures. If any record reports an error, the aggregate status is `:error`, even if other records report detections; those signatures remain in `:viruses`.

`commands!` discovers recognized commands; configuration can still disable them. `SELFCHECK` is not available on every ClamAV release (the tested 1.4.6 LTS daemon reports `UNKNOWN COMMAND`). Unsupported/disabled administration commands throw `ExceptionInfo` with `:type :daemon-error` and `:replies`. `STATS` deliberately stays diagnostic text because its format can change. `shutdown!` treats a normal EOF as acknowledgement, as required by the protocol; this does not independently verify that the process exited.

## Reusing a connection

```clojure
(with-open [s (clam/session {:client av})]
  (binding [clam/*client* s]
    (clam/ping!)
    (clam/scan! "one.pdf")
    (clam/scan! "two.pdf")))
```

A session uses `IDSESSION` and sends `END` on close. It reuses upload/read buffers and verifies response IDs. Calls on one session are serialized with **one request in flight**. This API supports `scan!`, `ping!`, `version!`, and `commands!` in a session. Path scans and `stats!` require a standalone client because they may produce multiple records without a per-request completion marker. A failed transport invalidates the session; open a new one instead of replaying uncertain work. No background reconnect, keepalive, or idle connection pool is hidden in the API.

## Parallel batches

```clojure
(clam/scan-many! ["one.pdf" "two.pdf" "three.pdf"]
                 {:client av :parallelism 4})
;; => [{:index 0 :result {:status :ok}}
;;     {:index 1 :result {:status :infected :viruses ["..."]}}
;;     {:index 2 :result {:status :error :message "..." :exception ...}}]
```

Results preserve input order; completed tasks immediately free a slot for the next input. There are at most `:parallelism` submitted scans (default 4, range 1–256), each with a separate connection. Dynamic bindings propagate to worker threads. Per-input exceptions become `:error` results; interruption propagates. The executor is shut down on completion/failure. Use a client, not a shared session, for batches.

Inputs must be finite: the returned vector retains O(number of inputs) results. Submitted work and streaming buffers are bounded by parallelism. Tune concurrency against daemon `MaxThreads`/`MaxQueue` and actual workloads; more client threads do not guarantee higher throughput.

## Ring middleware

```clojure
(require '[clj-clamav.middleware :as av-mw]
         '[ring.middleware.multipart-params :refer [wrap-multipart-params]])

(def app
  (-> handler
      (av-mw/wrap-virus-scan
        {:fields :all
         :scan-opts {:client av}
         :scan-attempts 3
         :retry-delay-ms 50
         :on-scan-error (fn [_ _] {:status 503 :body "Scanner unavailable"})})
      wrap-multipart-params))
```

Multipart parsing must run **before** scanning on the incoming request. Ring itself is supplied by your application; it is not a dependency of this library.

The synchronous middleware accepts Ring `:tempfile` and `:bytes` stores, repeated file fields, and text fields. Default selection is `:field "file"`; use `:fields ["avatar" "attachment"]` or `:fields :all`. Malformed file maps fail closed. An absent optional field passes through: required-upload validation remains the application's responsibility.

Only explicitly clean scan results reach the handler. Infection invokes `:on-virus` (default: HTTP 400 with JSON); scan failure invokes `:on-scan-error` (default: throw). Both callbacks receive the request and either a virus vector or an exception. JSON responses escape every control character. Retry applies only to replayable file/path/byte-array inputs; streams and custom `Scannable` inputs get one attempt. Handler/callback exceptions are never retried. This middleware implements the one-argument synchronous Ring handler contract.

## Testing without ClamAV

```clojure
(require '[clj-clamav.mock :as mock])

(mock/with-clamav :clean (clam/scan! "not-opened"))
(mock/with-clamav :infected (clam/scan! "not-opened"))
(mock/with-clamav :down (clam/ping!)) ; false
```

Modes: `:clean`, `:infected`, `:fail`, `:down`, or a literal result map. Unknown modes throw. Mock mode covers scans and ping; administration is rejected rather than simulated. For custom integration doubles, use Clojure bindings/redefs or a local protocol fixture.
