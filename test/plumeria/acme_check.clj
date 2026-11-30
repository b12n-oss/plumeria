;; F.19 gate, run by `jolt acme-check` against pebble (Let's Encrypt's test CA).
;; The task starts pebble and passes what it made in the environment:
;;   ACME_CHECK_CA        pebble's minica PEM (trusted for the ACME directory)
;;   ACME_CHECK_ROOT      the root pebble issues from, fetched from its management API
;;   ACME_CHECK_REDIRECT  the port the :redirect-http listener binds, which
;;                        pebble's config names as its httpPort
;; Starts plumeria with :tls {:acme ...} for localhost, waits up to 60 s for
;; a handshake whose certificate verifies against the root and covers
;; localhost, then prints ACME-CHECK OK and exits 0.
(require '[plumeria.core :as http]
         '[plumeria.socket :as socket]
         '[plumeria.test-client :as client]
         '[plumeria.tls :as tls])
(import '(java.nio.file Files)
        '(java.nio.file.attribute FileAttribute))

(def ca (System/getenv "ACME_CHECK_CA"))
(def root (System/getenv "ACME_CHECK_ROOT"))
(def red-port (parse-long (System/getenv "ACME_CHECK_REDIRECT")))
(def dir (str (Files/createTempDirectory "plumeria-acme-check" (make-array FileAttribute 0))))
(def events (atom []))

(defn now [] (System/currentTimeMillis))

(defn handshake-ok? [port]
  (let [s (client/connect "127.0.0.1" port)]
    (try
      (let [c (tls/verified-client s {:host "localhost" :ca-file root :handshake-ms 3000})]
        (socket/close! c) (socket/release! c) true)
      (catch Exception _ (try (.close s) (catch Exception _ nil)) false))))

;; :host "::" because pebble resolves localhost to ::1 first and does not fall
;; back to 127.0.0.1; the dual-stack bind answers both
(def handle
  (http/run-server (fn [_] {:status 200 :body "site"})
                   {:port 0 :host "::"
                    :tls {:acme {:domains ["localhost"] :directory "https://127.0.0.1:14000/dir"
                                 :dir dir :agree-tos true :ca-file ca}}
                    :redirect-http {:port red-port}
                    :on-error (fn [e] (swap! events conj e) (http/default-on-error e))}))

(def ok?
  (try
    (let [end (+ (now) 60000)]
      (loop []
        (or (handshake-ok? (:port handle))
            (when (< (now) end) (Thread/sleep 500) (recur)))))
    (finally (http/stop-server handle))))

(if (and ok? (some #(= :acme-issued (:type %)) @events))
  (do (println "ACME-CHECK OK") (System/exit 0))
  (do (println "ACME-CHECK FAILED: no verified handshake within 60 s; events:" (mapv :type @events))
      (System/exit 1)))
