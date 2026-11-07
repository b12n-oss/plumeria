(ns plumeria.async-test
  "F.13b: Ring's three-argument handlers with :async? true."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing run-tests]]
            [jolt.fibers :as fib]
            [plumeria.core :as http]
            [plumeria.test-client :as client]))

(defn wait-for [f ms]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop [] (cond (f) true (> (System/currentTimeMillis) end) false :else (do (Thread/sleep 5) (recur))))))

(defn later [ms f] (fib/spawn (fn [] (Thread/sleep ms) (f))))

(defn serve [handler & [opts]]
  (http/run-server handler (merge {:port 0 :async? true} opts)))

(defn get! [port path & [extra]]
  (let [[s in] (client/open port)]
    (try (client/send! s (str "GET " path " HTTP/1.1\r\nHost: x\r\nConnection: close\r\n" extra "\r\n"))
         (client/read-response in)
         (finally (client/close s)))))

(defn body [r] (String. ^bytes (:body r) "UTF-8"))

(deftest respond-from-another-fiber
  (let [h (serve (fn [req respond raise] (later 50 #(respond {:status 200 :body (str "late " (:uri req))}))))]
    (try (let [r (get! (:port h) "/x")] (is (= [200 "late /x"] [(:status r) (body r)])))
         (finally ((:stop h))))))

(deftest respond-inside-the-handler
  (let [h (serve (fn [req respond raise] (respond {:status 201 :body "now"})))]
    (try (is (= 201 (:status (get! (:port h) "/")))) (finally ((:stop h))))))

(deftest raise-and-a-synchronous-throw-are-500
  (let [evs (atom [])
        h (serve (fn [req respond raise]
                   (if (= "/raise" (:uri req))
                     (later 20 #(raise (ex-info "raised" {})))
                     (throw (ex-info "thrown" {}))))
                 {:on-error (fn [e] (swap! evs conj [(:type e) (some-> ^Throwable (:throwable e) .getMessage)]))})]
    (try
      (is (= 500 (:status (get! (:port h) "/raise"))))
      (is (= 500 (:status (get! (:port h) "/throw"))))
      (is (wait-for #(= 2 (count @evs)) 2000))
      (is (= #{[:handler-threw "raised"] [:handler-threw "thrown"]} (set @evs)))
      (finally ((:stop h))))))

(deftest a-handler-that-never-answers-times-out
  (let [evs (atom []) late (promise)
        h (serve (fn [req respond raise] (deliver late respond))
                 {:async-timeout-ms 150 :on-error (fn [e] (swap! evs conj (:type e)))})]
    (try
      (let [t0 (System/currentTimeMillis) r (get! (:port h) "/")]
        (is (= 503 (:status r)))
        (is (< 100 (- (System/currentTimeMillis) t0) 2000))
        (is (some #{:async-timeout} @evs))
        ;; a respond after the timeout is ignored and harmless
        (is (nil? (try (@late {:status 200 :body "too late"}) nil (catch Throwable e e)))))
      (finally ((:stop h))))))

(deftest only-the-first-answer-counts
  (let [h (serve (fn [req respond raise]
                   (respond {:status 200 :body "first"})
                   (respond {:status 200 :body "second"})
                   (raise (ex-info "third" {}))))]
    (try
      (let [[s in] (client/open (:port h))]
        (client/send! s "GET / HTTP/1.1\r\nHost: x\r\n\r\nGET / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
        (is (= ["first" "first"] [(body (client/read-response in)) (body (client/read-response in))]))
        (client/close s))
      (finally ((:stop h))))))

(deftest a-streamed-body-stays-readable-after-the-handler-returns
  (let [h (serve (fn [req respond raise]
                   (later 30 #(respond {:status 200 :body (slurp (:body req))})))
                 {:stream-body true})]
    (try
      (let [[s in] (client/open (:port h))]
        (client/send! s "POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 5\r\nConnection: close\r\n\r\nhello")
        (is (= "hello" (body (client/read-response in))))
        (client/close s))
      (finally ((:stop h))))))

(deftest a-websocket-listener-through-respond
  (let [h (serve (fn [req respond raise]
                   (later 10 #(respond {:ring.websocket/listener
                                        {:on-message (fn [s m] ((requiring-resolve 'ring.websocket.protocols/-send) s m))}}))))]
    (try
      (let [[s in w head] (client/ws-open (:port h) "/")]
        (is (str/starts-with? head "http/1.1 101"))
        (w (client/ws-frame 1 (.getBytes "echo" "UTF-8")))
        (is (= "echo" (String. ^bytes (:payload (client/ws-read in)) "UTF-8")))
        (client/close s))
      (finally ((:stop h))))))

(deftest sync-mode-is-unchanged
  (let [h (http/run-server (fn [req] {:status 200 :body "sync"}) {:port 0})]
    (try (is (= "sync" (body (get! (:port h) "/")))) (finally ((:stop h))))))

(let [{:keys [fail error]} (run-tests 'plumeria.async-test)]
  (shutdown-agents)
  (System/exit (if (pos? (+ fail error)) 1 0)))
