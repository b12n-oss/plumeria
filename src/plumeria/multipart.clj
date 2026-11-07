(ns plumeria.multipart
  "multipart/form-data uploads (F.17), shaped like Ring's
  ring.middleware.multipart-params, whose commons-fileupload doesn't run on
  Jolt. wrap-multipart-params adds :multipart-params (string keys, a repeated
  name collecting into a vector) and merges them into :params.

  The body is parsed with jolt-lang/multipart's incremental parser (RFC 7578,
  Apache-2.0), fed 64 KB at a time, and each file part is spooled as it
  arrives: in memory up to :memory-threshold, then to a temp file. Temp files
  are deleted once the handler returns, or answers in async mode."
  (:require [clojure.string :as str]
            [multipart.core :as mp])
  (:import (java.io ByteArrayInputStream ByteArrayOutputStream File FileInputStream
                    FileOutputStream InputStream OutputStream)))

(def ^:private ^:const CHUNK 65536)

;; ---- stores (Ring's shape: a fn of {:filename :content-type :stream}) ---------

(defn- copy! [^InputStream in ^OutputStream out]
  (let [buf (byte-array CHUNK)]
    (loop [n 0]
      (let [r (.read in buf)]
        (if (pos? r) (do (.write out buf 0 r) (recur (+ n r))) n)))))

(defn temp-file-store
  "A store that writes each upload to a temp file: {:filename :content-type
  :tempfile :size}. The default. The file is deleted once the handler has
  answered; copy it to keep it."
  ([] (temp-file-store {}))
  ([_opts]
   (with-meta
     (fn [{:keys [filename content-type ^InputStream stream]}]
       (let [f (File/createTempFile "plumeria-upload" ".part")
             n (with-open [o (FileOutputStream. f)] (copy! stream o))]
         {:filename filename :content-type content-type :tempfile f :size n}))
     {::temp-file-store true})))

(defn byte-array-store
  "A store that keeps each upload in memory: {:filename :content-type :bytes}."
  ([] (byte-array-store {}))
  ([_opts]
   (fn [{:keys [filename content-type ^InputStream stream]}]
     (let [out (ByteArrayOutputStream.)]
       (copy! stream out)
       {:filename filename :content-type content-type :bytes (.toByteArray out)}))))

(defn content-too-large-handler
  "Ring's default :error-handler: 413."
  ([_request] {:status 413 :headers {"Content-Type" "text/plain"} :body "Request Entity Too Large"})
  ([request respond _raise] (respond (content-too-large-handler request))))

;; ---- spooling a part ----------------------------------------------------------

(defn- spool [] (atom {:mem (ByteArrayOutputStream.) :file nil :out nil :size 0}))

(defn- spool-write! [sp ^bytes b threshold temps]
  (let [{:keys [^ByteArrayOutputStream mem ^OutputStream out size]} @sp
        size (+ size (alength b))]
    (cond
      out (.write out b)
      (> size threshold)
      (let [f (File/createTempFile "plumeria-upload" ".part")
            o (FileOutputStream. f)]
        (swap! temps conj f)
        (.write o (.toByteArray mem))
        (.write o b)
        (swap! sp assoc :mem nil :file f :out o))
      :else (.write mem b))
    (swap! sp assoc :size size)))

(defn- spool-finish!
  "Close the spool: [bytes-or-nil file-or-nil size]."
  [sp]
  (let [{:keys [^ByteArrayOutputStream mem ^OutputStream out file size]} @sp]
    (when out (.close out))
    [(when mem (.toByteArray mem)) file size]))

;; ---- parsing ------------------------------------------------------------------

(defn- boundary [content-type]
  (let [[primary opts] (mp/parse-options-header (str content-type))]
    (when (= "multipart/form-data" (str/lower-case (str primary)))
      (let [b (get opts "boundary")]
        (when-not (str/blank? b) b)))))

(defn- multipart? [req]
  (boolean (some-> (get-in req [:headers "content-type"]) str/lower-case
                   (str/starts-with? "multipart/form-data"))))

(defn- fail [kind msg] (throw (ex-info msg {::fail kind})))

(defn- add-param [m k v]
  (if-let [old (get m k)]
    (assoc m k (if (vector? old) (conj old v) [old v]))
    (assoc m k v)))

(defn- decode [^bytes b charset]
  (String. b ^String charset))

