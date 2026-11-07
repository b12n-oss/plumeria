(ns plumeria.multipart-test
  "F.17: Ring-shaped multipart/form-data uploads."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing run-tests]]
            [plumeria.core :as http]
            [plumeria.multipart :as mp]
            [plumeria.test-client :as client])
  (:import (java.io ByteArrayInputStream ByteArrayOutputStream File)))

(defn ->bytes [x] (if (bytes? x) x (.getBytes (str x) "UTF-8")))

(defn mp-body
  "A multipart/form-data body with boundary `b` from `parts`: maps of
  :name and either :value, or :filename (+ :content-type) and :bytes;
  :headers adds raw header lines."
  ^bytes [b parts & [{:keys [close?] :or {close? true}}]]
  (let [out (ByteArrayOutputStream.)
        w (fn [x] (let [bs (->bytes x)] (.write out bs 0 (alength bs))))]
    (doseq [{:keys [name value filename content-type bytes headers]} parts]
      (w (str "--" b "\r\nContent-Disposition: form-data; name=\"" name "\""
              (when filename (str "; filename=\"" filename "\"")) "\r\n"))
      (when content-type (w (str "Content-Type: " content-type "\r\n")))
      (doseq [h headers] (w (str h "\r\n")))
      (w "\r\n")
      (w (if filename bytes value))
      (w "\r\n"))
    (when close? (w (str "--" b "--\r\n")))
    (.toByteArray out)))

(defn req [^bytes body & [extra]]
  (merge {:request-method :post :uri "/" :headers {"content-type" "multipart/form-data; boundary=XyZ"}
          :body (ByteArrayInputStream. body)}
         extra))

(defn capture
  "Run `wrapped` (made from a handler that records its request) on `r`:
  [response seen-request]."
  [make r]
  (let [seen (atom nil)
        h (make (fn [q] (reset! seen q) {:status 200}))]
    [(h r) @seen]))

(deftest fields-and-files
  (let [body (mp-body "XyZ" [{:name "user" :value "alice"}
                             {:name "tag" :value "a"} {:name "tag" :value "b"}
                             {:name "doc" :filename "a.txt" :content-type "text/plain" :bytes "file contents"}])
        [resp q] (capture mp/wrap-multipart-params (req body {:params {"q" "1"}}))
        doc (get-in q [:multipart-params "doc"])]
    (is (= 200 (:status resp)))
    (is (= "alice" (get-in q [:multipart-params "user"])))
    (is (= ["a" "b"] (get-in q [:multipart-params "tag"])))
    (is (= {"q" "1" "user" "alice" "tag" ["a" "b"]} (dissoc (:params q) "doc")))
    (is (= ["a.txt" "text/plain" 13] [(:filename doc) (:content-type doc) (:size doc)]))
    (is (instance? File (:tempfile doc)))
    (is (= (get-in q [:params "doc"]) doc))))

