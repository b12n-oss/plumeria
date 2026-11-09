(ns plumeria.handler-pool-test
  "A.3: :handler-pool runs picked handlers and their response bodies on a
  jolt.fibers pool."
  (:require [clojure.test :refer [deftest is testing run-tests]]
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

(let [{:keys [fail error]} (run-tests 'plumeria.handler-pool-test)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
