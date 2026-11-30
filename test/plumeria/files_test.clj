(ns plumeria.files-test
  "F.15: plumeria.files, HTTP dates, file ETags, Range parsing and the
  conditional-request logic (wrap-file-conditions)."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests]]
            [plumeria.core :as http]
            [plumeria.files :as files]
            [plumeria.response :as response]
            [plumeria.test-client :as client]))

;; ---- dates ----

(deftest http-date-formats
  (is (= "Sun, 06 Nov 1994 08:49:37 GMT" (files/http-date 784111777000)))
  (is (= "Thu, 01 Jan 1970 00:00:00 GMT" (files/http-date 0)))
  (is (= "Tue, 29 Feb 2000 00:00:00 GMT" (files/http-date 951782400000)))
  (is (= "Sun, 06 Nov 1994 08:49:37 GMT" (files/http-date 784111777999))))

(deftest parse-http-date-forms
  (is (= 784111777000 (files/parse-http-date "Sun, 06 Nov 1994 08:49:37 GMT")))
  (is (= 784111777000 (files/parse-http-date "Sunday, 06-Nov-94 08:49:37 GMT")))
  (is (= 784111777000 (files/parse-http-date "Sun Nov  6 08:49:37 1994")))
  (doseq [bad ["garbage" "" nil "Sun, 32 Nov 1994 08:49:37 GMT"]]
    (is (nil? (files/parse-http-date bad)) (pr-str bad)))
  (doseq [i (range 50)]
    (let [t (+ (* i 83886080123) 12345)]   ; spread from 1970 to about 2102
      (is (= (* 1000 (quot t 1000)) (files/parse-http-date (files/http-date t))) (str t)))))

;; ---- ETags ----

(deftest file-etag-shape
  (is (= "\"100-b690b434e8\"" (files/file-etag 256 784111777000))))

(deftest none-match-cases
  (is (files/none-match? "*" "\"b\""))
  (is (files/none-match? "\"a\", W/\"b\"" "\"b\""))
  (is (not (files/none-match? "\"c\"" "\"b\"")))
  (is (not (files/none-match? nil "\"b\"")))
  (is (not (files/none-match? "" "\"b\""))))

(deftest strong-match-cases
  (is (files/strong-match? "\"a\"" "\"a\""))
  (is (not (files/strong-match? "W/\"a\"" "\"a\"")))
  (is (not (files/strong-match? "\"a\"" "\"b\""))))

;; ---- Range ----

(deftest parse-range-table
  (doseq [[h want] [["bytes=0-0" [0 0]] ["bytes=10-19" [10 19]] ["bytes=250-999" [250 255]]
                    ["bytes=10-" [10 255]] ["bytes=-10" [246 255]] ["bytes=-999" [0 255]]
                    ["bytes=-0" :unsatisfiable] ["bytes=256-" :unsatisfiable]
                    ["bytes=20-10" nil] ["bytes=0-1,5-6" nil] ["items=0-1" nil]
                    ["bytes=" nil] ["bytes=a-b" nil] [nil nil] [" bytes = 1 - 2 " [1 2]]
                    ["bytes=5-1" nil] ["bytes=-5" [251 255]] ["bytes=-" nil]
                    ["garbage" nil] ["bytes=1-2-3" nil] ["bytes=x" nil]]]
    (is (= want (files/parse-range h 256)) (pr-str h)))
  (is (= :unsatisfiable (files/parse-range "bytes=0-" 0))))

;; ---- conditional (Task 4) ----

