# ClamAV-CLJ audit and implementation

Audit date: 2026-09-07. Starting revision: `866fce8`. The repository initially contained four small runtime namespaces and six tests / fifteen assertions; its integration test silently skipped when the daemon was unavailable.

## Findings fixed

| Severity | Finding | Change and verification |
| --- | --- | --- |
| High | Middleware accepted maps with unknown/missing statuses as clean. | Only valid `:ok` / `:infected` results are accepted; malformed responses fail closed. Regression covers nil, booleans, empty maps, unknown statuses and invalid detection vectors. |
| High | Retrying an InputStream could rescan only its remaining bytes, or an already closed stream. | Only known replayable file/path/byte-array inputs retry. Streams/custom inputs get one attempt. |
| High | Capybara 2.1.2 used single unchecked socket writes for commands, headers and payloads. | Native NIO implementation loops on partial writes. An 8 MiB backpressure test checks exact size and CRC. |
| High | No configurable connect, read, or write deadline; operations could hang. | Separate connect and total request deadlines, interruption handling, and bounded select waits. Tests cover stalled readers/writers and a trickling response. |
| Medium | Caller-owned streams were always closed with no ownership option. | Borrowed streams stay open; `:close-input? true` opts in. Success/failure ownership tests. |
| Medium | String conversion could interpret URLs instead of only file paths. | Strings are converted through `File`; remote content requires an explicit stream. Regression verifies URL-like input is treated as a local path. |
| Medium | Upload maps without `:tempfile` were silently ignored; byte-array stores and non-vector repeated uploads were uncovered. | Ring byte stores, repeated fields, field selection and all-upload scanning; malformed maps fail closed. |
| Medium | JSON escaping missed control characters U+0000–U+001F. | Every control character is escaped. |
| Medium | Typoed mock modes silently returned clean scans. | Unknown mock modes throw. |
| Medium | The default tests appeared successful even when real ClamAV was never tested. | Separate deterministic socket suite and explicit integration suite; missing daemon fails integration. |
| Medium | Compose exposed unauthenticated clamd on every interface, forced amd64, and tested a nonexistent file as health check. | Bind localhost, remove forced emulation, pin a configurable image version, inherit the official PING health check. |
| Performance | 2 KiB payloads, separate header writes, tiny repeatedly allocated response buffers, no reusable session/batch API. | Larger combined frames, reusable session buffers, bounded parallel batch scheduling, benchmark with the old backend retained only as an optional dev dependency. |

The backend findings were verified from the locally resolved 2.1.2 JAR using `javap -c -p`, including `InStream.send`, `Command.send`, and `Command.readResponse`. Replacing it is an intentional API implementation change; [migration notes](MIGRATION.md) describe compatibility implications.

## ClamAV capability coverage

| Capability | API / boundary |
| --- | --- |
| Content scanning (`INSTREAM`) | `scan!`: File, Path, local path String, byte[], InputStream, custom Scannable |
| Daemon file/directory scans | `scan-path!` with SCAN, CONTSCAN, MULTISCAN, ALLMATCHSCAN |
| Health and introspection | `ping!`, `version!`, `commands!`, `stats!` |
| Database reload / self-check | `reload!`, version-dependent `self-check!`; no signature download |
| Daemon shutdown | Explicit `shutdown!`; never invoked as part of ordinary scanning |
| Reusable transport (`IDSESSION`, `END`) | Closeable session with serialized single-response requests and ID validation |
| Parallel local uploads | Ordered `scan-many!` with bounded independent connections |
| TCP and Unix sockets | Both implemented using the JDK |
| File descriptor passing (`FILDES`) | Not implemented: the standard JDK does not expose the required Unix ancillary-data interface. Use INSTREAM or a daemon-visible path. |
| Session pipelining / multiline session commands | Not implemented. One request per session at a time; use independent batch connections for concurrency. |
| Legacy STREAM / SESSION, removed detection statistics | Not exposed; use current commands. |
| Archives, document formats, heuristics, PUA, recursion/expansion limits | Executed/configured by clamd/libclamav; no per-request engine configuration mechanism in the socket API. |
| FreshClam, signature management, on-access scanning, mail filtering | Separate ClamAV components, outside this daemon-client library. |
| Quarantine / deletion | Application responsibility; scans never move or delete files. |

Coverage was checked against the [official protocol guide](https://docs.clamav.net/manual/Usage/ClamdProtocol.html) and [daemon man page](https://github.com/Cisco-Talos/clamav/blob/main/docs/man/clamd.8.in). The feature boundary follows the [ClamAV scanning documentation](https://docs.clamav.net/manual/Usage/Scanning.html). SELFCHECK acknowledgements were checked in [upstream session.c](https://github.com/Cisco-Talos/clamav/blob/main/clamd/session.c). The image health check comes from the [official Dockerfile](https://github.com/Cisco-Talos/clamav-docker/blob/main/clamav/1.4/alpine/Dockerfile).

## Verification

- **35 tests / 229 assertions passed on both JDK 17 and JDK 21**, with zero failures. `clj-kondo --lint src test dev` reported zero warnings/errors, and Compose configuration validation passed.
- Deterministic tests use real TCP/Unix sockets and an independently implemented test server: frame lengths, CRC, UTF-8 fragmentation, truncation, early replies, size limits, deadlines, session ordering, stream ownership, batch scheduling and middleware rejection.
- Real ClamAV **1.4.6** integration passed over TCP and Unix sockets (**12 assertions each**): clean bytes, EICAR bytes/stream, ZIP containing EICAR, reusable session and parallel batches. The test daemon used a minimal local EICAR hash signature database, not the full production signature database; these tests establish protocol/engine integration, not detection coverage.
- SCAN, CONTSCAN, MULTISCAN and ALLMATCHSCAN were also exercised against a real clean daemon-visible directory. This release reports `UNKNOWN COMMAND` for SELFCHECK; that rejection is preserved, and both newer acknowledgements are covered by protocol fixtures.
- The official macOS package was downloaded to `/tmp`, authenticated with the Cisco Talos detached GPG signature, extracted and locally relocated for testing. No system-wide ClamAV installation or production daemon configuration was changed. RELOAD and SHUTDOWN were also acknowledged by this daemon; it was stopped after verification.
- Docker's daemon was unresponsive locally. Compose is validated as configuration; CI includes the Docker-backed integration job, which still needs its first hosted run.
- Measurements and limitations are in [PERFORMANCE.md](PERFORMANCE.md); transport throughput is not antivirus-engine throughput.

## Remaining limits

This is a daemon client, not a complete replacement for all ClamAV programs. FILDES, native embedded libclamav, fully pipelined sessions, automatic failover, and asynchronous Ring handlers are intentionally not claimed. DNS resolution, caller-controlled blocking source reads, and session lock acquisition are outside the I/O deadline. The eager batch API retains one result per input. A session's request failures require a fresh session; there is no implicit retry of uncertain scans.

A client cannot guarantee complete archive inspection when daemon policies skip content. Configure engine size/recursion limits, `AlertExceedsMax`, trusted networking and signature updates at the deployment level. See the upstream documentation and [README](../README.md) for these operational boundaries.
