(ns plumeria.https-test
  "F.7: HTTPS through run-server's :tls, over real sockets."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests]]
            [plumeria.core :as http]
            [plumeria.files :as files]
            [plumeria.https :as https]
            [plumeria.socket :as socket]
            [plumeria.test-client :as client]
            [plumeria.tls :as tls])
  (:import (java.io File FileOutputStream)
           (java.net Socket)
           (java.nio.file Files)))

(def dir (str (or (System/getenv "JOLT_PWD") (System/getProperty "user.dir")) "/test/resources/tls/"))
(defn pair [n] {:cert (str dir n "-cert.pem") :key (str dir n "-key.pem")})
(def certs [(pair "a") (pair "b") (pair "wild")])
(def ssl0 (tls/open-ssl-count))

(def ^:private no-attrs (into-array java.nio.file.attribute.FileAttribute []))
(def tmp (.toFile (Files/createTempDirectory "plumeria-https" no-attrs)))
(def big-bytes (let [b (byte-array 200000)]
                 (dotimes [i 200000] (aset b i (unchecked-byte (mod (* i 7) 251))))
                 b))
(def big-file (let [f (File. ^File tmp "big.bin")]
                (with-open [o (FileOutputStream. f)] (.write o ^bytes big-bytes))
                f))
;; a stalled reader takes in about 540 KB before the server's write parks
;; (lifecycle_test), so 4 MB leaves a wide margin
(def HUGE (* 4 1024 1024))
(def huge (apply str (repeat HUGE "x")))

(defn app [req]
  (case (:uri req)
    "/"       {:status 200 :body "hi"}
    "/big"    {:status 200 :body big-file}
    "/stream" {:status 200 :body ["one" "two" "three"]}
    "/scheme" {:status 200 :body (name (:scheme req))}
    "/huge"   {:status 200 :body huge}
    {:status 404 :body "no"}))

(defn- start
  ([] (start {}))
  ([opts]
   (http/run-server (files/wrap-file-conditions app)
                    (merge {:port 0 :tls {:certs certs :handshake-ms 500}} opts))))

(defn- get!
  ([c in path] (get! c in path ""))
  ([c in path extra]
   (client/tls-send! c (str "GET " path " HTTP/1.1\r\nHost: a.test\r\n" extra "\r\n"))
   (client/read-response in)))

(defn- text [b] (String. ^bytes b "UTF-8"))
(defn- now [] (System/currentTimeMillis))

(defn- count-bytes
  "Read a plain socket until EOF, a reset or a read timeout: [bytes-read first-bytes]."
  [^Socket s]
  (let [buf (byte-array 65536) in (.getInputStream s) first-b (atom nil)]
    (loop [total 0]
      (let [n (try (.read in buf) (catch Exception _ -1))]
        (if (pos? n)
          (do (when-not @first-b (reset! first-b (String. buf 0 (int (min n 5)) "ISO-8859-1")))
              (recur (+ total n)))
          [total @first-b])))))

(defn- wait-for [pred ms]
  (let [end (+ (now) ms)]
    (loop [] (cond (pred) true (> (now) end) false :else (do (Thread/sleep 10) (recur))))))

