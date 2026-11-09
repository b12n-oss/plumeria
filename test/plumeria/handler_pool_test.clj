(ns plumeria.handler-pool-test
  "A.3: :handler-pool runs picked handlers and their response bodies on a
  jolt.fibers pool."
  (:require [clojure.test :refer [deftest is testing run-tests]]
            [jolt.ffi :as ffi]
            [jolt.fibers :as fib]
            [plumeria.core :as http]
            [plumeria.handler-pool :as hp]
            [plumeria.test-client :as client]))

(defn get! [port path & [extra]]
  (let [[s in] (client/open port)]
    (try (client/send! s (str "GET " path " HTTP/1.1\r\nHost: x\r\nConnection: close\r\n" extra "\r\n"))
         (client/read-response in)
         (finally (client/close s)))))

(defn body [r] (String. ^bytes (:body r) "UTF-8"))

;; a real blocking foreign call: it pins the carrier it runs on
(ffi/defcfn c-usleep "usleep" [:uint32] :int)
(defn pin! [ms] (c-usleep (* 1000 ms)))

(defn here [] (fib/pool-of (fib/current-fiber)))
(defn slow? [req] (= "/slow" (:uri req)))
(defn ms-since [t0] (- (System/currentTimeMillis) t0))

(defn wait-until [pred ms]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop [] (cond (pred) true (> (System/currentTimeMillis) end) false :else (do (Thread/sleep 10) (recur))))))

(def ^:dynamic *who* :root)

;; ---- Task 1: the option and its lifetime -----------------------------------