(deftest temp-files-are-deleted-after-the-handler
  (let [body (mp-body "XyZ" [{:name "f" :filename "x.bin" :bytes (byte-array 200000 (byte 7))}])
        kept (atom nil) contents (atom nil)
        h (mp/wrap-multipart-params (fn [q] (let [^File f (get-in q [:multipart-params "f" :tempfile])]
                                              (reset! kept f)
                                              (reset! contents (java.nio.file.Files/readAllBytes (.toPath f)))
                                              {:status 200})))]
    (h (req body))
    (is (= 200000 (alength ^bytes @contents)))
    (is (every? #(= 7 %) (seq @contents)))
    (is (not (.exists ^File @kept))))
  (testing "after a throw too"
    (let [kept (atom nil)
          h (mp/wrap-multipart-params (fn [q] (reset! kept (get-in q [:multipart-params "f" :tempfile]))
                                        (throw (ex-info "boom" {}))))]
      (is (thrown? Exception (h (req (mp-body "XyZ" [{:name "f" :filename "y" :bytes "z"}])))))
      (is (not (.exists ^File @kept))))))

(deftest byte-array-and-custom-stores
  (let [body (mp-body "XyZ" [{:name "f" :filename "b.bin" :content-type "application/octet-stream" :bytes "hello"}])
        [_ q] (capture #(mp/wrap-multipart-params % {:store (mp/byte-array-store)}) (req body))]
    (is (= "hello" (String. ^bytes (get-in q [:multipart-params "f" :bytes]) "UTF-8")))
    (is (= "b.bin" (get-in q [:multipart-params "f" :filename]))))
  (let [body (mp-body "XyZ" [{:name "f" :filename "c" :bytes "streamed"}])
        store (fn [{:keys [filename content-type stream]}] {:read (slurp stream) :filename filename})
        [_ q] (capture #(mp/wrap-multipart-params % {:store store}) (req body))]
    (is (= {:read "streamed" :filename "c"} (get-in q [:multipart-params "f"])))))

(deftest charsets
  (let [latin (.getBytes "café" "ISO-8859-1")
        body (mp-body "XyZ" [{:name "a" :value latin :headers ["Content-Type: text/plain; charset=ISO-8859-1"]}
                             {:name "b" :value "café"}])
        [_ q] (capture mp/wrap-multipart-params (req body))]
    (is (= "café" (get-in q [:multipart-params "a"])))
    (is (= "café" (get-in q [:multipart-params "b"]))))
  (let [body (mp-body "XyZ" [{:name "_charset_" :value "ISO-8859-1"}
                             {:name "c" :value (.getBytes "café" "ISO-8859-1")}])
        [_ q] (capture mp/wrap-multipart-params (req body))]
    (is (= "café" (get-in q [:multipart-params "c"])))))

(deftest an-empty-file-input-is-a-file
  (let [body (mp-body "XyZ" [{:name "f" :filename "" :content-type "application/octet-stream" :bytes ""}])
        [_ q] (capture mp/wrap-multipart-params (req body))]
    (is (= ["" 0] [(get-in q [:multipart-params "f" :filename]) (get-in q [:multipart-params "f" :size])]))))

(deftest limits-answer-413
  (let [big (mp-body "XyZ" [{:name "f" :filename "x" :bytes (byte-array 5000)}])
        [resp q] (capture #(mp/wrap-multipart-params % {:max-file-size 1000}) (req big))]
    (is (= 413 (:status resp)))
    (is (nil? q)))
  (let [three (mp-body "XyZ" (for [i (range 3)] {:name (str "f" i) :filename "x" :bytes "y"}))
        [resp _] (capture #(mp/wrap-multipart-params % {:max-file-count 2}) (req three))]
    (is (= 413 (:status resp))))
  (let [field (mp-body "XyZ" [{:name "huge" :value (apply str (repeat 3000 "x"))}])
        [resp _] (capture #(mp/wrap-multipart-params % {:max-field-size 1000}) (req field))]
    (is (= 413 (:status resp))))
  (let [[resp _] (capture #(mp/wrap-multipart-params % {:max-file-size 10
                                                        :error-handler (fn [_] {:status 422})})
                          (req (mp-body "XyZ" [{:name "f" :filename "x" :bytes (byte-array 50)}])))]
    (is (= 422 (:status resp)))))

(deftest malformed-bodies-are-400
  (doseq [[why r] [["no closing delimiter" (req (mp-body "XyZ" [{:name "a" :value "1"}] {:close? false}))]
                   ["garbage" (req (->bytes "not multipart at all"))]
                   ["no boundary" (req (mp-body "XyZ" [{:name "a" :value "1"}])
                                       {:headers {"content-type" "multipart/form-data"}})]
                   ["too many parts" (assoc (req (mp-body "XyZ" (for [i (range 5)] {:name "a" :value "1"})))
                                            ::max-parts 3)]]]
    (testing why
      (let [opts (if (::max-parts r) {:max-parts 3} {})
            [resp q] (capture #(mp/wrap-multipart-params % opts) r)]
        (is (= 400 (:status resp)))
        (is (nil? q))))))

(deftest the-part-limit-is-what-refused
  (let [body (mp-body "XyZ" (for [i (range 5)] {:name "a" :value "1"}))]
    (is (= 200 (:status (first (capture #(mp/wrap-multipart-params % {:max-parts 10}) (req body))))))
    (is (= 400 (:status (first (capture #(mp/wrap-multipart-params % {:max-parts 3}) (req body))))))
    (is (= 200 (:status (first (capture #(mp/wrap-multipart-params % {:max-file-size 10}) (req body)))))
        "a field is bounded by :max-field-size, not :max-file-size")))

(deftest other-requests-pass-through
  (doseq [ct [nil "application/json" "multipart/mixed; boundary=x"]]
    (let [r {:request-method :post :uri "/" :headers (if ct {"content-type" ct} {}) :body (ByteArrayInputStream. (->bytes "x"))}
          [_ q] (capture mp/wrap-multipart-params r)]
      (is (= r q)))))

(deftest a-boundary-split-across-reads
  ;; a stream that hands out 7 bytes at a time splits every delimiter
  (let [body (mp-body "XyZ" [{:name "a" :value "first"} {:name "f" :filename "x" :bytes (byte-array 70000 (byte 1))}])
        chunked (let [in (ByteArrayInputStream. body)]
                  (proxy [java.io.InputStream] []
                    (read
                      ([] (.read in))
                      ([b] (.read in b 0 (min 7 (alength ^bytes b))))
                      ([b off len] (.read in b off (min 7 len))))))
        [_ q] (capture mp/wrap-multipart-params (req body {:body chunked}))]
    (is (= "first" (get-in q [:multipart-params "a"])))
    (is (= 70000 (get-in q [:multipart-params "f" :size])))))

(deftest async-mode
  (let [body (mp-body "XyZ" [{:name "f" :filename "x" :bytes "data"}])
        kept (promise)
        h (mp/wrap-multipart-params (fn [q respond raise]
                                      (deliver kept (get-in q [:multipart-params "f" :tempfile]))
                                      (future (Thread/sleep 20) (respond {:status 200 :body (slurp (get-in q [:multipart-params "f" :tempfile]))}))))
        p (promise)]
    (h (req body) #(deliver p %) #(deliver p %))
    (is (= "data" (:body (deref p 3000 nil))))
    (is (not (.exists ^File @kept)))))

(deftest over-the-wire-with-a-streamed-body
  (let [file (byte-array (* 5 1024 1024) (byte 3))
        body (mp-body "XyZ" [{:name "who" :value "me"} {:name "f" :filename "big.bin" :bytes file}])
        h (http/run-server (mp/wrap-multipart-params
                            (fn [q] {:status 200 :body (str (get-in q [:params "who"]) " "
                                                            (get-in q [:params "f" :size]))}))
                           {:port 0 :stream-body true})]
    (try
      (let [[s in] (client/open (:port h)) out (.getOutputStream ^java.net.Socket s)]
        (.write out (->bytes (str "POST /up HTTP/1.1\r\nHost: x\r\nConnection: close\r\n"
                                  "Content-Type: multipart/form-data; boundary=XyZ\r\n"
                                  "Content-Length: " (alength body) "\r\n\r\n")))
        (.write out body) (.flush out)
        (let [r (client/read-response in)]
          (is (= 200 (:status r)))
          (is (= (str "me " (* 5 1024 1024)) (String. ^bytes (:body r) "UTF-8"))))
        (client/close s))
      (finally ((:stop h))))))


;; ---- review fixes (F.17 final review) -------------------------------------------

(defn req-b [b body] (req body {:headers {"content-type" (str "multipart/form-data; boundary=" b)}}))

(deftest a-boundary-outside-rfc-2046-is-400-at-once
  (let [long-b (apply str (repeat 4000 "a"))
        body (->bytes (str "--" long-b "\r\n" (apply str (repeat 200000 "a"))))
        t0 (System/currentTimeMillis)
        [resp q] (capture mp/wrap-multipart-params (req-b long-b body))]
    (is (= 400 (:status resp)))
    (is (nil? q))
    (is (< (- (System/currentTimeMillis) t0) 1000)))
  (is (= 400 (:status (first (capture mp/wrap-multipart-params
                                      (req-b (apply str (repeat 71 "b")) (mp-body (apply str (repeat 71 "b")) [{:name "a" :value "1"}])))))))
  (is (= 400 (:status (first (capture mp/wrap-multipart-params (req-b "a\u0001b" (byte-array 0)))))))
  (let [b70 (apply str (repeat 70 "c"))]
    (is (= 200 (:status (first (capture mp/wrap-multipart-params (req-b b70 (mp-body b70 [{:name "a" :value "1"}])))))))))

(deftest an-unknown-charset-falls-back
  (let [body (mp-body "XyZ" [{:name "a" :value "plain" :headers ["Content-Type: text/plain; charset=bogus-xx"]}])
        [resp q] (capture mp/wrap-multipart-params (req body))]
    (is (= 200 (:status resp)))
    (is (= "plain" (get-in q [:multipart-params "a"]))))
  (let [body (mp-body "XyZ" [{:name "_charset_" :value "bogus"} {:name "b" :value "x"}])
        [resp q] (capture mp/wrap-multipart-params (req body))]
    (is (= [200 "x"] [(:status resp) (get-in q [:multipart-params "b"])])))
  (is (thrown? Exception (mp/wrap-multipart-params identity {:encoding "no-such-charset"}))))

(deftest encoding-overrides-the-parts-charset
  (let [body (mp-body "XyZ" [{:name "a" :value (->bytes "café") :headers ["Content-Type: text/plain; charset=ISO-8859-1"]}])
        [_ q] (capture #(mp/wrap-multipart-params % {:encoding "UTF-8"}) (req body))]
    (is (= "café" (get-in q [:multipart-params "a"])))))

(defn open-fds []
  (count (.list (File. "/dev/fd"))))

(deftest a-spilled-part-that-fails-closes-its-file
  (let [body (mp-body "XyZ" [{:name "f" :filename "x" :bytes (byte-array 300000)}])
        cut  (java.util.Arrays/copyOf body 200000)           ; spilled, then truncated
        fd0  (open-fds)]
    (dotimes [_ 20]
      (capture #(mp/wrap-multipart-params % {:max-file-size 250000}) (req body))
      (capture mp/wrap-multipart-params (req cut)))
    (is (<= (- (open-fds) fd0) 2) "the spool streams are closed, not left to GC")))

(deftest field-bytes-are-capped-in-total
  (let [body (mp-body "XyZ" (for [i (range 6)] {:name (str "f" i) :value (apply str (repeat 1000 "x"))}))]
    (is (= 413 (:status (first (capture #(mp/wrap-multipart-params % {:max-fields-size 5000}) (req body))))))
    (is (= 200 (:status (first (capture #(mp/wrap-multipart-params % {:max-fields-size 7000}) (req body))))))))

(deftest a-stream-that-returns-zero-is-not-eof
  (let [body (mp-body "XyZ" [{:name "a" :value "hello"}])
        in (ByteArrayInputStream. body)
        flip (atom false)
        zeroish (proxy [java.io.InputStream] []
                  (read
                    ([] (.read in))
                    ([b] (.read ^java.io.InputStream this b 0 (alength ^bytes b)))
                    ([b off len] (if (swap! flip not) 0 (.read in b off (min 5 len))))))
        [resp q] (capture mp/wrap-multipart-params (req body {:body zeroish}))]
    (is (= 200 (:status resp)))
    (is (= "hello" (get-in q [:multipart-params "a"]))))
  (let [forever (proxy [java.io.InputStream] [] (read ([] 0) ([b] 0) ([b off len] 0)))
        f (future (first (capture mp/wrap-multipart-params (req (byte-array 0) {:body forever}))))]
    (is (= 400 (:status (deref f 5000 {:status :hung}))))))

(deftest a-parser-bug-is-not-a-quiet-400
  ;; a body that throws something other than a parse error surfaces as is
  (let [boom (proxy [java.io.InputStream] [] (read ([] (throw (IllegalStateException. "disk on fire")))
                                                   ([b] (throw (IllegalStateException. "disk on fire")))
                                                   ([b off len] (throw (IllegalStateException. "disk on fire")))))]
    (is (thrown? IllegalStateException (capture mp/wrap-multipart-params (req (byte-array 0) {:body boom}))))))

(deftest a-wrapped-temp-file-store-still-cleans-up
  (let [kept (atom nil)
        store (fn [m] (assoc ((mp/temp-file-store) m) :wrapped true))
        h (mp/wrap-multipart-params (fn [q] (reset! kept (get-in q [:multipart-params "f"])) {:status 200})
                                    {:store store})]
    (h (req (mp-body "XyZ" [{:name "f" :filename "x" :bytes "data"}])))
    (is (:wrapped @kept))
    (is (not (.exists ^File (:tempfile @kept))))))

(let [{:keys [fail error]} (run-tests 'plumeria.multipart-test)]
  (shutdown-agents)
  (System/exit (if (pos? (+ fail error)) 1 0)))
