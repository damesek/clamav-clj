(ns clj-clamav.transport
  "Internal, bounded NIO transport. JDK 17+; no native or third-party dependencies."
  (:require [clojure.string :as str])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream Closeable InputStream]
           [java.net InetSocketAddress StandardProtocolFamily StandardSocketOptions UnixDomainSocketAddress]
           [java.nio ByteBuffer]
           [java.nio.channels SelectionKey Selector SocketChannel]
           [java.nio.charset StandardCharsets]))

(set! *warn-on-reflection* true)

(def defaults
  {:host "localhost" :port 3310 :connect-timeout-ms 3000 :timeout-ms 60000
   :chunk-size 65536 :max-stream-bytes (* 25 1024 1024)
   :max-response-bytes (* 4 1024 1024) :max-command-bytes 4096})

(defn config [opts]
  (let [c (merge defaults opts)]
    (doseq [[k upper] [[:port 65535] [:connect-timeout-ms Integer/MAX_VALUE]
                      [:timeout-ms Integer/MAX_VALUE] [:chunk-size (* 16 1024 1024)]
                      [:max-stream-bytes Long/MAX_VALUE] [:max-response-bytes Integer/MAX_VALUE]
                      [:max-command-bytes Integer/MAX_VALUE]]]
      (when-not (and (integer? (k c)) (<= 1 (k c) upper))
        (throw (ex-info (str "Invalid " k) {:type :invalid-options :option k :value (k c)}))))
    (when-not (and (string? (:host c)) (not (str/blank? (:host c))))
      (throw (ex-info "Invalid :host" {:type :invalid-options :option :host})))
    (when (and (contains? c :socket-path)
               (not (and (string? (:socket-path c)) (not (str/blank? (:socket-path c))))))
      (throw (ex-info "Invalid :socket-path" {:type :invalid-options :option :socket-path})))
    c))

(defn- deadline [ms] (+ (System/nanoTime) (* (long ms) 1000000)))

(defn- check-deadline! [until phase]
  (when (.isInterrupted (Thread/currentThread))
    (throw (ex-info "ClamAV operation interrupted" {:type :interrupted :phase phase})))
  (let [remaining (- (long until) (System/nanoTime))]
    (when (<= remaining 0)
      (throw (ex-info "ClamAV operation timed out" {:type :timeout :phase phase})))
    (max 1 (quot (+ remaining 999999) 1000000))))

(defrecord Connection [^SocketChannel channel ^Selector selector options scratch upload-buffer]
  Closeable
  (close [_]
    (try (.close channel) (finally (.close selector)))))

(defn- await-ready! [{:keys [^SocketChannel channel ^Selector selector]} ops until phase]
  (let [ms (check-deadline! until phase)]
    (.interestOps (.keyFor channel selector) (int ops))
    (.select selector (long ms))
    (.clear (.selectedKeys selector))))

(defn open! [options]
  ;; Name resolution is performed by the JVM and is outside the connect timeout.
  (let [address (if-let [path (:socket-path options)]
                  (UnixDomainSocketAddress/of ^String path)
                  (InetSocketAddress. ^String (:host options) (int (:port options))))
        channel (if (:socket-path options)
                  (SocketChannel/open StandardProtocolFamily/UNIX)
                  (SocketChannel/open))]
    (try
      (let [selector (Selector/open)
            c (->Connection channel selector options (ByteBuffer/allocate 8192) (atom nil))]
        (try
          (.configureBlocking channel false)
          (when-not (:socket-path options)
            (.setOption channel StandardSocketOptions/TCP_NODELAY true))
          (.register channel selector SelectionKey/OP_CONNECT)
          (let [until (deadline (:connect-timeout-ms options))]
            (when-not (.connect channel address)
              (loop []
                (when-not (.finishConnect channel)
                  (await-ready! c SelectionKey/OP_CONNECT until :connect)
                  (recur)))))
          c
          (catch Throwable t (.close ^Closeable c) (throw t))))
      (catch Throwable t (.close channel) (throw t)))))

(defn- read-available! [c ^ByteArrayOutputStream received ^ByteBuffer scratch]
  (.clear scratch)
  (let [n (.read ^SocketChannel (:channel c) scratch)]
    (when (pos? n)
      (when (> (+ (.size received) n) (:max-response-bytes (:options c)))
        (throw (ex-info "ClamAV response exceeds limit" {:type :response-too-large})))
      (.write received (.array scratch) 0 n))
    n))

