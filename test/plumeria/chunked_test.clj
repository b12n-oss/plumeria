(ns plumeria.chunked-test
  "F.1 gate: chunked request bodies over the wire. Decoding, pipelining after a
  chunked body, the framing rejects, 100-continue on the chunked path, and the
  request deadline. Real http-listen on a background future; raw requests via
  plumeria.test-client."
  (:require [clojure.test :refer [deftest is run-tests]]
            [plumeria.core :as http]
            [plumeria.test-client :as client]
            [clojure.string :as str]))

(def ^:const PORT 18200)
(def ^:const STALL-PORT 18201)
(def ^:const CONTINUE "HTTP/1.1 100 Continue\r\n\r\n")

(defn- handler [req]
  (case (:uri req)
    "/echo"    {:status 200 :body (.readAllBytes (:body req))}
    "/headers" {:status 200 :body (pr-str [(get-in req [:headers "transfer-encoding"])
                                           (get-in req [:headers "content-length"])])}
    {:status 200 :body "ok"}))

(defonce ^:private servers
  (do (future (http/http-listen PORT handler {:max-body 1024}))
      (future (http/http-listen STALL-PORT handler {:idle-ms 600 :request-ms 900}))
      (Thread/sleep 400)
      :started))

(defn- ascii [s] (.getBytes ^String s "US-ASCII"))

(defn- send-bytes! [sock ^bytes bs]
  (let [out (.getOutputStream sock)]
    (.write out bs)
    (.flush out)))

(defn- recv-bytes
  "Read until the server closes (or a read times out); all bytes received."
  [sock]
  (let [in (.getInputStream sock) buf (byte-array 4096)]
    (loop [acc []]
      (let [n (try (.read in buf) (catch Exception _ -1))]
        (if (pos? n)
          (recur (into acc (take n buf)))
          (byte-array acc))))))

(defn- exchange
  "Send each byte array (or string) in `parts` on one fresh connection, then
  read to close; answers the response as a Latin-1 string (byte-exact)."
  [port & parts]
  (let [c (client/connect "127.0.0.1" port)]
    (client/set-recv-timeout! c 2000)
    (doseq [p parts] (send-bytes! c (if (string? p) (ascii p) p)))
    (let [bs (recv-bytes c)]
      (client/close c)
      (String. ^bytes bs "ISO-8859-1"))))

(defn- status-lines [resp] (re-seq #"HTTP/1\.1 \d{3}" resp))

(defn- body-of [resp] (subs resp (+ 4 (str/index-of resp "\r\n\r\n"))))

(deftest chunked-binary-round-trip
  (let [body (byte-array (map unchecked-byte (range 256)))
        resp (exchange PORT
                       (str "POST /echo HTTP/1.1\r\nTransfer-Encoding: chunked\r\n"
                            "Connection: close\r\n\r\n80\r\n")
                       (java.util.Arrays/copyOfRange body 0 128)
                       "\r\n80\r\n"
                       (java.util.Arrays/copyOfRange body 128 256)
                       "\r\n0\r\n\r\n")]
    (is (str/starts-with? resp "HTTP/1.1 200") resp)
    (is (= (seq body) (seq (.getBytes ^String (body-of resp) "ISO-8859-1"))))))

(deftest chunked-headers-kept
  (let [resp (exchange PORT (str "POST /headers HTTP/1.1\r\nTransfer-Encoding: chunked\r\n"
                                 "Connection: close\r\n\r\n3\r\nabc\r\n0\r\n\r\n"))]
    (is (= "[\"chunked\" nil]" (body-of resp)) resp)))

(deftest chunked-pipelined
  (let [resp (exchange PORT (str "POST /echo HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n"
                                 "3\r\nabc\r\n0\r\n\r\n"
                                 "GET /echo HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n"
                                 "2\r\nhi\r\n0\r\n\r\n"
                                 "GET /headers HTTP/1.1\r\nConnection: close\r\n\r\n"))]
    (is (= ["HTTP/1.1 200" "HTTP/1.1 200" "HTTP/1.1 200"] (status-lines resp)) resp)
    (is (< (str/index-of resp "abc") (str/index-of resp "hi")) resp)))

(deftest chunked-rejects
  (doseq [[raw code] [["POST / HTTP/1.1\r\nTransfer-Encoding: chunked\r\nContent-Length: 3\r\n\r\nabc" "400"]
                      ["POST / HTTP/1.0\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n" "400"]
                      ["POST / HTTP/1.1\r\nTransfer-Encoding: gzip, chunked\r\n\r\n" "501"]
                      ["POST / HTTP/1.1\r\nTransfer-Encoding: chunked, gzip\r\n\r\n" "400"]
                      ["POST / HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n800\r\n" "413"]
                      [(str "POST / HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n0\r\nX-A: "
                            (apply str (repeat 9000 "a")) "\r\n\r\n") "431"]]]
    (let [resp (exchange PORT raw)]
      (is (str/includes? (first (str/split resp #"\r\n")) (str " " code " ")) (subs raw 0 (min 60 (count raw)))))))

(deftest bad-chunk-framing-closes
  (let [resp (exchange PORT (str "POST / HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\nzz\r\n"
                                 "GET / HTTP/1.1\r\nConnection: close\r\n\r\n"))]
    (is (= ["HTTP/1.1 400"] (status-lines resp)) resp)))

(deftest chunked-continue
  (let [c (client/connect "127.0.0.1" PORT)]
    (client/set-recv-timeout! c 500)
    (client/send! c (str "POST /echo HTTP/1.1\r\nTransfer-Encoding: chunked\r\n"
                         "Expect: 100-continue\r\nConnection: close\r\n\r\n"))
    (let [first-read (client/recv c)]
      (client/set-recv-timeout! c 2000)
      (client/send! c "5\r\nhello\r\n0\r\n\r\n")
      (let [more (client/recv-all c)]
        (client/close c)
        (is (= CONTINUE first-read) "a 100 arrives before the body is sent")
        (is (str/starts-with? more "HTTP/1.1 200") more)
        (is (str/ends-with? more "hello") more)))))

(deftest chunked-continue-body-sent-early
  (let [resp (exchange PORT (str "POST /echo HTTP/1.1\r\nTransfer-Encoding: chunked\r\n"
                                 "Expect: 100-continue\r\nConnection: close\r\n\r\n"
                                 "5\r\nhello\r\n0\r\n\r\n"))]
    (is (str/starts-with? resp CONTINUE) resp)
    (is (< (str/index-of resp "100 Continue") (str/index-of resp "HTTP/1.1 200")) resp)
    (is (str/ends-with? resp "hello") resp)))

(deftest chunked-stall-408
  (let [c  (client/connect "127.0.0.1" STALL-PORT)
        _  (client/set-recv-timeout! c 2000)
        t0 (System/currentTimeMillis)]
    (client/send! c "POST /echo HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhe")
    (let [resp (client/recv-all c)
          dt   (- (System/currentTimeMillis) t0)]
      (client/close c)
      (is (str/includes? (first (str/split resp #"\r\n")) " 408 ") resp)
      (is (< 700 dt 1700) (str "408 after " dt " ms")))))

;; ALWAYS exit (the server futures never return): 0 on success, 1 on failure.
(let [{:keys [fail error]} (run-tests 'plumeria.chunked-test)]
  (System/exit (if (pos? (+ fail error)) 1 0)))
