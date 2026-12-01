(ns plumeria.ensemble
  "plumeria under jlt-commons/ensemble supervisors. server-spec is a child spec
  that runs run-server inside a gen_server, so a supervisor starts it in order,
  stops it with the draining stop and restarts it. pool, pool-spec and
  pool-call! give handlers a supervised pool of gen_server workers, such as
  one database connection per worker.

  ensemble is not a dependency of plumeria: an app that requires this
  namespace adds io.github.jlt-commons/ensemble itself."
  (:require [ensemble.actor :as act]
            [ensemble.gen-server :as gs]
            [ensemble.supervisor :as sup]
            [plumeria.core :as http]))

;; ---- a server as a supervisor's child --------------------------------------

(def ^:private spec-keys #{:id :restart :shutdown :name})

(defn- stop-handle!
  "Stop a run-server handle, waiting up to `drain-ms`. Never throws."
  [h drain-ms]
  (try ((:stop h) drain-ms) (catch Throwable _ nil)))

(defrecord ^:private Server [handler opts last-handle]
  gs/Server
  (init [_]
    ;; A child killed with :kill never ran terminate, so its listener is still
    ;; open; close it first or the restart can't bind the same port.
    (when-let [h @last-handle] (stop-handle! h 0) (reset! last-handle nil))
    ;; Every fiber the server spawns would inherit this actor's identity
    ;; (ensemble keeps it in a dynamic var, and fibers convey bindings), so a
    ;; handler's gen-server/call! would wait on this server's mailbox and time
    ;; out. The server starts outside any actor.
    (let [h (binding [act/*actor* nil] (http/run-server handler opts))]
      (reset! last-handle h)
      [:ok h]))
  (handle-call [_ req _from h]
    (case req
      ::handle [:reply h h]
      [:reply [:error [:unknown-call req]] h]))
  (handle-cast [_ _ h] [:noreply h])
  (handle-info [_ _ h] [:noreply h])
  (handle-timeout [_ h] [:noreply h])
  (handle-continue [_ _ h] [:noreply h])
  (terminate [_ _reason h]
    (stop-handle! h (get opts :drain-ms http/DRAIN-MS))
    (reset! last-handle nil)))

(defn server-spec
  "A child spec for an ensemble supervisor that runs (run-server handler
  opts) in a gen_server. `opts` is run-server's map plus:

    :id        the child id (default ::server)
    :name      register the server's actor under this name (see server-handle)
    :restart   :permanent (default), :transient or :temporary
    :shutdown  ms the supervisor waits for the stop (default :drain-ms + 5000)

  The child starts once the server has bound (a bad option fails the start
  with run-server's message). Stopping it runs the draining stop, so requests
  in flight finish within :drain-ms. A child killed outright leaves its
  listener open until the restart, which closes it before binding again."
  [handler opts]
  (let [server-opts (apply dissoc opts spec-keys)
        drain (get opts :drain-ms http/DRAIN-MS)
        last-handle (atom nil)]
    {:id       (get opts :id ::server)
     :start    #(gs/start-link (->Server handler server-opts last-handle)
                               (cond-> {:trap true} (:name opts) (assoc :name (:name opts))))
     :restart  (get opts :restart :permanent)
     :shutdown (get opts :shutdown (+ drain 5000))
     :type     :worker}))

(defn server-handle
  "The run-server handle {:port :host :stop ..} of a running server child,
  given its actor or registered :name."
  [srv]
  (gs/call! srv ::handle))

;; ---- a pool of workers -----------------------------------------------------

(defn- pool-fail [msg data] (throw (ex-info (str "plumeria: pool " msg) data)))

(defn pool
  "A pool of gen_server workers, not started yet: pass it to pool-spec (a
  child of your tree) or start-pool. Options:

    :name       a keyword; worker i registers as :<ns>/<name>.<i>
    :size       how many workers (a positive integer)
    :worker     (fn [i] server): the gen-server/Server for worker i, called
                again for each restart, so a restarted worker starts fresh
    :intensity  restarts allowed in :period seconds before the pool's
                supervisor gives up (default :size)
    :period     seconds (default 5)

  Answers a map; keep it to call the pool."
  [{:keys [name size worker intensity period] :as opts}]
  (when-not (keyword? name) (pool-fail ":name must be a keyword" {:name name}))
  (when-not (pos-int? size) (pool-fail ":size must be a positive integer" {:size size}))
  (when-not (ifn? worker) (pool-fail ":worker must be a fn of the worker index" {:worker worker}))
  (assoc opts
         :intensity (or intensity size)
         :period (or period 5)
         :workers (mapv #(keyword (namespace name) (str (clojure.core/name name) "." %)) (range size))
         :state (atom {:next 0 :busy (vec (repeat size 0))})))

(defn- worker-specs [{:keys [worker workers]}]
  (map-indexed (fn [i nm]
                 {:id i
                  :start #(gs/start-link (worker i) {:name nm :trap true})
                  :restart :permanent
                  :type :worker})
               workers))

(defn pool-spec
  "A child spec (a one-for-one supervisor of the workers) for `pool`."
  [{:keys [name intensity period] :as p}]
  {:id name
   :start #(sup/start-link {:strategy :one-for-one :intensity intensity :period period}
                           (worker-specs p))
   :restart :permanent
   :type :supervisor})

(defn start-pool
  "Start `pool` outside a supervision tree (for scripts and tests). Answers
  the pool's supervisor; stop-pool stops it."
  [{:keys [name intensity period] :as p}]
  (sup/start {:strategy :one-for-one :intensity intensity :period period}
             (worker-specs p)
             {:name name}))

(defn stop-pool
  "Stop a pool started with start-pool."
  [{:keys [name]}]
  (sup/stop! name))

(defn- pick!
  "Claim the worker with the fewest calls in flight, ties going round-robin
  from the last pick. Answers its index."
  [{:keys [state size]}]
  (let [st (swap! state
                  (fn [{:keys [next busy] :as st}]
                    (let [order (map #(mod (+ next %) size) (range size))
                          i (apply min-key busy (reverse order))]
                      (assoc st :next (mod (inc i) size) :picked i
                             :busy (update busy i inc)))))]
    (:picked st)))

(defn- release! [{:keys [state]} i]
  (swap! state update-in [:busy i] dec))

(defn- noproc? [e]
  (= :noproc (:reason (ex-data e))))

(defn pool-call!
  "Call a worker of `pool` with `request` and answer its reply, as
  gen-server/call!. The worker with the fewest calls in flight gets it, so a
  slow call doesn't hold up others while a worker is free. A worker that
  isn't running (mid-restart) is skipped for the next one; when none is,
  the last failure is thrown. Any other failure (the timeout, the worker
  dying on this call) is thrown as gen-server/call! throws it."
  ([pool request] (pool-call! pool request gs/*call-timeout*))
  ([{:keys [size workers] :as pool} request timeout-ms]
   (loop [tries 1]
     (let [i (pick! pool)
           r (try [:ok (gs/call! (workers i) request timeout-ms)]
                  (catch clojure.lang.ExceptionInfo e
                    (if (and (noproc? e) (< tries size)) [:skip e] (throw e)))
                  (finally (release! pool i)))]
       (if (= :ok (first r)) (second r) (recur (inc tries)))))))

(defn pool-cast!
  "Send `request` to a worker of `pool` as gen-server/cast!, round-robin (a
  cast has no reply, so nothing is counted in flight). A worker that isn't
  running is skipped. Answers nil."
  [{:keys [size workers state]} request]
  (loop [tries 1]
    (let [i (:picked (swap! state (fn [{:keys [next] :as st}]
                                    (assoc st :picked next :next (mod (inc next) size)))))]
      (if (or (act/whereis (workers i)) (>= tries size))
        (do (gs/cast! (workers i) request) nil)
        (recur (inc tries))))))