(defn- write-all! [c ^ByteBuffer buffer until received scratch]
  (loop []
    (when (.hasRemaining buffer)
      (check-deadline! until :write)
      ;; Drain early replies even while uploading: a daemon rejecting an oversized
      ;; stream must not deadlock against a client blocked in send().
      (let [n (read-available! c received scratch)]
        (when (or (pos? n) (neg? n))
          (throw (ex-info "ClamAV replied before upload completed" {:type ::early-response}))))
      (when (zero? (.write ^SocketChannel (:channel c) buffer))
        (await-ready! c (bit-or SelectionKey/OP_READ SelectionKey/OP_WRITE) until :write))
      (recur))))

(defn- command-buffer [c command]
  (when (str/includes? command "\u0000")
    (throw (ex-info "NUL is not allowed in a command" {:type :invalid-command})))
  (let [bytes (.getBytes (str "z" command "\u0000") StandardCharsets/UTF_8)]
    (when (> (alength bytes) (:max-command-bytes (:options c)))
      (throw (ex-info "ClamAV command exceeds limit" {:type :command-too-large})))
    (ByteBuffer/wrap bytes)))

(defn- upload! [c ^InputStream input until received scratch]
  ;; One reusable buffer contains both header and payload; one write per full chunk.
  (let [{:keys [chunk-size max-stream-bytes]} (:options c)
        chunk-size (int (if (instance? ByteArrayInputStream input)
                          (min chunk-size (max 1 (.available input))) chunk-size))
        ^ByteBuffer previous @(:upload-buffer c)
        ^ByteBuffer buffer (if (and previous (>= (.capacity previous) (+ 4 chunk-size)))
                             previous
                             (let [buffer (ByteBuffer/allocate (+ 4 chunk-size))]
                               (reset! (:upload-buffer c) buffer)
                               buffer))
        bytes (.array buffer)]
    (loop [total 0]
      (check-deadline! until :input)
      (let [n (.read input bytes 4 (int chunk-size))
            n (if (zero? n)
                (let [b (.read input)]
                  (if (neg? b) -1 (do (aset-byte bytes 4 (unchecked-byte b)) 1)))
                n)]
        (if (neg? n)
          (do
            (.clear buffer)
            (.putInt buffer 0)
            (.flip buffer)
            (write-all! c buffer until received scratch))
          (let [total (+ total n)]
            (when (> total max-stream-bytes)
              (throw (ex-info "Input exceeds :max-stream-bytes"
                              {:type :stream-too-large :limit max-stream-bytes :bytes-read total})))
            (.clear buffer)
            (.putInt buffer n)
            (.position buffer (int (+ 4 n)))
            (.flip buffer)
            (write-all! c buffer until received scratch)
            (recur (long total))))))))

(defn- read-reply! [c until ^ByteArrayOutputStream received scratch session-id stop-at-record?]
  (let [initial (.toByteArray received)]
    (loop [terminated? (and (pos? (alength initial))
                           (zero? (aget initial (dec (alength initial)))))]
      (when-not (and (or session-id stop-at-record?) terminated?)
        (check-deadline! until :read)
        (let [n (read-available! c received scratch)]
          (when-not (neg? n)
            (when (zero? n) (await-ready! c SelectionKey/OP_READ until :read))
            (recur (and (pos? n) (zero? (aget (.array ^ByteBuffer scratch) (dec n)))))))))
    (let [bytes (.toByteArray received)]
      (when (and (pos? (alength bytes)) (not (zero? (aget bytes (dec (alength bytes))))))
        (throw (ex-info "Truncated ClamAV response" {:type :invalid-response})))
      (let [text (str (.decode (.newDecoder StandardCharsets/UTF_8) (ByteBuffer/wrap bytes)))
            records (if (empty? text) [] (vec (butlast (str/split text #"\x00" -1))))]
        (if session-id
          (let [prefix (str session-id ": ")]
            (when-not (and (= 1 (count records)) (str/starts-with? (first records) prefix))
              (throw (ex-info "Unexpected ClamAV session response"
                              {:type :invalid-response :request-id session-id :replies records})))
            [(subs (first records) (count prefix))])
          records)))))

(defn request!
  "Execute one request on an exclusively held connection. Returns reply records."
  [c command input session-id]
  (let [until (deadline (:timeout-ms (:options c)))
        received (ByteArrayOutputStream.)
        scratch (:scratch c)
        early? (try
                 (write-all! c (command-buffer c command) until received scratch)
                 (when input (upload! c input until received scratch))
                 false
                 (catch clojure.lang.ExceptionInfo e
                   (if (= ::early-response (:type (ex-data e))) true (throw e))))
        records (read-reply! c until received scratch session-id early?)]
    (when early?
      ;; Never accept an early OK: the daemon has not received the complete input.
      (throw (ex-info "ClamAV rejected an incomplete request"
                      {:type :incomplete-request :replies records})))
    records))

(defn send-control! [c command]
  (write-all! c (command-buffer c command) (deadline (:timeout-ms (:options c)))
              (ByteArrayOutputStream.) (:scratch c)))
