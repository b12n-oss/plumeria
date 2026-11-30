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

(defn- save-state-quietly! [dir st]
  (try (store/save-state! dir st) (catch Throwable _ nil)))

(defn- emit!
  "Hands an event to the server's :on-error; a throw from it is dropped."
  [{:keys [on-error]} e]
  (try (on-error e) (catch Throwable _ nil)))

(defn- stop-requested? [{:keys [stop-p]}] (realized? stop-p))

(defn- sleep!
  "Waits `ms` or until stop; throws the stopped marker when stop came first."
  [{:keys [stop-p]} ms]
  (when-not (= ::timeout (deref stop-p (long ms) ::timeout))
    (throw (stopped-ex))))

(defn- wait-or-stop!
  "Waits `ms`; true when the wait ran out, false when stop ended it."
  [{:keys [stop-p]} ms]
  (= ::timeout (deref stop-p (long ms) ::timeout)))

(defn- stopped-throw? [ctx e]
  (or (::stopped (ex-data e)) (stop-requested? ctx)))

(defn- cert-times
  "[not-before-ms not-after-ms] of the first certificate in `chain-pem`."
  [chain-pem]
  (let [c (certs/str->certificate chain-pem)]
    [(.getTime (certs/not-before c)) (.getTime (certs/not-after c))]))

(defn- install!
  "Saves the order's certificate and installs it. False when the server is
  already stopped: nothing was installed."
  [{:keys [cfg dir tls cur] :as ctx} res]
  (store/save-cert! dir {:key-pem (:key-pem res) :chain-pem (:chain-pem res)
                         :directory (:directory cfg)})
  (let [pair (tls/load-pair {:cert (str dir "/fullchain.pem") :key (str dir "/cert.key")})
        [nb na] (cert-times (:chain-pem res))]
    (if (tls/install-pair! tls pair (conn/now-ms))
      (let [st {:next-attempt-ms 0 :failures 0}]
        (save-state-quietly! dir st)
        (swap! cur assoc :pair? true :reissue nil :not-before nb :not-after na
               :state st :last-retry-ms nil :last-problem nil)
        (emit! ctx {:type :acme-issued :domains (:domains cfg) :not-after (Date. na)})
        true)
      false)))

(defn- fail-retry-ms
  "The backoff after a failed order: the backoff for its kind, raised by the
  CA's Retry-After (or the rate-limit floor), capped at MAX-RETRY-MS."
  [backoff-fn failures d]
  (min MAX-RETRY-MS
       (max (backoff-fn failures (:acme/kind d))
            (or (:acme/retry-after-ms d)
                (when (= :rate-limited (:acme/kind d))
                  RATE-LIMITED-FLOOR-MS)
                0))))

(defn- fail!
  "Records a failed order: the real backoff replaces the reserved one."
  [{:keys [cur dir backoff-fn] :as ctx} e]
  (let [d        (ex-data e)
        failures (get-in @cur [:state :failures] 1) ; reserved by reserve!
        retry    (fail-retry-ms backoff-fn failures d)
        st       {:next-attempt-ms (+ (wall) retry) :failures failures}
        ev       (failure-event e (:not-after @cur) retry)]
    (save-state-quietly! dir st)
    (swap! cur assoc :state st :last-retry-ms retry :last-problem (:problem ev))
    (emit! ctx ev)))

;; the backoff is reserved before the order, so a stop, kill or crash
;; mid-attempt can't make the next start order again at once; install!
;; resets it and fail! overwrites it with the real kind and Retry-After
(defn- reserve! [{:keys [cur dir backoff-fn]}]
  (let [failures (inc (get-in @cur [:state :failures] 0))
        ;; a longer wait from the previous failure is kept
        wait     (max (backoff-fn failures :error) (get @cur :last-retry-ms 0))
        st       {:next-attempt-ms (+ (wall) wait)
                  :failures failures}]
    (save-state-quietly! dir st)
    (swap! cur assoc :state st)))