(def ^:private bs (byte-array (map unchecked-byte (range 256))))
(def ^:private mtime 784111777000)
(def ^:private etag (files/file-etag 256 mtime))
(def ^:private lm (files/http-date mtime))
(defn- meta-for [^bytes b]
  {:size (alength b) :mtime mtime :etag (files/file-etag (alength b) mtime) :last-modified lm
   :slice #(java.util.Arrays/copyOfRange b (int %1) (int (+ %1 %2)))})
(def ^:private m (meta-for bs))
(defn- rq ([] (rq {})) ([hs] (rq :get hs)) ([method hs] {:request-method method :uri "/f" :headers hs}))
(def ^:private ok {:status 200 :headers {"Content-Type" "application/octet-stream"} :body bs})
(defn- hv [resp name]
  (some (fn [[k v]] (when (= (str/lower-case k) (str/lower-case name)) v)) (:headers resp)))
(defn- hcount [resp name]
  (count (filter (fn [[k _]] (= (str/lower-case k) (str/lower-case name))) (:headers resp))))

(deftest conditional-200-adds-validators
  (let [r (files/conditional (rq) ok m)]
    (is (= 200 (:status r)))
    (is (= etag (hv r "etag")))
    (is (= lm (hv r "last-modified")))
    (is (= "bytes" (hv r "accept-ranges")))
    (is (identical? bs (:body r)))))

(deftest conditional-304-on-etag
  (is (= 304 (:status (files/conditional (rq {"if-none-match" etag}) ok m))))
  (is (= 304 (:status (files/conditional (rq {"if-none-match" (str "W/" etag)}) ok m))))
  (is (nil? (:body (files/conditional (rq {"if-none-match" etag}) ok m)))))

(deftest conditional-304-on-ims
  (is (= 304 (:status (files/conditional (rq {"if-modified-since" lm}) ok m))))
  (is (= 304 (:status (files/conditional (rq {"if-modified-since" (files/http-date (+ mtime 5000))}) ok m))))
  (is (= 200 (:status (files/conditional (rq {"if-modified-since" (files/http-date (- mtime 5000))}) ok m)))))

(deftest etag-mismatch-ignores-ims
  (is (= 200 (:status (files/conditional (rq {"if-none-match" "\"x\"" "if-modified-since" (files/http-date (+ mtime 5000))}) ok m)))))

(deftest conditional-206
  (let [r (files/conditional (rq {"range" "bytes=10-19"}) ok m)]
    (is (= 206 (:status r)))
    (is (= "bytes 10-19/256" (hv r "content-range")))
    (is (= (range 10 20) (map #(bit-and % 0xff) (:body r))))))

(deftest conditional-416
  (let [r (files/conditional (rq {"range" "bytes=300-"}) ok m)]
    (is (= 416 (:status r)))
    (is (= "bytes */256" (hv r "content-range")))
    (is (nil? (:body r)))))

(deftest if-range-cases
  (is (= 206 (:status (files/conditional (rq {"range" "bytes=0-1" "if-range" etag}) ok m))))
  (is (= 200 (:status (files/conditional (rq {"range" "bytes=0-1" "if-range" "\"other\""}) ok m))))
  (is (= 206 (:status (files/conditional (rq {"range" "bytes=0-1" "if-range" lm}) ok m))))
  (is (= 200 (:status (files/conditional (rq {"range" "bytes=0-1" "if-range" (files/http-date (+ mtime 1000))}) ok m))))
  (is (= 200 (:status (files/conditional (rq {"range" "bytes=0-1" "if-range" (str "W/" etag)}) ok m)))))

(deftest none-match-beats-range
  (is (= 304 (:status (files/conditional (rq {"range" "bytes=0-1" "if-none-match" etag}) ok m)))))

(deftest head-ignores-range
  (let [r (files/conditional (rq :head {"range" "bytes=0-1"}) ok m)]
    (is (= 200 (:status r)))
    (is (= etag (hv r "etag")))))

(deftest post-and-non-200-untouched
  (is (= ok (files/conditional (rq :post {"range" "bytes=0-1"}) ok m)))
  (let [nf {:status 404 :body "nf"}]
    (is (= nf (files/conditional (rq {"range" "bytes=0-1"}) nf m)))))

(deftest zero-length
  (let [e (byte-array 0) m0 (meta-for e) r (assoc ok :body e)]
    (is (= 200 (:status (files/conditional (rq) r m0))))
    (let [x (files/conditional (rq {"range" "bytes=0-"}) r m0)]
      (is (= 416 (:status x)))
      (is (= "bytes */0" (hv x "content-range"))))))

(deftest a-304-keeps-only-cache-headers
  (let [r (files/conditional (rq {"if-none-match" etag})
                             (assoc ok :headers {"Content-Type" "x/y" "X-Other" "1" "Cache-Control" "max-age=5" "Vary" "Accept-Encoding"})
                             m)]
    (is (= 304 (:status r)))
    (is (nil? (hv r "content-type")))
    (is (nil? (hv r "x-other")))
    (is (= "max-age=5" (hv r "cache-control")))
    (is (= "Accept-Encoding" (hv r "vary")))
    (is (= etag (hv r "etag")))))

(deftest existing-validator-headers-replaced
  (let [r (files/conditional (rq) (assoc ok :headers {"etag" "\"stale\"" "Accept-Ranges" "none"}) m)]
    (is (= 1 (hcount r "etag")))
    (is (= etag (hv r "etag")))
    (is (= 1 (hcount r "accept-ranges")))))

;; ---- wrap-file-conditions over a real server ----

(def ^:private f256
  (let [f (java.io.File/createTempFile "plumeria-files" ".bin")]
    (.deleteOnExit f)
    (with-open [o (java.io.FileOutputStream. f)] (.write o ^bytes bs))
    f))

(defn- wire-handler [req]
  (case (:uri req)
    "/mine"  {:status 200 :headers {"ETag" "\"mine\""} :body f256}
    "/range" {:status 200 :body (response/file-range f256 0 10)}
    {:status 200 :body f256}))

(def ^:private server (http/run-server (files/wrap-file-conditions wire-handler) {:port 0 :idle-ms 5000}))

(defn- get-req [path & [extra]] (str "GET " path " HTTP/1.1\r\nHost: x\r\n" (or extra "") "\r\n"))

(deftest wire-206-then-304
  (let [[s in] (client/open (:port server))]
    (client/send! s (get-req "/f" "Range: bytes=100-199\r\n"))
    (let [{:keys [head status body]} (client/read-response in)
          tag (client/head-value head "etag")]
      (is (= 206 status))
      (is (= "bytes 100-199/256" (client/head-value head "content-range")))
      (is (= (range 100 200) (map #(bit-and % 0xff) body)))
      (client/send! s (get-req "/f" (str "If-None-Match: " tag "\r\n")))
      (is (= 304 (:status (client/read-response in)))))
    (client/close s)))

(deftest wire-handler-etag-kept
  (let [[s in] (client/open (:port server))]
    (client/send! s (get-req "/mine" "If-None-Match: \"mine\"\r\n"))
    (let [{:keys [head status]} (client/read-response in)]
      (is (= 304 status))
      (is (= "\"mine\"" (client/head-value head "etag"))))
    (client/close s)))

(deftest wire-file-range-passes-through
  (let [[s in] (client/open (:port server))]
    (client/send! s (get-req "/range" "Range: bytes=0-1\r\n"))
    (let [{:keys [head status body]} (client/read-response in)]
      (is (= 200 status))
      (is (nil? (client/head-value head "etag")))
      (is (= 10 (alength ^bytes body))))
    (client/close s)))


(deftest missing-file-is-not-conditioned
  (let [missing (java.io.File. "/nonexistent/plumeria-f15-missing")
        h (files/wrap-file-conditions (fn [_] {:status 200 :body missing}))]
    (doseq [hs [{"if-modified-since" "Sun, 06 Nov 1994 08:49:37 GMT"} {"range" "bytes=0-1"} {}]]
      (let [r (h (rq hs))]
        (is (= 200 (:status r)) (pr-str hs))
        (is (identical? missing (:body r)))
        (is (nil? (hv r "etag")))))))

(let [{:keys [fail error]} (run-tests 'plumeria.files-test)]
  (when (pos? (+ fail error)) (System/exit 1)))
