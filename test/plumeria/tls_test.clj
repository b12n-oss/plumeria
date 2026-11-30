(ns plumeria.tls-test
  (:require [clojure.test :refer [deftest is testing run-tests]]
            [clojure.string :as str]
            [jolt.fibers :as fib]
            [plumeria.conn :as conn]
            [plumeria.socket :as socket]
            [plumeria.test-client :as client]
            [plumeria.privileges :as privileges]
            [plumeria.tls :as tls])
  (:import (java.io File)
           (java.nio.file Files)))

(def dir (str (or (System/getenv "JOLT_PWD") (System/getProperty "user.dir")) "/test/resources/tls/"))
(defn pair [n] {:cert (str dir n "-cert.pem") :key (str dir n "-key.pem")})

(deftest loads-openssl-not-libressl
  (let [{:keys [ssl crypto]} (tls/load-openssl!)]
    (is (string? ssl)) (is (string? crypto))
    (is (not (str/starts-with? ssl "/usr/lib/")))))

(deftest load-pair-and-free
  (let [n0 (tls/live-ctx-count) p (tls/load-pair (pair "a"))]
    (is (= (inc n0) (tls/live-ctx-count)))
    (is (tls/cert-matches? (:ctx p) "a.test"))
    (is (not (tls/cert-matches? (:ctx p) "b.test")))
    (is (= 4 (count (:stamp p))))
    (tls/free-ctx! (:ctx p))
    (is (= n0 (tls/live-ctx-count)))))

(deftest wildcard-matches-one-label
  (let [p (tls/load-pair (pair "wild"))]
    (is (tls/cert-matches? (:ctx p) "x.wild.test"))
    (is (not (tls/cert-matches? (:ctx p) "wild.test")))
    (is (not (tls/cert-matches? (:ctx p) "a.b.wild.test")))
    (tls/free-ctx! (:ctx p))))

(deftest bad-pairs-throw-naming-the-file
  (let [n0 (tls/live-ctx-count)]
    (doseq [[p step file] [[{:cert (str dir "nope.pem") :key (:key (pair "a"))} :cert "nope.pem"]
                           [{:cert (:cert (pair "a")) :key (str dir "nope.pem")} :key "nope.pem"]
                           [{:cert (:cert (pair "a")) :key (str dir "mismatch-key.pem")} :key "mismatch-key.pem"]]]
      (let [d (try (tls/load-pair p) nil (catch Exception e (ex-data e)))]
        (is (= step (:step d)))
        (is (str/ends-with? (str (:file d)) file))))
    (is (= n0 (tls/live-ctx-count)))))


;; --- Task 2: connections and SNI -------------------------------------------------

(def reg3 (delay (tls/registry (mapv (comp tls/load-pair pair) ["a" "b" "wild"]))))

(defn- bytes-of [^String s] (.getBytes s "UTF-8"))
(defn- text [b] (when (bytes? b) (String. ^bytes b "UTF-8")))

(defn- pair-up
  "A loopback TLS pair. The server side runs on a fiber: accept, tls/accept,
  handshake! with `hs-ms`, then (f conn reason); the conn is closed and
  released after. Answers [client-socket result-promise]."
  ([registry f] (pair-up registry 5000 f))
  ([registry hs-ms f]
   (let [ss  (socket/listen! "127.0.0.1" 0)
         res (promise)]
     (fib/spawn
      (fn []
        (let [s (socket/accept! ss)]
          (socket/close! ss)
          (let [c (tls/accept s registry)]
            (deliver res
                     (try (f c (tls/handshake! c hs-ms))
                          (catch Throwable e e)
                          (finally (socket/close! c) (socket/release! c))))))))
     [(client/connect "127.0.0.1" (socket/bound-port ss)) res])))

