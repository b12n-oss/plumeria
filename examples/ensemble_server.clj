(ns ensemble-server
  "Demo: plumeria under an ensemble supervisor, with a pool of stateful
  workers the handlers call. Needs io.github.jlt-commons/ensemble (this repo
  has it in the :test alias):

    jolt -A:test -m ensemble-server

  then try
    curl localhost:18090/visit/ana      (twice: each worker counts on its own)
    curl localhost:18090/crash          (crashes one worker; it restarts empty)
    curl localhost:18090/workers"
  (:require [ensemble.actor :as act]
            [ensemble.gen-server :as gs]
            [ensemble.supervisor :as sup]
            [plumeria.ensemble :as ens]
            [plumeria.router :as r]))

;; A worker keeps state of its own: here a count of visits per name. In an
;; app this would be something you want one of per worker, such as a
;; database connection opened in init and closed in terminate.
(defrecord Visits [i]
  gs/Server
  (init [_]
    (println (str "worker " i " started"))
    [:ok {}])
  (handle-call [_ req _from seen]
    (case (first req)
      :visit (let [nm (second req)
                   seen (update seen nm (fnil inc 0))]
               [:reply {:worker i :name nm :count (seen nm)} seen])
      :crash (throw (ex-info (str "worker " i " crashed on purpose") {}))))
  (handle-cast [_ _ seen] [:noreply seen])
  (handle-info [_ _ seen] [:noreply seen])
  (handle-timeout [_ seen] [:noreply seen])
  (handle-continue [_ _ seen] [:noreply seen])
  (terminate [_ reason _]
    (println (str "worker " i " stopped: " (pr-str reason)))))

(def visits (ens/pool {:name :demo/visits :size 3 :worker ->Visits}))

(def routes
  (r/router
   [(r/GET "/visit/:name"
      (fn [req]
        (let [{:keys [worker name count]}
              (ens/pool-call! visits [:visit (get-in req [:path-params :name])])]
          {:status 200
           :body (str "worker " worker " has seen " name " " count " time(s)\n")})))
    (r/GET "/crash"
      (fn [_]
        (try (ens/pool-call! visits [:crash])
             (catch Exception e
               {:status 500 :body (str "the call failed: " (ex-message (or (ex-cause e) e)) "\n")}))))
    (r/GET "/workers"
      (fn [_]
        {:status 200
         :body (apply str (for [nm (:workers visits)]
                            (str nm " " (if (act/whereis nm) "running" "down") "\n")))}))]))

(defn -main [& _]
  ;; :rest-for-one: if the pool's supervisor ever gives up and restarts, the
  ;; web server after it restarts too. The pool starts first, so the server
  ;; never answers a request it can't serve.
  (let [tree (sup/start {:strategy :rest-for-one}
                        [(ens/pool-spec visits)
                         (ens/server-spec routes {:port 18090 :name :demo/web})])]
    (println "ensemble server on" (:port (ens/server-handle :demo/web)))
    (.addShutdownHook (Runtime/getRuntime) (Thread. #(sup/stop! tree)))
    @(promise)))