(defn- parse!
  "Parse req's multipart body into a params map, storing files with
  `store`. Throws ex-info with ::fail :too-large or :bad."
  [req {:keys [store encoding fallback-encoding max-file-size max-file-count
               max-field-size max-parts memory-threshold]} temps]
  (let [b (or (boundary (get-in req [:headers "content-type"])) (fail :bad "no boundary"))
        ^InputStream in (or (:body req) (ByteArrayInputStream. (byte-array 0)))
        buf (byte-array CHUNK)
        default-store? (::temp-file-store (meta store))
        parser (try (mp/make-parser b {:max-segment-count max-parts})
                    (catch Throwable e (fail :bad (.getMessage e))))
        ;; parts in order: {:name :filename :content-type :charset :spool}
        finish-part
        (fn [files {:keys [name filename content-type charset sp] :as part}]
          (let [[bytes ^File file size] (spool-finish! sp)]
            (if (nil? filename)
              [files (assoc part :value-bytes (or bytes (java.nio.file.Files/readAllBytes (.toPath file))))]
              (let [files (inc files)]
                (when (and max-file-count (> files max-file-count)) (fail :too-large "too many files"))
                [files
                 (assoc part :value
                        (if default-store?
                          (let [f (or file (let [f (File/createTempFile "plumeria-upload" ".part")]
                                             (swap! temps conj f)
                                             (with-open [o (FileOutputStream. f)] (.write o ^bytes bytes))
                                             f))]
                            {:filename filename :content-type content-type :tempfile f :size size})
                          (with-open [s (if file (FileInputStream. file) (ByteArrayInputStream. bytes))]
                            (store {:filename filename :content-type content-type :stream s}))))]))))]
    (loop [parser parser parts [] cur nil files 0 eof? false]
      (let [n (if eof? -1 (.read in buf))
            chunk (if (pos? n) (java.util.Arrays/copyOf buf n) (byte-array 0))
            [parser evs] (try (mp/parse-chunk parser chunk)
                              (catch clojure.lang.ExceptionInfo e (fail :bad (.getMessage e)))
                              (catch Throwable e (fail :bad (str e))))
            [parts cur files]
            (reduce
             (fn [[parts cur files] [kind x]]
               (case kind
                 :segment [parts {:name (:name x) :filename (:filename x)
                                  :content-type (:content-type x) :charset (:charset x)
                                  :sp (spool)}
                           files]
                 :body (let [limit (if (:filename cur) max-file-size max-field-size)
                             size (+ (:size @(:sp cur)) (alength ^bytes x))]
                         (when (and limit (> size limit)) (fail :too-large "part too large"))
                         ;; a field never spills to disk: it ends up a String
                         (spool-write! (:sp cur) x (if (:filename cur) memory-threshold Long/MAX_VALUE) temps)
                         [parts cur files])
                 :end (let [[files done] (finish-part files cur)]
                        [(conj parts done) nil files])))
             [parts cur files] evs)]
        (if (or (pos? n) (and (not eof?) (zero? n)))
          (recur parser parts cur files false)
          (if eof?
            (let [charset (or encoding
                              (some #(when (= "_charset_" (:name %)) (some-> (:value-bytes %) (decode "US-ASCII") str/trim))
                                    parts)
                              fallback-encoding)]
              (reduce (fn [m {:keys [name filename value value-bytes] :as part}]
                        (cond
                          (nil? name) m
                          (nil? filename) (add-param m name (decode value-bytes (or (:charset part) charset)))
                          :else (add-param m name value)))
                      {} parts))
            ;; the stream ended: one empty chunk closes the parser (an
            ;; incomplete body throws there)
            (recur parser parts cur files true)))))))

(defn- prepare
  "Answer [:ok request-with-params] / [:too-large] / [:bad] for a multipart
  request, filling `temps` with the temp files to delete."
  [req opts temps]
  (try
    (let [params (parse! req opts temps)]
      [:ok (-> req
               (assoc :multipart-params params)
               (update :params #(merge % params)))])
    (catch clojure.lang.ExceptionInfo e
      (case (::fail (ex-data e))
        :too-large [:too-large]
        :bad [:bad]
        (throw e)))))

(defn- delete-all! [temps]
  (doseq [^File f @temps] (try (.delete f) (catch Throwable _ nil))))

(def ^:private bad-request
  {:status 400 :headers {"Content-Type" "text/plain"} :body "bad request"})

(defn wrap-multipart-params
  "Ring middleware: parse a multipart/form-data body into :multipart-params
  and merge it into :params. Options (Ring's, where they apply):
    :encoding          charset for every text field (else the part's own,
                       then an HTML5 _charset_ field, then :fallback-encoding)
    :fallback-encoding default \"UTF-8\"
    :store             a fn of {:filename :content-type :stream}; default
                       (temp-file-store), or (byte-array-store)
    :max-file-size     bytes per file (checked as they arrive)
    :max-file-count    files per request
    :error-handler     answer for a limit, default content-too-large-handler
                       (413); a 3-arity in async mode
  and plumeria's :max-field-size (bytes per text field, default 1 MiB),
  :max-parts (default 1000) and :memory-threshold (bytes of a file kept in
  memory before it goes to a temp file, default 65536). A malformed body, or
  one without the closing delimiter, is 400. Temp files are deleted once the
  handler answers. Both Ring arities (F.13b)."
  ([handler] (wrap-multipart-params handler {}))
  ([handler opts]
   (let [opts (merge {:fallback-encoding "UTF-8" :max-field-size 1048576 :max-parts 1000
                      :memory-threshold 65536 :store (temp-file-store)
                      :error-handler content-too-large-handler}
                     opts)
         err  (:error-handler opts)]
     (fn
       ([req]
        (if-not (multipart? req)
          (handler req)
          (let [temps (atom [])]
            (try
              (let [[k r] (prepare req opts temps)]
                (case k :ok (handler r) :too-large (err req) :bad bad-request))
              (finally (delete-all! temps))))))
       ([req respond raise]
        (if-not (multipart? req)
          (handler req respond raise)
          (let [temps (atom [])
                done  (fn [f] (fn [x] (delete-all! temps) (f x)))
                [k r] (try (prepare req opts temps)
                           (catch Throwable e (delete-all! temps) (raise e) [::raised]))]
            (case k
              :ok (try (handler r (done respond) (done raise))
                       (catch Throwable e ((done raise) e)))
              :too-large (do (delete-all! temps) (err req respond raise))
              :bad (do (delete-all! temps) (respond bad-request))
              ::raised nil))))))))
