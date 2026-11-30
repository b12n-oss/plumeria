(ns plumeria.acme-http-test
  "F.19 Task 4: the ACME HTTPS client against a real TLS run-server."
  (:require [clojure.test :refer [deftest is run-tests]]
            [plumeria.acme.http :as ah]
            [plumeria.core :as http]
            [plumeria.socket :as socket]
            [plumeria.tls :as tls]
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

;; --- a raw TLS server: the test writes the response bytes itself ---------------

(defn- with-raw-server
  "Accepts one connection, handshakes, reads the request head, then runs
  (respond c) on the server fiber and closes. Calls (f url)."
  [respond f]
  (let [h (tls/server {:certs certs} {:on-error (fn [_])})
        ss (socket/listen! "127.0.0.1" 0)
        done (promise)]
    (fib/spawn
     (fn []
       (let [s (socket/accept! ss)]
         (if-let [c ((:wrap h) s {})]
           (try (when-not ((:handshake h) c)
                  (loop [acc ""]
                    (let [b (socket/read! c 5000)]
                      (when (bytes? b)
                        (let [acc (str acc (String. ^bytes b "ISO-8859-1"))]
                          (if (.contains ^String acc "\r\n\r\n") nil (recur acc))))))
                  (respond c))
                (finally (socket/close! c) (socket/release! c) (deliver done true)))
           (do (socket/close! s) (deliver done true))))))
    (try (f (str "https://localhost:" (socket/bound-port ss)))
         (finally (socket/close! ss) ((:stop h)) (deref done 3000 nil)))))

(defn- wire [c ^String s] (socket/write! c (.getBytes s "ISO-8859-1")))

(defn- get-raw [base & [opts]]
  (on-pool #(ah/request (merge {:method :get :url (str base "/") :ca-file ca} opts))))

(deftest reads-an-eof-delimited-body
  (with-raw-server
    (fn [c] (wire c "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n\r\nhello eof"))
    (fn [base]
      (let [r (get-raw base)]
        (is (= 200 (:status r)))
        (is (= "hello eof" (text (:body r))))))))

(deftest eof-delimited-body-over-1-mib-is-bad-response
  (with-raw-server
    (fn [c] (wire c "HTTP/1.1 200 OK\r\n\r\n")
      (dotimes [_ 20] (socket/write! c (byte-array (* 64 1024) (byte 97)))))
    (fn [base] (is (= :bad-response (thrown-reason #(get-raw base)))))))

(deftest content-length-over-1-mib-is-bad-response
  (with-raw-server
    (fn [c] (wire c "HTTP/1.1 200 OK\r\nContent-Length: 2097152\r\n\r\n")
      (dotimes [_ 32] (socket/write! c (byte-array (* 64 1024) (byte 97)))))
    (fn [base] (is (= :bad-response (thrown-reason #(get-raw base)))))))

(deftest no-body-for-204-and-304
  (doseq [st ["204 No Content" "304 Not Modified"]]
    (with-raw-server
      ;; Content-Length 5 but no body, and the connection stays open: a client
      ;; that tried to read a body would wait for the deadline
      (fn [c] (wire c (str "HTTP/1.1 " st "\r\nContent-Length: 5\r\n\r\n"))
        (socket/read! c 3000))
      (fn [base]
        (let [t0 (System/currentTimeMillis)
              r (get-raw base {:timeout-ms 5000})]
          (is (= (parse-long (subs st 0 3)) (:status r)))
          (is (zero? (alength ^bytes (:body r))))
          (is (< (- (System/currentTimeMillis) t0) 2500)))))))

(deftest content-length-body-hits-the-total-deadline
  (with-raw-server
    (fn [c] (wire c "HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nx")
      (socket/read! c 4000))
    (fn [base]
      (let [t0 (System/currentTimeMillis)]
        (is (= :timeout (thrown-reason #(get-raw base {:timeout-ms 1000}))))
        (let [dt (- (System/currentTimeMillis) t0)]
          (is (<= 900 dt 2500) (str "elapsed " dt)))))))

(deftest malformed-response-head-lines-are-bad-response
  (doseq [bad ["HTTP/1.1 200 OK\r\nX-A: 1\r\n folded: bar\r\nContent-Length: 0\r\n\r\n"
               "HTTP/1.1 200 OK\r\nbad name: 1\r\nContent-Length: 0\r\n\r\n"
               "HTTP/1.1 200 OK\r\nno-colon\r\nContent-Length: 0\r\n\r\n"]]
    (with-raw-server
      (fn [c] (wire c bad))
      (fn [base] (is (= :bad-response (thrown-reason #(get-raw base))))))))

(deftest content-length-must-be-digits
  (doseq [v ["+5" "-1" "5x" ""]]
    (with-raw-server
      (fn [c] (wire c (str "HTTP/1.1 200 OK\r\nContent-Length: " v "\r\n\r\nhello")))
      (fn [base] (is (= :bad-response (thrown-reason #(get-raw base))) (pr-str v))))))

(deftest body-framing-branches
  (let [body (fn [resp & [opts]]
               (let [out (atom nil)]
                 (with-raw-server (fn [c] (wire c resp))
                   (fn [base] (reset! out (try (get-raw base opts)
                                               (catch Exception e (:reason (ex-data e)))))))
                 @out))]
    ;; Content-Length 0 and a 1xx status carry no body
    (is (zero? (alength ^bytes (:body (body "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n")))))
    (is (zero? (alength ^bytes (:body (body "HTTP/1.1 101 Switching\r\nContent-Length: 5\r\n\r\nhello")))))
    ;; a chunked body wins over Content-Length, and the token is case-insensitive
    (is (= "abc" (text (:body (body (str "HTTP/1.1 200 OK\r\nTransfer-Encoding: Chunked\r\nContent-Length: 1\r\n\r\n"
                                         "3\r\nabc\r\n0\r\n\r\n"))))))
    ;; a bad chunk size and a truncated content-length body
    (is (= :bad-response (body "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nzz\r\n")))
    (is (= :closed (body "HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nabc")))
    ;; a HEAD request never reads a body
    (let [out (atom nil)]
      (with-raw-server (fn [c] (wire c "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\n") (socket/read! c 3000))
        (fn [base] (reset! out (get-raw base {:method :head :timeout-ms 5000}))))
      (is (zero? (alength ^bytes (:body @out)))))))

(deftest bad-request-options-throw-url
  (doseq [o [{:headers {"Host" "evil"}} {:headers {"content-length" "3"}}
             {:headers {"CONNECTION" "keep-alive"}} {:headers {"Transfer-Encoding" "chunked"}}
             {:headers {"x-a" "a\u000bb"}} {:headers {"x-a" "a\u000cb"}}
             {:headers {"x-a" "a\u007fb"}} {:headers {"x-a" "a\u0001b"}}
             {:timeout-ms 0} {:timeout-ms -5} {:timeout-ms "30"} {:timeout-ms 1.5}]]
    (is (= :url (thrown-reason
                 #(on-pool (fn [] (ah/request (merge {:method :get :url "https://localhost:1/"} o))))))
        (pr-str o)))
  ;; HTAB is allowed in a value, so this reaches the connect step
  (is (= :connect (thrown-reason
                   #(on-pool (fn [] (ah/request {:method :get :url "https://localhost:1/"
                                                 :headers {"x-a" "a\tb"}})))))))

(let [{:keys [fail error]} (run-tests 'plumeria.acme-http-test)]
  (shutdown-agents)
  (System/exit (if (pos? (+ fail error)) 1 0)))
