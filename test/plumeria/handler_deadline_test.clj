(ns plumeria.handler-deadline-test
  "A.2: :handler-ms kills a handler that runs past its deadline."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests]]
            [jolt.fibers :as fib]
            [plumeria.core :as http]
            [plumeria.test-client :as client]
            [ring.websocket.protocols :as wp]))

(defn body [r] (String. ^bytes (:body r) "UTF-8"))
(defn now [] (System/currentTimeMillis))

(defn req! [in s path & [extra]]
  (client/send! s (str "GET " path " HTTP/1.1\r\nHost: x\r\n" extra "\r\n"))
  (client/read-response in))

(defn wait-until [pred ms]
  (let [end (+ (now) ms)]
    (loop [] (cond (pred) true (> (now) end) false :else (do (Thread/sleep 10) (recur))))))

(defmacro with-server [[sym handler opts] & body]
  `(let [~sym (http/run-server ~handler (merge {:port 0} ~opts))]
     (try ~@body (finally ((:stop ~sym))))))

(defn eof? [^java.net.Socket s]
  (try (neg? (.read (.getInputStream s))) (catch Exception _ true)))

(deftest option-validation
  (doseq [v [0 -1 1.5 "100"]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^plumeria: :handler-ms"
                          (http/run-server (fn [_] {:status 200}) {:port 0 :handler-ms v}))
        (pr-str v)))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^plumeria: :handler-ms doesn't apply to :async\? handlers"
                        (http/run-server (fn [_ r _] (r {:status 200})) {:port 0 :handler-ms 100 :async? true})))
  (let [h (http/run-server (fn [_] {:status 200}) {:port 0 :handler-ms 100})]
    ((:stop h))
    (is (pos-int? (:port h)))))

(deftest sleeper-gets-503-and-close
  (let [events (atom []) finally? (atom false)]
    (with-server [h (fn [_] (try (Thread/sleep 5000) {:status 200} (finally (reset! finally? true))))
                  {:handler-ms 200 :on-error #(swap! events conj %)}]
      (let [[s in] (client/open (:port h)) t0 (now)
            r (req! in s "/")]
        (is (= 503 (:status r)))
        (is (= "handler timed out" (body r)))
        (is (= "close" (client/head-value (:head r) "connection")))
        (is (eof? s))
        (is (< (- (now) t0) 1000))
        (is (wait-until #(true? @finally?) 1000))
        (is (= [[:handler-timeout 200]] (mapv (juxt :type :handler-ms) @events)))
        (client/close s)))))

(deftest throw-within-deadline-is-a-500
  (let [events (atom [])]
    (with-server [h (fn [_] (throw (ex-info "boom" {})))
                  {:handler-ms 500 :on-error #(swap! events conj %)}]
      (let [[s in] (client/open (:port h))
            r (req! in s "/")]
        (is (= 500 (:status r)))
        (is (= [:handler-threw] (mapv :type @events)))
        (client/close s)))))

(deftest catch-all-handler-still-killed
  (with-server [h (fn [_] (loop [] (try (Thread/sleep 20) (catch Throwable _ nil)) (recur)))
                {:handler-ms 200}]
    (let [[s in] (client/open (:port h))]
      (is (= 503 (:status (req! in s "/"))))
      (client/close s))))

(deftest busy-loop-with-catch-gets-503-and-close
  (let [n (atom 0)]
    (with-server [h (fn [_] (loop [] (try (swap! n inc) (catch Throwable _)) (recur)))
                  {:handler-ms 200}]
      (let [[s in] (client/open (:port h)) t0 (now)
            r (req! in s "/")]
        (is (= 503 (:status r)))
        (is (< (- (now) t0) 1000))
        (is (eof? s))
        (client/close s)))))

(deftest fast-handler-keeps-alive
  (with-server [h (fn [_] {:status 200 :body "ok"}) {:handler-ms 500}]
    (let [[s in] (client/open (:port h))]
      (is (= 200 (:status (req! in s "/"))))
      (is (= 200 (:status (req! in s "/"))))
      (client/close s))))

(deftest pool-slot-freed
  (with-server [h (fn [req] (if (= "/slow" (:uri req)) (do (Thread/sleep 5000) {:status 200}) {:status 200 :body "ok"}))
                {:handler-pool {:size 1} :handler-ms 200}]
    (let [[s1 in1] (client/open (:port h))]
      (is (= 503 (:status (req! in1 s1 "/slow"))))
      (let [[s2 in2] (client/open (:port h)) t0 (now)]
        (is (= 200 (:status (req! in2 s2 "/"))))
        (is (< (- (now) t0) 300))
        (client/close s2))
      (client/close s1))))

(deftest stream-body-killed-mid-read
  (with-server [h (fn [req] (let [^java.io.InputStream in (:body req)]
                              (loop [] (when (>= (.read in) 0) (recur)))
                              {:status 200 :body "done"}))
                {:stream-body true :handler-ms 300}]
    (let [[s in] (client/open (:port h))]
      (client/send! s "POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 100\r\n\r\n")
      (let [sender (future (try (dotimes [_ 20] (client/send! s "x") (Thread/sleep 100)) (catch Exception _ nil)))
            r (client/read-response in)]
        (is (= 503 (:status r)))
        (is (= "close" (client/head-value (:head r) "connection")))
        (is (eof? s))
        (client/close s)
        @sender))))

(deftest off-runs-on-the-connection-fiber
  (doseq [[opts same?] [[{} true] [{:handler-ms 500} false]]]
    (let [fibers (atom [])]
      (with-server [h (fn [_] (swap! fibers conj (fib/current-fiber)) {:status 200 :body "ok"}) opts]
        (let [[s in] (client/open (:port h))]
          (req! in s "/") (req! in s "/")
          (client/close s)
          (is (= 2 (count @fibers)))
          (is (= same? (= (first @fibers) (second @fibers))) (pr-str opts)))))))

(deftest websocket-upgrade-not-killed
  (with-server [h (fn [_] {:ring.websocket/listener
                           {:on-message (fn [s m] (wp/-send s m))}})
                {:handler-ms 200}]
    (let [[s in w head] (client/ws-open (:port h) "/")]
      (is (str/starts-with? head "http/1.1 101"))
      (Thread/sleep 500)
      (w (client/ws-frame 1 (.getBytes "hi" "UTF-8")))
      (let [f (client/ws-read in)]
        (is (= "hi" (String. ^bytes (:payload f) "UTF-8"))))
      (client/close s))))

(deftest after-timeout-new-connection-works
  (with-server [h (fn [req] (if (= "/slow" (:uri req)) (do (Thread/sleep 5000) {:status 200}) {:status 200 :body "ok"}))
                {:handler-ms 200}]
    (let [[s1 in1] (client/open (:port h))]
      (is (= 503 (:status (req! in1 s1 "/slow"))))
      (client/close s1))
    (let [[s2 in2] (client/open (:port h))]
      (is (= 200 (:status (req! in2 s2 "/"))))
      (client/close s2))))

(def tls-dir (str (or (System/getenv "JOLT_PWD") (System/getProperty "user.dir")) "/test/resources/tls/"))

(deftest redirect-listener-ignores-handler-ms
  ;; the redirect handler answers at once either way; what this pins is that
  ;; a server with :tls and :redirect-http still starts and redirects
  (with-server [h (fn [_] {:status 200 :body "hi"})
                {:handler-ms 100 :redirect-http {:port 0}
                 :tls {:certs [{:cert (str tls-dir "a-cert.pem") :key (str tls-dir "a-key.pem")}]}}]
    (let [[s in] (client/open (:redirect-port h))
          r (req! in s "/p")]
      (is (= 301 (:status r)))
      (client/close s))))

(let [{:keys [fail error]} (run-tests 'plumeria.handler-deadline-test)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
