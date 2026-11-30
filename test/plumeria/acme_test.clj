(ns plumeria.acme-test
  "F.19 Task 9: the background ACME task and its wiring into the server,
  against the fake CA. The CA's :validate fetches the challenge from the
  server's own port 80 listener, so the real handler path is exercised."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests]]
            [plumeria.acme :as acme]
            [plumeria.acme.proto :as proto]
            [plumeria.acme.store :as store]
            [plumeria.core :as http]
            [plumeria.fake-acme :as fake]
            [plumeria.socket :as socket]
            [plumeria.test-client :as client]
            [plumeria.tls :as tls]
            [jolt.crypto.certificates :as certs]
            [jolt.crypto.keys :as keys]
            [jolt.crypto.x509 :as x509])
  (:import (java.io File)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute PosixFilePermissions)
           (java.util Date)))

(def DAY 86400000)
(def domains ["a.example" "b.example"])
(def ca-cert (certs/certificate fake/ca-file))
(def ca-key (keys/private-key (str fake/res "ca-key.pem")))

(defn- tmp-dir []
  (str (Files/createTempDirectory "plumeria-acme-t" (make-array FileAttribute 0))))

(defn- now [] (System/currentTimeMillis))

(defn- wait-for [pred ms]
  (let [end (+ (now) ms)]
    (loop []
      (or (pred)
          (when (< (now) end) (Thread/sleep 25) (recur))))))

;; ---- decide (pure) ----

(deftest decide-cases
  (let [t 1000000000000
        base {:pair? true :not-before (- t (* 20 DAY)) :not-after (+ t (* 70 DAY))
              :state {:next-attempt-ms 0 :failures 0} :now-wall t :jitter-ms 1234}]
    (is (= {:issue true} (acme/decide (assoc base :pair? false))))
    (is (= {:issue true} (acme/decide (assoc base :reissue :names))))
    (is (= {:wait-ms 5000}
           (acme/decide (assoc base :pair? false :state {:next-attempt-ms (+ t 5000) :failures 2}))))
    (is (= {:wait-ms 7000}
           (acme/decide (assoc base :reissue :directory :state {:next-attempt-ms (+ t 7000) :failures 1}))))
    ;; 90 day certificate, 20 days in: renews at day 60, 40 days from now
    ;; (10 days before renew-at the wait is capped at 12 h plus jitter)
    (let [d (acme/decide (assoc base :not-before (- t (* 50 DAY)) :not-after (+ t (* 40 DAY))
                                :state {:next-attempt-ms (+ t 9999) :failures 3}))]
      (is (= {:wait-ms (+ (* 12 3600 1000) 1234)} d)))
    ;; renew-at in 3 h: wait for it
    (let [na (+ t (* 30 DAY) (* 3 3600 1000))
          nb (- na (* 90 DAY))]
      (is (= {:wait-ms (* 3 3600 1000)}
             (acme/decide (assoc base :not-before nb :not-after na)))))
    ;; past renew-at (a third left is 30 days of 90)
    (is (= {:issue true}
           (acme/decide (assoc base :not-before (- t (* 70 DAY)) :not-after (+ t (* 20 DAY))))))
    (is (= 10 (acme/retry-after-s (+ t 1000) t)))
    (is (= 3600 (acme/retry-after-s (+ t (* 99 3600 1000)) t)))
    (is (= 120 (acme/retry-after-s (+ t 120000) t)))))

;; ---- a server beside a fake CA ----

(defn- stored-cert!
  "Writes a CA-signed fullchain.pem, cert.key and cert.edn for `sans` into
  `dir`, valid from now+nb to now+na days, as if issued by `directory`."
  [dir sans nb na directory]
  (let [k (proto/new-key)
        c (x509/certificate {:subject (str "CN=" (first sans)) :public-key (:public k)
                             :signing-key ca-key :issuer ca-cert
                             :san (mapv (fn [s] [:dns s]) sans)
                             :not-before (Date. (long (+ (now) (* nb DAY))))
                             :not-after (Date. (long (+ (now) (* na DAY))))})]
    (store/ensure-dir! dir nil)
    (store/save-cert! dir {:key-pem (x509/pem (:private k))
                           :chain-pem (str (x509/pem c) (x509/pem ca-cert))
                           :directory directory})))

