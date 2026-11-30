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

(def ^:dynamic ^:private *temps*
  "The current request's cleanup list, bound while the store runs, so a
  temp-file-store wrapped in another fn still has its file deleted."
  nil)

(defn temp-file-store
  "A store that writes each upload to a temp file: {:filename :content-type
  :tempfile :size}. The default. The file is deleted once the handler has
  answered; copy it to keep it."
  ([] (temp-file-store {}))
  ([_opts]
   (with-meta
     (fn [{:keys [filename content-type ^InputStream stream]}]
       (let [f (File/createTempFile "plumeria-upload" ".part")
             _ (when *temps* (swap! *temps* conj f))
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
        ;; the stream first: cleanup closes it before deleting the file, on
        ;; a failure that leaves the part unfinished
        (swap! temps conj o f)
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

(defn- form-data? [content-type]
  (= "multipart/form-data"
     (some-> (mp/parse-options-header (str content-type)) first str str/trim str/lower-case)))

(defn- boundary
  "The boundary, when it is one RFC 2046 5.1.1 allows: 1 to 70 of its
  characters, not ending in a space. A longer one is refused. (Before
  jolt-lang/multipart v0.1.2 the parser's search was also naive, and a
  4000-byte boundary took 27.7 s over 512 KiB; v0.1.2's is linear.)"
  [content-type]
  (let [[_ opts] (mp/parse-options-header (str content-type))
        b (get opts "boundary")]
    (when (and (string? b) (re-matches #"[0-9A-Za-z'()+_,\-./:=? ]{0,69}[0-9A-Za-z'()+_,\-./:=?]" b))
      b)))

(defn- multipart? [req] (form-data? (get-in req [:headers "content-type"])))

(defn- fail [kind msg] (throw (ex-info msg {::fail kind})))

(defn- add-param [m k v]
  (if-let [old (get m k)]
    (assoc m k (if (vector? old) (conj old v) [old v]))
    (assoc m k v)))

(defn- known-charset? [cs]
  (and (string? cs) (not (str/blank? cs))
       (try (String. (byte-array 0) ^String cs) true (catch Throwable _ false))))

(defn- decode [^bytes b charset]
  (String. b ^String charset))

(defn- parse-error? [e]
  (and (instance? clojure.lang.ExceptionInfo e) (mp/multipart-error? e)))

(defn- rethrow-parse
  "A parser's own error becomes a :bad failure; anything else propagates."
  [^Throwable e]
  (if (parse-error? e) (fail :bad (.getMessage e)) (throw e)))

(defn- make-parser! [b max-parts]
  (try (mp/make-parser b {:max-segment-count max-parts})
       (catch Throwable e (rethrow-parse e))))

(defn- parse-chunk! [parser chunk]
  (try (mp/parse-chunk parser chunk)
       (catch Throwable e (rethrow-parse e))))

(defn- start-part [x]
  {:name (:name x) :filename (:filename x)
   :content-type (:content-type x) :charset (:charset x)
   :sp (spool)})

(defn- file-value
  "The :value of a file part: the default store's temp-file map, or what
  the app's `store` fn answers for a stream over the part."
  [{:keys [store default-store? temps]} {:keys [filename content-type]} bytes ^File file size]
  (if default-store?
    (let [f (or file (let [f (File/createTempFile "plumeria-upload" ".part")]
                       (swap! temps conj f)
                       (with-open [o (FileOutputStream. f)] (.write o ^bytes bytes))
                       f))]
      {:filename filename :content-type content-type :tempfile f :size size})
    (with-open [s (if file (FileInputStream. file) (ByteArrayInputStream. bytes))]
      (binding [*temps* temps]
        (store {:filename filename :content-type content-type :stream s})))))

(defn- finish-part
  "Close a part's spool: [files part], with :value-bytes for a field and
  :value for a file, and the file count checked against :max-file-count."
  [{:keys [max-file-count] :as cfg} files {:keys [filename sp] :as part}]
  (let [[bytes ^File file size] (spool-finish! sp)]
    (if (nil? filename)
      [files (assoc part :value-bytes (or bytes (java.nio.file.Files/readAllBytes (.toPath file))))]
      (let [files (inc files)]
        (when (and max-file-count (> files max-file-count)) (fail :too-large "too many files"))
        [files (assoc part :value (file-value cfg part bytes file size))]))))

(defn- add-body
  "Check the limits for a body chunk of the current part, spool it, and
  answer the new total of field bytes."
  [{:keys [max-file-size max-field-size max-fields-size memory-threshold temps]} cur fields x]
  (let [file? (some? (:filename cur))
        limit (if file? max-file-size max-field-size)
        size (+ (:size @(:sp cur)) (alength ^bytes x))
        fields (if file? fields (+ fields (alength ^bytes x)))]
    (when (and limit (> size limit)) (fail :too-large "part too large"))
    (when (and (not file?) max-fields-size (> fields max-fields-size))
      (fail :too-large "fields too large"))
    ;; a field never spills to disk: it ends up a String
    (spool-write! (:sp cur) x (if file? memory-threshold Long/MAX_VALUE) temps)
    fields))

(defn- apply-event
  "One parser event over [parts cur files fields]."
  [cfg [parts cur files fields] [kind x]]
  (case kind
    :segment [parts (start-part x) files fields]
    :body [parts cur files (add-body cfg cur fields x)]
    :end (let [[files done] (finish-part cfg files cur)]
           [(conj parts done) nil files fields])))

(defn- params-of
  "The params map of the finished parts, in order. Ring's charset order:
  :encoding forces; then the part's own charset, an HTML5 _charset_ field,
  :fallback-encoding; a charset this runtime doesn't know is skipped."
  [{:keys [encoding fallback-encoding]} parts]
  (let [html5 (some #(when (= "_charset_" (:name %))
                       (some-> (:value-bytes %) (decode "US-ASCII") str/trim))
                    parts)
        pick (fn [part] (or encoding
                            (first (filter known-charset? [(:charset part) html5]))
                            fallback-encoding))]
    (reduce (fn [m {:keys [name filename value value-bytes] :as part}]
              (cond
                (nil? name) m
                (nil? filename) (add-param m name (decode value-bytes (pick part)))
                :else (add-param m name value)))
            {} parts)))

(defn- parse!
  "Parse req's multipart body into a params map, storing files with
  `store`. Throws ex-info with ::fail :too-large or :bad."
  [req {:keys [store max-parts] :as opts} temps]
  (let [b (or (boundary (get-in req [:headers "content-type"])) (fail :bad "no boundary"))
        ^InputStream in (or (:body req) (ByteArrayInputStream. (byte-array 0)))
        buf (byte-array CHUNK)
        cfg (assoc opts :temps temps :default-store? (::temp-file-store (meta store)))]
    (loop [parser (make-parser! b max-parts) parts [] cur nil files 0 fields 0 eof? false zeros 0]
      (let [n (if eof? -1 (.read in buf))]
        (if (zero? n)
          ;; a read of 0 isn't the end (only -1 is); a stream that gives
          ;; nothing but 0 is refused rather than spun on
          (if (> zeros 1000)
            (fail :bad "the body stream made no progress")
            (recur parser parts cur files fields false (inc zeros)))
          (let [chunk (if (pos? n) (java.util.Arrays/copyOf buf n) (byte-array 0))
                [parser evs] (parse-chunk! parser chunk)
                [parts cur files fields] (reduce #(apply-event cfg %1 %2)
                                                 [parts cur files fields] evs)]
            (cond
              (pos? n) (recur parser parts cur files fields false 0)
              eof? (params-of cfg parts)
              ;; the stream ended: one empty chunk closes the parser (an
              ;; incomplete body throws there)
              :else (recur parser parts cur files fields true 0))))))))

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

(defn- delete-all!
  "Close every spool stream, then delete every temp file, of one request."
  [temps]
  (doseq [x @temps]
    (try (if (instance? File x) (.delete ^File x) (.close ^OutputStream x))
         (catch Throwable _ nil))))

(def ^:private bad-request
  {:status 400 :headers {"Content-Type" "text/plain"} :body "bad request"})

(defn- serve-multipart [handler opts err req]
  (let [temps (atom [])]
    (try
      (let [[k r] (prepare req opts temps)]
        (case k :ok (handler r) :too-large (err req) :bad bad-request))
      (finally (delete-all! temps)))))

(defn- serve-multipart-async [handler opts err req respond raise]
  (let [temps (atom [])
        done  (fn [f] (fn [x] (delete-all! temps) (f x)))
        [k r] (try (prepare req opts temps)
                   (catch Throwable e (delete-all! temps) (raise e) [::raised]))]
    (case k
      :ok (try (handler r (done respond) (done raise))
               (catch Throwable e ((done raise) e)))
      :too-large (do (delete-all! temps) (err req respond raise))
      :bad (do (delete-all! temps) (respond bad-request))
      ::raised nil)))

(defn- check-charsets!
  "Throw for an :encoding or :fallback-encoding this runtime doesn't know."
  [opts]
  (doseq [k [:encoding :fallback-encoding]]
    (when-let [cs (get opts k)]
      (when-not (known-charset? cs)
        (throw (ex-info (str "plumeria: unknown charset for " k ": " cs) {k cs}))))))

(defn wrap-multipart-params
  "Ring middleware: parse a multipart/form-data body into :multipart-params
  and merge it into :params. Options (Ring's, where they apply):
    :encoding          charset for every text field, overriding the part's
                       own (without it: the part's charset, then an HTML5
                       _charset_ field, then :fallback-encoding; a charset
                       this runtime doesn't know is skipped)
    :fallback-encoding default \"UTF-8\"
    :store             a fn of {:filename :content-type :stream}; default
                       (temp-file-store), or (byte-array-store)
    :max-file-size     bytes per file (checked as they arrive)
    :max-file-count    files per request
    :error-handler     answer for a limit, default content-too-large-handler
                       (413); a 3-arity in async mode
  and plumeria's :max-field-size (bytes per text field, default 1 MiB),
  :max-fields-size (text field bytes in all, default 4 MiB),
  :max-parts (default 1000) and :memory-threshold (bytes of a file kept in
  memory before it goes to a temp file, default 65536). A malformed body, one
  without the closing delimiter, or a boundary RFC 2046 doesn't allow (over
  70 characters) is 400; an error that isn't a parse error propagates. Temp files are deleted once the
  handler answers. Both Ring arities (F.13b)."
  ([handler] (wrap-multipart-params handler {}))
  ([handler opts]
   (let [opts (merge {:fallback-encoding "UTF-8" :max-field-size 1048576
                      :max-fields-size 4194304 :max-parts 1000
                      :memory-threshold 65536 :store (temp-file-store)
                      :error-handler content-too-large-handler}
                     opts)
         _    (check-charsets! opts)
         err  (:error-handler opts)]
     (fn
       ([req] (if (multipart? req) (serve-multipart handler opts err req) (handler req)))
       ([req respond raise]
        (if (multipart? req)
          (serve-multipart-async handler opts err req respond raise)
          (handler req respond raise)))))))
