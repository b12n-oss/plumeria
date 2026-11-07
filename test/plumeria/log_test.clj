(ns plumeria.log-test
  "F.18: the access log and server stats."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing run-tests]]
            [plumeria.core :as http]
            [plumeria.log :as log]
            [plumeria.test-client :as client]))

(defn wait-for [f ms]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop [] (cond (f) true (> (System/currentTimeMillis) end) false :else (do (Thread/sleep 5) (recur))))))

(defn serve [handler & [opts]]
  (let [log (atom [])]
    [(http/run-server handler (merge {:port 0 :access-log #(swap! log conj %)} opts)) log]))

(defn app [req]
  (case (:uri req)
    "/stream" {:status 200 :stream (fn [w] (w "abc") (w "def"))}
    "/missing" {:status 404 :body "nope"}
    {:status 200 :headers {"Content-Type" "text/plain"} :body "hello"}))

(deftest one-entry-per-keep-alive-request
  (let [[h log] (serve app)]
    (try
      (let [[s in] (client/open (:port h))]
        (client/send! s "GET /a?x=1 HTTP/1.1\r\nHost: x\r\nUser-Agent: t/1\r\nReferer: http://r/\r\n\r\n")
        (let [r1 (client/read-response in)]
          (client/send! s "HEAD /a HTTP/1.1\r\nHost: x\r\n\r\n")
          (client/read-response in true)
          (client/send! s "GET /missing HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
          (client/read-response in)
          (client/close s)
          (is (wait-for #(= 3 (count @log)) 2000))
          (let [[a b c] @log]
            (is (= [:get "/a" "x=1" "HTTP/1.1" 200] ((juxt :request-method :uri :query-string :protocol :status) a)))
            (is (= ["t/1" "http://r/" "127.0.0.1"] ((juxt :user-agent :referer :remote-addr) a)))
            (is (> (:bytes a) 5) "the head and the 5-byte body")
            (is (nat-int? (:duration-ms a)))
            (is (= [:head 200] ((juxt :request-method :status) b)))
            (is (< (:bytes b) (:bytes a)) "HEAD: no body bytes")
            (is (= 404 (:status c))))))
      (finally ((:stop h))))))

(deftest rejects-are-logged-too
  (let [[h log] (serve app {:max-body 10})]
    (try
      (let [[s in] (client/open (:port h))]
        (client/send! s "NOT A REQUEST LINE\r\n\r\n")
        (client/read-response in)
        (client/close s))
      (let [[s in] (client/open (:port h))]
        (client/send! s "POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 50\r\n\r\n")
        (client/read-response in)
        (client/close s))
      (is (wait-for #(= 2 (count @log)) 2000))
      (is (= [[nil 400] [:post 413]] (map (juxt :request-method :status) @log)))
      (finally ((:stop h))))))

(deftest a-peer-that-closes-without-asking-logs-nothing
  (let [[h log] (serve app)]
    (try
      (let [[s] (client/open (:port h))] (client/close s))
      (Thread/sleep 200)
      (is (empty? @log))
      (finally ((:stop h))))))

(deftest a-continue-is-not-the-status
  (let [[h log] (serve app)]
    (try
      (let [[s in] (client/open (:port h))]
        (client/send! s "POST / HTTP/1.1\r\nHost: x\r\nExpect: 100-continue\r\nContent-Length: 2\r\nConnection: close\r\n\r\n")
        (Thread/sleep 50)
        (client/send! s "hi")
        (client/close s))
      (is (wait-for #(seq @log) 2000))
      (is (= [200] (map :status @log)))
      (finally ((:stop h))))))

(deftest streamed-bytes-are-counted
  (let [[h log] (serve app)]
    (try
      (let [[s in] (client/open (:port h))]
        (client/send! s "GET /stream HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
        (let [all (client/recv-all s)]
          (client/close s)
          (is (wait-for #(seq @log) 2000))
          (is (= (count (.getBytes ^String all "UTF-8")) (:bytes (first @log))))))
      (finally ((:stop h))))))

(deftest a-websocket-upgrade-is-logged-once
  (let [[h log] (serve (fn [_] {:ring.websocket/listener {}}))]
    (try
      (let [[s in w] (client/ws-open (:port h) "/ws")]
        (is (wait-for #(seq @log) 2000))
        (is (= [[101 true]] (map (juxt :status :websocket?) @log)))
        (is (= 1 (:websockets ((:stats h)))))
        (w (client/ws-frame 8 (byte-array [3 (unchecked-byte 0xe8)])))
        (client/ws-read in)
        (client/close s)
        (is (wait-for #(zero? (:websockets ((:stats h)))) 2000))
        (is (= 1 (count @log))))
      (finally ((:stop h))))))

(deftest a-throwing-log-fn-is-ignored
  (let [h (http/run-server app {:port 0 :access-log (fn [_] (throw (ex-info "log down" {})))})]
    (try
      (let [[s in] (client/open (:port h))]
        (client/send! s "GET / HTTP/1.1\r\nHost: x\r\n\r\nGET / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
        (is (= [200 200] [(:status (client/read-response in)) (:status (client/read-response in))]))
        (client/close s))
      (finally ((:stop h))))))

(deftest server-stats-count
  (let [[h log] (serve app)]
    (try
      (let [[s in] (client/open (:port h))]
        (client/send! s "GET / HTTP/1.1\r\nHost: x\r\n\r\n")
        (client/read-response in)
        (is (= 1 (:connections (http/server-stats h))))
        (client/send! s "GET /missing HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
        (client/read-response in)
        (client/close s)
        (is (wait-for #(zero? (:connections (http/server-stats h))) 2000))
        (let [st (http/server-stats h)]
          (is (= 2 (:requests st)))
          (is (= {:1xx 0 :2xx 1 :3xx 0 :4xx 1 :5xx 0} (:responses st)))
          (is (= 0 (:websockets st)))))
      (finally ((:stop h))))))

(deftest common-log-line-format
  (is (= "127.0.0.1 - - [08/Nov/2026:01:02:03 +0000] \"GET /a?x=1 HTTP/1.1\" 200 42 \"http://r/\" \"t/1\""
         (log/common-log-line {:remote-addr "127.0.0.1" :request-method :get :uri "/a" :query-string "x=1"
                               :protocol "HTTP/1.1" :status 200 :bytes 42 :referer "http://r/" :user-agent "t/1"
                               :time-ms 1794099723000})))
  (is (= "1.2.3.4 - - [08/Nov/2026:01:02:03 +0000] \"-\" 400 10 \"-\" \"-\""
         (log/common-log-line {:remote-addr "1.2.3.4" :status 400 :bytes 10 :time-ms 1794099723000}))))


;; ---- review fixes (F.18 final review) -------------------------------------------

(deftest the-log-line-cannot-be-forged
  (let [line (log/common-log-line {:remote-addr "1.2.3.4" :request-method :get :uri "/a\\\" X" :protocol "HTTP/1.1"
                                   :status 200 :bytes 1 :referer "x\\" :user-agent "\u001b[31mevil\u007f"
                                   :time-ms 0})]
    (is (str/includes? line "\"GET /a\\\\\\\" X HTTP/1.1\""))
    (is (str/includes? line "\"x\\\\\""))
    (is (str/includes? line "\"\\x1b[31mevil\\x7f\""))
    (is (not-any? #(or (< (int %) 32) (= 127 (int %))) line))))

(deftest print-log-lines-stay-whole
  (let [w (java.io.StringWriter.)
        entry (fn [i] {:remote-addr "127.0.0.1" :request-method :get :uri (str "/" (apply str (repeat 60 (char (+ 65 i)))))
                       :protocol "HTTP/1.1" :status 200 :bytes 1 :time-ms 0})]
    (binding [*out* w]
      (let [fs (doall (for [i (range 8)] (future (dotimes [_ 300] (log/print-log (entry i))))))]
        (run! deref fs)
        (log/await-log)))
    (let [lines (str/split-lines (str w))]
      (is (= 2400 (count lines)))
      (is (every? #(re-matches #"127\.0\.0\.1 - - \[.*\] \"GET /([A-H])\1{59} HTTP/1\.1\" 200 1 \"-\" \"-\"" %) lines)))))

(deftest a-framing-reject-keeps-its-request-line
  (let [[h log] (serve app)]
    (try
      (let [[s in] (client/open (:port h))]
        (client/send! s "POST /te HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: gzip\r\n\r\n")
        (client/read-response in)
        (client/close s))
      (is (wait-for #(seq @log) 2000))
      (is (= [:post "/te" 400] ((juxt :request-method :uri :status) (first @log))))
      (finally ((:stop h))))))

(deftest bytes-count-only-what-went-out
  (let [big (byte-array (* 16 1024 1024))
        [h log] (serve (fn [_] {:status 200 :body big}) {:write-ms 300})]
    (try
      (let [[s in] (client/open (:port h))]
        (client/send! s "GET / HTTP/1.1\r\nHost: x\r\n\r\n")
        (client/read-head in)
        (client/close s))                                   ; gone after the head
      (is (wait-for #(seq @log) 5000))
      (is (< (:bytes (first @log)) (alength big)) (str (:bytes (first @log))))
      (finally ((:stop h))))))

(let [{:keys [fail error]} (run-tests 'plumeria.log-test)]
  (shutdown-agents)
  (System/exit (if (pos? (+ fail error)) 1 0)))