(defn- read-chunked
  "A chunked body from `in`, as a String (the head already read)."
  [in]
  (let [out (java.io.ByteArrayOutputStream.)]
    (loop []
      (let [n (Long/parseLong (str/trim (first (str/split (client/read-line-bytes in) #";"))) 16)]
        (if (zero? n)
          (do (client/read-line-bytes in) (String. (.toByteArray out) "UTF-8"))
          (do (.write out ^bytes (client/read-n in n) 0 (int n))
              (client/read-line-bytes in)
              (recur)))))))

(deftest https-get-with-sni
  (let [srv (start)]
    (doseq [n ["a.test" "b.test"]]
      (let [[c in] (client/tls-open (:port srv) n)
            r (get! c in "/")]
        (is (= 200 (:status r)))
        (is (= "hi" (text (:body r))))
        (is (tls/peer-matches? c n))
        (client/tls-close c)))
    (http/stop-server srv)))

(deftest scheme-is-https
  (let [srv (start) [c in] (client/tls-open (:port srv) "a.test")]
    (is (= "https" (text (:body (get! c in "/scheme")))))
    (client/tls-close c) (http/stop-server srv)))

(deftest keepalive-over-tls
  (let [srv (start) [c in] (client/tls-open (:port srv) "a.test")]
    (is (= [200 200 200] (vec (repeatedly 3 #(:status (get! c in "/"))))))
    (client/tls-close c) (http/stop-server srv)))

(deftest chunked-stream-over-tls
  (let [srv (start) [c in] (client/tls-open (:port srv) "a.test")]
    (client/tls-send! c "GET /stream HTTP/1.1\r\nHost: a.test\r\n\r\n")
    (let [head (client/read-head in)]
      (is (= "chunked" (client/head-value head "transfer-encoding")))
      (is (= "onetwothree" (read-chunked in))))
    (client/tls-close c) (http/stop-server srv)))

(deftest large-file-and-range-over-tls
  (let [srv (start) [c in] (client/tls-open (:port srv) "a.test")]
    (let [r (get! c in "/big")]
      (is (= 200 (:status r)))
      (is (= (seq big-bytes) (seq (:body r)))))
    (let [r (get! c in "/big" "Range: bytes=70000-139999\r\n")]
      (is (= 206 (:status r)))
      (is (= 70000 (alength ^bytes (:body r))))
      (is (= (take 70000 (drop 70000 (seq big-bytes))) (seq (:body r)))))
    (client/tls-close c) (http/stop-server srv)))

(deftest request-split-across-records
  (let [srv (start) [c in] (client/tls-open (:port srv) "a.test")]
    (client/tls-send! c "GET / HTTP/1.1\r\nHo")
    (Thread/sleep 50)
    (client/tls-send! c "st: a.test\r\n\r\n")
    (is (= 200 (:status (client/read-response in))))
    (client/tls-close c) (http/stop-server srv)))

(deftest idle-window-closes-quietly
  (let [srv (start {:idle-ms 200}) [c in] (client/tls-open (:port srv) "a.test")
        t0 (now) b (.read ^java.io.InputStream in) took (- (now) t0)]
    (is (= -1 b))
    (is (< took 2000) (str "took " took))
    (client/tls-close c) (http/stop-server srv)))

(deftest request-deadline-408
  (let [srv (start {:request-ms 300}) [c in] (client/tls-open (:port srv) "a.test")]
    (client/tls-send! c "GET / HTTP/1.1\r\n")
    (is (= 408 (:status (client/read-response in))))
    (client/tls-close c) (http/stop-server srv)))

(deftest half-client-hello-closed-by-handshake-ms
  (let [events (atom [])
        srv (start {:on-error #(swap! events conj %)})
        s (client/connect "127.0.0.1" (:port srv))
        _ (client/set-recv-timeout! s 3000)
        _ (.write (.getOutputStream s) (byte-array (map unchecked-byte [0x16 0x03 0x01 0x00 0xc8])))
        t0 (now) [n _] (count-bytes s) took (- (now) t0)]
    (is (= 0 n))
    (is (<= 300 took 2000) (str "took " took))
    (is (wait-for #(some #{{:type :tls-handshake-failed :reason :timeout}}
                         (map (fn [e] (select-keys e [:type :reason])) @events))
                  1000))
    (client/close s) (http/stop-server srv)))

(deftest plaintext-on-tls-port-gets-no-http
  (let [events (atom [])
        srv (start {:on-error #(swap! events conj %)})
        s (client/connect "127.0.0.1" (:port srv))]
    (client/set-recv-timeout! s 3000)
    (client/send! s "GET / HTTP/1.1\r\nHost: x\r\n\r\n")
    (let [[_ first-b] (count-bytes s)]
      (is (not (and first-b (str/starts-with? first-b "HTTP/")))))
    (is (wait-for #(some (fn [e] (= :tls-handshake-failed (:type e))) @events) 1000))
    (client/close s) (http/stop-server srv)))

(deftest max-connections-closes-without-503
  (let [srv (start {:max-connections 1})
        [c in] (client/tls-open (:port srv) "a.test")
        _ (is (= 200 (:status (get! c in "/"))))
        s (client/connect "127.0.0.1" (:port srv))]
    (client/set-recv-timeout! s 3000)
    (let [[_ first-b] (count-bytes s)]
      (is (nil? first-b)))
    (client/close s) (client/tls-close c) (http/stop-server srv)))

(deftest stalled-tls-reader-is-cut-off
  (let [srv (start {:write-ms 300}) [c _] (client/tls-open (:port srv) "a.test")]
    (client/tls-send! c "GET /huge HTTP/1.1\r\nHost: a.test\r\n\r\n")
    (Thread/sleep 1500)
    (let [s (:sock c)]
      (client/set-recv-timeout! s 3000)
      (let [[n _] (count-bytes s)]
        (is (pos? n))
        (is (< n HUGE))))
    (client/tls-close c) (http/stop-server srv)))

(deftest stop-drains-a-connection-mid-handshake
  (let [srv (start {:tls {:certs certs :handshake-ms 10000}})
        s (client/connect "127.0.0.1" (:port srv))
        _ (Thread/sleep 100)
        t0 (now)]
    (http/stop-server srv 200)
    (is (< (- (now) t0) 2000))
    (client/close s)))

(deftest default-on-error-is-quiet-for-handshakes
  (is (= "" (with-out-str (binding [*err* *out*]
                            (http/default-on-error {:type :tls-handshake-failed :reason :eof}))))))

(deftest bad-cert-throws-before-binding
  (let [port (let [ss (socket/listen! "127.0.0.1" 0) p (socket/bound-port ss)] (socket/close! ss) p)
        d (try (http/run-server app {:port port :tls {:certs [{:cert (:cert (pair "a"))
                                                                 :key (str dir "mismatch-key.pem")}]}})
               nil
               (catch Exception e (ex-data e)))]
    (is (str/ends-with? (str (:file d)) "mismatch-key.pem"))
    (let [ss (socket/listen! "127.0.0.1" port)]
      (is (= port (socket/bound-port ss)))
      (socket/close! ss))))

(deftest tls-needs-certs
  (is (thrown? Exception (http/run-server app {:port 0 :tls {:certs []}}))))

(defn- copy! [^String from ^String to]
  (java.nio.file.Files/write (.toPath (File. to)) (java.nio.file.Files/readAllBytes (.toPath (File. from)))
                             (into-array java.nio.file.OpenOption [])))

(deftest reload-under-concurrent-handshakes
  ;; the pair's files flip between a and b every 100 ms (written in place, so a
  ;; reload can catch a cert of one and a key of the other: that one fails and
  ;; keeps the old pair) while 10 threads handshake for 2 s
  (let [d   (str (.toFile (Files/createTempDirectory "plumeria-reload" no-attrs)))
        tp  {:cert (str d "/cert.pem") :key (str d "/key.pem")}
        _   (copy! (:cert (pair "a")) (:cert tp)) _ (copy! (:key (pair "a")) (:key tp))
        srv (start {:tls {:certs [tp] :reload-ms 50 :handshake-ms 500} :on-error (fn [_])})
        end (+ (now) 2000)
        seen (atom #{})
        fs  (doall (for [_ (range 10)]
                     (future
                       (loop [n 0]
                         (if (> (now) end)
                           n
                           (let [[c in] (client/tls-open (:port srv) "a.test")
                                 nm (some #(when (tls/peer-matches? c %) %) ["a.test" "b.test"])
                                 _  (when nm (swap! seen conj nm))
                                 ok (and nm
                                         (= 200 (:status (get! c in "/"))))]
                             (client/tls-close c)
                             ;; paced: unpaced, the threads opened ~4,900
                             ;; connections in 2 s and ran macOS out of
                             ;; ephemeral ports (TIME_WAIT), failing a connect
                             (Thread/sleep 20)
                             (if ok (recur (inc n)) :failed)))))))]
    (loop [i 0]
      (when (< (now) end)
        (let [n (if (even? i) "b" "a")]
          (copy! (:cert (pair n)) (:cert tp)) (copy! (:key (pair n)) (:key tp))
          (.setLastModified (File. ^String (:cert tp)) (+ (System/currentTimeMillis) (* 1000 i)))
          (.setLastModified (File. ^String (:key tp)) (+ (System/currentTimeMillis) (* 1000 i)))
          (Thread/sleep 100)
          (recur (inc i)))))
    (let [counts (map #(deref % 15000 :hung) fs)]
      (is (every? pos-int? counts) (str counts))
      (is (= #{"a.test" "b.test"} @seen)))
    (let [[c in] (client/tls-open (:port srv) "a.test")]
      (is (= 200 (:status (get! c in "/"))))
      (client/tls-close c))
    (http/stop-server srv)))

;; --- Task 5: the redirect listener and wrap-hsts ------------------------------------

(defn- redirect [opts host uri query]
  ((https/redirect-handler opts)
   {:request-method :get :uri uri :query-string query :scheme :http
    :headers (if host {"host" host} {})}))

(deftest redirect-to-default-port
  (let [r (redirect {:https-port 443} "example.com:80" "/a" "x=1")]
    (is (= 301 (:status r)))
    (is (= "https://example.com/a?x=1" (get-in r [:headers "Location"])))))

(deftest redirect-to-other-port
  (is (= "https://example.com:8443/a"
         (get-in (redirect {:https-port 8443} "example.com" "/a" nil) [:headers "Location"]))))

(deftest redirect-ipv6-host
  (is (= "https://[::1]:8443/"
         (get-in (redirect {:https-port 8443} "[::1]:8080" "/" nil) [:headers "Location"]))))

(deftest redirect-without-host-400
  (is (= 400 (:status (redirect {:https-port 443} nil "/" nil))))
  (is (= 400 (:status (redirect {:https-port 443} "  " "/" nil)))))

(deftest redirect-refuses-a-host-that-isnt-a-name
  (doseq [h ["evil.com/x" "a@b.com" "a b" "[::1]x" "exa_mple.com" "[zz]"]]
    (is (= 400 (:status (redirect {:https-port 443} h "/" nil))) h)))

(defn- settled-accepting-count
  "accepting-count once two reads 50 ms apart agree, or after about 3 s: an
  earlier test's accept loop can still decrement it just after its stop
  returns."
  []
  (let [end (+ (System/currentTimeMillis) 3000)]
    (loop [n (http/accepting-count)]
      (Thread/sleep 50)
      (let [m (http/accepting-count)]
        (if (or (= n m) (> (System/currentTimeMillis) end)) m (recur m))))))

(deftest redirect-listener-wire
  (let [before (settled-accepting-count)
        srv (start {:redirect-http {:port 0}})
        rp  (:redirect-port srv)
        s   (client/connect "127.0.0.1" rp)
        _   (client/set-recv-timeout! s 3000)
        _   (client/send! s "GET /p?q=1 HTTP/1.1\r\nHost: a.test\r\n\r\n")
        r   (client/read-response (java.io.BufferedInputStream. (.getInputStream s)))]
    (is (pos-int? rp))
    (is (not= rp (:port srv)))
    (is (= 301 (:status r)))
    (is (= (str "https://a.test:" (:port srv) "/p?q=1") (client/head-value (:head r) "location")))
    (is (= (+ before 2) (http/accepting-count)) "both accept loops running")
    (client/close s)
    (is (true? (http/stop-server srv)))
    ;; plumeria's own state, not a connect to the freed ports: an ephemeral
    ;; port can be taken by another process the moment it is released
    ;; an accept loop decrements the count as it exits, just after stop returns
    (let [end (+ (System/currentTimeMillis) 3000)]
      (loop []
        (when (and (not= before (http/accepting-count)) (< (System/currentTimeMillis) end))
          (Thread/sleep 10)
          (recur))))
    (is (= before (http/accepting-count)) "both accept loops ended")))

(deftest redirect-without-tls-throws
  (is (thrown? Exception (http/run-server app {:port 0 :redirect-http {:port 0}}))))

(deftest hsts-on-https-only
  (let [h (https/wrap-hsts (fn [_] {:status 200 :headers {} :body "x"}))
        h2 (https/wrap-hsts (fn [_] {:status 200 :headers {} :body "x"})
                            {:max-age 31536000 :include-subdomains? true :preload? true})]
    (is (= "max-age=31536000" (get-in (h {:scheme :https}) [:headers "Strict-Transport-Security"])))
    (is (nil? (get-in (h {:scheme :http}) [:headers "Strict-Transport-Security"])))
    (is (= "max-age=31536000; includeSubDomains; preload"
           (get-in (h2 {:scheme :https}) [:headers "Strict-Transport-Security"])))))

(deftest hsts-keeps-handler-header
  (let [h (https/wrap-hsts (fn [_] {:status 200 :headers {"strict-transport-security" "max-age=5"} :body "x"}))
        r (h {:scheme :https})]
    (is (= {"strict-transport-security" "max-age=5"} (:headers r)))))

(deftest stop-frees-contexts-only-after-connections-end
  ;; drain gives up on a connection stuck mid-handshake; stop must still wait
  ;; for its fiber to release the SSL before freeing the contexts it may use
  (let [srv (start {:tls {:certs certs :handshake-ms 10000}})
        s   (client/connect "127.0.0.1" (:port srv))]
    (Thread/sleep 100)
    (http/stop-server srv 50)
    (is (= ssl0 (tls/open-ssl-count)))
    (client/close s)))

;; --- Task 7: ACME challenges and the 503 before a certificate --------------------

(def ^:private ch-path "/.well-known/acme-challenge/")

(defn- acme-handler [serving? challenges]
  (https/redirect-handler {:https-port 443
                           :acme {:challenges (atom challenges)
                                  :serving? (fn [] serving?)
                                  :retry-after-s (fn [] 30)}}))

(defn- call [h method host uri]
  (h {:request-method method :uri uri :query-string nil :scheme :http
      :headers (if host {"host" host} {})}))

(deftest challenge-answered-for-any-host
  (let [h (acme-handler false {"tok" "tok.thumb"})]
    (doseq [host ["other.example" nil "bad host/"]
            method [:get :head]]
      (let [r (call h method host (str ch-path "tok"))]
        (is (= 200 (:status r)) (str host method))
        (is (= "tok.thumb" (:body r)))
        (is (= "application/octet-stream" (get-in r [:headers "Content-Type"])))))
    (let [p (promise)]
      (h {:request-method :get :uri (str ch-path "tok") :headers {}} p (fn [_] nil))
      (is (= "tok.thumb" (:body @p))))))

(deftest unknown-token-is-404
  (doseq [serving? [false true]]
    (let [h (acme-handler serving? {"tok" "x"})]
      (doseq [uri [(str ch-path "nope") ch-path (str ch-path "a/tok") (str ch-path "tok/")]]
        (is (= 404 (:status (call h :get "a.test" uri))) uri)))))

(deftest pending-is-503-everywhere
  (let [h (acme-handler false {})]
    (doseq [[m host uri] [[:get "a.test" "/"] [:get "a.test" "/index.html"]
                          [:head "a.test" "/"] [:get "evil.com/x" "/"] [:get nil "/"]]]
      (let [r (call h m host uri)]
        (is (= 503 (:status r)) uri)
        (is (= "30" (get-in r [:headers "Retry-After"])))
        (is (= "text/plain; charset=utf-8" (get-in r [:headers "Content-Type"])))
        (is (= "certificate pending, try again later" (:body r)))))))

(deftest serving-redirects-again
  (let [h (acme-handler true {"tok" "tok.thumb"})
        r (call h :get "example.com" "/a")]
    (is (= 301 (:status r)))
    (is (= "https://example.com/a" (get-in r [:headers "Location"])))
    (is (= 200 (:status (call h :get "example.com" (str ch-path "tok")))))
    (is (= 400 (:status (call h :get nil "/"))))))

(deftest challenge-path-post-is-not-a-challenge
  (is (= 503 (:status (call (acme-handler false {"tok" "x"}) :post "a.test" (str ch-path "tok")))))
  (let [r (call (acme-handler true {"tok" "x"}) :post "a.test" (str ch-path "tok"))]
    (is (= 301 (:status r)))
    (is (= (str "https://a.test" ch-path "tok") (get-in r [:headers "Location"])))))

(deftest challenge-path-traversal-never-reaches-a-site-path
  (doseq [serving? [false true]
          uri [(str ch-path "../x") (str ch-path "%2e%2e/x") (str ch-path "%2E%2E%2fx")
               (str ch-path "..%2fx") (str ch-path "./tok")]]
    (let [r (call (acme-handler serving? {"tok" "x"}) :get "a.test" uri)]
      (is (= 404 (:status r)) uri)
      (is (nil? (get-in r [:headers "Location"]))))))

(deftest async-arity-routes-a-throwing-callback-to-raise
  (doseq [[opts uri] [[{:serving? (fn [] (throw (ex-info "boom" {})))
                        :retry-after-s (fn [] 30)} "/"]
                      [{:serving? (fn [] false)
                        :retry-after-s (fn [] (throw (ex-info "boom" {})))} "/"]]]
    (let [h (https/redirect-handler {:https-port 443 :acme (assoc opts :challenges (atom {}))})
          resp (atom nil) err (atom nil)]
      (h {:request-method :get :uri uri :query-string nil :headers {"host" "a.test"}}
         #(reset! resp %) #(reset! err %))
      (is (nil? @resp))
      (is (= "boom" (ex-message @err))))))

;; Every SSL is released once its connection ends. Checked after all tests (run-tests
;; order isn't definition order), allowing the last connection fibers a moment.
(let [{:keys [fail error]} (run-tests 'plumeria.https-test)
      clean? (wait-for #(= ssl0 (tls/open-ssl-count)) 3000)]
  (when-not clean? (println "FAIL no-ssl-left-open:" (tls/open-ssl-count) "open, expected" ssl0))
  (shutdown-agents)
  (System/exit (if (or (pos? (+ fail error)) (not clean?)) 1 0)))