(defn- new-orders [ca]
  (count (filter #(and (= :post (:method %)) (= "/new-order" (:uri %))) @(:requests ca))))

(defn- start-ca
  "A fake CA whose validation asks the port 80 listener of the server in
  `red-port` for the token, after `gate` (a promise) is delivered."
  [script red-port gate]
  (fake/start!
   {:script script
    :validate (fn [token keyauth]
                (deref gate 15000 nil)
                (let [[s in] (client/open @red-port)]
                  (try
                    (client/send! s (str "GET /.well-known/acme-challenge/" token
                                         " HTTP/1.1\r\nHost: a.example\r\nConnection: close\r\n\r\n"))
                    (let [r (client/read-response in)]
                      (and (= 200 (:status r)) (= keyauth (String. ^bytes (:body r) "UTF-8"))))
                    (finally (client/close s)))))}))

(defn- start-server
  "run-server with :acme against `ca` in `dir`. Answers {:h handle :events atom}."
  [ca dir red-port extra]
  (let [events (atom [])
        h (http/run-server (fn [_] {:status 200 :body "site"})
                           (merge {:port 0
                                   :tls {:acme {:domains domains :directory (:directory ca) :dir dir
                                                :agree-tos true :ca-file (:ca-file ca)}}
                                   :redirect-http {:port 0}
                                   :on-error (fn [e] (swap! events conj e))}
                                  extra))]
    (reset! red-port (:redirect-port h))
    {:h h :events events}))

(defn- serving? [h host]
  (let [s (client/connect "127.0.0.1" (:port h))]
    (try
      (let [c (tls/verified-client s {:host host :ca-file fake/ca-file :handshake-ms 3000})]
        (socket/close! c) (socket/release! c) true)
      (catch Exception _ (try (.close s) (catch Exception _ nil)) false))))

(defn- port80 [h req-line]
  (let [[s in] (client/open (:redirect-port h))]
    (try (client/send! s (str req-line " HTTP/1.1\r\nHost: a.example\r\nConnection: close\r\n\r\n"))
         (client/read-response in)
         (finally (client/close s)))))

(defn- of-type [events t] (filterv #(= t (:type %)) @events))

(defmacro ^:private with-env
  "Binds `ca`, `red-port`, `gate` (delivered unless `gated`) and `dir`, and
  stops the CA afterwards."
  [[script gated] & body]
  `(let [~'red-port (atom nil)
         ~'gate (promise)
         ~'dir (tmp-dir)
         ~'script ~script
         ~'ca (start-ca ~'script ~'red-port ~'gate)]
     (when-not ~gated (deliver ~'gate true))
     (try ~@body
          (finally (deliver ~'gate true) ((:stop ~'ca))))))

(defn- stop! [{:keys [h]}] ((:stop h) 0))

;; ---- the tests ----

(deftest first-start-without-a-certificate
  (with-env [nil true]
    (let [s (start-server ca dir red-port {})
          h (:h s)]
      (try
        (is (not (serving? h "a.example")) "443 has no certificate yet")
        (let [r (port80 h "GET /")]
          (is (= 503 (:status r)))
          (is (some? (client/head-value (:head r) "retry-after")))
          (is (not (str/includes? (String. ^bytes (:body r) "UTF-8") "site"))))
        (is (= :acme-no-certificate (:type (first @(:events s)))))
        (is (= :missing (:reason (first @(:events s)))))
        (deliver gate true)
        (is (wait-for #(serving? h "a.example") 10000) "serving after issuance")
        (is (wait-for #(seq (of-type (:events s) :acme-issued)) 3000))
        (is (= 301 (:status (port80 h "GET /x"))))
        (is (.exists (File. ^String dir "fullchain.pem")))
        (let [k (File. ^String dir "cert.key")]
          (is (.exists k))
          (is (= "rw-------" (PosixFilePermissions/toString
                              (Files/getPosixFilePermissions (.toPath k) (make-array java.nio.file.LinkOption 0))))))
        (let [st ((:acme-status h))]
          (is (some? (:not-after st)))
          (is (zero? (:failures st))))
        (finally (stop! s))))))

(deftest restart-reuses-the-certificate
  (with-env [nil false]
    (let [s1 (start-server ca dir red-port {})]
      (is (wait-for #(serving? (:h s1) "a.example") 10000))
      (stop! s1)
      (let [orders (new-orders ca)
            s2 (start-server ca dir red-port {})]
        (try
          (is (serving? (:h s2) "a.example") "serving at once")
          (Thread/sleep 2000)
          (is (= orders (new-orders ca)))
          (is (empty? (of-type (:events s2) :acme-no-certificate)))
          (finally (stop! s2)))))))

(deftest restart-respects-saved-backoff
  (with-env [:rate-limited false]
    (let [s1 (start-server ca dir red-port {})]
      (is (wait-for #(seq (of-type (:events s1) :acme-failed)) 10000))
      (is (= :rate-limited-retry (if (= 3600000 (:retry-in-ms (first (of-type (:events s1) :acme-failed))))
                                   :rate-limited-retry :other)))
      (stop! s1)
      (let [orders (new-orders ca)
            s2 (start-server ca dir red-port {})]
        (try
          (Thread/sleep 2000)
          (is (= orders (new-orders ca)) "no order before the saved next attempt")
          (let [ahead (- (.getTime ^Date (:next-attempt ((:acme-status (:h s2))))) (now))]
            (is (< 3000000 ahead 3700000) (str ahead)))
          (is (= 1 (:failures ((:acme-status (:h s2))))))
          (finally (stop! s2)))))))

(deftest stop-mid-attempt-keeps-the-backoff
  (with-env [:stall-finalize false]
    (let [s1 (start-server ca dir red-port {})
          finalize? #(some (fn [r] (str/starts-with? (str (:uri r)) "/finalize/")) @(:requests ca))]
      (is (wait-for finalize? 10000) "the attempt reached finalize")
      (stop! s1)
      (let [orders (new-orders ca)
            s2 (start-server ca dir red-port {})]
        (try
          (Thread/sleep 2000)
          (is (= orders (new-orders ca)) "no new order after a restart mid-attempt")
          (let [ahead (- (.getTime ^Date (:next-attempt ((:acme-status (:h s2))))) (now))]
            (is (< 30000 ahead 90000) (str ahead)))
          (finally (stop! s2)))))))

(deftest failed-renewal-keeps-serving
  (with-env [:server-error false]
    ;; issued 70 days ago for 90: a third (30 days) is not left, so renewal is due
    (stored-cert! dir domains -70 20 (:directory ca))
    (let [s (start-server ca dir red-port {})]
      (try
        (is (serving? (:h s) "a.example") "the old certificate serves from the start")
        (is (wait-for #(seq (of-type (:events s) :acme-failed)) 10000))
        (Thread/sleep 500)
        (let [fs (of-type (:events s) :acme-failed)]
          (is (= 1 (count fs)))
          (is (some? (:not-after (first fs))))
          (is (= :order (:step (first fs)))))
        (is (serving? (:h s) "a.example") "still serving the old certificate")
        (finally (stop! s))))))

(deftest task-survives-a-throwing-step
  (with-env [nil false]
    (let [script (atom :garbled-chain)
          ca2 (start-ca script red-port gate)]
      (try
        (let [s (start-server ca2 dir red-port {:plumeria.acme/backoff-fn (fn [_ _] 1500)})]
          (try
            (is (wait-for #(seq (of-type (:events s) :acme-failed)) 10000))
            (reset! script nil)
            (is (wait-for #(seq (of-type (:events s) :acme-issued)) 15000))
            (is (= 1 (count (of-type (:events s) :acme-failed))))
            (is (= 1 (count (of-type (:events s) :acme-issued))))
            (is (wait-for #(serving? (:h s) "a.example") 3000))
            (finally (stop! s))))
        (finally ((:stop ca2)))))))

(deftest task-survives-a-throwing-decide
  (with-env [nil false]
    (stored-cert! dir domains 0 90 (:directory ca))
    (let [calls (atom 0)
          s (start-server ca dir red-port
                          {:plumeria.acme/backoff-fn (fn [_ _] 200)
                           :plumeria.acme/decide-fn (fn [m] (if (= 1 (swap! calls inc))
                                                              (throw (ex-info "boom" {}))
                                                              (acme/decide m)))})]
      (try
        (is (wait-for #(seq (of-type (:events s) :acme-failed)) 5000))
        (let [e (first (of-type (:events s) :acme-failed))]
          (is (= :task (:step e)))
          (is (str/includes? (get-in e [:problem "detail"]) "boom")))
        (is (= 1 (:failures (store/load-state dir))) "the unexpected failure is persisted")
        (is (wait-for #(>= @calls 2) 5000) "the loop kept going after the throw")
        (is (serving? (:h s) "a.example"))
        (finally (stop! s))))))

(deftest rate-limited-without-retry-after-waits-an-hour
  (with-env [:rate-limited-plain false]
    (let [s (start-server ca dir red-port {})]
      (try
        (is (wait-for #(seq (of-type (:events s) :acme-failed)) 10000))
        (is (>= (:retry-in-ms (first (of-type (:events s) :acme-failed))) 3600000))
        (is (>= (- (:next-attempt-ms (store/load-state dir)) (now)) 3500000))
        (finally (stop! s))))))

(deftest a-stopped-install-is-not-counted-as-a-failure
  (with-env [nil false]
    (with-redefs [tls/install-pair! (fn [_ pair _] (tls/free-ctx! (:ctx pair)) false)]
      (let [s (start-server ca dir red-port {})]
        (try
          (is (wait-for #(pos? (new-orders ca)) 10000))
          (Thread/sleep 500)
          (let [st (store/load-state dir)]
            (is (zero? (:failures st)) "failures is back at the pre-attempt value")
            (is (> (:next-attempt-ms st) (now)) "the reserved wait stays"))
          (is (empty? (of-type (:events s) :acme-failed)))
          (finally (stop! s)))))))

(deftest reserve-keeps-a-longer-wait-from-the-previous-failure
  (with-env [nil false]
    (let [script (atom :rate-limited-plain)
          ca2 (start-ca script red-port gate)
          n (atom 0)]
      (try
        (let [s (start-server ca2 dir red-port
                              {:plumeria.acme/backoff-fn (fn [_ _] 200)
                               ;; the first two passes order at once, then wait
                               :plumeria.acme/decide-fn (fn [_] (if (<= (swap! n inc) 2)
                                                                  {:issue true}
                                                                  {:wait-ms 600000}))})]
          (try
            (is (wait-for #(seq (of-type (:events s) :acme-failed)) 10000))
            (reset! script :pending-forever)
            (is (wait-for #(>= (new-orders ca2) 2) 10000))
            (Thread/sleep 300)
            (stop! s)
            (is (> (- (:next-attempt-ms (store/load-state dir)) (now)) 3000000)
                "the stopped second attempt left the hour-long wait in place")
            (finally (stop! s))))
        (finally ((:stop ca2)))))))

(deftest stop-during-wait-is-prompt
  (with-env [nil false]
    (stored-cert! dir domains 0 90 (:directory ca))
    (let [s (start-server ca dir red-port {})
          t0 (now)]
      (is (serving? (:h s) "a.example"))
      (Thread/sleep 200)
      ((:stop (:h s)) 0)
      (is (< (- (now) t0) 3000))
      ((:stop (:h s)) 0)
      (is (zero? (new-orders ca))))))

(deftest ca-retry-after-zero-does-not-spin
  (with-env [:server-error-retry-zero false]
    (let [s (start-server ca dir red-port {})]
      (try
        (is (wait-for #(seq (of-type (:events s) :acme-failed)) 10000))
        (Thread/sleep 500)
        (is (= 1 (count (of-type (:events s) :acme-failed))) "no tight re-order loop")
        (is (= 1 (new-orders ca)))
        (is (>= (:retry-in-ms (first (of-type (:events s) :acme-failed))) 60000))
        (is (>= (- (:next-attempt-ms (store/load-state dir)) (now)) 50000))
        (finally (stop! s))))))

(deftest bad-option-after-prepare-frees-the-stored-pair
  (with-env [nil false]
    (stored-cert! dir domains 0 90 (:directory ca))
    (let [c0 (tls/live-ctx-count)
          e (try (http/run-server (fn [_] {:status 200})
                                  {:port 0 :trusted-proxies ["not-an-address"]
                                   :tls {:acme {:domains domains :directory (:directory ca) :dir dir
                                                :agree-tos true :ca-file (:ca-file ca)}}
                                   :redirect-http {:port 0}})
                 nil (catch Exception e e))]
      (is (some? e) "startup throws")
      (is (= c0 (tls/live-ctx-count))))))

;; (a bad :handler-pool is parsed before prepare reads the :dir, so it never
;; holds a stored pair and says nothing about freeing one)

(deftest redirect-bind-failure-frees-every-context
  (with-env [nil false]
    (stored-cert! dir domains 0 90 (:directory ca))
    (let [taken (socket/listen! "127.0.0.1" 0)
          c0 (tls/live-ctx-count)]
      (try
        (let [e (try (http/run-server (fn [_] {:status 200})
                                      {:port 0 :host "127.0.0.1"
                                       :tls {:acme {:domains domains :directory (:directory ca) :dir dir
                                                    :agree-tos true :ca-file (:ca-file ca)}}
                                       :redirect-http {:port (socket/bound-port taken)}})
                     nil (catch Exception e e))]
          (is (some? e) "the redirect listener's port is taken")
          (is (= c0 (tls/live-ctx-count)) "the main listener's contexts were freed"))
        (finally (socket/close! taken))))))

(deftest invalid-authorization-event-has-the-hint
  (with-env [:invalid-authorization false]
    (let [s (start-server ca dir red-port {})]
      (try
        (is (wait-for #(seq (of-type (:events s) :acme-failed)) 10000))
        (let [e (first (of-type (:events s) :acme-failed))]
          (is (str/includes? (str (:hint e)) "port 80"))
          (is (>= (:retry-in-ms e) 900000)))
        (finally (stop! s))))))

(deftest missing-crypto-message
  (let [missing (fn [_] (throw (java.io.FileNotFoundException.
                                "Could not locate jolt/crypto/keys.jolt (or .clj/.cljc) on the source roots")))
        e (try (http/run-server (fn [_] {:status 200})
                                {:port 0 :tls {:acme {:domains domains :directory "https://127.0.0.1:1/dir" :dir (tmp-dir)
                                                      :agree-tos true}}
                                 :redirect-http {:port 0} :plumeria.acme/resolver missing})
               nil (catch Exception e e))]
    (is (some? e))
    (is (str/includes? (ex-message e) "jolt-lang/crypto"))
    (is (str/includes? (ex-message e) "jolt-lang/crypto {:git/url \"https://github.com/jolt-lang/crypto\" :git/tag \"v0.5.0\" :git/sha \"14626d0dd9638add6d3d906f4949bfdad1dca2e4\"}")))
  ;; as jolt reports it for a nested require: wrapped in a CompilerException
  (let [wrapped (fn [_] (throw (ex-info "Syntax error macroexpanding at (plumeria/acme/proto.clj:1:1)." {}
                                        (java.io.FileNotFoundException.
                                         "Could not locate jolt/crypto/keys.jolt (or .clj/.cljc) on the source roots"))))
        e (try (http/run-server (fn [_] {:status 200})
                                {:port 0 :tls {:acme {:domains domains :directory "https://127.0.0.1:1/dir" :dir (tmp-dir)
                                                      :agree-tos true}}
                                 :redirect-http {:port 0} :plumeria.acme/resolver wrapped})
               nil (catch Exception e e))]
    (is (str/includes? (ex-message e) "jolt-lang/crypto")))
  ;; another missing namespace is not blamed on crypto
  (let [other (fn [_] (throw (java.io.FileNotFoundException. "Could not locate my/lib.jolt")))
        e (try (http/run-server (fn [_] {:status 200})
                                {:port 0 :tls {:acme {:domains domains :directory "https://127.0.0.1:1/dir" :dir (tmp-dir)
                                                      :agree-tos true}}
                                 :redirect-http {:port 0} :plumeria.acme/resolver other})
               nil (catch Exception e e))]
    (is (not (str/includes? (ex-message e) "jolt-lang/crypto")))))

(defn- free-port []
  (let [ss (socket/listen! "127.0.0.1" 0) p (socket/bound-port ss)]
    (socket/close! ss) p))

(defn- both-ports-free? [p1 p2]
  (try (let [a (socket/listen! "127.0.0.1" p1) b (socket/listen! "127.0.0.1" p2)]
         (socket/close! a) (socket/close! b) true)
       (catch Throwable _ false)))

(defn- start-bad [dir p1 p2]
  (try (http/run-server (fn [_] {:status 200})
                        {:port p1 :tls {:acme {:domains domains :directory "https://127.0.0.1:1/dir" :dir dir :agree-tos true}}
                         :redirect-http {:port p2}})
       nil (catch Exception e e)))

(deftest bad-dir-fails-startup
  (let [parent (tmp-dir)
        p1 (free-port) p2 (free-port)]
    ;; an existing directory the process can't write: found after binding
    (let [dir (str parent "/ro")]
      (stored-cert! dir domains 0 90 "https://127.0.0.1:1/dir")
      (Files/setPosixFilePermissions (.toPath (File. ^String dir)) (PosixFilePermissions/fromString "r-x------"))
      (try
        (let [c0 (tls/live-ctx-count)
              e (start-bad dir p1 p2)]
          (is (= c0 (tls/live-ctx-count)) "the stored pair's context was freed")
          (is (some? e) "a read-only :dir fails startup")
          (is (str/starts-with? (ex-message e) "plumeria: :acme"))
          (is (str/includes? (ex-message e) dir))
          (is (both-ports-free? p1 p2) "both listeners were unbound"))
        (finally (Files/setPosixFilePermissions (.toPath (File. ^String dir)) (PosixFilePermissions/fromString "rwx------")))))
    ;; a :dir that can't be created under a read-only parent
    (let [ro (str parent "/ro-parent")]
      (Files/createDirectories (.toPath (File. ^String ro)) (make-array FileAttribute 0))
      (Files/setPosixFilePermissions (.toPath (File. ^String ro)) (PosixFilePermissions/fromString "r-x------"))
      (try
        (let [dir (str ro "/acme")
              e (start-bad dir p1 p2)]
          (is (some? e))
          (is (str/starts-with? (ex-message e) "plumeria: :acme"))
          (is (str/includes? (ex-message e) dir))
          (is (both-ports-free? p1 p2)))
        (finally (Files/setPosixFilePermissions (.toPath (File. ^String ro)) (PosixFilePermissions/fromString "rwx------")))))))

(deftest acme-and-certs-together-throw
  (let [pair {:cert (str fake/res "localhost-cert.pem") :key (str fake/res "localhost-key.pem")}
        e (try (http/run-server (fn [_] {:status 200})
                                {:port 0 :tls {:certs [pair]
                                               :acme {:domains domains :directory "https://127.0.0.1:1/dir" :dir (tmp-dir) :agree-tos true}}
                                 :redirect-http {:port 0}})
               nil (catch Exception e e))]
    (is (some? e))
    (is (str/starts-with? (ex-message e) "plumeria: :acme"))))

(deftest default-on-error-prints-acme-events
  (let [out (with-out-str
              (binding [*err* *out*]
                (plumeria.server/default-on-error
                 {:type :acme-failed :step :order :problem {"type" "t" "detail" "d"}
                  :not-after (Date. 0) :retry-in-ms 60000 :hint "check things"})))]
    (is (str/includes? out "acme-failed"))
    (is (str/includes? out "order"))
    (is (str/includes? out "t d"))
    (is (str/includes? out "1970-01-01"))
    (is (str/includes? out "60000"))
    (is (str/includes? out "check things"))))

(let [{:keys [fail error]} (run-tests 'plumeria.acme-test)]
  (shutdown-agents)
  (System/exit (if (pos? (+ fail error)) 1 0)))
