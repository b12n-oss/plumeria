(ns plumeria.file-test
  "F.15: File and file-range response bodies in core, over a real server."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests]]
            [jolt.fibers :as fibers]
            [plumeria.core :as http]
            [plumeria.gzip :as gzip]
            [plumeria.response :as response]
            [plumeria.test-client :as client]))

(defn- temp-file ^java.io.File [^bytes content]
  (let [f (java.io.File/createTempFile "plumeria-file" ".bin")]
    (.deleteOnExit f)
    (with-open [o (java.io.FileOutputStream. f)] (.write o content))
    f))

(def ^:private bytes-256 (byte-array (map unchecked-byte (range 256))))
(def ^:private f256 (temp-file bytes-256))
(def ^:private text-f (temp-file (.getBytes (apply str (repeat 400 "hello text ")) "UTF-8")))

(defn- slice [^bytes b from n] (java.util.Arrays/copyOfRange b (int from) (int (+ from n))))

(defn- handler [req]
  (case (:uri req)
    "/range"  {:status 206 :headers {"Content-Range" "bytes 10-19/256"} :body (response/file-range f256 10 10)}
    "/whole"  {:status 200 :body f256}
    "/short"  {:status 206 :body (response/file-range f256 250 10)}
    "/text"   {:status 200 :headers {"Content-Type" "text/plain"} :body (response/file-range text-f 0 (.length text-f))}
    {:status 404 :body "nf"}))

(def ^:private server (http/run-server (gzip/wrap-gzip handler) {:port 0 :idle-ms 5000}))
(def ^:private port (:port server))

(defn- req [method path & [extra]]
  (str method " " path " HTTP/1.1\r\nHost: x\r\n" (or extra "") "\r\n"))

(deftest file-range-validates
  (is (thrown? IllegalArgumentException (response/file-range f256 -1 2)))
  (is (thrown? IllegalArgumentException (response/file-range f256 0 -1)))
  (is (thrown? IllegalArgumentException (response/file-range "x" 0 1)))
  (is (= :file (response/body-kind (response/file-range f256 0 1))))
  (is (response/file-range? (response/file-range f256 0 1)))
  (is (not (response/file-range? f256))))

(deftest file-range-sends-the-slice
  (let [[s in] (client/open port)]
    (client/send! s (req "GET" "/range"))
    (let [{:keys [head status body]} (client/read-response in)]
      (is (= 206 status))
      (is (= "10" (client/head-value head "content-length")))
      (is (= (seq (slice bytes-256 10 10)) (seq body))))
    (client/close s)))

(deftest file-range-keeps-alive
  (let [[s in] (client/open port)]
    (client/send! s (str (req "GET" "/range") (req "GET" "/whole")))
    (let [a (client/read-response in) b (client/read-response in)]
      (is (= 206 (:status a)))
      (is (= 200 (:status b)))
      (is (= "256" (client/head-value (:head b) "content-length")))
      (is (= (seq bytes-256) (seq (:body b)))))
    (client/close s)))

(deftest file-range-head
  (let [[s in] (client/open port)]
    (client/send! s (str (req "HEAD" "/range") (req "GET" "/whole")))
    (let [a (client/read-response in true) b (client/read-response in)]
      (is (= "10" (client/head-value (:head a) "content-length")))
      (is (= 200 (:status b)))
      (is (= (seq bytes-256) (seq (:body b)))))
    (client/close s)))

(deftest file-range-past-eof-closes
  (let [[s in] (client/open port)]
    (client/send! s (req "GET" "/short"))
    (let [head (client/read-head in)
          body (client/read-n in 10)]
      (is (= "10" (client/head-value head "content-length")))
      (is (= (seq (slice bytes-256 250 6)) (seq body)))
      (is (= -1 (try (.read ^java.io.InputStream in) (catch Exception _ -1)))))
    (client/close s)))

(deftest gzip-leaves-file-range-alone
  (let [[s in] (client/open port)]
    (client/send! s (req "GET" "/text" "Accept-Encoding: gzip\r\n"))
    (let [{:keys [head body]} (client/read-response in)]
      (is (nil? (client/head-value head "content-encoding")))
      (is (= (.length text-f) (alength ^bytes body))))
    (client/close s)))

;; ---- the disk pool (Task 2) ----

(def ^:private big-f (temp-file (byte-array (* 8 1024 1024) (unchecked-byte 7))))
(def ^:private seen-pool (atom nil))

