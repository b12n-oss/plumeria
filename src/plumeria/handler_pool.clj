(ns plumeria.handler-pool
  "A.3: the :handler-pool option. A request it picks runs its handler, and the
  user code producing its response body, on a jolt.fibers pool of its own, so
  a handler that blocks in a foreign call pins only that pool's carriers.

  The connection fiber waits with join, which parks it: nothing it would run
  is held up. A fiber stays on one carrier for life, so a pinned pool carrier
  still holds up the pool fibers queued on it: size the pool like a thread
  pool, for the blocking calls expected at once, and let :when keep cheap
  requests inline (a spawn and a join cost about 10-12 us, measured
  2026-11-10 on jolt v0.8.25)."
  (:require [jolt.fibers :as fib]))

(defn- bad [v why]
  (throw (ex-info (str "plumeria: :handler-pool " why) {:handler-pool v})))

(defn- check-when [v w]
  (cond (or (nil? w) (true? w)) nil
        (ifn? w) w
        :else (bad v "needs :when to be a predicate or true")))

(defn- parse-map [v]
  (let [{:keys [pool size]} v
        extra (seq (remove #{:pool :size :when} (keys v)))]
    (cond
      extra (bad v (str "has unknown keys " (vec extra)))
      (= (some? pool) (some? size)) (bad v "needs exactly one of :pool and :size")
      (and pool (not (fib/pool? pool))) (bad v "needs :pool to be a jolt.fibers pool")
      (and size (not (and (int? size) (pos? size)))) (bad v "needs :size to be a positive int")
      :else {:pool pool :size size :when (check-when v (:when v))})))

(defn parse
  "Validate a :handler-pool value, before anything binds. nil is off. A pool
  runs every request on it; a map takes exactly one of :pool (a pool the app
  owns) or :size (a positive int: plumeria makes and stops the pool), and an
  optional :when (a predicate on the request, or true for every request).
  Answers nil or {:pool :size :when}; anything else throws."
  [v]
  (cond
    (nil? v) nil
    (fib/pool? v) {:pool v :size nil :when nil}
    (not (map? v)) (bad v "must be a jolt.fibers pool or a map")
    :else (parse-map v)))

(defn start
  "Start a parsed value: answers nil or {:pool :when :owned?}, making the
  :plumeria-handler pool for :size."
  [{:keys [pool size] :as parsed}]
  (when parsed
    {:pool   (or pool (fib/pool {:name :plumeria-handler :size size}))
     :when   (:when parsed)
     :owned? (some? size)}))

(defn stop!
  "Shut down the pool when plumeria made it; an app's pool is left alone."
  [hp]
  (when (:owned? hp) (fib/shutdown! (:pool hp)))
  nil)

(defn pick
  "The pool `req` runs on, or nil to run inline. A throw from :when
  propagates (the caller answers it like a handler throw)."
  [hp req]
  (when hp
    (let [w (:when hp)]
      (when (or (nil? w) (w req)) (:pool hp)))))

(defn run
  "(f) on `pool`, waiting for it (parked) and answering its value or
  rethrowing what it threw; (f) here when `pool` is nil."
  [pool f]
  (if pool
    (fib/join (fib/spawn f {:pool pool}))
    (f)))

(defn spawn!
  "Start (f) on `pool` without waiting; (f) here when `pool` is nil. Answers nil."
  [pool f]
  (if pool (fib/spawn f {:pool pool}) (f))
  nil)

(defn run-deadline
  "(f) on a fiber of `pool` (the default carriers when nil), waiting for it
  parked. The clock starts when the fiber starts running, so time queued on a
  busy pool isn't counted. Answers {:value v}, rethrows what (f) threw within
  `ms`, or answers ::timed-out after killing the fiber with an ex-info
  (fib/kill!, which no catch can swallow; its finally blocks run). `on-late`
  is called at most once, on a fiber of its own, with the value (f) returned
  after the deadline: a fiber in a blocking foreign call isn't stopped during
  the call; the kill lands at its next safe point (a park or a preemption)
  after the call returns, so a value arrives only when (f) returns before
  reaching one. A value returned just before the kill landed is kept (recorded
  in a masked region, where the kill waits). It isn't called when the kill
  stopped (f) before it returned. A throw after the deadline is dropped (the
  503 and :handler-timeout are already reported), and `on-late` must not throw."
  [pool f ms on-late]
  (let [started (promise)
        out     (volatile! nil)
        g       (fn []
                  (deliver started true)
                  (fib/masked (fn [] (let [v (fib/unmasked f)] (vreset! out [v]) v))))
        fiber   (if pool (fib/spawn g {:pool pool}) (fib/spawn g))]
    @started
    (let [r (fib/join fiber ms ::pending)]
      (if (= ::pending r)
        (do (fib/kill! fiber (ex-info "plumeria: handler exceeded :handler-ms" {:handler-ms ms}))
            (fib/spawn (fn []
                         (let [late (try [(fib/join fiber)]
                                         (catch Throwable _ @out))]
                           (when late (on-late (first late))))))
            ::timed-out)
        {:value r}))))
