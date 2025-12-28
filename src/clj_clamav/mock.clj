(ns clj-clamav.mock
  (:require [clj-clamav.core :as clam]))

(defmacro with-clamav
  "Executes body with ClamAV in mock mode.
   mode can be: :clean, :infected, :fail, :down or a map like {:status :infected ...}"
  [mode & body]
  `(binding [clam/*mock-mode* ~mode]
     ~@body))
