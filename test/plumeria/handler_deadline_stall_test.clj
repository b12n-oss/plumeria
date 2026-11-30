(ns plumeria.handler-deadline-stall-test
  ":handler-ms with a handler in a blocking C call, which a kill can't stop: the
  client still gets its 503 at the deadline, and the response the handler
  returns late is discarded with its body closed. Its own namespace, on one
  carrier, like handler_pool_stall_test."
  (:require [clojure.test :refer [deftest is run-tests]]
            [jolt.ffi :as ffi]
            [jolt.fibers :as fib]
            [plumeria.core :as http]
            [plumeria.test-client :as client]))

(fib/set-carrier-count! 1)

(ffi/defcfn c-usleep "usleep" [:uint32] :int {:blocking true})

(defn now [] (System/currentTimeMillis))

(deftest blocking-call-gets-503-and-the-late-body-is-closed
  (let [closed (atom false)
        h (http/run-server
           (fn [_]
             (c-usleep 1500000)
             {:status 200
              :body (proxy [java.io.ByteArrayInputStream] [(.getBytes "late" "UTF-8")]
                      (close [] (reset! closed true)))})
           {:port 0 :handler-ms 200 :handler-pool {:size 1}})]
    (try
      (let [[s in] (client/open (:port h)) t0 (now)]
        (client/send! s "GET / HTTP/1.1\r\nHost: x\r\n\r\n")
        (let [r (client/read-response in)]
          (is (= 503 (:status r)))
          (is (< (- (now) t0) 600)))
        (let [end (+ (now) 2500)]
          (loop [] (when (and (not @closed) (< (now) end)) (Thread/sleep 20) (recur))))
        (is @closed "the late body was closed")
        (is (neg? (try (.read (.getInputStream s)) (catch Exception _ -1)))
            "no second response, the socket is closed")
        (client/close s))
      (finally ((:stop h))))))

(let [{:keys [fail error]} (run-tests 'plumeria.handler-deadline-stall-test)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
