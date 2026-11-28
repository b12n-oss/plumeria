;; H.17 gate, run as root by `jolt drop-check` (sudo env PATH="$PATH" jolt drop-check):
;; start HTTPS plus the :redirect-http listener with :run-as nobody, then check
;; from inside the dropped process that it is nobody, can't get root back,
;; still serves both listeners, and (DROP_CHECK_LOCKED=1) turns reload off
;; when nobody can't read the key. The thread check in privileges/check! runs
;; on Linux only. Unprivileged, it prints a skip line and exits 0.
(require '[clojure.string :as str]
         '[jolt.ffi :as ffi]
         '[plumeria.core :as http]
         '[plumeria.https]
         '[plumeria.privileges :as privileges]
         '[plumeria.test-client :as client]
         '[plumeria.tls])
(import '(java.io File)
        '(java.nio.file Files Paths))

(ffi/defcfn c-setuid "setuid" [:uint32] :int)

;; DROP_CHECK_AS=<your user> runs it unprivileged against yourself: a dry run
;; of everything but the real drop (the script's own check)
(def as-user (or (System/getenv "DROP_CHECK_AS") "nobody"))
(def locked? (= "1" (System/getenv "DROP_CHECK_LOCKED")))
(def label (if locked? "locked key" "readable key"))

(when-not (or (zero? (:euid (privileges/current-ids)))
              (= as-user (System/getProperty "user.name")))
  (println "drop-check: skipped (needs root: sudo env PATH=\"$PATH\" jolt drop-check)")
  (System/exit 0))

(def failures (atom []))
(defn check [what ok?]
  (println (if ok? "  ok  " "  FAIL") what)
  (when-not ok? (swap! failures conj what)))

;; the PEM copies live under /tmp (root's TMPDIR is 0700, so nobody couldn't
;; reach it); the dir and cert are world-readable, the key is 0644 or 0600
(def src (str (or (System/getenv "JOLT_PWD") (System/getProperty "user.dir")) "/test/resources/tls/"))
(def d (.toFile (Files/createTempDirectory (Paths/get "/tmp" (into-array String []))
                                           "plumeria-drop"
                                           (into-array java.nio.file.attribute.FileAttribute []))))
(.setReadable d true false)
(.setExecutable d true false)
(defn copy [name readable?]
  (let [f (File. ^File d ^String name)]
    (spit f (slurp (str src name)))
    (.setReadable f false false)
    (.setReadable f true true)
    (when readable? (.setReadable f true false))
    (str f)))
(def pair {:cert (copy "a-cert.pem" true) :key (copy "a-key.pem" (not locked?))})

(def target (privileges/resolve-run-as {:user as-user}))
(def events (atom []))
(def h (http/run-server (fn [_] {:status 200 :body (pr-str (privileges/current-ids))})
                        {:port 0 :host "127.0.0.1"
                         :tls {:certs [pair]} :redirect-http {:port 0}
                         :run-as {:user as-user}
                         :on-error (fn [e] (swap! events conj e))}))

(println (str "drop-check (" label ", " (System/getProperty "os.name") "):"))
(let [ids (privileges/current-ids)]
  (check (str "ids are " as-user "'s " (select-keys ids [:uid :euid :gid :egid]))
         (nil? (privileges/check-ids target ids))))
(check "setuid(0) fails" (= -1 (c-setuid 0)))
(check "privileges/check! passes (threads too, on Linux)"
       (try (privileges/check! target) true
            (catch Throwable e (println "       " (.getMessage e)) false)))
(let [[c in] (client/tls-open (:port h) "a.test")
      _ (client/tls-send! c "GET / HTTP/1.1\r\nHost: a.test\r\nConnection: close\r\n\r\n")
      r (client/read-response in)
      ids (try (read-string (String. ^bytes (:body r) "UTF-8")) (catch Throwable _ nil))]
  (client/tls-close c)
  (check "HTTPS answers 200" (= 200 (:status r)))
  (check (str "the handler runs as " as-user) (= (:uid target) (:uid ids) (:euid ids))))
(let [[s in] (client/open (:redirect-port h))]
  (client/send! s "GET /x HTTP/1.1\r\nHost: a.test\r\nConnection: close\r\n\r\n")
  (check "the redirect listener answers 301" (= 301 (:status (client/read-response in))))
  (client/close s))
(let [disabled (filterv #(= :tls-reload-disabled (:type %)) @events)]
  (if locked?
    (check "reload turned off, naming the key" (= [{:type :tls-reload-disabled :files [(:key pair)]}] disabled))
    (check "reload stays on" (empty? disabled))))

((:stop h))
(if (seq @failures)
  (do (println "drop-check FAILED:" (str/join "; " @failures)) (System/exit 1))
  (do (println "drop-check OK") (System/exit 0)))
