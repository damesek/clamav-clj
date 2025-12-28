(ns clj-clamav.protocol
  (:require [clojure.java.io :as io])
  (:import [java.io InputStream File]))

(defprotocol Scannable
  (as-input-stream [this] "Returns an InputStream for the object to be scanned."))

(extend-protocol Scannable
  InputStream
  (as-input-stream [this] this)

  File
  (as-input-stream [this] (io/input-stream this))

  String
  (as-input-stream [this] (io/input-stream this)))

;; Byte array support
(extend (Class/forName "[B")
  Scannable
  {:as-input-stream (fn [this] (io/input-stream this))})