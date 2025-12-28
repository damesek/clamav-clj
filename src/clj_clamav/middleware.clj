(ns clj-clamav.middleware
  (:require [clj-clamav.core :as clam]))

(defn wrap-virus-scan
  "Ring middleware that scans a multipart file upload for viruses. 
   
   opts:
   :field     - The name of the multipart field to scan (default: "file").
   :on-virus  - A function (fn [req viruses]) that returns a response when a virus is found.
                Default: Returns 400 Bad Request with JSON body.
   :scan-opts - Options passed to clam/scan! (e.g., :client, :host, :port)."
  [handler & [{:keys [field on-virus scan-opts] 
               :or {field "file"
                    on-virus (fn [_ v] 
                               {:status 400 
                                :headers {"Content-Type" "application/json"}
                                :body (str "{\"error\": \"Virus found\", \"viruses\": " (pr-str v) "}")})}}]]
  (fn [req]
    (let [file-info (get-in req [:multipart-params field])]
      (if file-info
        (let [files (if (vector? file-info) file-info [file-info])
              valid-files (filter #(and (map? %) (:tempfile %)) files)]
          
          (loop [[f & rest] valid-files]
            (if f
              (let [result (clam/scan! (:tempfile f) scan-opts)]
                (if (= (:status result) :infected)
                  (on-virus req (:viruses result))
                  (recur rest)))
              (handler req))))
        (handler req)))))
