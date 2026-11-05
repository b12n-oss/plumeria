(ns plumeria.gzip-test
  "F.14: plumeria.gzip, the gzip middleware. Pure helpers, wrap-gzip called
  directly, then (further down) the same over a real server."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests]]
            [plumeria.core :as http]
            [plumeria.gzip :as gzip]
            [plumeria.response :as response]
            [plumeria.test-client :as client])
  (:import (java.net Socket)))

;; ---- negotiation and header helpers ----

(deftest accepts-gzip-table
  (doseq [[h want] [[nil false] ["" false] ["identity" false] ["gzip" true] ["GZIP" true]
                    ["deflate, gzip" true] ["gzip;q=0.5" true] ["gzip;q=0" false]
                    ["gzip;q=0.0" false] ["gzip;q=0.000" false] ["*" true] ["*;q=0, gzip" true]
                    ["*, gzip;q=0" false] ["notgzip" false] ["x-gzip" true]
                    ["GZIP ; Q=0" false] [" deflate ,  gzip " true] ["gzip;q=abc" false]
                    ["gzip;q=abc, *" true]]]
    (is (= want (gzip/accepts-gzip? h)) (pr-str h))))

(deftest strip-gz-etags-cases
  (is (= "\"a\"" (gzip/strip-gz-etags "\"a-gz\"")))
  (is (= "W/\"a\"" (gzip/strip-gz-etags "W/\"a-gz\"")))
  (is (= "\"a\", \"b\", W/\"c\"" (gzip/strip-gz-etags "\"a-gz\", \"b\", W/\"c-gz\"")))
  (is (= "*" (gzip/strip-gz-etags "*")))
  (is (= "\"agz\"" (gzip/strip-gz-etags "\"agz\"")))
  (is (nil? (gzip/strip-gz-etags nil))))

(deftest compressible-defaults
  (doseq [ct ["text/html" "text/plain; charset=utf-8" "TEXT/CSS" "application/json"
              "application/javascript" "application/xml" "application/ld+json"
              "application/atom+xml" "image/svg+xml" "text/event-stream"]]
    (is (gzip/compressible? ct) ct))
  (doseq [ct [nil "" "image/png" "application/octet-stream" "application/jsonx" "video/mp4"]]
    (is (not (gzip/compressible? ct)) (pr-str ct))))

