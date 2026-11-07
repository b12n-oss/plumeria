(ns plumeria.ring-compat-test
  "P3.T1: Ring-core middleware runs against a real Plumeria server."
  (:require [clojure.test :refer [deftest is run-tests]]
            [plumeria.core :as http]
            [plumeria.test-client :as client]
            [ring.middleware.params :refer [wrap-params]]
            [ring.middleware.keyword-params :refer [wrap-keyword-params]]
            [ring.middleware.cookies :refer [wrap-cookies]]
            [ring.middleware.session :refer [wrap-session]]
            [ring.middleware.not-modified :refer [wrap-not-modified]]
            [plumeria.gzip :refer [wrap-gzip]]
            [ring.util.codec :as codec]
            [ring.util.response :as response]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [ring.websocket :as rws])
  (:import (java.net Socket)))

(def ^:const PORT 18170)

(defn- recv-bytes
  "Read all response bytes from socket until peer closes."
  [^Socket s]
  (let [in (.getInputStream s)
        out (java.io.ByteArrayOutputStream.)
        buf (byte-array 65536)]
    (loop []
      (let [n (try (.read in buf) (catch Exception _ -1))]
        (when (pos? n)
          (.write out buf 0 n)
          (recur))))
    (.toByteArray out)))

(defn- split-response
  "Split response into [head-string body-bytes]."
  [^bytes bs]
  (let [sep (.getBytes "\r\n\r\n" "UTF-8")
        n (alength bs)
        m (alength sep)]
    (loop [i 0]
      (cond (> (+ i m) n) [(String. bs "UTF-8") (byte-array 0)]
            (java.util.Arrays/equals (java.util.Arrays/copyOfRange bs i (+ i m)) sep)
            [(String. (java.util.Arrays/copyOfRange bs 0 (+ i 4)) "UTF-8")
             (java.util.Arrays/copyOfRange bs (+ i 4) n)]
            :else (recur (inc i))))))

(defn- exchange-on
  "Send raw HTTP request to port, return response bytes."
  [port req-str]
  (let [fd (client/connect "127.0.0.1" port)]
    (client/set-recv-timeout! fd 3000)
    (client/send! fd req-str)
    (let [bs (recv-bytes fd)]
      (client/close fd)
      bs)))

(defn- exchange [req-str] (exchange-on PORT req-str))

(defn- handler [req]
  (case (:uri req)
    "/file" {:status 200 :body (java.io.File. "README.md")}
    (-> (response/response (pr-str (:params req)))
        (response/content-type "text/plain"))))

(def ^:private wrapped-handler
  (-> handler
      wrap-keyword-params
      wrap-params))

;; Start server once for the namespace; sleep to ensure port is bound.
(future (http/http-listen PORT wrapped-handler {:idle-ms 5000}))
(Thread/sleep 400)

(deftest get-with-url-query-params
  (let [req "GET /p?a=1&b=h%C3%A9 HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
        bs (exchange req)
        [head body] (split-response bs)
        body-str (String. body "UTF-8")
        params (edn/read-string body-str)]
    (is (str/includes? head "HTTP/1.1 200"))
    (is (str/includes? head "content-type: text/plain\r\n"))
    (is (= params {:a "1" :b "hé"}))))

(deftest post-with-form-body
  (let [req "POST /p?a=1 HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/x-www-form-urlencoded\r\nContent-Length: 3\r\nConnection: close\r\n\r\nc=3"
        bs (exchange req)
        [head body] (split-response bs)
        body-str (String. body "UTF-8")
        params (edn/read-string body-str)]
    (is (str/includes? head "HTTP/1.1 200"))
    (is (= params {:a "1" :c "3"}))))

(deftest get-file-response
  (let [expected-len (.length (java.io.File. "README.md"))
        req "GET /file HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
        bs (exchange req)
        [head body] (split-response bs)]
    (is (str/includes? head "HTTP/1.1 200"))
    (is (str/includes? head (str "content-length: " expected-len)))
    (is (= (alength body) expected-len))))

;; ---- F.16: cookies and sessions, via jolt-lang/time's java.util.Locale ----

(def ^:private cookie-routes
  {"/cookies" (wrap-cookies
               (fn [req]
                 {:status 200
                  :cookies {"n" {:value "a=b c" :max-age 60 :path "/" :http-only true
                                 :expires (java.time.ZonedDateTime/of 2030 1 1 0 0 0 0
                                                                      java.time.ZoneOffset/UTC)}
                            "m" "x"}
                  :body (pr-str (:cookies req))}))
   "/session" (wrap-session
               (fn [req]
                 {:status 200
                  :session {:count (inc (get-in req [:session :count] 0))}
                  :body (pr-str (:session req))}))})

(def ^:private cookie-server
  (http/run-server (fn [req] ((cookie-routes (:uri req)) req)) {:port 0}))

