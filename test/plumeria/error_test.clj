(ns plumeria.error-test
  "F.10 gate: the :on-error hook. Each case runs a real http-listen on its own
  port with a hook that collects events, makes one thing go wrong, and checks
  both what the client saw and what the hook was told."
  (:require [clojure.test :refer [deftest is run-tests]]
            [plumeria.core :as http]
            [plumeria.socket :as socket]
            [plumeria.conn :as conn]
            [plumeria.test-client :as client]
            [clojure.string :as str]))

(def ^:const PORT 18180)

(defn- exchange
  "Send `raw` on a new connection and read until the server closes."
  [port raw]
  (let [c (client/connect "127.0.0.1" port)]
    (client/set-recv-timeout! c 2000)
    (client/send! c raw)
    (let [resp (client/recv-all c)] (client/close c) resp)))

(defn- get-req [path] (str "GET " path " HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"))

(defn- wait-for
  "Poll `pred` every 20 ms for up to `ms`; answers its last value."
  [pred ms]
  (let [until (+ (conn/now-ms) ms)]
    (loop []
      (or (pred)
          (if (< (conn/now-ms) until) (do (Thread/sleep 20) (recur)) (pred))))))

(defn- serve
  "Start a server on `port` whose hook appends to the returned atom; answers
  [events stop!]."
  ([port handler] (serve port handler {}))
  ([port handler opts]
   (let [events (atom [])
         stop!  (http/http-listen port handler
                                  (merge {:on-error (fn [e] (swap! events conj e))} opts))]
     [events stop!])))

