(ns clj-clamav.test-server
  "A real loopback/Unix socket fixture, independent of the client's wire implementation."
  (:require [clojure.test :as test])
  (:import [java.io ByteArrayOutputStream DataInputStream OutputStream EOFException IOException]
           [java.net InetSocketAddress StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio.channels Channels ServerSocketChannel SocketChannel]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files Paths]
           [java.util.concurrent Executors ExecutorService TimeUnit]
           [java.util.zip CRC32]))

(defn read-command [^DataInputStream in]
  (let [first-byte (.read in)]
    (when-not (= -1 first-byte)
      (let [bytes (ByteArrayOutputStream.) terminator (if (= first-byte (int \n)) 10 0)]
        (.write bytes first-byte)
        (loop []
          (let [b (.read in)]
            (cond
              (= -1 b) (throw (EOFException.))
              (= terminator b) (.toString bytes "UTF-8")
              :else (do (.write bytes b) (recur)))))))))

(defn read-upload [^DataInputStream in]
  (let [buffer (byte-array 8192) crc (CRC32.)]
    (loop [size 0 chunks 0]
      (let [n (.readInt in)]
        (when (neg? n) (throw (ex-info "Invalid upload chunk" {:length n})))
        (if (zero? n)
          {:size size :chunks chunks :crc (.getValue crc)}
          (do
            (loop [remaining n]
              (when (pos? remaining)
                (let [n (min remaining (alength buffer))]
                  (.readFully in buffer 0 n)
                  (.update crc buffer 0 n)
                  (recur (- remaining n)))))
            (recur (+ size n) (inc chunks))))))))

(defn reply!
  ([out records] (reply! out records Integer/MAX_VALUE))
  ([^OutputStream out records fragment-size]
   (doseq [record records]
     (let [data (.getBytes (str record "\u0000") StandardCharsets/UTF_8)]
       (loop [offset 0]
         (when (< offset (alength data))
           (let [n (min fragment-size (- (alength data) offset))]
             (.write out data offset n)
             (.flush out)
             (recur (+ offset n)))))))))

(defn start!
  ([handler] (start! handler {}))
  ([handler {:keys [socket-path allow-disconnect?]}]
   (let [server (if socket-path (ServerSocketChannel/open StandardProtocolFamily/UNIX)
                    (ServerSocketChannel/open))
         address (if socket-path (UnixDomainSocketAddress/of ^String socket-path)
                     (InetSocketAddress. "127.0.0.1" 0))
         _ (.bind server address)
         pool (Executors/newCachedThreadPool)
         active (atom #{}) errors (atom []) accepted (atom 0)
         worker (bound-fn []
                  (try
                    (while (.isOpen server)
                      (let [channel (.accept server)]
                        (swap! accepted inc)
                        (swap! active conj channel)
                        (.submit ^ExecutorService pool ^Runnable
                                 (bound-fn []
                                   (try
                                     (with-open [^SocketChannel channel channel]
                                       (handler {:channel channel
                                                 :in (DataInputStream. (Channels/newInputStream channel))
                                                 :out (Channels/newOutputStream channel)}))
                                     (catch Throwable e
                                       (when-not (and allow-disconnect? (instance? IOException e))
                                         (swap! errors conj e)))
                                     (finally (swap! active disj channel)))))))
                    (catch java.nio.channels.AsynchronousCloseException _)))
         thread (doto (Thread. ^Runnable worker "clamav-test-accept") (.setDaemon true) (.start))]
     {:opts (if socket-path {:socket-path socket-path}
                {:host "127.0.0.1" :port (.getPort ^InetSocketAddress (.getLocalAddress server))})
      :accepted accepted :errors errors
      :stop (fn []
              (.close server)
              (doseq [^SocketChannel c @active] (.close c))
              (.shutdownNow ^ExecutorService pool)
              (.awaitTermination ^ExecutorService pool 2 TimeUnit/SECONDS)
              (.join thread 2000)
              (when socket-path (Files/deleteIfExists (Paths/get socket-path (make-array String 0)))))})))

(defmacro with-server [[name handler & [opts]] & body]
  `(let [~name (start! ~handler ~(or opts {}))]
     (try ~@body
          (finally
            ((:stop ~name))
            (test/is (empty? @(:errors ~name)) (pr-str @(:errors ~name)))))))

(defn scanning-handler
  "Handle both standalone scans and serial IDSESSION requests. callback sees upload metadata."
  [callback]
  (fn [{:keys [in out]}]
    (loop [session? false id 1]
      (when-let [command (read-command in)]
        (case (str "z" (subs command 1))
          "zIDSESSION" (recur true 1)
          "zEND" nil
          (let [records (case (str "z" (subs command 1))
                          "zINSTREAM" (callback (read-upload in))
                          "zPING" ["PONG"]
                          "zVERSION" ["ClamAV test/123/test"]
                          "zVERSIONCOMMANDS" ["ClamAV test/123/test| COMMANDS: INSTREAM PING VERSION IDSESSION END"]
                          ["UNKNOWN COMMAND"])]
            (if (.startsWith ^String command "n")
              (doseq [record records]
                (.write ^OutputStream out (.getBytes (str record "\n") StandardCharsets/UTF_8)))
              (reply! out (if session? (map #(str id ": " %) records) records)))
            (when session? (recur true (inc id)))))))))