(defn- cookie-get [path & header-lines]
  (let [[head body] (split-response
                     (exchange-on (:port cookie-server)
                                  (str "GET " path " HTTP/1.1\r\nHost: localhost\r\n"
                                       (apply str (map #(str % "\r\n") header-lines))
                                       "Connection: close\r\n\r\n")))]
    [head (String. body "UTF-8")]))

(defn- set-cookie-lines [head]
  (re-seq #"(?m)^set-cookie: [^\r]*" head))

(deftest cookies-parse-and-two-set-cookie-lines
  (let [[head body] (cookie-get "/cookies" "Cookie: a=1; b=2")
        lines (set-cookie-lines head)
        n     (first (filter #(str/starts-with? % "set-cookie: n=") lines))]
    (is (str/includes? head "HTTP/1.1 200"))
    (is (= {"a" {:value "1"} "b" {:value "2"}} (edn/read-string body)))
    (is (= 2 (count lines)) (str "set-cookie lines: " (pr-str lines)))
    (is (some #{"set-cookie: m=x"} lines))
    (doseq [part ["Max-Age=60" "Path=/" "HttpOnly" "Expires=Tue, 01 Jan 2030 00:00:00 GMT"]]
      (is (and n (str/includes? n part)) (str part " in " n)))
    ;; ring encodes the value (a%3Db+c); decoding it here checks the encoding
    (is (= "a=b c" (some->> n (re-find #"set-cookie: n=([^;]+);") second codec/form-decode-str)))))

(deftest two-cookie-lines-give-two-cookies
  ;; plumeria joins repeated header lines with ","; ring's parser splits on it
  (let [[_ body] (cookie-get "/cookies" "Cookie: a=1" "Cookie: b=2")]
    (is (= {"a" {:value "1"} "b" {:value "2"}} (edn/read-string body)))))

(deftest session-round-trip-over-two-connections
  (let [[head1 body1] (cookie-get "/session")
        sid           (second (re-find #"(?m)^set-cookie: ring-session=([^;\r]+)" head1))
        [_ body2]     (cookie-get "/session" (str "Cookie: ring-session=" sid))]
    (is (= "{}" body1))
    (is (some? sid) head1)
    (is (= "{:count 1}" body2))))

;; ALWAYS exit (the server futures never return) - 0 on success, 1 on failure.
;; ---- F.14: gzip with ring's wrap-not-modified inside it ----

(def ^:private gzip-server
  (http/run-server (wrap-gzip (wrap-not-modified
                               (fn [_] {:status 200
                                        :headers {"ETag" "\"v1\"" "Content-Type" "text/plain"}
                                        :body (apply str (repeat 2000 "z"))})))
                   {:port 0}))

(deftest gzip-not-modified-round-trip
  (let [get-head (fn [extra]
                   (first (split-response
                           (exchange-on (:port gzip-server)
                                        (str "GET /g HTTP/1.1\r\nHost: x\r\nAccept-Encoding: gzip\r\n"
                                             extra "Connection: close\r\n\r\n")))))
        first-head (get-head "")
        second-head (get-head "If-None-Match: \"v1-gz\"\r\n")]
    (is (str/includes? first-head "HTTP/1.1 200"))
    (is (str/includes? first-head "etag: \"v1-gz\"\r\n"))
    (is (str/includes? second-head "HTTP/1.1 304"))
    (is (str/includes? second-head "etag: \"v1-gz\"\r\n"))
    (is (str/includes? second-head "vary: Accept-Encoding\r\n"))))

(deftest ring-websocket-fns-drive-a-plumeria-socket
  ;; F.6: a handler written for ring.websocket, unchanged: upgrade-request?,
  ;; a map listener, send/ping/close and open? on the socket plumeria gives it
  (let [seen (atom []) closed (promise)
        h (http/run-server
           (fn [req]
             (if (rws/upgrade-request? req)
               {:ring.websocket/listener
                {:on-open    (fn [s] (rws/send s "welcome") (rws/ping s))
                 :on-message (fn [s m] (swap! seen conj m)
                               (if (= m "bye") (rws/close s 1000 "done") (rws/send s (str "echo " m))))
                 :on-close   (fn [s c r] (deliver closed [c r (rws/open? s)]))}}
               {:status 400}))
           {:port 0})]
    (try
      (let [[s in w head] (client/ws-open (:port h) "/")
            frame #(let [f (client/ws-read in)] [(:op f) (String. ^bytes (:payload f) "UTF-8")])]
        (is (str/starts-with? head "http/1.1 101"))
        (is (= [1 "welcome"] (frame)))
        (is (= 9 (first (frame))))                                ; rws/ping
        (w (client/ws-frame 1 (.getBytes "hi" "UTF-8")))
        (is (= [1 "echo hi"] (frame)))
        (w (client/ws-frame 9 (.getBytes "p" "UTF-8")))           ; the map's on-ping default: pong
        (is (= [10 "p"] (frame)))
        (w (client/ws-frame 1 (.getBytes "bye" "UTF-8")))
        (is (= 8 (first (frame))))
        (w (client/ws-frame 8 (byte-array [3 (unchecked-byte 0xe8)])))
        (is (= [1000 "done" false] (deref closed 3000 :timeout)))
        (client/close s))
      (finally ((:stop h))))))

(let [{:keys [fail error]} (run-tests 'plumeria.ring-compat-test)]
  (System/exit (if (pos? (+ fail error)) 1 0)))