(defn- pool-handler [req]
  (reset! seen-pool (:plumeria/file-pool req))
  (case (:uri req)
    "/big"     {:status 200 :body big-f}
    "/missing" {:status 200 :body (java.io.File. "/nonexistent/plumeria-f15")}
    {:status 200 :body f256}))

(def ^:private pool-server (http/run-server pool-handler {:port 0 :idle-ms 5000 :file-threads 2 :on-error (fn [_] nil)}))

(defn- wait-until [pred ms]
  (loop [left ms]
    (cond (pred) true
          (neg? left) false
          :else (do (Thread/sleep 20) (recur (- left 20))))))

(deftest reads-run-on-the-disk-pool
  (let [seen (atom [])]
    (with-redefs [plumeria.write/read-slice
                  (fn [^java.io.InputStream in ^bytes buf n]
                    (swap! seen conj (fibers/pool-name (fibers/pool-of (fibers/current-fiber))))
                    (.read in buf 0 (int n)))]
      (let [[s in] (client/open (:port pool-server))]
        (client/send! s (req "GET" "/whole"))
        (is (= (seq bytes-256) (seq (:body (client/read-response in)))))
        (client/close s)))
    (is (seq @seen))
    (is (every? #{:plumeria-file} @seen))))

(deftest request-carries-the-pool
  (let [[s in] (client/open (:port pool-server))]
    (client/send! s (req "GET" "/whole"))
    (client/read-response in)
    (client/close s))
  (is (fibers/pool? @seen-pool))
  (is (= 2 (fibers/pool-size @seen-pool))))

(deftest default-file-threads
  (let [seen (atom nil)
        srv  (http/run-server (fn [r] (reset! seen (:plumeria/file-pool r)) {:status 200 :body "x"}) {:port 0})
        [s in] (client/open (:port srv))]
    (client/send! s (req "GET" "/"))
    (client/read-response in)
    (client/close s)
    (http/stop-server srv)
    (is (= (fibers/carrier-count) (fibers/pool-size @seen)))))

(deftest client-gone-mid-transfer-frees-the-file
  (let [before (http/open-file-transfers)
        [s in] (client/open (:port pool-server))]
    (client/send! s (req "GET" "/big"))
    (client/read-head in)
    (client/read-n in 65536)
    (client/close s)
    (is (wait-until #(= before (http/open-file-transfers)) 2000))))

(deftest open-failure-is-500
  (let [before (http/open-file-transfers)
        [s in] (client/open (:port pool-server))]
    (client/send! s (req "GET" "/missing"))
    (let [{:keys [status]} (client/read-response in)]
      (is (= 500 status)))
    (is (= -1 (try (.read ^java.io.InputStream in) (catch Exception _ -1))))
    (client/close s)
    (is (wait-until #(= before (http/open-file-transfers)) 2000))))

(deftest stop-during-transfer
  (let [srv    (http/run-server (fn [_] {:status 200 :body big-f}) {:port 0 :idle-ms 5000})
        before (http/open-file-transfers)
        [s in] (client/open (:port srv))]
    (client/send! s (req "GET" "/"))
    (client/read-head in)
    (client/read-n in 8192)
    (Thread/sleep 100)
    (let [t0 (System/nanoTime)]
      (http/stop-server srv 200)
      (is (< (/ (- (System/nanoTime) t0) 1e6) 2000)))
    (is (wait-until #(= before (http/open-file-transfers)) 2000))
    (client/close s)))

(deftest read-error-mid-transfer-closes
  (let [calls  (atom 0)
        events (atom [])
        srv    (http/run-server (fn [_] {:status 200 :body big-f})
                                {:port 0 :idle-ms 5000 :on-error #(swap! events conj (:type %))})
        before (http/open-file-transfers)]
    (with-redefs [plumeria.write/read-slice
                  (fn [^java.io.InputStream in ^bytes buf n]
                    (if (= 2 (swap! calls inc))
                      (throw (java.io.IOException. "EIO"))
                      (.read in buf 0 (int n))))]
      (let [[s in] (client/open (:port srv))]
        (client/send! s (req "GET" "/"))
        (let [head (client/read-head in)
              body (client/read-n in (* 8 1024 1024))]
          (is (= (str (* 8 1024 1024)) (client/head-value head "content-length")))
          (is (= 65536 (alength ^bytes body))))
        (client/close s)))
    (is (wait-until #(= before (http/open-file-transfers)) 2000))
    (is (some #{:file-failed} @events))
    (http/stop-server srv)))

(let [{:keys [fail error]} (run-tests 'plumeria.file-test)]
  (when (pos? (+ fail error)) (System/exit 1)))
