# ClamAV-CLJ

An idiomatic, modern Clojure wrapper for ClamAV.

It provides a simple API to scan files, streams, or byte arrays for viruses, includes a **Ring Middleware** for automatic file upload scanning, and offers a **Mock mode** for easy testing without a running ClamAV instance.

## Features

- 🛡️ **Ring Middleware**: Drop-in protection for file uploads.
- 🧪 **Mock Mode**: Test your application logic without running ClamAV (supports clean, infected, and error simulation).
- 🔌 **Polymorphic Input**: Scan `java.io.File`, `java.io.InputStream`, `byte[]`, or file paths (`String`) seamlessly.
- ☕ **Stable Backend**: Built on top of the `xyz.capybara/clamav-client` Java library.

## Prerequisites

You need a running ClamAV server listening on a TCP port (default: 3310).

### Docker (Recommended)

```bash
# Start ClamAV using the included Docker Compose file
docker compose -f docker/docker-compose.yml up -d
```

## Installation

Add the following to your `deps.edn`:

```clojure
{:deps {local/clj-clamav {:local/root "."}}} 
;; Or if hosted on git:
;; io.github.username/clj-clamav {:git/tag "..." :git/sha "..."}
```

## Usage

### 1. Core API

The core namespace provides `scan!` and `ping!`.

```clojure
(ns my-app.core
  (:require [clj-clamav.core :as clam]))

;; Check connection
(clam/ping!) ;; => true

;; Scan a file path
(clam/scan! "path/to/file.txt") 
;; => {:status :ok}

;; Scan an InputStream or Byte Array
(clam/scan! my-input-stream)

;; Handling infected files
(clam/scan! infected-file) 
;; => {:status :infected
;;     :viruses ["Eicar-Test-Signature"]}
```

**Configuration:**
By default, it connects to `localhost:3310`. You can pass options:

```clojure
(clam/scan! file {:host "clamav-server" :port 3310})
```

### 2. Ring Middleware

Protect your endpoints automatically. If a virus is found, the middleware intercepts the request and returns a 400 Bad Request (customizable), so your handler never processes the infected file. If the scan fails (e.g., ClamAV is down), the middleware retries 3 times by default and then calls `:on-scan-error` (defaults to re-throwing).

```clojure
(ns my-app.server
  (:require [clj-clamav.middleware :as clam-mw]
            [ring.adapter.jetty :as jetty]))

(def app
  (-> my-handler
      ;; Scans the "file" field in multipart-params
      (clam-mw/wrap-virus-scan
        {:field "file"
         :scan-attempts 3
         :retry-delay-ms 0
         ;; Customize the virus response
         :on-virus (fn [_req viruses]
                    {:status 400
                     :headers {"Content-Type" "application/edn"}
                     :body (pr-str {:error "Virus found" :viruses viruses})})
         ;; Customize scan failures (after retries)
         :on-scan-error (fn [_req _ex]
                          {:status 503 :body "ClamAV unavailable"})})))
```

### 3. Testing (Mock Mode)

Don't let CI fail because ClamAV isn't running. Use the `mock` namespace.

```clojure
(ns my-app.test
  (:require [clojure.test :refer :all]
            [clj-clamav.core :as clam]
            [clj-clamav.mock :as mock]))

(deftest my-upload-test
  ;; Simulate a CLEAN scan
  (mock/with-clamav :clean
    (is (= {:status :ok} (clam/scan! "any-file"))))

  ;; Simulate an INFECTED file
  (mock/with-clamav :infected
    (let [result (clam/scan! "any-file")]
      (is (= :infected (:status result))))))
```

## Running Tests

✦ 1. Automated Tests (CLI)
This is the fastest way to verify functionality. Run the following command in the project root:


```bash
clj -M:test
```
This executes:
- Mock Tests (without network access).
- Protocol Tests (type conversions).
- Integration Tests (if Docker is running, it attempts to scan the EICAR test string and clean content).


✦ 2. Manual Tests (REPL)
If you prefer to test "manually," start a REPL:

```bash
clj
```

Then copy and paste the following commands sequentially:

```clojure

;; Load namespaces
(require '[clj-clamav.core :as clam])
(require '[clj-clamav.mock :as mock])

;; 1. Check connection (Docker must be running!)
(clam/ping!)
;; => true (if clamav is running), false (if not)

;; 2. Clean scan (scanning the README file itself)
(clam/scan! "README.md")
;; => {:status :ok}

;; 3. Virus scan (EICAR test string)
;; Warning: Do not write this string to a file, as your Mac's antivirus will delete it immediately!
;; This is why we send it as a byte array from memory.
(def eicar "X5O!P%@AP[4\\PZX54(P^)7CC)7}$EICAR-STANDARD-ANTIVIRUS-TEST-FILE!$H+H*")
(clam/scan! (.getBytes eicar))
;; => {:status :infected, :viruses ["Eicar-Test-Signature"]}
;; 4. Try Mock Mode (works even if Docker is stopped)

(mock/with-clamav :clean
  (clam/scan! "non-existent-file.txt"))
;; => {:status :ok}

```

Managing Docker
If you need to restart or stop the ClamAV server:
```bash
# Start (in detached mode)
docker compose -f docker/docker-compose.yml up -d

# Follow logs (to see incoming scan requests)
docker compose -f docker/docker-compose.yml logs -f

# Stop
docker compose -f docker/docker-compose.yml down
```

## License

Copyright © 2025
Distributed under the Eclipse Public License version 2.0.
