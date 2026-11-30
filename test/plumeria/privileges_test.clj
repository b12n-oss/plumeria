(ns plumeria.privileges-test
  "H.17: resolving, dropping to and checking a :run-as user. The real drop
  needs root; that runs in `jolt drop-check` (script/drop_check.clj)."
  (:require [clojure.test :refer [deftest is run-tests]]
            [plumeria.core :as http]
            [plumeria.privileges :as p]
            [plumeria.socket :as socket]
            [plumeria.test-client :as client]
            [plumeria.tls :as tls]))

(def me (p/current-ids))
(def my-name (System/getProperty "user.name"))
(def mac? (= "Mac OS X" (System/getProperty "os.name")))

(deftest resolves-a-name-and-a-uid
  (is (= {:uid (:uid me) :gid (:gid me) :name my-name} (p/resolve-run-as {:user my-name})))
  (is (= my-name (:name (p/resolve-run-as {:user (:uid me)})))))

(deftest resolves-a-group-override
  (when mac?
    (is (= 20 (:gid (p/resolve-run-as {:user my-name :group "staff"})))))
  (is (= (:gid me) (:gid (p/resolve-run-as {:user my-name :group (:gid me)})))))

(deftest unknown-names-throw
  (is (thrown-with-msg? Exception #"no such user" (p/resolve-run-as {:user "no-such-user-xyz"})))
  (is (thrown-with-msg? Exception #"no such user" (p/resolve-run-as {:user 2000000000})))
  (is (thrown-with-msg? Exception #"no such group" (p/resolve-run-as {:user my-name :group "no-such-group-xyz"})))
  (is (thrown-with-msg? Exception #"needs :user" (p/resolve-run-as {}))))

(deftest refuses-root-targets
  (doseq [o [{:user "root"} {:user 0} {:user my-name :group 0}]]
    (is (thrown-with-msg? Exception #"refuses root" (p/resolve-run-as o)))))

(deftest check-rejects-group-zero
  (let [t  {:uid 501 :gid 20 :name "x"}
        ok {:uid 501 :euid 501 :gid 20 :egid 20 :groups #{20 12}}]
    (is (nil? (p/check-ids t ok)))
    (is (re-find #"group 0" (p/check-ids t (assoc ok :groups #{20 0}))))
    (is (p/check-ids t (assoc ok :euid 0)))
    (is (p/check-ids t (assoc ok :uid 0)))
    (is (p/check-ids t (assoc ok :egid 0)))
    (is (p/check-ids t (assoc ok :gid 0)))))

;; this Mac's account is in wheel (gid 0); a Linux CI user usually isn't
(def group-0? (contains? (:groups me) 0))

(deftest already-the-target-still-runs-the-check
  (if group-0?
    (is (thrown-with-msg? Exception #"group 0" (p/drop! (p/resolve-run-as {:user my-name}))))
    (is (= :already (p/drop! (p/resolve-run-as {:user my-name})))))
  (is (= me (p/current-ids))))

(deftest groups-match-id-G
  (let [out (:out ((requiring-resolve 'clojure.java.shell/sh) "id" "-G"))
        ids (into #{} (map parse-long) (re-seq #"\d+" out))]
    (is (= ids (into ids (:groups me))))                     ; id -G adds the primary gid
    (is (= (disj ids (:gid me)) (disj (:groups me) (:gid me))))))

(deftest a-failing-getgroups-throws
  (is (thrown-with-msg? Exception #"getgroups" (p/groups-with (fn [_ _] -1))))
  (is (thrown-with-msg? Exception #"getgroups" (p/groups-with (fn [n _] (if (zero? n) 2 -1))))))

(defn fake-tasks
  "A temp dir shaped like /proc/self/task with one thread per status text."
  [& statuses]
  (let [d (.toFile (java.nio.file.Files/createTempDirectory "plumeria-task"
                     (into-array java.nio.file.attribute.FileAttribute [])))]
    (doseq [[i st] (map-indexed vector statuses)]
      (let [t (java.io.File. d (str (+ 100 i)))]
        (.mkdir t)
        (spit (java.io.File. t "status") st)))
    (str d)))

(deftest thread-ids-check
  (let [t {:uid 7 :gid 8}
        ok "Name:\tx\nUid:\t7\t7\t7\t7\nGid:\t8\t8\t8\t8\n"]
    (is (nil? (p/thread-ids-problem t {:linux? false :dir "/nonexistent"})))
    (is (re-find #"/proc" (p/thread-ids-problem t {:linux? true :dir "/nonexistent"})))
    (is (nil? (p/thread-ids-problem t {:linux? true :dir (fake-tasks ok ok)})))
    (is (re-find #"thread" (p/thread-ids-problem t {:linux? true :dir (fake-tasks ok "Uid:\t7\t0\t7\t7\nGid:\t8\t8\t8\t8\n")})))
    (is (re-find #"thread" (p/thread-ids-problem t {:linux? true :dir (fake-tasks ok "Name:\tx\n")})))
    (is (re-find #"/proc" (p/thread-ids-problem t {:linux? true :dir (fake-tasks)})))
    ;; the reason names the thread and the ids it shows
    (is (re-find #"^thread \S+ has Uid \[7 0 7 7\] Gid \[8 8 8 8\]$"
                 (p/thread-ids-problem t {:linux? true :dir (fake-tasks ok "Uid:\t7\t0\t7\t7\nGid:\t8\t8\t8\t8\n")})))))

(deftest another-user-without-root-throws
  (is (thrown-with-msg? Exception #"needs root" (p/drop! (p/resolve-run-as {:user "nobody"})))))

;; ---- through run-server (core binds, drops, then accepts) -----------------

(def dir (str (or (System/getenv "JOLT_PWD") (System/getProperty "user.dir")) "/test/resources/tls/"))
(defn pair [n] {:cert (str dir n "-cert.pem") :key (str dir n "-key.pem")})

(defn free-port []
  (let [ss (socket/listen! "127.0.0.1" 0) port (socket/bound-port ss)]
    (socket/close! ss)
    port))

(defn port-free? [port]
  (try (socket/close! (socket/listen! "127.0.0.1" port)) true
       (catch Throwable _ false)))

(defn get-status [port]
  (let [[s in] (client/open port)]
    (try (client/send! s "GET / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
         (:status (client/read-response in))
         (finally (client/close s)))))

(deftest run-as-the-current-user-serves
  (if group-0?
    (is (thrown-with-msg? Exception #"group 0"
          (http/run-server (fn [_] {:status 200 :body "ok"}) {:port 0 :run-as {:user my-name}})))
    (let [h (http/run-server (fn [_] {:status 200 :body "ok"}) {:port 0 :run-as {:user my-name}})]
      (try (is (= 200 (get-status (:port h)))) (finally ((:stop h)))))))

(deftest another-user-without-root-throws-before-binding
  ;; the port is taken, so a bind would fail with a bind error instead
  (let [ss (socket/listen! "127.0.0.1" 0)]
    (try (is (thrown-with-msg? Exception #"needs root"
               (http/run-server (fn [_] {:status 200})
                                {:port (socket/bound-port ss) :run-as {:user "nobody"}})))
         (finally (socket/close! ss)))))

(deftest a-failed-serve-unbinds-everything
  (let [port (free-port) rport (free-port) ctx0 (tls/live-ctx-count)]
    (is (thrown? Exception
          (http/run-server (fn [_] {:status 200})
                           {:port port :tls {:certs [(pair "a")]} :redirect-http {:port rport}
                            :file-threads 0 ; fib/pool refuses it, inside serve-one!
                            :run-as {:user my-name} ::http/drop-fn (fn [_] :dropped)})))
    (is (port-free? port))
    (is (port-free? rport))
    (is (= ctx0 (tls/live-ctx-count)))))

(deftest run-as-another-user-without-root-throws-and-frees-the-port
  (let [port (free-port)]
    (is (thrown-with-msg? Exception #"needs root"
          (http/run-server (fn [_] {:status 200}) {:port port :run-as {:user "nobody"}})))
    (is (port-free? port))))

(deftest unknown-user-throws-before-binding
  (let [port (free-port)]
    (is (thrown-with-msg? Exception #"no such user"
          (http/run-server (fn [_] {:status 200}) {:port port :run-as {:user "no-such-user-xyz"}})))
    (is (port-free? port))))

(defn wait-for [f ms]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop [] (cond (f) true (> (System/currentTimeMillis) end) false :else (do (Thread/sleep 10) (recur))))))

(deftest nothing-accepts-before-the-drop
  ;; an earlier test's accept loop ends a moment after its stop
  (is (wait-for #(zero? (http/accepting-count)) 2000))
  (let [seen (atom nil)
        h (http/run-server (fn [_] {:status 200 :body "ok"})
                           {:port 0 :tls {:certs [(pair "a")]} :redirect-http {:port 0}
                            :run-as {:user my-name}
                            ::http/drop-fn (fn [_] (reset! seen (http/accepting-count)) :dropped)})]
    (try (is (= 0 @seen))
         (is (= 301 (get-status (:redirect-port h))))
         (finally ((:stop h))))))

(deftest a-failed-drop-unbinds-everything
  (let [port (free-port) rport (free-port) ctx0 (tls/live-ctx-count)]
    (is (thrown-with-msg? Exception #"boom"
          (http/run-server (fn [_] {:status 200})
                           {:port port :tls {:certs [(pair "a")]} :redirect-http {:port rport}
                            :run-as {:user my-name}
                            ::http/drop-fn (fn [_] (throw (ex-info "boom" {})))})))
    (is (port-free? port))
    (is (port-free? rport))
    (is (= ctx0 (tls/live-ctx-count)))
    (is (wait-for #(zero? (http/accepting-count)) 2000))))

(deftest run-server-turns-reload-off-for-unreadable-keys
  (when-not (zero? (:euid me))
    (let [d   (.toFile (java.nio.file.Files/createTempDirectory "plumeria-priv"
                         (into-array java.nio.file.attribute.FileAttribute [])))
          cp  (fn [src] (let [f (java.io.File. ^java.io.File d (.getName (java.io.File. ^String src)))]
                          (spit f (slurp src)) (str f)))
          p   {:cert (cp (:cert (pair "a"))) :key (cp (:key (pair "a")))}
          evs (atom [])
          ;; readable for the load, unreadable by the time the drop has run
          drop-f (fn [_] (.setReadable (java.io.File. ^String (:key p)) false false) :dropped)
          h   (http/run-server (fn [_] {:status 200})
                               {:port 0 :tls {:certs [p]} :run-as {:user my-name}
                                :on-error (fn [e] (swap! evs conj e)) ::http/drop-fn drop-f})]
      (try (is (= [{:type :tls-reload-disabled :files [(:key p)]}]
                  (filterv #(= :tls-reload-disabled (:type %)) @evs)))
           (finally (.setReadable (java.io.File. ^String (:key p)) true false) ((:stop h)))))))

(deftest chown-own-file-and-missing-path
  (let [f (java.io.File/createTempFile "plumeria-chown" ".txt")
        ids (p/current-ids)]
    (try
      (is (nil? (p/chown! (str f) (:uid ids) (:gid ids))))
      (is (thrown-with-msg? Exception #"plumeria: chown failed"
            (p/chown! (str f ".missing") (:uid ids) (:gid ids))))
      (finally (.delete f)))))

(let [{:keys [fail error]} (run-tests 'plumeria.privileges-test)]
  (shutdown-agents)
  (System/exit (if (pos? (+ fail error)) 1 0)))