(defn- of-type [events t] (filterv #(= t (:type %)) @events))

(deftest handler-threw
  (let [[events stop!] (serve PORT (fn [_] (throw (IllegalStateException. "boom"))))]
    (is (str/starts-with? (exchange PORT (get-req "/users/7")) "HTTP/1.1 500"))
    (let [[e :as es] (of-type events :handler-threw)]
      (is (= 1 (count es)))
      (is (= "boom" (.getMessage ^Throwable (:throwable e))))
      (is (= "/users/7" (get-in e [:request :uri])))
      (is (= :get (get-in e [:request :request-method]))))
    (stop! 1000)))

(deftest render-failed
  (let [[events stop!] (serve (+ PORT 1) (fn [_] {:status 200 :headers 5 :body "x"}))]
    (is (str/starts-with? (exchange (+ PORT 1) (get-req "/r")) "HTTP/1.1 500"))
    (let [[e] (of-type events :render-failed)]
      (is (some? (:throwable e)))
      (is (= "/r" (get-in e [:request :uri]))))
    (stop! 1000)))

(deftest stream-threw
  (let [[events stop!] (serve (+ PORT 2)
                              (fn [_] {:status 200
                                       :stream (fn [write!] (write! "a") (throw (ex-info "mid-stream" {})))}))]
    (let [resp (exchange (+ PORT 2) (get-req "/s"))]
      (is (str/starts-with? resp "HTTP/1.1 200"))
      (is (not (str/ends-with? resp "0\r\n\r\n")) "no terminator after a throw"))
    (let [[e :as es] (of-type events :stream-threw)]
      (is (= 1 (count es)))
      (is (= "mid-stream" (.getMessage ^Throwable (:throwable e)))))
    (stop! 1000)))

(deftest file-failed
  (let [f (java.io.File. "/nonexistent/plumeria-error-test.bin")
        [events stop!] (serve (+ PORT 3) (fn [_] {:status 200 :body f}))]
    (is (str/starts-with? (exchange (+ PORT 3) (get-req "/f")) "HTTP/1.1 500"))
    (let [[e] (of-type events :file-failed)]
      (is (= f (:file e)))
      (is (some? (:throwable e))))
    (stop! 1000)))

(deftest header-dropped-names-the-header-only
  (let [[events stop!] (serve (+ PORT 4)
                              (fn [_] {:status 200
                                       :headers {"X-Bad" "a\r\nSet-Cookie: s=1" "X-Good" "ok"}
                                       :body "x"}))]
    (let [resp (exchange (+ PORT 4) (get-req "/h"))]
      (is (str/includes? resp "x-good: ok"))
      (is (not (str/includes? resp "s=1"))))
    (let [es (of-type events :header-dropped)]
      (is (= ["x-bad"] (mapv :header es)))
      (is (not (str/includes? (pr-str (mapv #(dissoc % :request) es)) "s=1"))
          "the value never reaches the hook"))
    (stop! 1000)))

(deftest write-timeout
  (let [port (+ PORT 5)
        [events stop!] (serve port (fn [_] {:status 200 :body (byte-array (* 4 1024 1024))})
                              {:write-ms 300})
        c (client/connect "127.0.0.1" port)]
    (client/send! c (get-req "/big"))                   ; and never read
    (is (wait-for #(seq (of-type events :write-timeout)) 3000))
    (is (string? (:remote-addr (first (of-type events :write-timeout)))))
    (client/close c)
    (stop! 1000)))

(deftest accept-failed
  (let [port  (+ PORT 6)
        real  socket/accept!
        fails (atom 2)]
    (with-redefs [socket/accept! (fn [ss] (if (pos? (swap! fails dec)) :failed (real ss)))]
      (let [[events stop!] (serve port (fn [_] {:status 200 :body "ok"}))]
        (Thread/sleep 200)
        (is (str/includes? (exchange port (get-req "/")) "ok"))
        (let [es (of-type events :accept-failed)]
          (is (= 1 (count es)))
          (is (pos-int? (:backoff-ms (first es)))))
        (stop! 1000)))))

(deftest connection-threw
  (let [port (+ PORT 7)]
    (with-redefs [conn/read-head! (fn [& _] (throw (ex-info "reader broke" {})))]
      (let [[events stop!] (serve port (fn [_] {:status 200 :body "ok"}))]
        (exchange port (get-req "/"))
        (let [[e :as es] (of-type events :connection-threw)]
          (is (= 1 (count es)))
          (is (= "reader broke" (.getMessage ^Throwable (:throwable e))))
          (is (string? (:remote-addr e))))
        (stop! 1000)))))

(deftest a-throwing-hook-is-ignored
  (let [port  (+ PORT 8)
        stop! (http/http-listen port
                                (fn [req] (if (= "/boom" (:uri req))
                                            (throw (ex-info "handler" {}))
                                            {:status 200 :body "fine"}))
                                {:on-error (fn [_] (throw (ex-info "hook" {})))})]
    (is (str/starts-with? (exchange port (get-req "/boom")) "HTTP/1.1 500"))
    (is (str/includes? (exchange port (get-req "/ok")) "fine"))
    (stop! 1000)))

(deftest client-errors-are-not-reported
  (let [[events stop!] (serve (+ PORT 9) (fn [_] {:status 200 :body "ok"}) {:max-body 4})]
    (exchange (+ PORT 9) "garbage\r\n\r\n")
    (exchange (+ PORT 9) "POST / HTTP/1.1\r\nContent-Length: 99\r\n\r\n")
    (exchange (+ PORT 9) "GET / HTTP/9.9\r\n\r\n")
    (is (= [] @events))
    (stop! 1000)))

(deftest default-on-error-prints-one-line
  (let [w (java.io.StringWriter.)]
    (binding [*err* w]
      (http/default-on-error {:type :handler-threw
                              :throwable (IllegalStateException. "boom")
                              :request {:request-method :get :uri "/users/7"}})
      (http/default-on-error {:type :accept-failed :backoff-ms 20}))
    (let [lines (str/split-lines (str w))]
      (is (= 2 (count lines)))
      (is (= "plumeria: handler-threw GET /users/7: java.lang.IllegalStateException: boom"
             (first lines)))
      (is (str/starts-with? (second lines) "plumeria: accept-failed")))))

(deftest default-on-error-text-for-every-field
  (let [text (fn [e] (let [w (java.io.StringWriter.)]
                       (binding [*err* w] (http/default-on-error e))
                       (str w)))]
    (is (= "plumeria: x\n" (text {:type :x})))
    (is (= "plumeria: x POST /a header h file f files a b from 1.2.3.4 backoff 5 ms\n"
           (text {:type :x :request {:request-method :post :uri "/a"} :header "h" :file "f"
                  :files ["a" "b"] :remote-addr "1.2.3.4" :backoff-ms 5})))
    (is (= "plumeria: x\n" (text {:type :x :files []})))
    (is (= "plumeria: x a.com,b.com boom after 7 ms renew: t d, certificate expires 1970-01-01T00:00:01Z, retry in 9 ms, hint!: java.lang.IllegalStateException: bad\n"
           (text {:type :x :domains ["a.com" "b.com"] :reason :boom :handler-ms 7 :step :renew
                  :problem {"type" "t" "detail" "d"} :not-after (java.util.Date. 1000)
                  :retry-in-ms 9 :hint "hint!" :throwable (IllegalStateException. "bad")})))
    (is (= "" (text {:type :tls-handshake-failed :reason :boom})))))

(let [{:keys [fail error]} (run-tests 'plumeria.error-test)]
  (System/exit (if (pos? (+ fail error)) 1 0)))