(deftest gz-etag-and-vary
  (is (= "\"abc-gz\"" (#'gzip/gz-etag "\"abc\"")))
  (is (= "W/\"abc-gz\"" (#'gzip/gz-etag "W/\"abc\"")))
  (is (= "abc" (#'gzip/gz-etag "abc")))
  (is (= "Accept-Encoding" (#'gzip/merge-vary nil)))
  (is (= "Cookie, Accept-Encoding" (#'gzip/merge-vary "Cookie")))
  (is (= "cookie, accept-encoding" (#'gzip/merge-vary "cookie, accept-encoding")))
  (is (= "*" (#'gzip/merge-vary "*"))))

;; ---- wrap-gzip, buffered bodies ----

(defn- gunzip-bytes ^bytes [^bytes b]
  (let [in (java.util.zip.GZIPInputStream. (java.io.ByteArrayInputStream. b))
        out (java.io.ByteArrayOutputStream.)
        buf (byte-array 65536)]
    (loop [] (let [n (.read in buf)] (when (pos? n) (.write out buf 0 n) (recur))))
    (.toByteArray out)))

(defn- gunzip [^bytes b] (String. (gunzip-bytes b) "UTF-8"))

(defn- h [resp] (fn [_] resp))

(def ^:private gz-req {:request-method :get :uri "/" :headers {"accept-encoding" "gzip"}})
(def ^:private plain-req {:request-method :get :uri "/" :headers {}})
(def ^:private text-2000 (apply str (repeat 2000 "a")))

(deftest buffered-string-compressed
  (let [resp ((gzip/wrap-gzip (h {:status 200
                                  :headers {"Content-Type" "text/plain" "Content-Length" "2000"
                                            "ETag" "\"v1\""}
                                  :body text-2000}))
              gz-req)
        hs (:headers resp)]
    (is (= "gzip" (get hs "Content-Encoding")))
    (is (not (contains? hs "Content-Length")))
    (is (= "\"v1-gz\"" (get hs "ETag")))
    (is (= "Accept-Encoding" (get hs "Vary")))
    (is (bytes? (:body resp)))
    (is (= text-2000 (gunzip (:body resp))))))

(deftest buffered-over-64k-gunzips
  (let [b (byte-array (map (fn [i] (mod i 251)) (range 200000)))
        resp ((gzip/wrap-gzip (h {:status 200 :headers {"Content-Type" "application/json"} :body b}))
              gz-req)]
    (is (java.util.Arrays/equals b (gunzip-bytes (:body resp))))
    (is (= 0 (gzip/open-compressors)))))

(deftest skip-conditions
  (let [text {"Content-Type" "text/plain"}
        same (fn [resp req] (is (= resp ((gzip/wrap-gzip (h resp)) req)) (pr-str (dissoc resp :body))))]
    (same {:status 200 :headers text :body (apply str (repeat 900 "a"))} gz-req)
    (same {:status 200 :headers {"Content-Type" "image/png"} :body text-2000} gz-req)
    (same {:status 200 :headers {} :body text-2000} gz-req)
    (same {:status 200 :headers text :body nil} gz-req)
    (same {:status 200 :headers text :body (java.io.File. "README.md")} gz-req)
    (same {:status 204 :headers text :body text-2000} gz-req)
    (same {:status 206 :headers text :body text-2000} gz-req)
    (same {:status 200 :headers (assoc text "Content-Encoding" "br") :body text-2000} gz-req)
    (same {:status 200 :headers (assoc text "Cache-Control" "public, no-transform") :body text-2000} gz-req))
  (let [resp {:status 200 :headers {"Content-Type" "text/plain"} :body text-2000}
        out ((gzip/wrap-gzip (h resp)) plain-req)]
    (is (= text-2000 (:body out)))
    (is (= "Accept-Encoding" (get-in out [:headers "Vary"])))
    (is (nil? (get-in out [:headers "Content-Encoding"])))))

(deftest compress?-false-untouched
  (let [resp {:status 200 :headers {"Content-Type" "text/plain"} :body text-2000}]
    (is (= resp ((gzip/wrap-gzip (h resp) {:compress? (fn [_ _] false)}) gz-req)))))

(deftest min-size-and-compressible?-options
  (let [mw (fn [ct] ((gzip/wrap-gzip (h {:status 200 :headers {"Content-Type" ct}
                                         :body (apply str (repeat 20 "b"))})
                                      {:min-size 10 :compressible? (fn [ct] (= ct "image/png"))})
                     gz-req))]
    (is (= "gzip" (get-in (mw "image/png") [:headers "Content-Encoding"])))
    (is (nil? (get-in (mw "text/plain") [:headers "Content-Encoding"])))))

(deftest utf8-at-least?-agrees-with-encoding
  ;; the decline path sizes a String body without encoding it; the answer
  ;; must match what .getBytes would have said, for every width of char
  (let [at-least? (ns-resolve 'plumeria.gzip 'utf8-at-least?)
        emoji     (String. (Character/toChars 0x1F600))
        lone      (str (char 0xD800))
        strs      ["" "abc" (apply str (repeat 300 "\u00e9")) (apply str (repeat 300 "\u20ac"))
                   (apply str (repeat 260 emoji)) (apply str (repeat 200 (str "a\u00e9\u20ac" emoji)))
                   (apply str (repeat 400 lone))]]
    (is (some? at-least?))
    (when at-least?
      (doseq [s strs, n [0 1 599 600 601 900 901 1000 1040 1041 2000]]
        (is (= (>= (alength (.getBytes ^String s "UTF-8")) n) (boolean (at-least? s n)))
            (str "length " (count s) " n " n))))))

(deftest min-size-counts-utf8-bytes
  ;; 300 euro signs: 300 chars, 900 bytes; :min-size is in bytes
  (let [body (apply str (repeat 300 "\u20ac"))
        run  (fn [req min-size]
               ((gzip/wrap-gzip (h {:status 200 :headers {"Content-Type" "text/plain"} :body body}) {:min-size min-size}) req))]
    (is (= "gzip" (get-in (run gz-req 900) [:headers "Content-Encoding"])))
    (is (= body (gunzip (:body (run gz-req 900)))))
    (is (nil? (get-in (run gz-req 901) [:headers "Content-Encoding"])))
    (is (= "Accept-Encoding" (get-in (run plain-req 900) [:headers "Vary"])))
    (is (= body (:body (run plain-req 900))))
    (is (nil? (get-in (run plain-req 901) [:headers "Vary"])))))

(deftest header-case-insensitive
  (let [out ((gzip/wrap-gzip (h {:status 200
                                 :headers {"content-type" "text/html" "content-length" "2000" "VARY" "Cookie"}
                                 :body text-2000}))
             gz-req)
        hs (:headers out)]
    (is (not (contains? hs "content-length")))
    (is (= "Cookie, Accept-Encoding" (get hs "VARY")))
    (is (not (contains? hs "Vary")))
    (is (= "gzip" (get hs "Content-Encoding"))))
  (let [resp {:status 200 :headers {"content-type" "text/html" "CONTENT-ENCODING" "br"} :body text-2000}]
    (is (= resp ((gzip/wrap-gzip (h resp)) gz-req)))))

(deftest request-etags-stripped
  (let [seen (atom nil)
        mw (gzip/wrap-gzip (fn [req] (reset! seen (get-in req [:headers "if-none-match"]))
                             {:status 200 :headers {} :body ""}))
        sent "\"a-gz\", W/\"b-gz\""]
    (mw (assoc-in gz-req [:headers "if-none-match"] sent))
    (is (= "\"a\", W/\"b\"" @seen))
    (mw (assoc-in plain-req [:headers "if-none-match"] sent))
    (is (= sent @seen)))
  (let [seen (atom nil)
        mw (gzip/wrap-gzip (fn [req] (reset! seen (get-in req [:headers "if-match"])) nil))]
    (mw (assoc-in gz-req [:headers "if-match"] "\"a-gz\""))
    (is (= "\"a\"" @seen))))

(deftest not-modified-gets-gz-tag
  (let [mw (gzip/wrap-gzip (h {:status 304 :headers {"ETag" "\"a\""}}))]
    (is (= {:status 304 :headers {"ETag" "\"a-gz\"" "Vary" "Accept-Encoding"}} (mw gz-req)))
    (is (= {:status 304 :headers {"ETag" "\"a\""}} (mw plain-req)))))

(deftest non-map-passthrough
  (is (nil? ((gzip/wrap-gzip (h nil)) gz-req)))
  (is (= "hi" ((gzip/wrap-gzip (h "hi")) gz-req))))

;; ---- streamed bodies ----

(defn- text-resp [body] {:status 200 :headers {"Content-Type" "text/plain"} :body body})

(defn- read-all-bytes ^bytes [^java.io.InputStream in]
  (let [out (java.io.ByteArrayOutputStream.) buf (byte-array 65536)]
    (loop [] (let [n (.read in buf)] (when (pos? n) (.write out buf 0 n) (recur))))
    (.toByteArray out)))

(defn- tracked-source
  "An InputStream over `b` whose close sets `closed`."
  [^bytes b closed]
  (let [in (java.io.ByteArrayInputStream. b)]
    (proxy [java.io.InputStream] []
      (read ([] (.read in)) ([buf] (.read in buf 0 (alength buf))) ([buf off len] (.read in buf off len)))
      (close [] (reset! closed true)))))

(deftest inputstream-body-gunzips
  (let [text (apply str (repeat 30000 "0123456789"))
        out ((gzip/wrap-gzip (h (text-resp (java.io.ByteArrayInputStream. (.getBytes text "UTF-8"))))) gz-req)
        s (:body out)]
    (is (instance? java.io.InputStream s))
    (is (= "gzip" (get-in out [:headers "Content-Encoding"])))
    (is (= text (gunzip (read-all-bytes s))))
    (.close s)
    (is (= 0 (gzip/open-compressors)))))

(deftest small-reads-gunzip-to-original
  (let [text (apply str (map (fn [i] (char (+ 97 (mod (* i 7) 26)))) (range 5000)))
        s (:body ((gzip/wrap-gzip (h (text-resp (java.io.ByteArrayInputStream. (.getBytes text "UTF-8"))))) gz-req))
        out (java.io.ByteArrayOutputStream.)
        buf (byte-array 3)]
    (loop [] (let [n (.read s buf 0 3)] (when (pos? n) (.write out buf 0 n) (recur))))
    (.close s)
    (is (= text (gunzip (.toByteArray out))))))

(deftest seq-body-flushes-per-element
  (let [mk (fn [] (:body ((gzip/wrap-gzip (h (text-resp ["data: one\n\n" "" (.getBytes "two" "UTF-8")]))) gz-req)))
        s (mk) buf (byte-array 65536) n (.read s buf)
        first-part (java.util.Arrays/copyOfRange buf 0 n)
        gi (java.util.zip.GZIPInputStream. (java.io.ByteArrayInputStream. first-part))
        dbuf (byte-array 100) dn (.read gi dbuf)]
    (is (instance? java.io.InputStream s))
    (is (= "data: one\n\n" (String. dbuf 0 dn "UTF-8")))
    (.close s)
    (let [s2 (mk)] (is (= "data: one\n\ntwo" (gunzip (read-all-bytes s2)))) (.close s2))))

(deftest inputstream-closed-early-or-never-read
  (let [start (gzip/open-compressors)
        closed (atom false)
        s (:body ((gzip/wrap-gzip (h (text-resp (tracked-source (.getBytes text-2000 "UTF-8") closed)))) gz-req))]
    (.read s (byte-array 10) 0 10)
    (is (= (inc start) (gzip/open-compressors)))
    (.close s)
    (is @closed)
    (is (= start (gzip/open-compressors)))
    (.close s)
    (is (= start (gzip/open-compressors)) "a second close ends nothing twice"))
  (let [start (gzip/open-compressors)
        closed (atom false)
        s (:body ((gzip/wrap-gzip (h (text-resp (tracked-source (.getBytes text-2000 "UTF-8") closed)))) gz-req))]
    (is (= start (gzip/open-compressors)) "no compressor before the first read")
    (.close s)
    (is @closed)
    (is (= start (gzip/open-compressors)))))

(defn- stream-resp [f] {:status 200 :headers {"Content-Type" "text/plain"} :stream f})

(deftest stream-fn-gunzips-and-flushes
  (let [out ((gzip/wrap-gzip (h (stream-resp (fn [write!] (write! "a") (write! "") (write! "b"))))) gz-req)
        calls (atom [])]
    (is (= "gzip" (get-in out [:headers "Content-Encoding"])))
    ((:stream out) (fn [b] (swap! calls conj b)))
    (is (= 3 (count @calls)))
    (let [gi (java.util.zip.GZIPInputStream. (java.io.ByteArrayInputStream. (first @calls)))
          buf (byte-array 10)]
      (is (= "a" (String. buf 0 (.read gi buf) "UTF-8"))))
    (let [all (java.io.ByteArrayOutputStream.)]
      (doseq [^bytes b @calls] (.write all b 0 (alength b)))
      (is (= "ab" (gunzip (.toByteArray all)))))
    (is (= 0 (gzip/open-compressors)))))

(deftest stream-fn-throw-ends-compressor
  (let [out ((gzip/wrap-gzip (h (stream-resp (fn [write!] (write! "a") (throw (ex-info "boom" {:x 1})))))) gz-req)
        thrown (try ((:stream out) (fn [_] nil)) nil (catch clojure.lang.ExceptionInfo e e))]
    (is (= {:x 1} (ex-data thrown)))
    (is (= 0 (gzip/open-compressors)))))

;; ---- review fixes ----

(deftest collection-header-values
  (let [out ((gzip/wrap-gzip (h {:status 200
                                 :headers {"Content-Type" ["text/plain"] "Vary" ["Origin" "Cookie"]}
                                 :body text-2000}))
             gz-req)]
    (is (= "gzip" (get-in out [:headers "Content-Encoding"])))
    (is (= ["Origin" "Cookie" "Accept-Encoding"] (get-in out [:headers "Vary"]))))
  (let [out ((gzip/wrap-gzip (h {:status 200 :headers {"Content-Type" "text/plain" "Vary" ["Origin"]}
                                 :body text-2000}))
             plain-req)]
    (is (= ["Origin" "Accept-Encoding"] (get-in out [:headers "Vary"])))))

(deftest zero-returning-source-ends
  (let [zero (proxy [java.io.InputStream] []
               (read ([] -1) ([b] 0) ([b off len] 0))
               (close [] nil))
        s (:body ((gzip/wrap-gzip (h (text-resp zero))) gz-req))
        result (deref (future (try (gunzip (read-all-bytes s)) (catch Exception e e))) 3000 :spun)]
    (is (= "" result))
    (.close s)))

(deftest not-modified-plain-tag-untouched
  (let [mw (gzip/wrap-gzip (h {:status 304 :headers {"ETag" "\"p1\""}}))]
    (is (= {:status 304 :headers {"ETag" "\"p1\""}}
           (mw (assoc-in gz-req [:headers "if-none-match"] "\"p1\""))))
    (is (= {:status 304 :headers {"ETag" "\"p1\""}}
           (mw (assoc-in gz-req [:headers "if-none-match"] "\"p0\",\"p1\""))))
    (is (= {:status 304 :headers {"ETag" "\"p1-gz\"" "Vary" "Accept-Encoding"}}
           (mw (assoc-in gz-req [:headers "if-none-match"] "\"p1-gz\""))))))

;; ---- over a real server ----

(defn- read-line-bytes
  "One CRLF-terminated line from `in`, without the CRLF; nil at EOF."
  [^java.io.InputStream in]
  (let [out (java.io.ByteArrayOutputStream.)]
    (loop [prev -1]
      (let [c (.read in)]
        (cond
          (neg? c) (when (pos? (.size out)) (String. (.toByteArray out) "UTF-8"))
          (and (= c 10) (= prev 13))
          (let [b (.toByteArray out)] (String. b 0 (dec (alength b)) "UTF-8"))
          :else (do (.write out c) (recur c)))))))

(defn- read-n ^bytes [^java.io.InputStream in n]
  (let [b (byte-array n)]
    (loop [off 0]
      (when (< off n)
        (let [r (.read in b off (- n off))]
          (when (pos? r) (recur (+ off r))))))
    b))

(defn- read-chunk
  "One chunk's payload from a chunked body; nil for the terminating chunk."
  [in]
  (let [n (Long/parseLong (first (str/split (read-line-bytes in) #";")) 16)]
    (if (zero? n)
      (do (read-line-bytes in) nil)
      (let [b (read-n in n)] (read-line-bytes in) b))))

(defn- read-head [in]
  (loop [lines []]
    (let [l (read-line-bytes in)]
      (if (or (nil? l) (= "" l)) (str/join "\n" lines) (recur (conj lines (str/lower-case l)))))))

(defn- head-value [head name]
  (some (fn [l] (when (str/starts-with? l (str name ": ")) (subs l (+ 2 (count name)))))
        (str/split head #"\n")))

(defn- read-response
  "One response from `in`: {:head (lower-cased, \n-joined) :body bytes}.
  `head?` true reads no body."
  ([in] (read-response in false))
  ([in head?]
   (let [head (read-head in)
         cl   (head-value head "content-length")
         body (cond
                (or head? (str/includes? head " 304 ")) (byte-array 0)
                cl (read-n in (Long/parseLong cl))
                (= "chunked" (head-value head "transfer-encoding"))
                (let [out (java.io.ByteArrayOutputStream.)]
                  (loop [] (when-let [^bytes c (read-chunk in)] (.write out c 0 (alength c)) (recur)))
                  (.toByteArray out))
                :else (read-all-bytes in))]
     {:head head :body body})))

(defn- open [port]
  (let [s (client/connect "127.0.0.1" port)]
    (client/set-recv-timeout! s 3000)
    [s (java.io.BufferedInputStream. (.getInputStream ^Socket s))]))

(defn- get-req [path & [extra]]
  (str "GET " path " HTTP/1.1\r\nHost: x\r\nAccept-Encoding: gzip\r\n" (or extra "") "\r\n"))

(def ^:private stream-text (apply str (repeat 30000 "0123456789")))
(def ^:private seq-parts ["alpha " "beta " "gamma"])
(def ^:private sse-gate (atom (promise)))
(def ^:private tracked (atom nil))

(defn- random-bytes ^bytes [n]
  (let [r (java.util.Random. 42) b (byte-array n)] (.nextBytes r b) b))

(defn- wire-handler [req]
  (case (:uri req)
    "/buffered" (text-resp text-2000)
    "/stream"   (text-resp (java.io.ByteArrayInputStream. (.getBytes stream-text "UTF-8")))
    "/seq"      (text-resp seq-parts)
    "/fn"       (stream-resp (fn [write!] (write! "one ") (write! "two")))
    "/sse"      (response/sse (fn [send!]
                                (send! {:data "one"})
                                (deref @sse-gate 3000 :timeout)
                                (send! {:data "two"})))
    "/tracked"  (let [closed (atom false)]
                  (reset! tracked closed)
                  (text-resp (tracked-source (random-bytes (* 4 1024 1024)) closed)))
    "/small"    (text-resp (apply str (repeat 900 "a")))
    "/png"      {:status 200 :headers {"Content-Type" "image/png"} :body text-2000}
    "/br"       {:status 200 :headers {"Content-Type" "text/plain" "Content-Encoding" "br"} :body text-2000}
    {:status 404 :body "no"}))

(def ^:private server (http/run-server (gzip/wrap-gzip wire-handler) {:port 0 :idle-ms 5000}))
(def ^:private wire-port (:port server))

(defn- exchange-one [path & [extra]]
  (let [[s in] (open wire-port)]
    (client/send! s (get-req path (str "Connection: close\r\n" (or extra ""))))
    (let [r (read-response in)] (client/close s) r)))

(defn- await-true [f ms]
  (loop [left ms] (cond (f) true (neg? left) false :else (do (Thread/sleep 20) (recur (- left 20))))))

(deftest wire-each-body-kind
  (doseq [[path want framing] [["/buffered" text-2000 :length] ["/stream" stream-text :chunked]
                               ["/seq" (apply str seq-parts) :chunked] ["/fn" "one two" :chunked]]]
    (let [{:keys [head body]} (exchange-one path)]
      (is (= "gzip" (head-value head "content-encoding")) path)
      (is (= "accept-encoding" (head-value head "vary")) path)
      (if (= :length framing)
        (is (= (str (alength ^bytes body)) (head-value head "content-length")) path)
        (is (= "chunked" (head-value head "transfer-encoding")) path))
      (is (= want (gunzip body)) path))))

(deftest wire-keepalive-after-compressed
  (let [[s in] (open wire-port)]
    (client/send! s (str (get-req "/stream") (get-req "/buffered" "Connection: close\r\n")))
    (let [a (read-response in) b (read-response in)]
      (client/close s)
      (is (= stream-text (gunzip (:body a))))
      (is (= text-2000 (gunzip (:body b)))))))

(deftest wire-sse-sync-flush
  (reset! sse-gate (promise))
  (let [[s in] (open wire-port)]
    (client/send! s (get-req "/sse" "Connection: close\r\n"))
    (let [head (read-head in)
          first-chunk (read-chunk in)
          gi (java.util.zip.GZIPInputStream. (java.io.ByteArrayInputStream. first-chunk))
          buf (byte-array 100)]
      (is (= "gzip" (head-value head "content-encoding")))
      (is (= "data: one\n\n" (String. buf 0 (.read gi buf) "UTF-8")))
      (deliver @sse-gate :go)
      (let [out (java.io.ByteArrayOutputStream.)]
        (.write out first-chunk 0 (alength first-chunk))
        (loop [] (when-let [^bytes c (read-chunk in)] (.write out c 0 (alength c)) (recur)))
        (client/close s)
        (is (= "data: one\n\ndata: two\n\n" (gunzip (.toByteArray out))))))))

(deftest wire-head-and-hangup-close-source
  (let [before (gzip/open-compressors)
        [s in] (open wire-port)]
    (client/send! s "HEAD /tracked HTTP/1.1\r\nHost: x\r\nAccept-Encoding: gzip\r\nConnection: close\r\n\r\n")
    (let [{:keys [head body]} (read-response in true)]
      (is (= "gzip" (head-value head "content-encoding")))
      (is (neg? (.read ^java.io.InputStream in)) "no body after a HEAD")
      (client/close s)
      (is (await-true (fn [] @@tracked) 1000) "HEAD closed the source")
      (is (await-true (fn [] (= before (gzip/open-compressors))) 1000))))
  (let [before (gzip/open-compressors)
        [s in] (open wire-port)]
    (client/send! s (get-req "/tracked" "Connection: close\r\n"))
    (read-head in)
    (client/close s)
    (is (await-true (fn [] @@tracked) 2000) "a hang-up closed the source")
    (is (await-true (fn [] (= before (gzip/open-compressors))) 2000))))

(deftest wire-small-and-png-uncompressed
  (is (nil? (head-value (:head (exchange-one "/small")) "content-encoding")))
  (is (nil? (head-value (:head (exchange-one "/png")) "content-encoding")))
  (let [{:keys [head body]} (exchange-one "/br")]
    (is (= "br" (head-value head "content-encoding")))
    (is (= text-2000 (String. ^bytes body "UTF-8")))))

(let [{:keys [fail error]} (run-tests 'plumeria.gzip-test)]
  (when (pos? (+ fail error)) (System/exit 1)))
