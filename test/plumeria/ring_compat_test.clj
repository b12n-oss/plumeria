(ns plumeria.ring-compat-test
  "P3.T1: Ring-core middleware runs against a real Plumeria server."
  (:require [clojure.test :refer [deftest is run-tests]]
            [plumeria.core :as http]
            [plumeria.test-client :as client]
            [ring.middleware.params :refer [wrap-params]]
            [ring.middleware.keyword-params :refer [wrap-keyword-params]]
            [ring.util.response :as response]
            [clojure.string :as str])
  (:import (java.net Socket)))

(def ^:const PORT 18170)

(defn- recv-all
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

(defn- exchange
  "Send raw HTTP request, return response."
  [req-str]
  (let [fd (client/connect "127.0.0.1" PORT)]
    (client/set-recv-timeout! fd 3000)
    (client/send! fd req-str)
    (let [bs (recv-all fd)]
      (client/close fd)
      bs)))

(defn- serve! [handler]
  (future (http/http-listen PORT handler {:idle-ms 5000}))
  (Thread/sleep 400))

(def ^:const README-PATH "/Users/choomnuanb/dev/b12n-oss/plumeria/README.md")

(defn- handler [req]
  (case (:uri req)
    "/file" {:status 200 :body (java.io.File. README-PATH)}
    (-> (response/response (pr-str (:params req)))
        (response/content-type "text/plain"))))

(def ^:private wrapped-handler
  (-> handler
      wrap-keyword-params
      wrap-params))

(deftest get-with-url-query-params
  (serve! wrapped-handler)
  (let [req "GET /p?a=1&b=h%C3%A9 HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
        bs (exchange req)
        [head body] (split-response bs)
        body-str (String. body "UTF-8")]
    (is (str/includes? head "HTTP/1.1 200"))
    (is (str/includes? head "content-type: text/plain\r\n"))
    (is (str/includes? body-str ":a"))
    (is (str/includes? body-str "\"1\""))
    (is (str/includes? body-str ":b"))
    (is (str/includes? body-str "\"hé\""))))

(deftest post-with-form-body
  (serve! wrapped-handler)
  (let [req "POST /p?a=1 HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/x-www-form-urlencoded\r\nContent-Length: 3\r\nConnection: close\r\n\r\nc=3"
        bs (exchange req)
        [head body] (split-response bs)
        body-str (String. body "UTF-8")]
    (is (str/includes? head "HTTP/1.1 200"))
    (is (str/includes? body-str ":a"))
    (is (str/includes? body-str "\"1\""))
    (is (str/includes? body-str ":c"))
    (is (str/includes? body-str "\"3\""))))

(deftest get-file-response
  (serve! wrapped-handler)
  (let [expected-len (.length (java.io.File. README-PATH))
        req "GET /file HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
        bs (exchange req)
        [head body] (split-response bs)]
    (is (str/includes? head "HTTP/1.1 200"))
    (is (str/includes? head (str "content-length: " expected-len)))
    (is (= (alength body) expected-len))))

;; ALWAYS exit (the server futures never return) - 0 on success, 1 on failure.
(let [{:keys [fail error]} (run-tests 'plumeria.ring-compat-test)]
  (System/exit (if (pos? (+ fail error)) 1 0)))
