(ns plumeria.handler-pool-test
  "A.3: :handler-pool runs picked handlers and their response bodies on a
  jolt.fibers pool."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests]]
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

(deftest parse-messages
  (let [p (fib/pool {:size 1})
        msg (fn [v] (try (hp/parse v) nil (catch clojure.lang.ExceptionInfo e (ex-message e))))]
    (is (= "plumeria: :handler-pool must be a jolt.fibers pool or a map" (msg true)))
    (is (= "plumeria: :handler-pool needs exactly one of :pool and :size" (msg {})))
    (is (= "plumeria: :handler-pool needs exactly one of :pool and :size" (msg {:pool p :size 2})))
    (is (= "plumeria: :handler-pool needs :size to be a positive int" (msg {:size 0})))
    (is (= "plumeria: :handler-pool needs :pool to be a jolt.fibers pool" (msg {:pool :x})))
    (is (= "plumeria: :handler-pool needs :when to be a predicate or true" (msg {:size 2 :when "yes"})))
    (is (= "plumeria: :handler-pool has unknown keys [:bogus]" (msg {:size 2 :bogus 1})))
    ;; an unknown key is reported before the pool/size checks
    (is (= "plumeria: :handler-pool has unknown keys [:bogus]" (msg {:bogus 1})))
    (fib/shutdown! p)))

(deftest a-bad-option-throws-before-binding
  ;; the port is held by a running server: a bind would fail with a
  ;; BindException, so the :handler-pool message proves the check came first
  (let [h0 (http/run-server (fn [_] {:status 200}) {:port 0})]
    (try (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^plumeria: :handler-pool"
                               (http/run-server (fn [_] {:status 200})
                                                {:port (:port h0) :handler-pool {:size 0}})))
         (finally ((:stop h0))))))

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

