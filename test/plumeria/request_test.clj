(ns plumeria.request-test
  "P1.T1 gate: the Ring request map a handler receives over a real connection."
  (:require [clojure.test :refer [deftest is run-tests]]
            [clojure.string :as str]
            [plumeria.core :as http]
            [plumeria.test-client :as client]))

(def ^:const PORT 18150)
(def ^:const PROXY-PORT 18151)
(def ^:const BIND-PORT 18152)

(defn- echo-handler
  "Answers the request map with :body read out to a byte vector, as EDN text."
  [req]
  {:status 200
   :body (pr-str (-> req
                     (dissoc :body)
                     (assoc :body-bytes (vec (.readAllBytes (:body req))))))})

(defn- start! []
  (future (http/http-listen PORT echo-handler {:idle-ms 5000}))
  ;; F.11: the same handler behind a proxy on 127.0.0.1
  (future (http/http-listen PROXY-PORT echo-handler {:idle-ms 5000 :trusted-proxies ["127.0.0.1"]}))
  (Thread/sleep 400))

(defn- body-of [resp]
  (subs resp (+ 4 (str/index-of resp "\r\n\r\n"))))

(defn- exchange-on
  "Send RAW (a byte array) to PORT, answer the response's parsed body map."
  [port ^bytes raw]
  (let [fd (client/connect "127.0.0.1" port)]
    (client/set-recv-timeout! fd 2000)
    (let [out (.getOutputStream fd)]
      (.write out raw)
      (.flush out))
    (let [resp (client/recv-all fd)]
      (client/close fd)
      (read-string (body-of resp)))))

(defn- exchange
  "Send RAW (a byte array), answer the response's parsed body map."
  [^bytes raw]
  (exchange-on PORT raw))

(defn- ascii [^String s] (.getBytes s "UTF-8"))

(deftest ring-keys-over-the-wire
  (start!)
  (let [m (exchange (ascii (str "GET /p/q?x=1 HTTP/1.1\r\nHost: example.com:18150\r\n"
                                "X-A: 1\r\nX-A: 2\r\nConnection: close\r\n\r\n")))]
    (is (= :get (:request-method m)))
    (is (= "/p/q" (:uri m)))
    (is (= "x=1" (:query-string m)))
    (is (= "HTTP/1.1" (:protocol m)))
    (is (= :http (:scheme m)))
    (is (= "example.com" (:server-name m)))
    (is (= 18150 (:server-port m)))
    (is (= "127.0.0.1" (:remote-addr m)))
    (is (= "1,2" (get-in m [:headers "x-a"])))
    (is (= [] (:body-bytes m)))
    (is (not (contains? m :method)))
    (is (not (contains? m :path)))))

(deftest binary-body-arrives-intact
  (let [head (ascii (str "POST /b HTTP/1.1\r\nHost: x\r\nContent-Length: 6\r\n"
                         "Connection: close\r\n\r\n"))
        body (byte-array (map unchecked-byte [0 255 195 40 10 13]))
        all  (byte-array (+ (alength head) (alength body)))]
    (System/arraycopy head 0 all 0 (alength head))
    (System/arraycopy body 0 all (alength head) (alength body))
    (is (= [0 -1 -61 40 10 13] (:body-bytes (exchange all))))))

(deftest empty-bodies-are-empty-streams
  (is (= [] (:body-bytes (exchange (ascii "POST /e HTTP/1.1\r\nHost: x\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")))))
  (is (= [] (:body-bytes (exchange (ascii "GET /e HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"))))))

(deftest http10-without-host
  (let [m (exchange (ascii "GET / HTTP/1.0\r\n\r\n"))]
    (is (= "localhost" (:server-name m)))
    (is (= "HTTP/1.0" (:protocol m)))))

;; ---- proxy headers (F.11) ---------------------------------------------------
(def ^:private proxied-head
  (str "GET / HTTP/1.1\r\nHost: x\r\nX-Forwarded-For: 1.2.3.4\r\n"
       "X-Forwarded-Proto: https\r\nX-Forwarded-Host: ex.com\r\nConnection: close\r\n\r\n"))

(deftest forwarded-from-trusted-proxy
  (let [m (exchange-on PROXY-PORT (ascii proxied-head))]
    (is (= {:remote-addr "1.2.3.4" :scheme :https :server-name "ex.com" :server-port 443}
           (select-keys m [:remote-addr :scheme :server-name :server-port])))
    (is (= "1.2.3.4" (get-in m [:headers "x-forwarded-for"])))))

(deftest forwarded-header-wins-on-the-wire
  (let [m (exchange-on PROXY-PORT
                       (ascii (str "GET / HTTP/1.1\r\nHost: x\r\nForwarded: for=5.6.7.8;proto=https\r\n"
                                   "X-Forwarded-For: 1.2.3.4\r\nConnection: close\r\n\r\n")))]
    (is (= ["5.6.7.8" :https] [(:remote-addr m) (:scheme m)]))))

(deftest proxy-headers-ignored-without-option
  (let [m (exchange (ascii proxied-head))]
    (is (= ["127.0.0.1" :http] [(:remote-addr m) (:scheme m)]))))

(deftest bad-trusted-proxy-throws-before-binding
  (is (try (http/http-listen BIND-PORT echo-handler {:trusted-proxies ["nope"]}) false
           (catch IllegalArgumentException _ true)))
  (let [stop (http/http-listen BIND-PORT echo-handler {})]
    (is (fn? stop) "the port was never taken")
    (stop 100)))

(let [{:keys [fail error]} (run-tests 'plumeria.request-test)]
  (System/exit (if (pos? (+ fail error)) 1 0)))
