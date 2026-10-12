(ns plumeria.stream-body-test
  "F.12 gate: request bodies streamed to handlers that ask (:stream-body). The
  handler reading before the body is all sent, round trips and pipelining, the
  lazy 100, drain-or-close, the per-read timeout, failure statuses, the
  :max-stream-body cap and the predicate. Real http-listen on background
  futures; raw requests via plumeria.test-client."
  (:require [clojure.test :refer [deftest is run-tests]]
            [plumeria.core :as http]
            [plumeria.test-client :as client]
            [clojure.string :as str]))

(def ^:const PORT 18210)
(def ^:const STALL-PORT 18211)
(def ^:const STOP-PORT 18212)
(def ^:const VAR-PORT 18213)
(def ^:const CONTINUE "HTTP/1.1 100 Continue\r\n\r\n")

(def ^:private events (atom []))
(def ^:private first-seen (atom (promise)))
(def ^:private kept (atom nil))

(defn- read-n
  "Exactly `n` bytes from `in` (fewer only at its end)."
  [^java.io.InputStream in n]
  (let [buf (byte-array n)]
    (loop [off 0]
      (if (= off n)
        buf
        (let [r (.read in buf off (- n off))]
          (if (neg? r) (java.util.Arrays/copyOf buf off) (recur (+ off r))))))))

(defn- handler [req]
  (let [in (:body req)]
    (case (:uri req)
      "/s/echo"   {:status 200 :body (.readAllBytes in)}
      "/s/first"  (let [head (read-n in 5)]
                    (deliver @first-seen (String. ^bytes head "UTF-8"))
                    {:status 200 :body (str (String. ^bytes head "UTF-8")
                                            (String. ^bytes (.readAllBytes in) "UTF-8"))})
      "/s/ignore" {:status 200 :body "ignored"}
      "/s/catch"  (try (.readAllBytes in) {:status 200 :body "read"}
                       (catch java.io.IOException _ {:status 200 :body "caught"}))
      "/s/keep"   (do (reset! kept in) {:status 200 :body "kept"})
      "/s/slow"   (do (Thread/sleep 600)
                      {:status 200 :body (str "read " (alength ^bytes (.readAllBytes in)))})
      "/b/echo"   {:status 200 :body (.readAllBytes in)}
      {:status 200 :body "ok"})))

(defn- stream? [req]
  (when (= "/pred-boom" (:uri req)) (throw (IllegalStateException. "pred boom")))
  (str/starts-with? (:uri req) "/s/"))

(def ^:private base-opts
  {:max-body 1024 :max-stream-body 1048576 :stream-body stream?
   :on-error (fn [e] (swap! events conj e))})