(defn- attempt!
  "One order: reserve the backoff, run the flow, install the result."
  [{:keys [cfg cur dir challenges] :as ctx}]
  (try
    (let [_    (reserve! ctx)
          acct (store/account dir (:directory cfg))
          res  (flow/issue! {:cfg cfg :account acct :challenges challenges
                             :sleep (partial sleep! ctx) :now-wall wall})]
      ;; nothing was installed (the server stopped) but the new
      ;; certificate is on disk: keep the reserved wait and
      ;; don't count the attempt as a failure
      (when-not (install! ctx res)
        (let [st (assoc (:state @cur) :failures 0)]
          (save-state-quietly! dir st)
          (swap! cur assoc :state st))))
    (catch Throwable e
      (when-not (stopped-throw? ctx e)
        (fail! ctx e)))))

;; one pass of the loop: true to go round again, false once stopped
(defn- step! [{:keys [cur decide*] :as ctx}]
  (let [c @cur
        d (decide* (assoc (select-keys c [:pair? :reissue :not-before :not-after :state])
                          :now-wall (wall) :jitter-ms (rand-int JITTER-MS)))]
    (if (:issue d)
      (do (swap! cur assoc :next-ms (wall))
          (attempt! ctx)
          true)
      (do (swap! cur assoc :next-ms (+ (wall) (:wait-ms d)))
          (wait-or-stop! ctx (:wait-ms d))))))

;; a throw from decide or the bookkeeping is reported and waited out, so
;; renewal never ends silently
(defn- unexpected! [{:keys [cur dir backoff-fn] :as ctx} e]
  (let [failures (inc (get-in @cur [:state :failures] 0))
        retry    (min MAX-RETRY-MS (backoff-fn failures :error))
        st       {:next-attempt-ms (+ (wall) retry) :failures failures}
        ev       (assoc (failure-event e (:not-after @cur) retry) :step :task)]
    (save-state-quietly! dir st)
    (swap! cur assoc :state st :last-problem (:problem ev)
           :next-ms (+ (wall) retry))
    (emit! ctx ev)
    (wait-or-stop! ctx retry)))

(defn- guarded-step!
  "`step!`, with a throw from it reported and waited out; false once stopped."
  [ctx]
  (try (step! ctx)
       (catch Throwable e
         (if (stopped-throw? ctx e)
           false
           (unexpected! ctx e)))))

(defn- run-loop! [{:keys [done-p] :as ctx}]
  (try
    (loop []
      (when-not (stop-requested? ctx)
        (when (guarded-step! ctx)
          (recur))))
    (finally (deliver done-p true))))

(defn- initial-state [stored dir]
  {:pair? (some? (:pair stored)) :reissue (:reissue stored)
   :not-before (:not-before stored) :not-after (:not-after stored)
   :state (store/load-state dir) :next-ms (wall) :last-problem nil})

(defn- status-of [cur]
  (let [c @cur]
    {:not-after    (some-> (:not-after c) (Date.))
     :next-attempt (Date. (long (:next-ms c)))
     :failures     (get-in c [:state :failures] 0)
     :last-problem (:last-problem c)}))

(defn start!
  "Starts the task: {:cfg :stored :tls tls-handle :challenges atom :on-error f}
  (:plumeria.acme/backoff-fn replaces proto/backoff-ms and
  :plumeria.acme/decide-fn replaces decide, both test seams). Answers
  {:stop (fn []) :status (fn [] {:not-after inst-or-nil :next-attempt inst
  :failures n :last-problem m-or-nil})}. :stop is safe to call twice."
  [{:keys [cfg stored tls challenges on-error] :as o}]
  (let [dir  (:dir cfg)
        pool (fib/pool {:name :plumeria-acme :size 1})
        cur  (atom (initial-state stored dir))
        ctx  {:cfg cfg :tls tls :challenges challenges :on-error on-error
              :dir dir :cur cur :stop-p (promise) :done-p (promise)
              :backoff-fn (get o :plumeria.acme/backoff-fn proto/backoff-ms)
              :decide*    (get o :plumeria.acme/decide-fn decide)}]
    (fib/spawn #(run-loop! ctx) {:pool pool})
    {:stop   (fn []
               (deliver (:stop-p ctx) true)
               (deref (:done-p ctx) STOP-WAIT-MS nil)
               (fib/shutdown! pool)
               nil)
     :status (fn [] (status-of cur))}))
