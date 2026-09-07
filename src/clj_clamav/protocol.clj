(ns clj-clamav.protocol
  (:require [clojure.java.io :as io])
  (:import [java.io ByteArrayInputStream InputStream File]
           [java.nio.file Files Path OpenOption]))

(defprotocol Scannable
  (as-input-stream [this] "Open an InputStream. Implementations must return readable bytes."))

(extend-protocol Scannable
  InputStream
  (as-input-stream [this] this)
  File
  (as-input-stream [this] (io/input-stream this))
  String
  ;; A String is always a local file path, never a URL.
  (as-input-stream [this] (io/input-stream (File. this)))
  Path
  (as-input-stream [this] (Files/newInputStream this (make-array OpenOption 0))))

(extend (Class/forName "[B") Scannable
  {:as-input-stream (fn [this] (ByteArrayInputStream. this))})

(defn replayable?
  "True only for built-in inputs that can safely be reopened for a retry."
  [input]
  (or (instance? File input) (instance? Path input) (string? input) (bytes? input)))
