;; H.14 gate, run by script/emfile-check.sh under a low `ulimit -n`: hold idle
;; connections until the process runs out of file descriptors, so the server's
;; accept fails with EMFILE, then free them and check a new connection is still
;; served. Before H.14 a single failed accept ended the accept loop for good.
(require '[plumeria.core :as http]
         '[plumeria.test-client :as client]
         '[clojure.string :as str])

(def port (parse-long (or (System/getenv "EMFILE_PORT") "18190")))

(defn- get-ok?
  "A one-shot GET on a new connection; true when the server answered 200."
  []
  (try (let [fd (client/connect "127.0.0.1" port)]
         (client/set-recv-timeout! fd 3000)
         (client/send! fd "GET / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
         (let [r (client/recv-all fd)] (client/close fd) (str/includes? r "200 OK")))
       (catch Exception _ false)))

(http/http-listen port (fn [_] {:status 200 :body "ok"}) {:idle-ms 30000})
(Thread/sleep 400)
(let [before (get-ok?)
      held   (loop [held []]                    ; connect until the fds run out
               (if-let [fd (when (< (count held) 1000)
                             (try (client/connect "127.0.0.1" port) (catch Exception _ nil)))]
                 (recur (conj held fd))
                 held))]
  (Thread/sleep 500)                            ; let the server's accept hit EMFILE
  (doseq [fd held] (try (client/close fd) (catch Exception _ nil)))
  (Thread/sleep 1500)                           ; past the longest accept backoff
  (let [after (get-ok?)]
    (println "before:" before "· held:" (count held) "· after freeing:" after)
    ;; held > 10: the fds really ran out under load, not at the first connect;
    ;; held < 1000: they ran out at all (the ulimit took effect)
    (if (and before after (< 10 (count held) 1000))
      (do (println "EMFILE-CHECK OK") (System/exit 0))
      (do (println "EMFILE-CHECK FAILED") (System/exit 1)))))