(defn- served-name
  "Handshake as a client sending `servername` (nil: none) and answer which of
  a.test / b.test / x.wild.test the server's certificate covers (nil when the
  handshake failed)."
  ([servername] (served-name @reg3 servername))
  ([reg servername]
  (let [[s res] (pair-up reg (fn [c r] (when-not r (socket/read! c 2000)) r))
        cl (tls/client s {:servername servername})
        got (first (filter #(tls/peer-matches? cl %) ["a.test" "b.test" "x.wild.test"]))]
    (socket/write! cl (bytes-of "x"))
    (deref res 5000 :hung)
    (socket/close! cl) (socket/release! cl)
    got)))

(deftest echo-over-tls
  (let [n0 (tls/open-ssl-count)
        [s res] (pair-up @reg3 (fn [c r]
                                 (when-not r
                                   (let [b (socket/read! c 2000)]
                                     (socket/write! c b)
                                     (text b)))))
        cl (tls/client s {:servername "a.test"})]
    (is (true? (socket/write! cl (bytes-of "ping"))))
    (is (= "ping" (text (socket/read! cl 2000))))
    (is (= "ping" (deref res 5000 :hung)))
    (socket/close! cl) (socket/release! cl)
    (is (= n0 (tls/open-ssl-count)))))

(deftest sni-picks-each-certificate
  (is (= "a.test" (served-name "a.test")))
  (is (= "b.test" (served-name "b.test")))
  (is (= "x.wild.test" (served-name "x.wild.test")))
  (is (= "a.test" (served-name "other.test")))
  (is (= "a.test" (served-name nil))))

(deftest sni-is-case-insensitive-and-ignores-trailing-dot
  (is (= "b.test" (served-name "B.TEST")))
  (is (= "b.test" (served-name "b.test."))))

(deftest sni-under-concurrency
  (let [n0 (tls/open-ssl-count)
        fs (doall (for [i (range 20)]
                    (future (let [want (if (even? i) "a.test" "b.test")]
                              (every? #(= want %) (repeatedly 10 #(served-name want)))))))]
    (is (every? true? (map #(deref % 60000 :hung) fs)))
    (is (= n0 (tls/open-ssl-count)))))

(deftest tls-1-1-is-refused
  (let [[s res] (pair-up @reg3 (fn [_ r] r))]
    (is (thrown? Exception (tls/client s {:servername "a.test" :max-version 0x0302})))
    (.close s)
    (is (= :protocol (deref res 5000 :hung)))))

(deftest handshake-deadline
  (let [t0 (conn/now-ms)
        [s res] (pair-up @reg3 200 (fn [_ r] [r (- (conn/now-ms) t0)]))
        [r took] (deref res 5000 [:hung 0])]
    (is (= :timeout r))
    (is (<= 200 took 1000) (str "took " took))
    (.close s)))

(deftest read-answers-eof-on-timeout-and-close
  (let [[s res] (pair-up @reg3 (fn [c r]
                                 (when-not r
                                   (let [a (socket/read! c 100)
                                         _ (socket/write! c (bytes-of "go"))
                                         b (socket/read! c 3000)]
                                     [a b]))))
        cl (tls/client s {:servername "a.test"})]
    (is (= "go" (text (socket/read! cl 3000))))
    (socket/close! cl) (socket/release! cl)
    (is (= [:eof :eof] (deref res 5000 :hung)))))

(deftest goodbye-is-a-close-notify
  (let [[s res] (pair-up @reg3 (fn [c r]
                                 (when-not r
                                   (let [g1 (socket/goodbye c) g2 (socket/goodbye c)]
                                     [(and (bytes? g1) (pos? (alength ^bytes g1))) g2]))))
        cl (tls/client s {:servername "a.test"})]
    (is (= [true nil] (deref res 5000 :hung)))
    (socket/close! cl) (socket/release! cl)))

;; --- Task 4: reload ----------------------------------------------------------------

(def ^:private no-attrs (into-array java.nio.file.attribute.FileAttribute []))

(defn- copy! [from to]
  (java.nio.file.Files/write (.toPath (java.io.File. ^String to))
                             (java.nio.file.Files/readAllBytes (.toPath (java.io.File. ^String from)))
                             (into-array java.nio.file.OpenOption [])))

(defn- temp-pair
  "A pair in a fresh temp dir, holding a copy of pair `n`."
  [n]
  (let [d (str (.toFile (java.nio.file.Files/createTempDirectory "plumeria-tls" no-attrs)))
        p {:cert (str d "/cert.pem") :key (str d "/key.pem")}]
    (copy! (:cert (pair n)) (:cert p)) (copy! (:key (pair n)) (:key p))
    p))

(defn- touch! [path plus-ms]
  (.setLastModified (java.io.File. ^String path) (+ (System/currentTimeMillis) plus-ms)))

(defn- served-by [reg]
  (let [[s res] (pair-up reg (fn [c r] (when-not r (socket/read! c 2000)) r))
        cl  (tls/client s {:servername "a.test"})
        got (first (filter #(tls/peer-matches? cl %) ["a.test" "b.test"]))]
    (socket/write! cl (bytes-of "x"))
    (deref res 5000 :hung)
    (socket/close! cl) (socket/release! cl)
    got))

(deftest reload-picks-up-a-new-pair
  (let [n0 (tls/live-ctx-count)
        tp (temp-pair "a")
        h  (tls/server {:certs [tp] :handshake-ms 100 :reload-ms 3600000} {:on-error (fn [_])})]
    (is (= "a.test" (served-by (:registry h))))
    (is (= [] (tls/check-reload! h (conn/now-ms))))
    (copy! (:cert (pair "b")) (:cert tp)) (copy! (:key (pair "b")) (:key tp))
    (touch! (:cert tp) 5000) (touch! (:key tp) 5000)
    (let [t (conn/now-ms)]
      (is (= [{:file (:cert tp) :ok? true}] (tls/check-reload! h t)))
      (is (= "b.test" (served-by (:registry h))))
      (is (= (+ n0 2) (tls/live-ctx-count)))          ; the new one and the retired one
      (tls/check-reload! h (+ t 50))
      (is (= (+ n0 2) (tls/live-ctx-count)))          ; still inside :handshake-ms
      (tls/check-reload! h (+ t 101))
      (is (= (+ n0 1) (tls/live-ctx-count))))
    ((:stop h))
    (is (= n0 (tls/live-ctx-count)))))

(deftest a-bad-rewrite-keeps-the-old-cert
  (let [events (atom [])
        tp (temp-pair "a")
        h  (tls/server {:certs [tp] :handshake-ms 100 :reload-ms 3600000}
                       {:on-error #(swap! events conj %)})]
    (copy! (str dir "mismatch-key.pem") (:key tp))
    (touch! (:key tp) 5000)
    (is (= [{:file (:cert tp) :ok? false}] (tls/check-reload! h (conn/now-ms))))
    (is (= [:tls-reload-failed] (map :type @events)))
    (is (str/ends-with? (str (:file (first @events))) "key.pem"))
    (is (= "a.test" (served-by (:registry h))))
    (copy! (:key (pair "a")) (:key tp))
    (touch! (:key tp) 10000)
    (is (= [{:file (:cert tp) :ok? true}] (tls/check-reload! h (conn/now-ms))))
    (is (= "a.test" (served-by (:registry h))))
    ((:stop h))))

(deftest stop-frees-every-context
  (let [n0 (tls/live-ctx-count)
        tp (temp-pair "a")
        h  (tls/server {:certs [tp (pair "b")] :handshake-ms 10000 :reload-ms 3600000} {:on-error (fn [_])})]
    (touch! (:cert tp) 5000)
    (tls/check-reload! h (conn/now-ms))               ; one retired, not yet free
    (is (= (+ n0 3) (tls/live-ctx-count)))
    ((:stop h))
    ((:stop h))
    (is (= n0 (tls/live-ctx-count)))))

;; --- final review fixes ---------------------------------------------------------

(deftest tls-writes-stamp-the-write-deadline
  ;; every ciphertext write a TlsConn makes (here a 4 MB response to a client
  ;; that never reads) stamps the :write-until it was accepted with, so the
  ;; server's reaper can bound it; that includes writes OpenSSL makes from
  ;; inside a read (handshake flights, tickets, KeyUpdates)
  (let [wu  (atom nil)
        ss  (socket/listen! "127.0.0.1" 0)
        res (promise)
        _   (fib/spawn
             (fn []
               (let [s (socket/accept! ss)
                     c (tls/accept s @reg3 {:write-until wu :write-ms 60000})]
                 (socket/close! ss)
                 (deliver res
                          (try (when-not (tls/handshake! c 5000)
                                 (socket/write! c (byte-array (* 4 1024 1024))))
                               (finally (socket/close! c) (socket/release! c)))))))
        cl  (tls/client (client/connect "127.0.0.1" (socket/bound-port ss)) {:servername "a.test"})]
    (Thread/sleep 500)
    (is (number? @wu) "a parked ciphertext write carries a deadline")
    (socket/close! cl) (socket/release! cl)
    (deref res 5000 :hung)
    (is (nil? @wu))))

(deftest wrap-after-stop-answers-nil
  ;; a socket the accept loop took just before stop closed the listener must
  ;; not reach SSL_new on a context stop has freed
  (let [h  (tls/server {:certs [(pair "a")]} {:on-error (fn [_])})
        ss (socket/listen! "127.0.0.1" 0)
        c  (client/connect "127.0.0.1" (socket/bound-port ss))
        s  (socket/accept! ss)]
    ((:stop h))
    (is (nil? ((:wrap h) s {})))
    (socket/close! s) (.close c) (socket/close! ss)))

;; --- the ClientHello reader (replaces the servername callback) -------------------

(defn- u8s [& xs] (byte-array (map unchecked-byte (flatten xs))))
(defn- u16 [n] [(bit-shift-right n 8) (bit-and n 0xff)])
(defn- u24 [n] [(bit-shift-right n 16) (bit-and (bit-shift-right n 8) 0xff) (bit-and n 0xff)])

(defn- hello
  "A TLS record holding a ClientHello whose extensions are `exts`
  ([type bytes] pairs)."
  [exts]
  (let [ext-bytes (vec (mapcat (fn [[t b]] (concat (u16 t) (u16 (count b)) b)) exts))
        body (vec (concat [3 3] (repeat 32 7) [0] (u16 2) [0x13 0x01] [1 0]
                          (u16 (count ext-bytes)) ext-bytes))
        hs   (vec (concat [1] (u24 (count body)) body))]
    (u8s 0x16 3 1 (u16 (count hs)) hs)))

(defn- sni-ext [^String name]
  (let [n (vec (.getBytes name "UTF-8"))]
    [0 (vec (concat (u16 (+ 3 (count n))) [0] (u16 (count n)) n))]))

(deftest client-hello-sni
  (is (= "a.test" (tls/client-hello-sni (hello [(sni-ext "a.test")]))))
  (is (= "b.test" (tls/client-hello-sni (hello [[10 [0 2 0 29]] (sni-ext "b.test")]))))
  (is (nil? (tls/client-hello-sni (hello [[10 [0 2 0 29]]]))))         ; no SNI
  (is (nil? (tls/client-hello-sni (u8s 0x47 0x45 0x54 0x20 0x2f))))    ; "GET /"
  (is (nil? (tls/client-hello-sni (byte-array 0))))
  (let [h (hello [(sni-ext "a.test")])]
    ;; every truncation answers nil, never a throw or a wrong name
    (doseq [n (range (alength ^bytes h))]
      (is (nil? (tls/client-hello-sni (java.util.Arrays/copyOf ^bytes h (int n)))) (str "cut at " n))))
  ;; a name length that runs past the extension
  (is (nil? (tls/client-hello-sni (hello [[0 [0 9 0 0 50 97 98]]])))))

(deftest client-hello-sni-rejects-malformed-records
  (let [h (hello [(sni-ext "a.test")])
        with (fn [i v] (let [c (aclone ^bytes h)] (aset c (int i) (unchecked-byte v)) c))]
    (is (= "a.test" (tls/client-hello-sni h)))
    ;; not a handshake record (application data), same bytes otherwise
    (is (nil? (tls/client-hello-sni (with 0 0x17))))
    ;; a handshake that isn't a ClientHello (ServerHello)
    (is (nil? (tls/client-hello-sni (with 5 2))))
    ;; record length far past the bytes that arrived (the high byte 0x7f makes it
    ;; about 32 KB; client-hello-sni does not check MAX-RECORD, only what arrived)
    (is (nil? (tls/client-hello-sni (with 4 (+ 1 (bit-and 0xff (aget ^bytes h 4)))))))
    (is (nil? (tls/client-hello-sni (with 3 0x7f))))
    ;; handshake length longer than its record (a split ClientHello)
    (is (nil? (tls/client-hello-sni (with 8 (+ 1 (bit-and 0xff (aget ^bytes h 8)))))))
    ;; the server_name list's first entry is not name_type 0 (host_name)
    (let [n (vec (.getBytes "a.test" "UTF-8"))
          ext [0 (vec (concat (u16 (+ 3 (count n))) [1] (u16 (count n)) n))]]
      (is (nil? (tls/client-hello-sni (hello [ext])))))
    ;; an empty host_name
    (is (nil? (tls/client-hello-sni (hello [[0 [0 3 0 0 0]]]))))
    ;; a list length that overruns its extension
    (is (nil? (tls/client-hello-sni (hello [[0 [0 99 0 0 1 97]]]))))
    ;; an extension that is cut short by the extensions block
    (is (nil? (tls/client-hello-sni (hello [[10 [0 2]] [0 []]]))))))

(deftest record-length
  (is (= (+ 5 0x01fc) (tls/record-length (u8s 0x16 3 1 1 0xfc))))
  (is (nil? (tls/record-length (u8s 0x16 3 1))))
  (is (= -1 (tls/record-length (u8s 0x47 0x45 0x54 0x20 0x2f)))))

(deftest sni-survives-a-tight-preemption-quantum
  ;; the servername callback this replaced failed 12 of 200 handshakes here
  ;; (a fiber preempted inside the callback abandons OpenSSL's C frames); with
  ;; SNI read in Clojure there is no foreign callback to be preempted in
  ;; 199 a pairs before b, so picking b walks the whole list (the reviewer's
  ;; 200-pair repro)
  (let [ticks (fib/preempt-ticks)
        stop  (atom false)
        reg   (tls/registry (conj (vec (repeatedly 199 #(tls/load-pair (pair "a")))) (tls/load-pair (pair "b"))))]
    (dotimes [_ 20] (fib/spawn (fn [] (loop [x 0] (when-not @stop (recur (inc x)))))))
    (fib/set-preempt-ticks! 3000)
    (try
      (let [got (mapcat deref (doall (for [_ (range 8)]
                                       (future (doall (repeatedly 25 #(served-name reg "b.test")))))))]
        (is (= {"b.test" 200} (frequencies got))))
      (finally (fib/set-preempt-ticks! ticks) (reset! stop true)
               (doseq [{:keys [ctx]} @reg] (tls/free-ctx! ctx))))))

;; --- one owner per connection ----------------------------------------------------
;; A handler may hand a stream's write! (or the :body) to another fiber. Over
;; plain HTTP a late or overlapping write fails or mixes bytes; over TLS it must
;; not reach freed or concurrently used OpenSSL memory.

(deftest a-released-conn-answers-without-touching-openssl
  (let [[s res] (pair-up @reg3 (fn [c r] (when-not r c)))
        cl (tls/client s {:servername "a.test"})
        c  (deref res 5000 :hung)]               ; pair-up has closed and released it
    (is (false? (socket/write! c (bytes-of "late"))))
    (is (= :eof (socket/read! c 100)))
    (is (nil? (socket/goodbye c)))
    (socket/close! cl) (socket/release! cl)))

(deftest concurrent-writers-on-one-conn-stay-memory-safe
  ;; ten fibers write to one TLS connection at once while the client reads;
  ;; the bytes may come out garbled (as over plain HTTP), but the process
  ;; survives, every write answers true or false, and the SSL is released
  (let [n0 (tls/open-ssl-count)
        [s res] (pair-up @reg3
                         (fn [c r]
                           (when-not r
                             (let [ps (doall (for [i (range 10)]
                                               (let [p (promise)]
                                                 (fib/spawn (fn []
                                                              (deliver p (vec (for [_ (range 200)]
                                                                                (socket/write! c (bytes-of (str "m" i "-"))))))))
                                                 p)))]
                               (mapcat #(deref % 20000 [:hung]) ps)))))
        cl (tls/client s {:servername "a.test"})
        reader (future (loop [] (when (bytes? (socket/read! cl 2000)) (recur))))
        got (deref res 30000 [:hung])]
    (is (every? boolean? got))
    (deref reader 10000 nil)
    (socket/close! cl) (socket/release! cl)
    (is (= n0 (tls/open-ssl-count)))))

;; shutdown-agents lets the future threads that called OpenSSL exit while
;; System/exit runs; before OPENSSL_INIT_NO_ATEXIT that crashed about 5 exits
;; in 18 (OPENSSL_cleanup racing thread-exit destructors), so this tail checks it.
;; ---- H.17: reload after the privilege drop ------------------------------

(def ^:private no-attrs (into-array java.nio.file.attribute.FileAttribute []))
(defn tmp-pair
  "A copy of pair `n` in a fresh temp dir, so permission changes never touch
  test/resources."
  [n]
  (let [d (.toFile (Files/createTempDirectory "plumeria-tls" no-attrs))
        cp (fn [src] (let [f (File. ^File d (.getName (File. ^String src)))]
                       (spit f (slurp src)) (str f)))
        {:keys [cert key]} (pair n)]
    {:cert (cp cert) :key (cp key)}))
(def root? (zero? (:euid (privileges/current-ids))))

(deftest after-drop-with-readable-files-keeps-reload
  (let [evs (atom []) h (tls/server {:certs [(tmp-pair "a")]} {:on-error (fn [e] (swap! evs conj e))})]
    (try (is (= [] (tls/after-drop! h)))
         (is (false? @(:reload-off h)))
         (is (empty? @evs))
         (finally ((:stop h))))))

(deftest unreadable-key-turns-reload-off-once
  (when-not root?                       ; root reads any file
    (let [evs (atom []) p (tmp-pair "a")
          h (tls/server {:certs [p]} {:on-error (fn [e] (swap! evs conj e))})]
      (try (.setReadable (File. ^String (:key p)) false false)
           (is (= [(:key p)] (tls/after-drop! h)))
           (is (true? @(:reload-off h)))
           (is (= [{:type :tls-reload-disabled :files [(:key p)]}] @evs))
           (finally (.setReadable (File. ^String (:key p)) true false) ((:stop h)))))))

(deftest reload-off-stops-reload-attempts
  (when-not root?
    (let [evs (atom []) p (tmp-pair "a")
          h (tls/server {:certs [p] :reload-ms 50} {:on-error (fn [e] (swap! evs conj e))})]
      (try (.setReadable (File. ^String (:key p)) false false)
           (tls/after-drop! h)
           (.setLastModified (File. ^String (:cert p)) 1000000) ; the stamp changes
           (Thread/sleep 300)
           (is (empty? (filter #(= :tls-reload-failed (:type %)) @evs)))
           (is (= [] (tls/check-reload! h (conn/now-ms))))
           (finally (.setReadable (File. ^String (:key p)) true false) ((:stop h)))))))

(def ^:private ca-file (str dir "ca-cert.pem"))

(defn- verified-attempt
  "Serve `server-pair` on a loopback pair and connect with verified-client.
  Answers the conn's echo of \"ping\" on success, else the ex-data."
  [server-pair host]
  (let [reg (tls/registry [(tls/load-pair (pair server-pair))])
        [s res] (pair-up reg (fn [c r] (when-not r
                                         (let [b (socket/read! c 2000)]
                                           (when (bytes? b) (socket/write! c b))))))
        out (try
              (let [cl (tls/verified-client s {:host host :ca-file ca-file})]
                (socket/write! cl (bytes-of "ping"))
                (let [t (text (socket/read! cl 2000))]
                  (socket/close! cl) (socket/release! cl)
                  t))
              (catch Exception e (ex-data e)))]
    (deref res 5000 :hung)
    (doseq [{:keys [ctx]} @reg] (tls/free-ctx! ctx))
    out))

(deftest verified-client-accepts-a-trusted-cert
  (is (= "ping" (verified-attempt "localhost" "localhost"))))

(deftest verified-client-rejects-an-untrusted-cert
  (let [d (verified-attempt "a" "a.test")]
    (is (= :verify (:reason d)))
    (is (pos? (:verify-result d)))))

(deftest verified-client-rejects-the-wrong-host
  (is (= :verify (:reason (verified-attempt "localhost" "example.com")))))

(deftest verified-client-frees-on-failure
  (let [c0 (tls/live-ctx-count) s0 (tls/open-ssl-count)]
    (verified-attempt "a" "a.test")
    (verified-attempt "localhost" "example.com")
    (is (= c0 (tls/live-ctx-count)))
    (is (= s0 (tls/open-ssl-count)))))

(deftest verified-client-rejects-a-bad-host-and-frees
  (let [c0 (tls/live-ctx-count) s0 (tls/open-ssl-count)
        ss (socket/listen! "127.0.0.1" 0)
        sock (client/connect "127.0.0.1" (socket/bound-port ss))]
    (doseq [h [nil "" "  " 42]]
      (let [e (try (tls/verified-client sock {:host h :ca-file ca-file}) nil
                   (catch Exception e e))]
        (is (some? e) (pr-str h))
        (is (str/starts-with? (ex-message e) "plumeria: TLS verification failed"))))
    (is (= c0 (tls/live-ctx-count)))
    (is (= s0 (tls/open-ssl-count)))
    (socket/close! sock) (socket/close! ss)))

(deftest verified-client-with-an-odd-host-throws-and-frees
  ;; OpenSSL 3 accepts a space in set1_host, so this runs the handshake against
  ;; a silent peer; the SSL_set1_host == 0 branch has no input that reaches it
  (let [c0 (tls/live-ctx-count) s0 (tls/open-ssl-count)
        ss (socket/listen! "127.0.0.1" 0)
        sock (client/connect "127.0.0.1" (socket/bound-port ss))
        e (try (tls/verified-client sock {:host "bad host" :ca-file ca-file :handshake-ms 300}) nil
               (catch Exception e e))]
    (is (some? e))
    (is (str/starts-with? (ex-message e) "plumeria: TLS verification failed"))
    (is (keyword? (:reason (ex-data e))))
    (is (= c0 (tls/live-ctx-count)))
    (is (= s0 (tls/open-ssl-count)))
    (socket/close! sock)))

(deftest verified-client-matches-an-ip-literal-against-ip-sans
  (is (= "ping" (verified-attempt "localhost" "127.0.0.1")))
  (is (= :verify (:reason (verified-attempt "localhost" "127.0.0.2")))))

(defn- sni-sent-to-silent-server
  "Connect verified-client to `host` on a server that records the ClientHello
  and closes. Answers the SNI name the hello carried (nil when none)."
  [host]
  (let [ss (socket/listen! "127.0.0.1" 0)
        res (fib/spawn (fn [] (when-let [s (socket/accept! ss)]
                                (let [b (socket/read! s 2000)]
                                  (socket/close! s)
                                  (when (bytes? b) (tls/client-hello-sni b))))))
        cl (client/connect "127.0.0.1" (socket/bound-port ss))]
    (try (tls/verified-client cl {:host host :ca-file ca-file :handshake-ms 2000}) nil
         (catch Exception _ nil))
    (let [r (fib/join res)]
      (socket/close! cl) (socket/close! ss)
      r)))

(deftest verified-client-sends-sni-only-for-a-name
  (is (= "localhost" (sni-sent-to-silent-server "localhost")))
  (is (nil? (sni-sent-to-silent-server "127.0.0.1"))))

(deftest verified-client-handshake-failures-free-everything
  (let [c0 (tls/live-ctx-count) s0 (tls/open-ssl-count)
        ss (socket/listen! "127.0.0.1" 0)
        sock (client/connect "127.0.0.1" (socket/bound-port ss))]
    (testing "a :ca-file that does not exist"
      (let [e (try (tls/verified-client sock {:host "localhost" :ca-file (str dir "no-such.pem")}) nil
                   (catch Exception e e))]
        (is (= :handshake (:reason (ex-data e))))))
    (testing "a :ca-file that is not PEM"
      (let [e (try (tls/verified-client sock {:host "localhost" :ca-file (str dir "README")}) nil
                   (catch Exception e e))]
        (is (= :handshake (:reason (ex-data e))))))
    (socket/close! sock)
    (testing "a server that closes right after accept"
      (let [res (fib/spawn (fn [] (when-let [s (socket/accept! ss)] (socket/close! s))))
            cl  (client/connect "127.0.0.1" (socket/bound-port ss))
            e   (try (tls/verified-client cl {:host "localhost" :ca-file ca-file}) nil
                     (catch Exception e e))]
        (fib/join res)
        (is (= :handshake (:reason (ex-data e))))
        (socket/close! cl)))
    (socket/close! ss)
    (is (= c0 (tls/live-ctx-count)))
    (is (= s0 (tls/open-ssl-count)))))

;; --- F.19: a registry that starts empty and takes an ACME pair ------------------

(defn- acme-handle [] (tls/server {:acme {} :handshake-ms 100 :reload-ms 3600000} {:pairs []}))

(defn- verified-against
  "Serve handle `h` on a loopback pair and connect with verified-client for
  localhost. Answers the echo of \"ping\", or the ex-data on failure."
  [h]
  (let [[s res] (pair-up (:registry h)
                         (fn [c r] (when-not r
                                     (let [b (socket/read! c 2000)]
                                       (when (bytes? b) (socket/write! c b))))))
        out (try
              (let [cl (tls/verified-client s {:host "localhost" :ca-file ca-file})]
                (socket/write! cl (bytes-of "ping"))
                (let [t (text (socket/read! cl 2000))]
                  (socket/close! cl) (socket/release! cl)
                  t))
              (catch Exception e (ex-data e)))]
    (deref res 5000 :hung)
    out))

(deftest acme-registry-starts-empty
  (let [h  (acme-handle)
        ss (socket/listen! "127.0.0.1" 0)
        _  (fib/spawn (fn []
                        (let [s (socket/accept! ss)]
                          (if-let [c ((:wrap h) s {})]
                            (do (socket/close! c) (socket/release! c))
                            (socket/close! s)))))
        raw (java.net.Socket. "127.0.0.1" (int (socket/bound-port ss)))
        _   (.setSoTimeout raw 1000)
        r   (.read (.getInputStream raw))]
    (is (= -1 r))
    (is (false? (tls/serving? h)))
    (.close raw) (socket/close! ss)
    ((:stop h))))

(deftest install-pair-starts-serving
  (let [n0 (tls/live-ctx-count)
        h  (acme-handle)]
    (is (true? (tls/install-pair! h (tls/load-pair (pair "localhost")) (conn/now-ms))))
    (is (true? (tls/serving? h)))
    (is (= "ping" (verified-against h)))
    ((:stop h))
    (is (= n0 (tls/live-ctx-count)))))

(deftest install-pair-replaces-and-retires
  (let [n0 (tls/live-ctx-count)
        h  (acme-handle)]
    (tls/install-pair! h (tls/load-pair (pair "a")) (conn/now-ms))
    (tls/install-pair! h (tls/load-pair (pair "b")) (conn/now-ms))
    (is (= 1 (count @(:registry h))))
    (is (= (:cert (pair "b")) (:cert (first @(:registry h)))))
    (is (true? (:acme? (first @(:registry h)))))
    (is (= 1 (count @(:retired h))))
    ((:stop h))
    (is (= n0 (tls/live-ctx-count)))))

(deftest install-pair-frees-retired-without-reload
  (let [n0 (tls/live-ctx-count)
        h  (acme-handle)
        t  (conn/now-ms)]
    (tls/install-pair! h (tls/load-pair (pair "a")) t)
    (tls/install-pair! h (tls/load-pair (pair "b")) t)
    (is (= 1 (count @(:retired h))))
    (is (= (+ n0 2) (tls/live-ctx-count)))
    ;; far past :handshake-ms, the next install frees the earlier retiree
    (tls/install-pair! h (tls/load-pair (pair "a")) (+ t 100000))
    (is (<= (count @(:retired h)) 1))
    (is (= (+ n0 2) (tls/live-ctx-count)))
    ((:stop h))
    (is (= n0 (tls/live-ctx-count)))))

(deftest reload-skips-the-acme-pair
  (let [tp (temp-pair "a")
        h  (acme-handle)]
    (tls/install-pair! h (tls/load-pair tp) (conn/now-ms))
    (touch! (:cert tp) 5000) (touch! (:key tp) 5000)
    (is (= [] (tls/check-reload! h (conn/now-ms))))
    ((:stop h))))

(deftest install-after-stop-frees
  (let [h  (acme-handle)
        _  ((:stop h))
        n0 (tls/live-ctx-count)
        p  (tls/load-pair (pair "a"))]
    (is (= (inc n0) (tls/live-ctx-count)))
    (is (false? (tls/install-pair! h p (conn/now-ms))))
    (is (= n0 (tls/live-ctx-count)))
    (is (false? (tls/serving? h)))))

(deftest certs-mode-unchanged
  (let [e (try (tls/server {:certs []} {}) nil (catch Exception e e))]
    (is (some? e))
    (is (= "plumeria: :tls needs :certs" (ex-message e)))))

(let [{:keys [fail error]} (run-tests 'plumeria.tls-test)]
  (shutdown-agents)
  (System/exit (if (pos? (+ fail error)) 1 0)))
