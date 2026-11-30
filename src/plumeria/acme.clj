(ns plumeria.acme
  "The background ACME task (F.19): at start it decides whether a certificate
  is due, orders one on the :plumeria-acme pool (one carrier, so DNS, HTTPS,
  crypto and file writes never run on a connection carrier), installs it into
  the TLS registry and sleeps until the next check. plumeria.server reaches
  this namespace only through requiring-resolve when :tls has :acme, because it
  needs jolt-lang/crypto."
  (:require [plumeria.acme.flow :as flow]
            [plumeria.acme.proto :as proto]
            [plumeria.acme.store :as store]
            [plumeria.conn :as conn]
            [plumeria.tls :as tls]
            [jolt.crypto.certificates :as certs]
            [jolt.fibers :as fib])
  (:import (java.util Date)))

(def ^:private CHECK-MS (* 12 3600 1000))
(def ^:private JITTER-MS (* 3600 1000))
(def ^:private STOP-WAIT-MS 2000)
;; a CA's Retry-After raises the backoff, never lowers it, and is capped here
(def ^:private MAX-RETRY-MS (* 24 3600 1000))
;; a rate-limited failure with no Retry-After waits at least this long
(def ^:private RATE-LIMITED-FLOOR-MS (* 3600 1000))
(def ^:private INVALID-HINT
  "check that every name resolves to this host and port 80 is reachable")

(defn- wall [] (System/currentTimeMillis))

(defn prepare
  "Validates `tls-opts`' :acme with the server's :redirect-http (throws
  \"plumeria: :acme ...\" before anything binds), then reads what the :dir
  already holds. Answers {:cfg cfg :stored (store/stored-pair ...)}. Writes
  nothing, so it may run as root before the privilege drop; the caller owns
  the stored pair's context."
  [tls-opts {:keys [redirect-http now-wall]}]
  (let [cfg (proto/parse-opts (:acme tls-opts) {:redirect-http redirect-http})]
    {:cfg cfg :stored (store/stored-pair (:dir cfg) cfg now-wall)}))

(defn decide
  "What the task does next, as a pure function of
  {:pair? a certificate is serving, :reissue why a new order is due at once or
  nil, :not-before ms, :not-after ms, :state {:next-attempt-ms :failures},
  :now-wall ms, :jitter-ms n}: {:issue true}, or {:wait-ms n}. An order is
  due with no certificate, a :reissue, or when a third of the lifetime is
  left, and waits for state's :next-attempt-ms when that is later. Otherwise
  it waits until the renewal time or 12 h plus jitter, whichever is sooner."
  [{:keys [pair? reissue not-before not-after state now-wall jitter-ms]}]
  (let [next-ms (get state :next-attempt-ms 0)
        renew   (when pair? (proto/renew-at-ms not-before not-after))
        due?    (or (not pair?) (some? reissue) (>= now-wall renew))]
    (cond
      (and due? (<= next-ms now-wall)) {:issue true}
      due?                             {:wait-ms (- next-ms now-wall)}
      :else                            {:wait-ms (min (- renew now-wall)
                                                      (+ CHECK-MS (or jitter-ms 0)))})))

(defn retry-after-s
  "Seconds port 80 tells a client to wait: the time to `next-attempt-ms`,
  clamped to 10..3600."
  [next-attempt-ms now-wall-ms]
  (-> (quot (- next-attempt-ms now-wall-ms) 1000) (max 10) (min 3600)))

(defn- stopped-ex [] (ex-info "plumeria: ACME task stopped" {::stopped true}))

(defn- failure-event
  [e serving-not-after retry-ms]
  (let [d    (ex-data e)
        kind (:acme/kind d)]
    (cond-> {:type :acme-failed
             :step (or (:acme/step d) :unexpected)
             :problem (or (:acme/problem d)
                          {"type" "plumeria:unexpected"
                           "detail" (str (.getName (class e)) ": " (ex-message e))})
             :not-after (some-> serving-not-after (Date.))
             :retry-in-ms retry-ms}
      (= :invalid kind) (assoc :hint INVALID-HINT))))

