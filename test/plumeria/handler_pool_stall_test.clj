(ns plumeria.handler-pool-stall-test
  ":handler-pool on a single carrier. With several carriers a pinned handler rarely
  lands on the carrier a fast request needs, so handler_pool_test's stall
  test passes with or without the pool. Here the default pool has one
  carrier: without :handler-pool a pinned handler stalls every connection,
  and with it only the pool waits. Its own namespace, since the carrier
  count is read once, at the first spawn."
  (:require [clojure.test :refer [deftest is run-tests]]
            [jolt.ffi :as ffi]
            [jolt.fibers :as fib]
            [plumeria.core :as http]
            [plumeria.test-client :as client]))

(fib/set-carrier-count! 1)

;; :blocking (Chez __collect_safe): without it a collection waits for the call
;; to return, which stalls every allocating thread, pool or not
(ffi/defcfn c-usleep "usleep" [:uint32] :int {:blocking true})

(defn get! [port path]
  (let [[s in] (client/open port)]
    (try (client/send! s (str "GET " path " HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"))
         (client/read-response in)
         (finally (client/close s)))))

(defn slow? [req] (= "/slow" (:uri req)))

(defn fast-ms
  "Starts /slow (it pins its carrier in usleep for 1500 ms), then times a
  /fast request from this OS thread."
  [opts]
  (let [h (http/run-server (fn [req] (when (slow? req) (c-usleep 1500000)) {:status 200 :body (:uri req)})
                           (merge {:port 0} opts))]
    (try
      (let [slow (future (get! (:port h) "/slow"))
            _    (Thread/sleep 200)
            t0   (System/currentTimeMillis)
            r    (get! (:port h) "/fast")
            ms   (- (System/currentTimeMillis) t0)]
        (is (= 200 (:status r)))
        (is (= 200 (:status @slow)))
        ms)
      (finally ((:stop h))))))

(deftest the-carrier-count-is-one
  (is (= 1 (fib/carrier-count))))

(deftest without-a-pool-a-pinned-handler-stalls-the-others
  ;; the control: proves this setup can see the stall the pool removes
  (is (> (fast-ms {}) 1000)))

(deftest with-a-pool-a-pinned-handler-stalls-only-the-pool
  (is (< (fast-ms {:handler-pool {:size 1 :when slow?}}) 500)))

(let [{:keys [fail error]} (run-tests 'plumeria.handler-pool-stall-test)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
