(ns plumeria.acme-http-test
  "F.19 Task 4: the ACME HTTPS client against a real TLS run-server."
  (:require [clojure.test :refer [deftest is run-tests]]
            [plumeria.acme.http :as ah]
            [plumeria.core :as http]
            [jolt.fibers :as fib]))

(def dir (str (or (System/getenv "JOLT_PWD") (System/getProperty "user.dir")) "/test/resources/tls/"))
(def ca (str dir "ca-cert.pem"))
(def certs [{:cert (str dir "localhost-cert.pem") :key (str dir "localhost-key.pem")}])

(defn- text [b] (String. ^bytes b "UTF-8"))

(defn- on-pool [f]
  (let [p (fib/pool {:name :acme-test :size 1})]
    (try (fib/join (fib/spawn f {:pool p}))
         (finally (fib/shutdown! p)))))

(defn- app [req]
  (case (:uri req)
    "/hello" {:status 200 :headers {"Content-Type" "text/plain" "X-Seen" "one"} :body "hello"}
    "/echo"  {:status 200
              :headers {"Content-Type" "text/plain"}
              :body (str (get-in req [:headers "content-type"]) "|" (slurp (:body req)))}
    "/chunked" {:status 200 :body ["ab" "cd"]}
    "/link"  {:status 200 :headers {"Link" ["<a>;rel=\"up\"" "<b>;rel=\"index\""]} :body "x"}
    {:status 404 :body "no"}))

(defn- with-server [f]
  (let [srv (http/run-server app {:port 0 :tls {:certs certs}})]
    (try (f (str "https://localhost:" (:port srv)))
         (finally (http/stop-server srv)))))

(defn- thrown-reason [f]
  (try (f) nil (catch Exception e (:reason (ex-data e)))))

(deftest get-reads-a-content-length-body
  (with-server
    (fn [base]
      (let [r (on-pool #(ah/request {:method :get :url (str base "/hello") :ca-file ca}))]
        (is (= 200 (:status r)))
        (is (= "hello" (text (:body r))))
        (is (= "text/plain" (get-in r [:headers "content-type"])))))))

(deftest post-sends-the-body
  (with-server
    (fn [base]
      (let [r (on-pool #(ah/request {:method :post :url (str base "/echo") :ca-file ca
                                     :headers {"content-type" "application/jose+json"}
                                     :body (.getBytes "{\"a\":1}" "UTF-8")}))]
        (is (= "application/jose+json|{\"a\":1}" (text (:body r))))))))

(deftest reads-a-chunked-body
  (with-server
    (fn [base]
      (let [r (on-pool #(ah/request {:method :get :url (str base "/chunked") :ca-file ca}))]
        (is (= "abcd" (text (:body r))))))))

(deftest head-has-no-body
  (with-server
    (fn [base]
      (let [r (on-pool #(ah/request {:method :head :url (str base "/hello") :ca-file ca}))]
        (is (= 200 (:status r)))
        (is (zero? (alength ^bytes (:body r))))))))

(deftest link-headers-are-a-vector
  (with-server
    (fn [base]
      (let [r (on-pool #(ah/request {:method :get :url (str base "/link") :ca-file ca}))
            l (get-in r [:headers "link"])]
        (is (vector? l))
        (is (= 2 (count l)))))))

(deftest untrusted-server-throws-tls
  (with-server
    (fn [base]
      (is (= :tls (thrown-reason
                   #(on-pool (fn [] (ah/request {:method :get :url (str base "/hello")})))))))))

(deftest refused-port-throws-connect
  (let [srv (http/run-server app {:port 0 :tls {:certs certs}})
        port (:port srv)]
    (http/stop-server srv)
    (is (= :connect (thrown-reason
                     #(on-pool (fn [] (ah/request {:method :get :ca-file ca
                                                   :url (str "https://localhost:" port "/")}))))))))

(deftest http-url-throws-url
  (is (= :url (thrown-reason
               #(on-pool (fn [] (ah/request {:method :get :url "http://localhost/"})))))))

(deftest crlf-in-url-throws-url
  (is (= :url (thrown-reason
               #(on-pool (fn [] (ah/request {:method :get :url "https://localhost/a b\r\nX-Evil: 1"}))))))
  (is (= :url (thrown-reason
               #(on-pool (fn [] (ah/request {:method :get :url "https://localhost/a\r\nX-Evil: 1"})))))))

(deftest crlf-in-header-throws-url
  (is (= :url (thrown-reason
               #(on-pool (fn [] (ah/request {:method :get :url "https://localhost:1/"
                                             :headers {"x-a" "v\r\nX-Evil: 1"}}))))))
  (is (= :url (thrown-reason
               #(on-pool (fn [] (ah/request {:method :get :url "https://localhost:1/"
                                             :headers {"x a" "v"}})))))))

(deftest unknown-method-throws-url
  (is (= :url (thrown-reason
               #(on-pool (fn [] (ah/request {:method :delete :url "https://localhost:1/"})))))))

(deftest string-method-is-normalised
  (with-server
    (fn [base]
      (let [r (on-pool #(ah/request {:method "head" :url (str base "/hello") :ca-file ca}))]
        (is (zero? (alength ^bytes (:body r))))))))

(deftest dribbling-server-hits-the-total-deadline
  (let [srv (http/run-server
             (fn [_] {:status 200 :body (map (fn [x] (Thread/sleep 200) x) (repeat 1000 "a"))})
             {:port 0 :tls {:certs certs}})
        t0 (System/currentTimeMillis)]
    (try
      (is (= :timeout (thrown-reason
                       #(on-pool (fn [] (ah/request {:method :get :ca-file ca :timeout-ms 1000
                                                     :url (str "https://localhost:" (:port srv) "/")}))))))
      (let [dt (- (System/currentTimeMillis) t0)]
        (is (<= 900 dt 2500) (str "elapsed " dt)))
      (finally (http/stop-server srv)))))

(let [{:keys [fail error]} (run-tests 'plumeria.acme-http-test)]
  (shutdown-agents)
  (System/exit (if (pos? (+ fail error)) 1 0)))
