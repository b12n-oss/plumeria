(ns plumeria.async-test
  "F.13b: Ring's three-argument handlers with :async? true."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing run-tests]]
            [jolt.fibers :as fib]
            [plumeria.core :as http]
            [plumeria.files :as files]
            [plumeria.gzip :as gzip]
            [plumeria.https :as https]
            [plumeria.router :as router]
            [plumeria.static :as static]
            [plumeria.test-client :as client])
  (:import (java.io File)
           (java.nio.file Files)))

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


;; ---- plumeria's middleware and router in async mode --------------------------

(defn call3
  "Call a 3-arity handler and wait for its answer: [:respond resp] or
  [:raise throwable]."
  [h req]
  (let [p (promise)]
    (h req #(deliver p [:respond %]) #(deliver p [:raise %]))
    (deref p 3000 [:timeout])))

(defn async-handler [f] (fn [req respond raise] (later 5 #(try (respond (f req)) (catch Throwable e (raise e))))))

(deftest router-in-async-mode
  (let [r (router/router [(router/GET "/users/:id" (async-handler (fn [req] {:status 200 :body (get-in req [:path-params :id])})))
                          (router/POST "/users" (async-handler (fn [_] {:status 201})))])]
    (is (= [:respond {:status 200 :body "7"}] (call3 r {:request-method :get :uri "/users/7"})))
    (is (= 404 (:status (second (call3 r {:request-method :get :uri "/nope"})))))
    (is (= 405 (:status (second (call3 r {:request-method :delete :uri "/users"})))))
    (is (= 400 (:status (second (call3 r {:request-method :get :uri "/users/%zz"})))))
    ;; the 1-arity is unchanged for sync routes
    (is (= 404 (:status ((router/router []) {:request-method :get :uri "/"}))))))

(deftest gzip-in-async-mode
  (let [big (apply str (repeat 3000 "a"))
        h (gzip/wrap-gzip (async-handler (fn [_] {:status 200 :headers {"Content-Type" "text/plain"} :body big})))
        [k resp] (call3 h {:request-method :get :uri "/" :headers {"accept-encoding" "gzip"}})]
    (is (= :respond k))
    (is (= "gzip" (get-in resp [:headers "Content-Encoding"])))
    (is (= "Accept-Encoding" (get-in resp [:headers "Vary"])))))

(deftest a-middleware-that-throws-in-respond-raises
  (let [h (https/wrap-hsts (async-handler (fn [_] {:status 200 :headers 42})))   ; a bad :headers
        [k v] (call3 h {:request-method :get :uri "/" :scheme :https})]
    (is (= :raise k))
    (is (instance? Throwable v))))

(deftest hsts-in-async-mode
  (let [h (https/wrap-hsts (async-handler (fn [_] {:status 200})))]
    (is (= "max-age=31536000"
           (get-in (second (call3 h {:request-method :get :uri "/" :scheme :https}))
                   [:headers "Strict-Transport-Security"])))))

(deftest redirect-in-async-mode
  (let [h (https/redirect-handler {:https-port 8443})]
    (is (= "https://a.test:8443/p?q=1"
           (get-in (second (call3 h {:request-method :get :uri "/p" :query-string "q=1"
                                     :headers {"host" "a.test"}}))
                   [:headers "Location"])))))

(def ^:private no-attrs (into-array java.nio.file.attribute.FileAttribute []))
(def root (let [d (.toFile (Files/createTempDirectory "plumeria-async" no-attrs))]
            (spit (File. d "app.css") (apply str (repeat 2000 "body{}")))
            d))

(deftest static-and-file-conditions-in-async-mode
  (let [fallback (async-handler (fn [_] {:status 404 :body "nf"}))
        h (static/wrap-static fallback (str root) {})
        [k resp] (call3 h {:request-method :get :uri "/app.css" :headers {}})]
    (is (= [:respond 200] [k (:status resp)]))
    (let [etag (get-in resp [:headers "ETag"])
          [_ r304] (call3 h {:request-method :get :uri "/app.css" :headers {"if-none-match" etag}})]
      (is (= 304 (:status r304))))
    (is (= [:respond 404] (update (call3 h {:request-method :get :uri "/missing.css" :headers {}}) 1 :status))))
  (let [f (File. ^File root "app.css")
        h (files/wrap-file-conditions (async-handler (fn [_] {:status 200 :body f})))
        [_ r] (call3 h {:request-method :get :uri "/" :headers {}})
        [_ r2] (call3 h {:request-method :get :uri "/" :headers {"if-none-match" (get-in r [:headers "ETag"])}})]
    (is (= 304 (:status r2)))))

(def tls-dir (str (or (System/getenv "JOLT_PWD") (System/getProperty "user.dir")) "/test/resources/tls/"))

(deftest the-redirect-listener-works-with-async
  (let [h (serve (fn [req respond raise] (respond {:status 200}))
                 {:tls {:certs [{:cert (str tls-dir "a-cert.pem") :key (str tls-dir "a-key.pem")}]}
                  :redirect-http {:port 0}})]
    (try
      (let [[s in] (client/open (:redirect-port h))]
        (client/send! s "GET /x HTTP/1.1\r\nHost: a.test\r\nConnection: close\r\n\r\n")
        (is (= 301 (:status (client/read-response in))))
        (client/close s))
      (finally ((:stop h))))))


;; ---- review fixes (F.13b final review) -------------------------------------------

(deftest hsts-sends-a-respond-side-throw-to-raise
  (let [h (https/wrap-hsts (fn [req respond raise] (later 5 #(respond {:status 200 :headers 42}))))
        [k v] (call3 h {:request-method :get :uri "/" :scheme :https})]
    (is (= :raise k))))

(deftest raise-nil-is-a-500-and-reported
  (let [evs (atom [])
        h (serve (fn [req respond raise] (raise nil))
                 {:on-error (fn [e] (swap! evs conj (:type e)))})]
    (try (is (= 500 (:status (get! (:port h) "/"))))
         (is (wait-for #(some #{:handler-threw} @evs) 2000))
         (finally ((:stop h))))))

(deftest a-late-respond-closes-its-body
  (let [closed (atom 0) late (promise)
        h (serve (fn [req respond raise] (deliver late respond)) {:async-timeout-ms 100})]
    (try
      (is (= 503 (:status (get! (:port h) "/"))))
      (@late {:status 200 :body (proxy [java.io.ByteArrayInputStream] [(byte-array 3)]
                                  (close [] (swap! closed inc)))})
      (is (= 1 @closed))
      (finally ((:stop h))))))

(deftest an-error-after-the-answer-is-reported
  (let [evs (atom [])
        h (serve (fn [req respond raise] (respond {:status 200 :body "ok"}) (throw (ex-info "after" {})))
                 {:on-error (fn [e] (swap! evs conj [(:type e) (some-> ^Throwable (:throwable e) .getMessage)]))})]
    (try (is (= 200 (:status (get! (:port h) "/"))))
         (is (wait-for #(some #{[:handler-threw "after"]} @evs) 2000))
         (finally ((:stop h))))))

(deftest a-timed-out-streamed-request-answers-without-draining
  (let [h (serve (fn [req respond raise] nil)
                 {:stream-body true :async-timeout-ms 150 :body-read-ms 5000})]
    (try
      (let [[s in] (client/open (:port h)) t0 (System/currentTimeMillis)]
        ;; promises 10 bytes, sends 5: a drain would wait for the rest
        (client/send! s "POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 10\r\n\r\nhello")
        (is (= 503 (:status (client/read-response in))))
        (is (< (- (System/currentTimeMillis) t0) 2000))
        (client/close s))
      (finally ((:stop h))))))

(let [{:keys [fail error]} (run-tests 'plumeria.async-test)]
  (shutdown-agents)
  (System/exit (if (pos? (+ fail error)) 1 0)))
