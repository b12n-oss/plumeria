(ns plumeria.ensemble-test
  "plumeria.ensemble: a server as a supervisor's child, and a pool of
  gen_server workers that handlers call."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests]]
            [ensemble.actor :as act]
            [ensemble.gen-server :as gs]
            [ensemble.supervisor :as sup]
            [plumeria.core :as http]
            [plumeria.ensemble :as ens]
            [plumeria.test-client :as client]))

(defn body [r] (String. ^bytes (:body r) "UTF-8"))
(defn now [] (System/currentTimeMillis))

(defn get! [port path]
  (let [[s in] (client/open port)]
    (try
      (client/send! s (str "GET " path " HTTP/1.1\r\nHost: x\r\n\r\n"))
      (client/read-response in)
      (finally (client/close s)))))

(defn refused? [port]
  (try (client/close (first (client/open port))) false
       (catch Exception _ true)))

(defn wait-until [pred ms]
  (let [end (+ (now) ms)]
    (loop [] (cond (pred) true (> (now) end) false :else (do (Thread/sleep 10) (recur))))))

(defn free-port []
  (let [h (http/run-server (fn [_] {:status 200}) {:port 0})]
    ((:stop h) 0)
    (:port h)))

(defn messages
  "Every message and ex-data :reason in the chain of `e`, as one string."
  [e]
  (str/join " | " (loop [t e acc []]
                    (if t
                      (recur (.getCause ^Throwable t)
                             (conj acc (str (.getMessage ^Throwable t) " " (pr-str (:reason (ex-data t))))))
                      acc))))

(def hello (fn [_] {:status 200 :headers {"Content-Type" "text/plain"} :body "hello"}))

;; ---- a server as a child ----------------------------------------------------

(deftest server-child-serves-and-stops-with-the-tree
  (let [tree (sup/start {:strategy :one-for-one}
                        [(ens/server-spec hello {:port 0 :name ::web})])
        port (:port (ens/server-handle ::web))]
    (is (pos-int? port))
    (is (= "hello" (body (get! port "/"))))
    (is (pos-int? (:requests (http/server-stats (ens/server-handle ::web)))))
    (sup/stop! tree)
    (is (refused? port) "the listener closes with the tree")))

(deftest stopping-the-tree-drains-an-in-flight-request
  (let [started (promise)
        slow (fn [_] (deliver started true) (Thread/sleep 300) {:status 200 :body "done"})
        tree (sup/start {:strategy :one-for-one}
                        [(ens/server-spec slow {:port 0 :name ::slow :drain-ms 2000})])
        port (:port (ens/server-handle ::slow))
        resp (future (get! port "/"))]
    (is (deref started 2000 false))
    (sup/stop! tree)
    (let [r (deref resp 3000 nil)]
      (is (= 200 (:status r)))
      (is (= "done" (body r)))
      (is (= "close" (client/head-value (:head r) "connection"))))))