(defonce ^:private servers
  (do (future (http/http-listen PORT handler base-opts))
      (future (http/http-listen STALL-PORT handler (assoc base-opts :body-read-ms 600)))
      ;; a var predicate, the usual way to pass a reloadable fn
      (future (http/http-listen VAR-PORT handler (assoc base-opts :stream-body #'stream?)))
      (Thread/sleep 400)
      :started))

(defn- ascii [s] (.getBytes ^String s "ISO-8859-1"))

(defn- send-bytes! [sock ^bytes bs]
  (let [out (.getOutputStream sock)]
    (.write out bs)
    (.flush out)))

(defn- recv-bytes
  "Read until the server closes (or a read times out); all bytes received."
  [sock]
  (let [in (.getInputStream sock) buf (byte-array 4096)]
    (loop [acc (java.io.ByteArrayOutputStream.)]
      (let [n (try (.read in buf) (catch Exception _ -1))]
        (if (pos? n)
          (do (.write acc buf 0 n) (recur acc))
          (.toByteArray acc))))))

(defn- exchange
  "Send each byte array (or string) in `parts` on one fresh connection, then
  read to close; answers the response as a Latin-1 string (byte-exact)."
  [port & parts]
  (let [c (client/connect "127.0.0.1" port)]
    (client/set-recv-timeout! c 3000)
    (doseq [p parts] (send-bytes! c (if (string? p) (ascii p) p)))
    (let [bs (recv-bytes c)]
      (client/close c)
      (String. ^bytes bs "ISO-8859-1"))))

(defn- status-lines [resp] (re-seq #"HTTP/1\.1 \d{3}" resp))
(defn- status-of [resp] (first (status-lines resp)))
(defn- body-of [resp] (subs resp (+ 4 (str/index-of resp "\r\n\r\n"))))
(defn- closes? [resp] (str/includes? (str/lower-case resp) "connection: close"))

(deftest handler-reads-before-body-sent
  (reset! first-seen (promise))
  (let [c (client/connect "127.0.0.1" PORT)]
    (client/set-recv-timeout! c 3000)
    (client/send! c "POST /s/first HTTP/1.1\r\nContent-Length: 10\r\nConnection: close\r\n\r\nhello")
    (is (= "hello" (deref @first-seen 2000 :not-seen)) "the handler read before the rest was sent")
    (client/send! c "world")
    (let [resp (client/recv-all c)]
      (client/close c)
      (is (str/ends-with? resp "helloworld") resp))))

(deftest content-length-round-trip-then-pipelined
  (let [body (byte-array (map unchecked-byte (range 256)))
        resp (exchange PORT "POST /s/echo HTTP/1.1\r\nContent-Length: 256\r\n\r\n" body
                       "GET /b/echo HTTP/1.1\r\nConnection: close\r\n\r\n")]
    (is (= ["HTTP/1.1 200" "HTTP/1.1 200"] (status-lines resp)) resp)
    (let [i (+ 4 (str/index-of resp "\r\n\r\n"))]
      (is (= (seq body) (seq (.getBytes ^String (subs resp i (+ i 256)) "ISO-8859-1")))))))

(deftest chunked-round-trip
  (let [body (byte-array (map unchecked-byte (range 256)))
        resp (exchange PORT
                       (str "POST /s/echo HTTP/1.1\r\nTransfer-Encoding: chunked\r\n"
                            "Connection: close\r\n\r\n80\r\n")
                       (java.util.Arrays/copyOfRange body 0 128)
                       "\r\n80\r\n"
                       (java.util.Arrays/copyOfRange body 128 256)
                       "\r\n0\r\n\r\n")]
    (is (= "HTTP/1.1 200" (status-of resp)) resp)
    (is (= (seq body) (seq (.getBytes ^String (body-of resp) "ISO-8859-1"))))))

(deftest lazy-continue-not-sent
  (let [t0   (System/currentTimeMillis)
        resp (exchange PORT "POST /s/ignore HTTP/1.1\r\nContent-Length: 5\r\nExpect: 100-continue\r\n\r\n")
        dt   (- (System/currentTimeMillis) t0)]
    (is (str/starts-with? resp "HTTP/1.1 200") resp)
    (is (not (str/includes? resp "100 Continue")) resp)
    (is (closes? resp) resp)
    (is (< dt 2000) (str "the server closed, not the client timeout: " dt " ms"))))

(deftest lazy-continue-sent-on-read
  (let [c (client/connect "127.0.0.1" PORT)]
    (client/set-recv-timeout! c 1000)
    (client/send! c (str "POST /s/echo HTTP/1.1\r\nTransfer-Encoding: chunked\r\n"
                         "Expect: 100-continue\r\nConnection: close\r\n\r\n"))
    (let [first-read (client/recv c)]
      (client/set-recv-timeout! c 3000)
      (client/send! c "5\r\nhello\r\n0\r\n\r\n")
      (let [more (client/recv-all c)]
        (client/close c)
        (is (= CONTINUE first-read) "the handler's first read sent the 100")
        (is (str/starts-with? more "HTTP/1.1 200") more)
        (is (str/ends-with? more "hello") more)))))

(deftest small-leftover-drained
  (let [resp (exchange PORT "POST /s/ignore HTTP/1.1\r\nContent-Length: 100\r\n\r\n"
                       (apply str (repeat 100 "x"))
                       "GET /b/echo HTTP/1.1\r\nConnection: close\r\n\r\n")]
    (is (= ["HTTP/1.1 200" "HTTP/1.1 200"] (status-lines resp)) resp)))

(deftest large-leftover-closes
  (let [resp (exchange PORT "POST /s/ignore HTTP/1.1\r\nContent-Length: 200000\r\n\r\n"
                       (byte-array 200000)
                       "GET /b/echo HTTP/1.1\r\n\r\n")]
    (is (= ["HTTP/1.1 200"] (status-lines resp)) resp)
    (is (closes? resp) resp)))

(deftest stall-408
  (let [c  (client/connect "127.0.0.1" STALL-PORT)
        _  (client/set-recv-timeout! c 3000)
        t0 (System/currentTimeMillis)]
    (client/send! c "POST /s/echo HTTP/1.1\r\nContent-Length: 10\r\n\r\nhel")
    (let [resp (client/recv-all c)
          dt   (- (System/currentTimeMillis) t0)]
      (client/close c)
      (is (= "HTTP/1.1 408" (status-of resp)) resp)
      (is (< 500 dt 1600) (str "408 after " dt " ms")))))

(deftest bad-chunk-400
  (reset! events [])
  (let [resp (exchange PORT (str "POST /s/echo HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n"
                                 "5\r\nhello\r\nzz\r\n"))]
    (is (= ["HTTP/1.1 400"] (status-lines resp)) resp)
    (is (not-any? #(= :handler-threw (:type %)) @events) (pr-str (map :type @events)))))

(deftest caught-failure-closes
  (let [resp (exchange PORT (str "POST /s/catch HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n"
                                 "5\r\nhello\r\nzz\r\n"))]
    (is (= "HTTP/1.1 200" (status-of resp)) resp)
    (is (= "caught" (body-of resp)) resp)
    (is (closes? resp) resp)))

(deftest over-cap-413
  (let [resp (exchange PORT (str "POST /s/echo HTTP/1.1\r\nContent-Length: 2000000\r\n"
                                 "Expect: 100-continue\r\n\r\n"))]
    (is (= "HTTP/1.1 413" (status-of resp)) resp)
    (is (not (str/includes? resp "100 Continue")) resp)))

(deftest predicate-false-is-buffered
  (let [resp (exchange PORT "POST /b/echo HTTP/1.1\r\nContent-Length: 2000\r\n\r\n")]
    (is (= "HTTP/1.1 413" (status-of resp)) resp)))

(deftest predicate-throws-500
  (reset! events [])
  (let [resp (exchange PORT "POST /pred-boom HTTP/1.1\r\nContent-Length: 3\r\n\r\nabc")]
    (is (= "HTTP/1.1 500" (status-of resp)) resp)
    (is (some #(and (= :handler-threw (:type %)) (= "/pred-boom" (get-in % [:request :uri])))
              @events)
        (pr-str @events))))

(deftest head-with-streamed-body-failure
  (let [resp (exchange PORT "HEAD /s/echo HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\nzz\r\n")]
    (is (= "HTTP/1.1 400" (status-of resp)) resp)
    (is (str/ends-with? resp "\r\n\r\n") "no body after the head")))

(deftest stored-stream-throws-after-return
  (reset! kept nil)
  (let [resp (exchange PORT "POST /s/keep HTTP/1.1\r\nContent-Length: 5\r\nConnection: close\r\n\r\nhello")]
    (is (= "HTTP/1.1 200" (status-of resp)) resp)
    (is (some? @kept))
    (is (try (.read ^java.io.InputStream @kept) false
             (catch java.io.IOException _ true))
        "a read after the handler returned throws")))

;; ALWAYS exit (the server futures never return): 0 on success, 1 on failure.
;; the stop fn's drain lets an in-flight streamed request finish, even when its
;; body arrived with the head and the handler hasn't read yet
(deftest stop-lets-streamed-request-finish
  (let [stop (http/http-listen STOP-PORT handler (assoc base-opts :stream-body true))
        _    (Thread/sleep 200)
        c    (client/connect "127.0.0.1" STOP-PORT)]
    (client/set-recv-timeout! c 3000)
    (client/send! c "POST /s/slow HTTP/1.1\r\nContent-Length: 5\r\n\r\nhello")
    (Thread/sleep 150)
    (let [drained (future (stop 3000))
          resp    (client/recv-all c)]
      (client/close c)
      (is (str/starts-with? resp "HTTP/1.1 200") resp)
      (is (str/ends-with? resp "read 5") resp)
      (is (true? @drained)))))

(deftest var-predicate-streams
  (let [resp (exchange VAR-PORT (str "POST /s/echo HTTP/1.1\r\nContent-Length: 2000\r\n"
                                     "Connection: close\r\n\r\n" (apply str (repeat 2000 "v"))))]
    (is (= "HTTP/1.1 200" (status-of resp)) resp)))

(let [{:keys [fail error]} (run-tests 'plumeria.stream-body-test)]
  (System/exit (if (pos? (+ fail error)) 1 0)))