(deftest async-error-on-the-pool-still-closes
  ;; review Important 1: an Error escaping the async call must close the
  ;; connection at once, as it does inline, not wait for the timeout
  (let [[h evs] (serve-async (fn [_ _ _] (throw (AssertionError. "assert")))
                             {:handler-pool {:size 1} :async-timeout-ms 3000})
        s  (client/connect "127.0.0.1" (:port h))
        t0 (System/currentTimeMillis)]
    (try (client/set-recv-timeout! s 5000)
         (client/send! s "GET / HTTP/1.1\r\nHost: x\r\n\r\n")
         (is (= "" (client/recv-all s)) "no response bytes")
         (is (< (ms-since t0) 1000) "closed without waiting for :async-timeout-ms")
         (is (not-any? (comp #{:async-timeout} :type) @evs))
         (finally (client/close s) ((:stop h))))))

(deftest async-timeout-with-a-stuck-pool-handler
  ;; the call pins the pool for 1000 ms and never answers: the timeout still fires
  (let [[h evs] (serve-async (fn [_ _ _] (pin! 1000)) {:handler-pool {:size 1} :async-timeout-ms 300})
        t0 (System/currentTimeMillis)]
    (try (is (= 503 (:status (get! (:port h) "/"))))
         (is (< (ms-since t0) 900) "the 503 didn't wait for the pinned call")
         (is (wait-until #(some (comp #{:async-timeout} :type) @evs) 1000))
         (finally ((:stop h))))))

;; ---- Task 4: response bodies on the pool ------------------------------------

(defn- read-chunked
  "A chunked body from `in`, as a String (the head already read); nil when
  the stream ends before the terminating chunk."
  [in]
  (let [out (java.io.ByteArrayOutputStream.)]
    (loop []
      (when-let [line (client/read-line-bytes in)]
        (let [n (Long/parseLong (str/trim (first (str/split line #";"))) 16)]
          (if (zero? n)
            (do (client/read-line-bytes in) (String. (.toByteArray out) "UTF-8"))
            (let [b (client/read-n in n)]
              (.write out ^bytes b 0 (alength ^bytes b))
              (when (= n (alength ^bytes b))
                (client/read-line-bytes in)
                (recur)))))))))

(defn- get-chunked! [port path]
  (let [[s in] (client/open port)]
    (try (client/send! s (str "GET " path " HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"))
         (let [head (client/read-head in)] [head (read-chunked in)])
         (finally (client/close s)))))

(deftest stream-fn-runs-on-the-pool
  (let [p (fib/pool {:size 1}) where (atom :unset)
        h (http/run-server (fn [_] {:status 200 :stream (fn [w] (reset! where (here)) (w "ab") (w "cd"))})
                           {:port 0 :handler-pool p})]
    (try (is (= "abcd" (second (get-chunked! (:port h) "/"))))
         (is (identical? p @where))
         (finally ((:stop h)) (fib/shutdown! p)))))

(defn- recording-stream
  "An InputStream that records the pool it is read on, pins 50 ms on its
  first read, then serves `text`."
  [where ^String text]
  (let [in (java.io.ByteArrayInputStream. (.getBytes text "UTF-8")) first? (atom true)
        note! (fn [] (reset! where (here)) (when (compare-and-set! first? true false) (pin! 50)))]
    (proxy [java.io.InputStream] []
      (read
        ([] (note!) (.read in))
        ([b] (note!) (.read in ^bytes b))
        ([b off len] (note!) (.read in ^bytes b (int off) (int len))))
      (close [] (.close in)))))

(deftest inputstream-body-read-on-the-pool
  (let [p (fib/pool {:size 1}) where (atom :unset)
        h (http/run-server (fn [_] {:status 200 :body (recording-stream where "xyz")}) {:port 0 :handler-pool p})]
    (try (is (= "xyz" (second (get-chunked! (:port h) "/"))))
         (is (identical? p @where))
         (finally ((:stop h)) (fib/shutdown! p)))))

(deftest seq-body-on-the-pool
  (let [p (fib/pool {:size 1}) where (atom :unset)
        h (http/run-server (fn [_] {:status 200 :body (map (fn [x] (reset! where (here)) x) ["a" "b"])})
                           {:port 0 :handler-pool p})]
    (try (is (= "ab" (second (get-chunked! (:port h) "/"))))
         (is (identical? p @where))
         (finally ((:stop h)) (fib/shutdown! p)))))

(deftest unpicked-bodies-stay-inline
  (let [where (atom :unset)
        h (http/run-server (fn [_] {:status 200 :stream (fn [w] (reset! where (here)) (w "x"))})
                           {:port 0 :handler-pool {:size 1 :when slow?}})]
    (try (is (= "x" (second (get-chunked! (:port h) "/fast"))))
         (is (nil? @where))
         (finally ((:stop h))))))

(deftest a-pinned-stream-doesnt-stall-other-requests
  (let [h (http/run-server (fn [req] (if (slow? req)
                                       {:status 200 :stream (fn [w] (w "a") (pin! 1500) (w "b"))}
                                       {:status 200 :body "fast"}))
                           {:port 0 :handler-pool {:size 1 :when slow?}})]
    (try
      (let [slow (fib/spawn #(get-chunked! (:port h) "/slow"))
            _    (Thread/sleep 100)
            t0   (System/currentTimeMillis)]
        (is (= "fast" (body (get! (:port h) "/fast"))))
        (is (< (ms-since t0) 500))
        (is (= "ab" (second (fib/join slow)))))
      (finally ((:stop h))))))

(deftest stream-throw-on-the-pool
  (let [[h evs] (serve-reporting (fn [_] {:status 200 :stream (fn [w] (w "a") (throw (ex-info "mid" {})))})
                                 {:handler-pool {:size 1}})]
    (try (let [[head b] (get-chunked! (:port h) "/")]
           (is (re-find #"^http/1.1 200" head))
           (is (nil? b) "no terminating chunk"))
         (is (wait-until #(some (comp #{:stream-threw} :type) @evs) 1000))
         (finally ((:stop h))))))

(deftest a-pool-shut-before-the-body-is-stream-threw
  ;; review Important 2: the picked handler shuts the app pool, so the body
  ;; can't be spawned there: :stream-threw, and the connection closes
  (let [p (fib/pool {:size 1})
        [h evs] (serve-reporting (fn [_] (fib/shutdown! p) {:status 200 :stream (fn [w] (w "x"))})
                                 {:handler-pool p})]
    (try (let [[head b] (get-chunked! (:port h) "/")]
           (is (re-find #"^http/1.1 200" head))
           (is (nil? b) "the body never ends: the connection closes"))
         (is (wait-until #(seq @evs) 1000))
         (is (= [:stream-threw "pool is shut down"]
                [(:type (first @evs)) (some-> (:throwable (first @evs)) ex-message)]))
         (finally ((:stop h))))))

(deftest head-never-runs-the-stream-fn
  (let [ran (atom false)
        h (http/run-server (fn [_] {:status 200 :stream (fn [w] (reset! ran true) (w "x"))})
                           {:port 0 :handler-pool {:size 1}})
        [s in] (client/open (:port h))]
    (try (client/send! s "HEAD / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
         (is (= 200 (:status (client/read-response in true))))
         (is (false? @ran))
         (finally (client/close s) ((:stop h))))))

(def tls-dir (str (or (System/getenv "JOLT_PWD") (System/getProperty "user.dir")) "/test/resources/tls/"))
(defn- tls-pair [n] {:cert (str tls-dir n "-cert.pem") :key (str tls-dir n "-key.pem")})

(deftest tls-stream-from-the-pool
  (let [chunk (apply str (repeat 20000 "z")) where (atom :unset)
        h (http/run-server (fn [_] {:status 200 :stream (fn [w] (reset! where (here)) (dotimes [_ 3] (w chunk)))})
                           {:port 0 :tls {:certs [(tls-pair "a")] :handshake-ms 2000} :handler-pool {:size 1}})
        [c in] (client/tls-open (:port h) "a.test")]
    (try (client/tls-send! c "GET / HTTP/1.1\r\nHost: a.test\r\nConnection: close\r\n\r\n")
         (is (re-find #"^http/1.1 200" (client/read-head in)))
         (is (= 60000 (count (read-chunked in))))
         (is (= :plumeria-handler (some-> @where fib/pool-name)) "written from the pool fiber")
         (finally (client/tls-close c) ((:stop h))))))

(deftest access-log-counts-a-pool-stream
  (let [log (atom []) where (atom :unset)
        h (http/run-server (fn [_] {:status 200 :stream (fn [w] (reset! where (here)) (w "hello"))})
                           {:port 0 :handler-pool {:size 1} :access-log #(swap! log conj %)})]
    (try (is (= "hello" (second (get-chunked! (:port h) "/"))))
         (is (wait-until #(seq @log) 1000))
         (is (= 200 (:status (first @log))))
         (is (> (:bytes (first @log)) 5) "the head and the body")
         (is (= :plumeria-handler (some-> @where fib/pool-name)) "the body ran on the pool")
         (finally ((:stop h))))))

;; ---- A.2: run-deadline ------------------------------------------------------

(defmacro with-pool [[sym n] & body]
  `(let [~sym (fib/pool {:size ~n})]
     (try ~@body (finally (fib/shutdown! ~sym)))))

(deftest deadline-value-within
  (with-pool [p 1]
    (is (= {:value :ok} (hp/run-deadline p (fn [] :ok) 500 identity)))))

(deftest deadline-rethrows-within
  (with-pool [p 1]
    (is (thrown-with-msg? Exception #"boom"
                          (hp/run-deadline p (fn [] (throw (ex-info "boom" {}))) 500 identity)))))

(deftest deadline-kills-a-sleeper
  (with-pool [p 1]
    (let [fin (atom false) late (atom 0) t0 (System/currentTimeMillis)
          r (hp/run-deadline p (fn [] (try (Thread/sleep 10000) (finally (reset! fin true)))) 100 (fn [_] (swap! late inc)))]
      (is (= ::hp/timed-out r))
      (is (< (ms-since t0) 500))
      (is (wait-until #(deref fin) 200) "its finally ran")
      (Thread/sleep 50)
      (is (zero? @late) "a killed handler never reaches on-late"))))

(deftest deadline-kills-a-catch-all-loop
  (with-pool [p 1]
   (let [late-kills (atom 0)]
    (is (= ::hp/timed-out
           (hp/run-deadline p (fn [] (loop [] (try (Thread/sleep 20) (catch Throwable _)) (recur))) 100
                            (fn [_] (swap! late-kills inc)))))
    (let [t0 (System/currentTimeMillis)]
      (is (= {:value :next} (hp/run-deadline p (fn [] :next) 500 identity)))
      (is (< (ms-since t0) 200) "the pool carrier is free again"))
    (Thread/sleep 50)
    (is (zero? @late-kills)))))

;; a blocking C call isn't stopped by the kill: it returns, and on-late gets the value
(ffi/defcfn c-usleep-blocking "usleep" [:uint32] :int {:blocking true})

(deftest deadline-blocking-call-reaches-on-late
  (with-pool [p 1]
    (let [late (atom []) t0 (System/currentTimeMillis)
          r (hp/run-deadline p (fn [] (c-usleep-blocking 300000) :woke) 50 #(swap! late conj %))]
      (is (= ::hp/timed-out r))
      (is (< (ms-since t0) 250) "answered at the deadline, not after the call")
      (is (wait-until #(seq @late) 1500))
      (Thread/sleep 100)
      (is (= [:woke] @late) "exactly once"))))

;; every value (f) returns is accounted for: answered, or handed to on-late
(deftest deadline-never-reports-a-value-twice
  ;; The masked-region property (a value returned just before the kill still
  ;; reaches on-late) can't be forced from a test; this checks the accounting
  ;; that can be: every returned value is a result or a late value, never both.
  (with-pool [p 1]
    (let [returned (atom 0) values (atom 0) late (atom 0)]
      (dotimes [_ 300]
        (let [r (hp/run-deadline p (fn [] (Thread/sleep 5) (swap! returned inc) :v) 5 (fn [_] (swap! late inc)))]
          (when-not (= ::hp/timed-out r) (swap! values inc))))
      (Thread/sleep 100)
      (is (<= (+ @values @late) @returned)
          (str "returned " @returned " values " @values " late " @late)))))

(deftest queue-wait-not-counted
  (with-pool [p 1]
    (let [first-r (promise)]
      (fib/spawn (fn [] (deliver first-r (hp/run-deadline p (fn [] (Thread/sleep 300) :slow) 1000 identity))))
      (Thread/sleep 10)
      (is (= {:value :quick} (hp/run-deadline p (fn [] :quick) 200 identity))
          "queued ~290 ms, longer than its 200 ms, and not killed")
      (is (= {:value :slow} (deref first-r 2000 :none))))))

(deftest deadline-race-answers-once
  (with-pool [p 1]
    (let [late (atom 0) values (atom 0) kills (atom 0) throws (atom 0)]
      (dotimes [_ 200]
        (try (let [r (hp/run-deadline p (fn [] (Thread/sleep 20) :done) 20 (fn [_] (swap! late inc)))]
               (if (= ::hp/timed-out r) (swap! kills inc) (do (is (= :done (:value r))) (swap! values inc))))
             (catch Throwable _ (swap! throws inc))))
      (Thread/sleep 100)
      (is (zero? @throws))
      (is (= 200 (+ @values @kills)))
      (is (<= @late @kills) "on-late only follows a timeout, and at most once each"))))

(deftest deadline-nil-pool
  (let [me (fib/current-fiber)
        r (hp/run-deadline nil (fn [] (fib/current-fiber)) 500 identity)]
    (is (some? (:value r)))
    (is (not= me (:value r)))))

(let [{:keys [fail error]} (run-tests 'plumeria.handler-pool-test)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