(deftest a-killed-child-restarts-on-the-same-port
  ;; a port freed a moment ago can be taken by another process before the
  ;; tree binds it, so pick again when that happens
  (let [[port tree] (some (fn [_]
                            (let [port (free-port)]
                              (try [port (sup/start {:strategy :one-for-one}
                                                    [(ens/server-spec hello {:port port :id :web})])]
                                   (catch Throwable e
                                     (when-not (str/includes? (messages e) "Address already in use") (throw e))))))
                          (range 5))
        first-actor (sup/child tree :web)]
    (is (= "hello" (body (get! port "/"))))
    ;; :kill can't be trapped, so terminate never runs and the listener stays
    ;; open until the restarted child's init closes it
    (act/exit! first-actor :kill)
    (is (wait-until #(let [a (sup/child tree :web)] (and a (not= a first-actor))) 3000))
    (is (= "hello" (body (get! port "/"))))
    (sup/stop! tree)
    (is (refused? port))))

(deftest a-bad-option-fails-the-start
  (let [e (try (sup/start {:strategy :one-for-one}
                          [(ens/server-spec hello {:port 0 :handler-ms -1})])
               nil
               (catch Throwable e e))]
    (is (some? e))
    (is (str/includes? (messages e) "plumeria: :handler-ms") (messages e))))

(deftest one-spec-can-start-two-children
  (let [spec (ens/server-spec hello {:port 0})
        t1 (sup/start {:strategy :one-for-one} [spec])
        t2 (sup/start {:strategy :one-for-one} [spec])
        port-of #(:port (ens/server-handle (sup/child % ::ens/server)))
        p1 (port-of t1) p2 (port-of t2)]
    (try
      (is (= "hello" (body (get! p1 "/"))) "starting the second didn't stop the first")
      (is (= "hello" (body (get! p2 "/"))))
      (finally (sup/stop! t1) (sup/stop! t2)))
    (is (refused? p1))
    (is (refused? p2))))

(deftest a-bad-drain-ms-fails-the-spec
  (doseq [v ["5" -1 1.5 nil]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^plumeria: :drain-ms must be a non-negative integer"
                          (ens/server-spec hello {:drain-ms v}))
        (pr-str v))))

(deftest server-spec-defaults-and-overrides
  (let [s (ens/server-spec hello {:port 0})]
    (is (= ::ens/server (:id s)))
    (is (= :permanent (:restart s)))
    (is (= :worker (:type s)))
    (is (= 15000 (:shutdown s)) "the default drain plus 5000 ms"))
  (is (= 7000 (:shutdown (ens/server-spec hello {:drain-ms 2000}))))
  (let [s (ens/server-spec hello {:id :a :restart :transient :shutdown :infinity})]
    (is (= [:a :transient :infinity] [(:id s) (:restart s) (:shutdown s)]))))

;; ---- the worker pool --------------------------------------------------------

(defrecord Counter [i]
  gs/Server
  (init [_] [:ok 0])
  (handle-call [_ req _from n]
    (case req
      :whoami [:reply i n]
      :inc    [:reply [i (inc n)] (inc n)]
      :count  [:reply [i n] n]
      :crash  (throw (ex-info "worker crash" {}))))
  (handle-cast [_ req n] (case req :inc [:noreply (inc n)]))
  (handle-info [_ _ n] [:noreply n])
  (handle-timeout [_ n] [:noreply n])
  (handle-continue [_ _ n] [:noreply n])
  (terminate [_ _ _] nil))

(defmacro with-pool [[sym opts] & body]
  `(let [~sym (ens/pool ~opts)]
     (ens/start-pool ~sym)
     (try ~@body (finally (ens/stop-pool ~sym)))))

(deftest pool-calls-go-round-robin
  (with-pool [p {:name ::rr :size 3 :worker ->Counter}]
    (is (= [0 1 2 0 1 2] (repeatedly 6 #(ens/pool-call! p :whoami))))))

(defrecord Gated [i entered gate]
  gs/Server
  (init [_] [:ok nil])
  (handle-call [_ req _from st]
    (when (= :block req)
      (deliver (entered i) true)
      @gate)
    [:reply i st])
  (handle-cast [_ _ st] [:noreply st])
  (handle-info [_ _ st] [:noreply st])
  (handle-timeout [_ st] [:noreply st])
  (handle-continue [_ _ st] [:noreply st])
  (terminate [_ _ _] nil))

(deftest calls-avoid-a-busy-worker
  (let [entered (vec (repeatedly 3 promise)) gate (promise)]
    (with-pool [p {:name ::busy :size 3 :worker #(->Gated % entered gate)}]
      (let [blocked (future (ens/pool-call! p :block))]
        (is (deref (entered 0) 2000 false) "the first call takes worker 0 and holds it")
        (is (not-any? zero? (repeatedly 6 #(ens/pool-call! p :who)))
            "worker 0 is busy, so the others take the rest")
        (deliver gate true)
        (is (= 0 (deref blocked 3000 :hung)))))))

(deftest pool-cast-reaches-the-workers
  (with-pool [p {:name ::cast :size 2 :worker ->Counter}]
    (dotimes [_ 4] (ens/pool-cast! p :inc))
    (is (wait-until #(= [[0 2] [1 2]] [(ens/pool-call! p :count) (ens/pool-call! p :count)]) 2000))))

(deftest a-crashed-worker-restarts-alone-with-fresh-state
  (with-pool [p {:name ::crash :size 2 :worker ->Counter}]
    (is (= [[0 1] [1 1] [0 2] [1 2]] (repeatedly 4 #(ens/pool-call! p :inc))))
    ;; the next call goes to worker 0, which crashes on it
    (is (thrown? clojure.lang.ExceptionInfo (ens/pool-call! p :crash)))
    (is (wait-until #(some? (act/whereis :plumeria.ensemble-test/crash.0)) 2000))
    (let [counts (into {} (repeatedly 2 #(ens/pool-call! p :count)))]
      (is (= {0 0 1 2} counts) "worker 0 starts over, worker 1 kept its count"))))

(deftest a-call-skips-a-worker-that-is-down
  (with-pool [p {:name ::skip :size 2 :worker ->Counter}]
    (sup/terminate-child! ::skip 0)
    (is (nil? (act/whereis :plumeria.ensemble-test/skip.0)))
    (is (= [1 1 1 1] (map first (repeatedly 4 #(ens/pool-call! p :count))))
        "every call lands on worker 1 while worker 0 is down")
    (sup/restart-child! ::skip 0)
    (is (= #{0 1} (set (map first (repeatedly 4 #(ens/pool-call! p :count))))))))

(deftest a-call-fails-when-every-worker-is-down
  (with-pool [p {:name ::none :size 2 :worker ->Counter}]
    (sup/terminate-child! ::none 0)
    (sup/terminate-child! ::none 1)
    (let [e (try (ens/pool-call! p :count) nil (catch clojure.lang.ExceptionInfo e e))]
      (is (= :noproc (:reason (ex-data e)))))))

(deftest a-call-waits-for-a-live-worker-when-the-rest-are-down
  ;; worker 0 down, workers 1 and 2 busy: the call must queue on a live
  ;; worker, not retry the dead one until it gives up with :noproc
  (let [entered (vec (repeatedly 3 promise)) gate (promise)]
    (with-pool [p {:name ::gated :size 3 :worker #(->Gated % entered gate)}]
      (sup/terminate-child! ::gated 0)
      (let [busy (doall (repeatedly 2 #(future (ens/pool-call! p :block))))]
        (is (deref (entered 1) 2000 false))
        (is (deref (entered 2) 2000 false))
        (let [third (future (try (ens/pool-call! p :who)
                                 (catch Exception e [:threw (:reason (ex-data e))])))]
          (Thread/sleep 100)
          (deliver gate true)
          (is (#{1 2} (deref third 3000 :hung)))
          (is (= #{1 2} (set (map #(deref % 3000 :hung) busy)))))))))

(deftest pool-options-are-checked
  (doseq [bad [{:size 2 :worker ->Counter}
               {:name ::x :size 0 :worker ->Counter}
               {:name ::x :size 2}
               {:name "x" :size 2 :worker ->Counter}]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^plumeria: pool" (ens/pool bad)) (pr-str bad))))

;; ---- both together ----------------------------------------------------------

(deftest a-handler-calls-the-pool
  (let [p (ens/pool {:name ::web-pool :size 2 :worker ->Counter})
        handler (fn [_] (let [[i n] (ens/pool-call! p :inc)]
                          {:status 200 :body (str i ":" n)}))
        tree (sup/start {:strategy :rest-for-one}
                        [(ens/pool-spec p)
                         (ens/server-spec handler {:port 0 :name ::web2})])
        port (:port (ens/server-handle ::web2))]
    (try
      (is (= ["0:1" "1:1" "0:2"] (mapv #(body (get! port (str "/" %))) (range 3))))
      (finally (sup/stop! tree)))))

(let [{:keys [fail error]} (run-tests 'plumeria.ensemble-test)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