(deftest parse-accepts-the-four-shapes
  (let [p (fib/pool {:size 1})]
    (is (nil? (hp/parse nil)))
    (is (= {:pool p :size nil :when nil} (hp/parse p)))
    (is (= {:pool p :size nil :when nil} (hp/parse {:pool p :when true})))
    (is (= {:pool nil :size 3 :when even?} (hp/parse {:size 3 :when even?})))
    (is (= {:pool nil :size 2 :when #'body} (hp/parse {:size 2 :when #'body})))
    (fib/shutdown! p)))

(deftest parse-rejects-bad-shapes
  (let [p (fib/pool {:size 1})]
    (doseq [v [true 4 {} {:size 0} {:size -1} {:size 1.5} {:pool :x}
               {:pool p :size 2} {:size 2 :when "yes"} {:size 2 :bogus 1}]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^plumeria: :handler-pool" (hp/parse v)) (pr-str v)))
    (fib/shutdown! p)))

(deftest a-bad-option-throws-before-binding
  ;; the port is still free afterwards: binding it again works
  (let [h0   (http/run-server (fn [_] {:status 200}) {:port 0})
        port (:port h0)]
    ((:stop h0))
    (is (thrown? clojure.lang.ExceptionInfo
                 (http/run-server (fn [_] {:status 200}) {:port port :handler-pool {:size 0}})))
    (let [h (http/run-server (fn [_] {:status 200}) {:port port})]
      (is (= port (:port h)))
      ((:stop h)))))

(deftest an-owned-pool-is-shut-down-by-stop
  ;; the run-server handle carries the started pool as :handler-pool (nil when off)
  (let [h (http/run-server (fn [_] {:status 200 :body "ok"}) {:port 0 :handler-pool {:size 1}})
        p (:handler-pool h)]
    (is (= :plumeria-handler (fib/pool-name p)))
    ((:stop h))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"shut down" (fib/spawn (fn [] 1) {:pool p})))))

(deftest an-app-pool-outlives-stop
  (let [p (fib/pool {:size 1})
        h (http/run-server (fn [_] {:status 200}) {:port 0 :handler-pool p})]
    (is (identical? p (:handler-pool h)))
    ((:stop h))
    (is (= 7 (fib/join (fib/spawn (fn [] 7) {:pool p}))))
    (fib/shutdown! p)))

(deftest off-means-no-pool-on-the-handle
  (let [h (http/run-server (fn [_] {:status 200}) {:port 0})]
    (is (nil? (:handler-pool h)))
    ((:stop h))))

(deftest run-and-spawn-without-a-pool-call-inline
  (is (= 3 (hp/run nil (fn [] 3))))
  (let [a (atom nil)]
    (is (nil? (hp/spawn! nil #(reset! a :ran))))
    (is (= :ran @a))))

;; ---- Task 2: handlers on the pool -------------------------------------------

(deftest picked-runs-on-the-pool-others-inline
  (let [pool (fib/pool {:size 1}) where (atom {})
        h (http/run-server (fn [req] (swap! where assoc (:uri req) (here)) {:status 200 :body "ok"})
                           {:port 0 :handler-pool {:pool pool :when slow?}})]
    (try (is (= 200 (:status (get! (:port h) "/slow"))))
         (is (= 200 (:status (get! (:port h) "/fast"))))
         (is (identical? pool (get @where "/slow")))
         (is (contains? @where "/fast"))
         (is (nil? (get @where "/fast")))
         (finally ((:stop h)) (fib/shutdown! pool)))))

(deftest a-pinned-pool-handler-doesnt-stall-other-requests
  ;; /slow pins the pool's only carrier in usleep for 1500 ms
  (let [h (http/run-server (fn [req] (when (slow? req) (pin! 1500)) {:status 200 :body (:uri req)})
                           {:port 0 :handler-pool {:size 1 :when slow?}})]
    (try
      (let [slow (fib/spawn #(get! (:port h) "/slow"))
            _    (Thread/sleep 100)
            t0   (System/currentTimeMillis)
            r    (get! (:port h) "/fast")]
        (is (= [200 "/fast"] [(:status r) (body r)]))
        (is (< (ms-since t0) 500) "the unpicked request didn't wait for the pinned one")
        (is (= "/slow" (body (fib/join slow)))))
      (finally ((:stop h))))))

(deftest keep-alive-after-a-picked-request
  (let [h (http/run-server (fn [req] {:status 200 :body (str (:uri req) " " (some? (here)))})
                           {:port 0 :handler-pool {:size 1}})
        [s in] (client/open (:port h))]
    (try (client/send! s "GET /a HTTP/1.1\r\nHost: x\r\n\r\n")
         (is (= "/a true" (body (client/read-response in))))
         (client/send! s "GET /b HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
         (is (= "/b true" (body (client/read-response in))))
         (finally (client/close s) ((:stop h))))))

(deftest streamed-body-read-from-the-pool
  (let [h (http/run-server (fn [req] {:status 200 :body (str (slurp (:body req)) " " (some? (here)))})
                           {:port 0 :stream-body true :handler-pool {:size 1}})
        [s in] (client/open (:port h))]
    (try (client/send! s (str "POST /u HTTP/1.1\r\nHost: x\r\nContent-Length: 5\r\n"
                              "Expect: 100-continue\r\nConnection: close\r\n\r\n"))
         (is (re-find #"^http/1.1 100" (client/read-head in)) "the 100 went out from the pool's read")
         (client/send! s "hello")
         (let [r (client/read-response in)]
           (is (= [200 "hello true"] [(:status r) (body r)])))
         (finally (client/close s) ((:stop h))))))

(defn- serve-reporting [handler opts]
  (let [evs (atom [])]
    [(http/run-server handler (merge {:port 0 :on-error #(swap! evs conj %)} opts)) evs]))

(deftest handler-throw-on-the-pool-is-500
  (let [e (ex-info "boom" {})
        [h evs] (serve-reporting (fn [_] (throw e)) {:handler-pool {:size 1}})]
    (try (let [r (get! (:port h) "/")] (is (= [500 "error"] [(:status r) (body r)])))
         (is (wait-until #(seq @evs) 1000))
         (is (= :handler-threw (:type (first @evs))))
         (is (identical? e (:throwable (first @evs))))
         (finally ((:stop h))))))

(deftest an-error-on-the-pool-still-closes
  (let [[h _] (serve-reporting (fn [req] (if (slow? req) (throw (Error. "not an Exception")) {:status 200}))
                               {:handler-pool {:size 1 :when slow?}})
        s (client/connect "127.0.0.1" (:port h))
        t0 (System/currentTimeMillis)]
    (try (client/set-recv-timeout! s 2000)
         (client/send! s "GET /slow HTTP/1.1\r\nHost: x\r\n\r\n")
         (is (= "" (client/recv-all s)) "no response bytes")
         (is (< (ms-since t0) 2000) "the server closed the connection")
         (is (= 200 (:status (get! (:port h) "/fast"))) "the server still serves")
         (finally (client/close s) ((:stop h))))))

(deftest a-throwing-when-is-500
  (let [[h evs] (serve-reporting (fn [_] {:status 200})
                                 {:handler-pool {:size 1 :when (fn [_] (throw (ex-info "when" {})))}})]
    (try (is (= 500 (:status (get! (:port h) "/"))))
         (is (wait-until #(seq @evs) 1000))
         (is (= [:handler-threw "when"] [(:type (first @evs)) (ex-message (:throwable (first @evs)))]))
         (finally ((:stop h))))))

(deftest a-shut-app-pool-is-500
  (let [p (fib/pool {:size 1})
        [h evs] (serve-reporting (fn [_] {:status 200}) {:handler-pool p})]
    (fib/shutdown! p)
    (try (is (= 500 (:status (get! (:port h) "/"))))
         (is (wait-until #(seq @evs) 1000))
         (is (= [:handler-threw "pool is shut down"]
                [(:type (first @evs)) (ex-message (:throwable (first @evs)))]))
         (finally ((:stop h))))))

(deftest bindings-reach-a-pool-handler
  (let [h (binding [*who* :bound]
            (http/run-server (fn [_] {:status 200 :body (name *who*)})
                             {:port 0 :handler-pool {:size 1 :when slow?}}))]
    (try (is (= "bound" (body (get! (:port h) "/slow"))))
         (is (= "bound" (body (get! (:port h) "/fast"))))
         (finally ((:stop h))))))

(deftest stop-with-a-stuck-pool-handler
  ;; unchanged from a handler stuck on the connection fiber: stop can't evict it
  (let [started (promise)
        h (http/run-server (fn [_] (deliver started true) (pin! 1500) {:status 200})
                           {:port 0 :handler-pool {:size 1}})
        p (:handler-pool h)
        c (fib/spawn #(try (get! (:port h) "/") (catch Exception _ :closed)))]
    (is (deref started 2000 false))
    (is (false? ((:stop h) 200)) "stop answers false with the handler still stuck")
    (is (some? (fib/join c 3000 nil)) "the client finishes once the call returns")
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"shut down" (fib/spawn (fn [] 1) {:pool p})))))

;; ---- Task 3: async handlers -------------------------------------------------

(defn- serve-async [handler opts]
  (serve-reporting handler (merge {:async? true} opts)))

(deftest async-respond-from-the-pool
  (let [p (fib/pool {:size 1}) where (atom :unset)
        [h _] (serve-async (fn [_ respond _] (reset! where (here)) (respond {:status 200 :body "a"}))
                           {:handler-pool p})]
    (try (let [r (get! (:port h) "/")] (is (= [200 "a"] [(:status r) (body r)])))
         (is (identical? p @where))
         (finally ((:stop h)) (fib/shutdown! p)))))

(deftest async-raise-from-the-pool
  (let [[h evs] (serve-async (fn [_ _ raise] (raise (ex-info "r" {}))) {:handler-pool {:size 1}})]
    (try (is (= 500 (:status (get! (:port h) "/"))))
         (is (wait-until #(seq @evs) 1000))
         (is (= :handler-threw (:type (first @evs))))
         (finally ((:stop h))))))

(deftest async-throw-from-the-call
  (let [e (ex-info "call" {})
        [h evs] (serve-async (fn [_ _ _] (throw e)) {:handler-pool {:size 1}})]
    (try (is (= 500 (:status (get! (:port h) "/"))))
         (is (wait-until #(seq @evs) 1000))
         (is (identical? e (:throwable (first @evs))))
         (finally ((:stop h))))))

(deftest async-timeout-with-a-stuck-pool-handler
  ;; the call pins the pool for 1000 ms and never answers: the timeout still fires
  (let [[h evs] (serve-async (fn [_ _ _] (pin! 1000)) {:handler-pool {:size 1} :async-timeout-ms 300})
        t0 (System/currentTimeMillis)]
    (try (is (= 503 (:status (get! (:port h) "/"))))
         (is (< (ms-since t0) 900) "the 503 didn't wait for the pinned call")
         (is (wait-until #(some (comp #{:async-timeout} :type) @evs) 1000))
         (finally ((:stop h))))))

(let [{:keys [fail error]} (run-tests 'plumeria.handler-pool-test)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