(defn start!
  "Starts the task: {:cfg :stored :tls tls-handle :challenges atom :on-error f}
  (:plumeria.acme/backoff-fn replaces proto/backoff-ms and
  :plumeria.acme/decide-fn replaces decide, both test seams). Answers
  {:stop (fn []) :status (fn [] {:not-after inst-or-nil :next-attempt inst
  :failures n :last-problem m-or-nil})}. :stop is safe to call twice."
  [{:keys [cfg stored tls challenges on-error] :as o}]
  (let [backoff-fn (get o :plumeria.acme/backoff-fn proto/backoff-ms)
        decide*    (get o :plumeria.acme/decide-fn decide)
        dir        (:dir cfg)
        pool       (fib/pool {:name :plumeria-acme :size 1})
        stop-p     (promise)
        done-p     (promise)
        cur        (atom {:pair? (some? (:pair stored)) :reissue (:reissue stored)
                          :not-before (:not-before stored) :not-after (:not-after stored)
                          :state (store/load-state dir) :next-ms (wall) :last-problem nil})
        stopped?   #(realized? stop-p)
        sleep      (fn [ms] (when-not (= ::timeout (deref stop-p (long ms) ::timeout))
                              (throw (stopped-ex))))
        emit!      (fn [e] (try (on-error e) (catch Throwable _ nil)))
        install!   (fn [res]
                     (store/save-cert! dir {:key-pem (:key-pem res) :chain-pem (:chain-pem res)
                                            :directory (:directory cfg)})
                     (let [pair (tls/load-pair {:cert (str dir "/fullchain.pem") :key (str dir "/cert.key")})
                           c    (certs/str->certificate (:chain-pem res))
                           nb   (.getTime (certs/not-before c))
                           na   (.getTime (certs/not-after c))]
                       ;; false when the server is already stopped: nothing was installed
                       (if (tls/install-pair! tls pair (conn/now-ms))
                         (let [st {:next-attempt-ms 0 :failures 0}]
                           (try (store/save-state! dir st) (catch Throwable _ nil))
                           (swap! cur assoc :pair? true :reissue nil :not-before nb :not-after na
                                  :state st :last-retry-ms nil :last-problem nil)
                           (emit! {:type :acme-issued :domains (:domains cfg) :not-after (Date. na)})
                           true)
                         false)))
        fail!      (fn [e]
                     (let [d        (ex-data e)
                           failures (get-in @cur [:state :failures] 1) ; reserved by reserve!
                           retry    (min MAX-RETRY-MS
                                         (max (backoff-fn failures (:acme/kind d))
                                              (or (:acme/retry-after-ms d)
                                                  (when (= :rate-limited (:acme/kind d))
                                                    RATE-LIMITED-FLOOR-MS)
                                                  0)))
                           st       {:next-attempt-ms (+ (wall) retry) :failures failures}
                           ev       (failure-event e (:not-after @cur) retry)]
                       (try (store/save-state! dir st) (catch Throwable _ nil))
                       (swap! cur assoc :state st :last-retry-ms retry :last-problem (:problem ev))
                       (emit! ev)))
        ;; the backoff is reserved before the order, so a stop, kill or crash
        ;; mid-attempt can't make the next start order again at once; install!
        ;; resets it and fail! overwrites it with the real kind and Retry-After
        reserve!   (fn []
                     (let [failures (inc (get-in @cur [:state :failures] 0))
                           ;; a longer wait from the previous failure is kept
                           wait     (max (backoff-fn failures :error) (get @cur :last-retry-ms 0))
                           st       {:next-attempt-ms (+ (wall) wait)
                                     :failures failures}]
                       (try (store/save-state! dir st) (catch Throwable _ nil))
                       (swap! cur assoc :state st)))
        attempt!   (fn []
                     (try
                       (let [before (get-in @cur [:state :failures] 0)
                             _      (reserve!)
                             acct   (store/account dir (:directory cfg))
                             res    (flow/issue! {:cfg cfg :account acct :challenges challenges
                                                  :sleep sleep :now-wall wall})]
                         ;; nothing was installed (the server stopped): keep the
                         ;; reserved wait but don't count the attempt as a failure
                         (when-not (install! res)
                           (let [st (assoc (:state @cur) :failures before)]
                             (try (store/save-state! dir st) (catch Throwable _ nil))
                             (swap! cur assoc :state st))))
                       (catch Throwable e
                         (when-not (or (::stopped (ex-data e)) (stopped?))
                           (fail! e)))))
        ;; one pass of the loop: true to go round again, false once stopped
        step!      (fn []
                     (let [c @cur
                           d (decide* (assoc (select-keys c [:pair? :reissue :not-before :not-after :state])
                                             :now-wall (wall) :jitter-ms (rand-int JITTER-MS)))]
                       (if (:issue d)
                         (do (swap! cur assoc :next-ms (wall))
                             (attempt!)
                             true)
                         (do (swap! cur assoc :next-ms (+ (wall) (:wait-ms d)))
                             (= ::timeout (deref stop-p (long (:wait-ms d)) ::timeout))))))
        ;; a throw from decide or the bookkeeping is reported and waited out, so
        ;; renewal never ends silently
        unexpected! (fn [e]
                      (let [failures (inc (get-in @cur [:state :failures] 0))
                            retry    (min MAX-RETRY-MS (backoff-fn failures :error))
                            st       {:next-attempt-ms (+ (wall) retry) :failures failures}
                            ev       (assoc (failure-event e (:not-after @cur) retry) :step :task)]
                        (try (store/save-state! dir st) (catch Throwable _ nil))
                        (swap! cur assoc :state st :last-problem (:problem ev)
                               :next-ms (+ (wall) retry))
                        (emit! ev)
                        (= ::timeout (deref stop-p (long retry) ::timeout))))
        run        (fn []
                     (try
                       (loop []
                         (when-not (stopped?)
                           (when (try (step!)
                                      (catch Throwable e
                                        (if (or (::stopped (ex-data e)) (stopped?))
                                          false
                                          (unexpected! e))))
                             (recur))))
                       (finally (deliver done-p true))))]
    (fib/spawn run {:pool pool})
    {:stop   (fn []
               (deliver stop-p true)
               (deref done-p STOP-WAIT-MS nil)
               (fib/shutdown! pool)
               nil)
     :status (fn [] (let [c @cur]
                      {:not-after    (some-> (:not-after c) (Date.))
                       :next-attempt (Date. (long (:next-ms c)))
                       :failures     (get-in c [:state :failures] 0)
                       :last-problem (:last-problem c)}))}))
