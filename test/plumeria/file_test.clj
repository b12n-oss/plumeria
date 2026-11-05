(ns plumeria.file-test
  "F.15: File and file-range response bodies in core, over a real server."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests]]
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

(let [{:keys [fail error]} (run-tests 'plumeria.file-test)]
  (when (pos? (+ fail error)) (System/exit 1)))
