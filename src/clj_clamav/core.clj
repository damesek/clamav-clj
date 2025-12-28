(ns clj-clamav.core
  (:require [clj-clamav.protocol :as proto])
  (:import [xyz.capybara.clamav ClamavClient]
           [xyz.capybara.clamav.commands.scan.result ScanResult$OK ScanResult$VirusFound]))

(def ^:dynamic *client* 
  "The current ClamAV client instance. Can be bound for testing or specific configurations."
  nil)

(def ^:dynamic *mock-mode*
  "If set to a keyword or map, scan! and ping! will behave in mock mode.
   Values:
   :clean    -> scan! returns {:status :ok}
   :infected -> scan! returns {:status :infected :viruses [\"MOCK-TEST-VIRUS\"]}
   :fail     -> scan! returns {:status :error :message \"Mock error\"}
   {:status ...} -> returns the map literal.
   
   ping! returns true in mock mode unless *mock-mode* is set to :down."
  nil)

(defn client
  "Creates a new ClamAV client.
   Options:
   :host - The ClamAV host (default: \"localhost\")
   :port - The ClamAV port (default: 3310)"
  [{:keys [host port] :or {host "localhost" port 3310}}]
  (ClamavClient. host port))

(defn- parse-result [result]
  (cond
    (instance? ScanResult$OK result)
    {:status :ok}

    (instance? ScanResult$VirusFound result)
    {:status :infected
     ;; getFoundViruses returns Map<String, Collection<String>>
     ;; We flatten the values to get a list of all viruses found.
     :viruses (vec (mapcat val (.getFoundViruses result)))}

    :else
    {:status :error :message (str "Unknown result type: " (type result))}))

(defn scan!
  "Scans the input for viruses.
   Input must satisfy clj-clamav.protocol/Scannable (File, InputStream, String path, byte[]).
   
   Options:
   :client - Explicit client instance. If not provided, looks for *client* or creates a default one."
  ([input] (scan! input {}))
  ([input opts]
   (if *mock-mode*
     (case *mock-mode*
       :clean    {:status :ok}
       :infected {:status :infected :viruses ["MOCK-TEST-VIRUS"]}
       :fail     {:status :error :message "Mock error"}
       :down     {:status :error :message "Mock: ClamAV is down"}
       (if (map? *mock-mode*) *mock-mode* {:status :ok}))
     (let [c (or (:client opts) *client* (client opts))] 
       (with-open [in (proto/as-input-stream input)]
         (parse-result (.scan c in)))))))

(defn ping!
  "Checks if the ClamAV server is available."
  ([] (ping! {}))
  ([opts]
   (if *mock-mode*
     (not= *mock-mode* :down)
     (let [c (or (:client opts) *client* (client opts))]
       (try
         (.ping c)
         true
         (catch Exception _ false))))))
