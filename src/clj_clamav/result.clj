(ns clj-clamav.result
  "Pure parsing of clamd scan replies. Unknown or incomplete replies fail closed."
  (:require [clojure.string :as str]))

(defn parse-record [line]
  (cond
    (re-matches #"(?s).+: OK" line)
    {:status :ok :path (subs line 0 (- (count line) 4))}

    (re-matches #"(?s).+: .+ FOUND" line)
    (let [[_ path virus] (re-matches #"(?s)(.+): (.+) FOUND" line)]
      {:status :infected :path path :viruses [virus]})

    (str/ends-with? line " ERROR")
    {:status :error :message (subs line 0 (- (count line) 6))}

    :else {:status :error :message (str "Unexpected ClamAV response: " (pr-str line))}))

(defn summarize [records]
  (let [results (mapv parse-record records)
        errors (filterv #(= :error (:status %)) results)
        viruses (vec (distinct (mapcat :viruses results)))]
    (cond
      (empty? records) {:status :error :message "Empty ClamAV response"}
      (seq errors) (cond-> {:status :error :message (str/join "; " (map :message errors))}
                     (seq viruses) (assoc :viruses viruses))
      (seq viruses) {:status :infected :viruses viruses}
      :else {:status :ok})))
