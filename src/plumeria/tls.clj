(ns plumeria.tls
  "HTTPS for plumeria (F.7): OpenSSL 3 over memory BIOs. OpenSSL never touches
  a file descriptor. The ciphertext moves through plumeria.socket's read!/write!,
  so every wait parks the connection's fiber, and the OpenSSL calls themselves
  are CPU-only (AGENTS.md invariant 1).

  Loaded only when a server is given `:tls` (plumeria.server reaches it with
  requiring-resolve), so a plaintext-only program never loads libssl.

  The memory-BIO shape and the OpenSSL pinning are adapted from
  jolt-lang/http-client's `jolt.http.tls` (EPL-2.0). Unlike that list, this
  one never falls back to /usr/lib on macOS, which is LibreSSL."
  (:require [clojure.string :as str]
            [jolt.ffi :as ffi]
            [jolt.fibers :as fib]
            [plumeria.conn :as conn]
            [plumeria.socket :as socket])
  (:import (java.io File ByteArrayOutputStream)))

;; --- loading the right OpenSSL ----------------------------------------------
;; Chez resolves a foreign symbol against the loaded shared objects
;; most-recent-first, when the defcfn is evaluated (http-client's note). So the
;; libraries are loaded here, libcrypto then libssl, before any defcfn below.

(defn- mac? []
  (str/includes? (str/lower-case (or (System/getProperty "os.name") "")) "mac"))

(defn- candidates []
  (let [dir (System/getenv "JOLT_OPENSSL_LIBDIR")
        ext (if (mac?) ".dylib" ".so.3")
        in  (fn [d] {:crypto (str d "/libcrypto" ext) :ssl (str d "/libssl" ext)})]
    (cond-> []
      (seq dir) (conj (in dir))
      (mac?)    (into [(in "/opt/homebrew/opt/openssl@3/lib")
                       (in "/usr/local/opt/openssl@3/lib")])
      (not (mac?)) (conj {:crypto "libcrypto.so.3" :ssl "libssl.so.3"}))))

(defn- try-load [path]
  (try (ffi/load-library path) true (catch Throwable _ false)))

(def ^:private loaded
  (delay
    (let [cs (candidates)]
      (or (some (fn [{:keys [crypto ssl] :as c}]
                  (when (and (try-load crypto) (try-load ssl)) c))
                cs)
          (throw (ex-info "plumeria: OpenSSL not found"
                          {:tried (vec (mapcat (juxt :crypto :ssl) cs))}))))))

(defn load-openssl!
  "Load libcrypto then libssl (once) and answer the paths that loaded,
  `{:crypto path :ssl path}`. Throws ex-info naming every path tried."
  []
  @loaded)

(load-openssl!)

;; OpenSSL registers OPENSSL_cleanup with atexit. At process exit it deletes
;; its per-thread keys while other threads (carriers, a future pool) may be
;; exiting and running their thread-local destructors on those same keys:
;; macOS crash reports showed pthread_key_delete faulting under
;; OPENSSL_cleanup, about 5 exits in 18 of the TLS tests. Opting out before any
;; other OpenSSL call leaves that memory to the exiting process instead.
(ffi/defcfn OPENSSL-init-crypto "OPENSSL_init_crypto" [:uint64 :pointer] :int)
(def ^:private OPENSSL-INIT-NO-ATEXIT 0x00080000)
(OPENSSL-init-crypto OPENSSL-INIT-NO-ATEXIT ffi/null)

;; --- bindings ----------------------------------------------------------------

(ffi/defcfn TLS-server-method "TLS_server_method" [] :pointer)
(ffi/defcfn TLS-client-method "TLS_client_method" [] :pointer)
(ffi/defcfn SSL-CTX-new "SSL_CTX_new" [:pointer] :pointer)
(ffi/defcfn SSL-CTX-free "SSL_CTX_free" [:pointer] :void)
(ffi/defcfn SSL-CTX-use-chain "SSL_CTX_use_certificate_chain_file" [:pointer :pointer] :int)
(ffi/defcfn SSL-CTX-use-key "SSL_CTX_use_PrivateKey_file" [:pointer :pointer :int] :int)
(ffi/defcfn SSL-CTX-check-key "SSL_CTX_check_private_key" [:pointer] :int)
(ffi/defcfn SSL-CTX-ctrl "SSL_CTX_ctrl" [:pointer :int :int64 :pointer] :int64)
(ffi/defcfn SSL-CTX-get0-cert "SSL_CTX_get0_certificate" [:pointer] :pointer)
(ffi/defcfn X509-check-host "X509_check_host" [:pointer :pointer :uint64 :uint :pointer] :int)
(ffi/defcfn X509-free "X509_free" [:pointer] :void)
(ffi/defcfn SSL-new "SSL_new" [:pointer] :pointer)
(ffi/defcfn SSL-free "SSL_free" [:pointer] :void)
(ffi/defcfn SSL-set-bio "SSL_set_bio" [:pointer :pointer :pointer] :void)
(ffi/defcfn SSL-set-accept-state "SSL_set_accept_state" [:pointer] :void)
(ffi/defcfn SSL-set-connect-state "SSL_set_connect_state" [:pointer] :void)
(ffi/defcfn SSL-do-handshake "SSL_do_handshake" [:pointer] :int)
(ffi/defcfn SSL-read "SSL_read" [:pointer :pointer :int] :int)
(ffi/defcfn SSL-write "SSL_write" [:pointer :pointer :int] :int)
(ffi/defcfn SSL-shutdown "SSL_shutdown" [:pointer] :int)
(ffi/defcfn SSL-get-error "SSL_get_error" [:pointer :int] :int)
(ffi/defcfn SSL-set-SSL-CTX "SSL_set_SSL_CTX" [:pointer :pointer] :pointer)
(ffi/defcfn SSL-ctrl "SSL_ctrl" [:pointer :int :int64 :pointer] :int64)
(ffi/defcfn SSL-get1-peer-cert "SSL_get1_peer_certificate" [:pointer] :pointer)
(ffi/defcfn BIO-new "BIO_new" [:pointer] :pointer)
(ffi/defcfn BIO-s-mem "BIO_s_mem" [] :pointer)
(ffi/defcfn BIO-read "BIO_read" [:pointer :pointer :int] :int)
(ffi/defcfn BIO-write "BIO_write" [:pointer :pointer :int] :int)
(ffi/defcfn SSL-CTX-set-verify "SSL_CTX_set_verify" [:pointer :int :pointer] :void)
(ffi/defcfn SSL-CTX-set-default-verify-paths "SSL_CTX_set_default_verify_paths" [:pointer] :int)
(ffi/defcfn SSL-CTX-load-verify-locations "SSL_CTX_load_verify_locations" [:pointer :pointer :pointer] :int)
(ffi/defcfn SSL-set1-host "SSL_set1_host" [:pointer :pointer] :int)
(ffi/defcfn SSL-get0-param "SSL_get0_param" [:pointer] :pointer)
(ffi/defcfn X509-VERIFY-PARAM-set1-ip-asc "X509_VERIFY_PARAM_set1_ip_asc" [:pointer :pointer] :int)
(ffi/defcfn SSL-get-verify-result "SSL_get_verify_result" [:pointer] :int64)
(ffi/defcfn ERR-clear-error "ERR_clear_error" [] :void)

(def ^:private FILETYPE-PEM 1)
(def ^:private VERIFY-PEER 1)
(def ^:private X509-V-OK 0)
(def ^:private CTRL-SET-MIN-PROTO 123)
(def ^:private CTRL-SET-MAX-PROTO 124)
(def ^:private TLS1-2 0x0303)
(def ^:private CTRL-SET-TLSEXT-HOSTNAME 55)
(def ^:private WANT-READ 2)
(def ^:private WANT-WRITE 3)
;; one TLS record of plaintext (16 KB), plus room for its ciphertext overhead.
;; Every copy through a native buffer is chunked to this size.
(def ^:private RECORD 16384)
(def ^:private BUF-SIZE (+ RECORD 1024))

;; --- contexts ------------------------------------------------------------------

(def ^:private ctx-count (atom 0))

(defn live-ctx-count
  "SSL_CTXs made by load-pair (and client) minus those freed."
  []
  @ctx-count)

(defn free-ctx! [ctx]
  (SSL-CTX-free ctx)
  (swap! ctx-count dec)
  nil)

(defn- with-cstr [^String s f]
  (let [p (ffi/string->ptr s)]
    (try (f p) (finally (ffi/free p)))))

(defn- stamp [{:keys [cert key]}]
  (let [c (File. ^String cert) k (File. ^String key)]
    [(.length c) (.lastModified c) (.length k) (.lastModified k)]))

(defn load-pair
  "A server SSL_CTX (TLS 1.2 minimum) holding the certificate chain and key of
  `{:cert path :key path}`, as `{:cert :key :ctx :stamp}`. The stamp is the
  size and mtime of both files, for reload. A bad pair throws ex-info with
  `{:file path :step :cert|:key|:check}`, and the context is freed."
  [{:keys [cert key] :as p}]
  (let [st  (stamp p)
        ctx (SSL-CTX-new (TLS-server-method))]
    (when (ffi/null? ctx)
      (throw (ex-info "plumeria: SSL_CTX_new failed" {:file cert :step :cert})))
    (swap! ctx-count inc)
    (try
      (SSL-CTX-ctrl ctx CTRL-SET-MIN-PROTO TLS1-2 ffi/null)
      (when-not (= 1 (with-cstr cert #(SSL-CTX-use-chain ctx %)))
        (throw (ex-info (str "plumeria: can't load certificate " cert) {:file cert :step :cert})))
      (when-not (= 1 (with-cstr key #(SSL-CTX-use-key ctx % FILETYPE-PEM)))
        (throw (ex-info (str "plumeria: can't load key " key) {:file key :step :key})))
      (when-not (= 1 (SSL-CTX-check-key ctx))
        (throw (ex-info (str "plumeria: key " key " doesn't match " cert) {:file key :step :check})))
      {:cert cert :key key :ctx ctx :stamp st}
      (catch Throwable e
        (free-ctx! ctx)
        (throw e)))))

(defn- host-matches? [x509 ^String name]
  (let [b (.getBytes name "UTF-8")
        p (ffi/alloc (max 1 (alength b)))]
    (try
      (ffi/write-array p b)
      (= 1 (X509-check-host x509 p (alength b) 0 ffi/null))
      (finally (ffi/free p)))))

(defn cert-matches?
  "Whether the certificate in `ctx` covers host `name` (X509_check_host:
  case-insensitive, a wildcard matches one label)."
  [ctx name]
  (let [x (SSL-CTX-get0-cert ctx)]
    (and (not (ffi/null? x)) (host-matches? x name))))

;; --- connections ---------------------------------------------------------------

(def ^:private ssl-count (atom 0))

(defn open-ssl-count
  "Live SSL objects (connections made by accept or client, minus released)."
  []
  @ssl-count)

(defn- send-cipher!
  "socket/write! of ciphertext, with the connection's :write-until stamped
  while it waits (when the server gave one), so the reaper's :write-ms bounds
  TLS-layer writes too: handshake flights, tickets, and the KeyUpdates OpenSSL
  writes from inside SSL_read, which a client that never reads could otherwise
  park forever."
  [{:keys [sock state]} ^bytes b]
  (let [{:keys [write-until write-ms]} @state]
    (if write-until
      (do (reset! write-until (+ (conn/now-ms) write-ms))
          (try (socket/write! sock b) (finally (reset! write-until nil))))
      (socket/write! sock b))))

(defn- feed!
  "Hand ciphertext bytes `b` to the read BIO, through `inbuf`."
  [{:keys [rbio inbuf]} ^bytes b]
  (let [n (alength b)]
    (loop [off 0]
      (when (< off n)
        (let [k (min (- n off) BUF-SIZE)]
          (ffi/write-array inbuf :uint8 b 0 off k)
          (BIO-write rbio inbuf k)
          (recur (+ off k)))))))

(defn- read-cipher!
  "The next ciphertext from the socket before `deadline` (nil: no deadline),
  or :eof."
  [{:keys [sock]} deadline buf]
  (if (nil? deadline)
    (socket/read! sock 0 buf)
    (let [left (- deadline (conn/now-ms))]
      (if (pos? left) (socket/read! sock left buf) :eof))))

(defn- drain-bytes
  "Everything pending in the write BIO as one byte array, or nil. The common
  case, one read's worth, is answered as read, with no further copy."
  [{:keys [wbio outbuf]}]
  (let [n (BIO-read wbio outbuf BUF-SIZE)]
    (when (pos? n)
      (let [first-b (ffi/read-array outbuf n)
            m       (BIO-read wbio outbuf BUF-SIZE)]
        (if-not (pos? m)
          first-b
          (let [out (ByteArrayOutputStream.)]
            (.write out ^bytes first-b 0 (int n))
            (loop [m m]
              (when (pos? m)
                (.write out ^bytes (ffi/read-array outbuf m) 0 (int m))
                (recur (BIO-read wbio outbuf BUF-SIZE))))
            (.toByteArray out)))))))

;; `inbuf` carries ciphertext into the read BIO and the plaintext SSL_read
;; answers; `outbuf` carries plaintext into SSL_write and the ciphertext
;; drained from the write BIO. They are apart because a read flushes the write
;; BIO before its plaintext is copied out. Feeding through `inbuf` on
;; WANT_READ is safe: an SSL_read that wants input left no plaintext there.
;; `state`: {:closed? :released? :goodbye-sent? :client-ctx :registry
;; :write-until :write-ms}.
(defn- send-all!
  "Send ciphertext drained under the lock (nil: nothing); true when it went."
  [c b]
  (if b (send-cipher! c b) true))

;; One lock per connection guards the SSL, its BIOs and both buffers. It is
;; held only across OpenSSL calls and buffer copies, never across a park: the
;; ciphertext is drained to a heap array under the lock and sent after. So a
;; handler that hands its stream or :body to another fiber can garble the
;; stream (as over plain HTTP) but can't run two OpenSSL calls on one SSL at
;; once, and a connection released by its owner answers :eof / false / nil
;; without touching freed memory.
;;
;; A second lock, `wlock`, keeps records in order on the wire (F.6 review):
;; every path that makes ciphertext (SSL_write, and SSL_read, which writes
;; KeyUpdates and alerts) holds it from the OpenSSL call through the send, so
;; a record encrypted first is sent first even when a websocket's senders and
;; its reader write at once. It may be held across the send's park (Jolt keeps
;; locks correct across a park); the socket read's park is outside it.
(defrecord TlsConn [sock ssl rbio wbio inbuf outbuf state lock wlock]
  socket/Transport
  (-read! [c timeout-ms buf]
    (let [deadline (when (pos? timeout-ms) (+ (conn/now-ms) timeout-ms))
          want     (int (min RECORD (alength ^bytes buf)))]
      (loop []
        (let [[n e data sent?]
              (locking wlock
                (let [[n e data out]
                      (locking lock
                        (if (:released? @state)
                          [-1 :released nil nil]
                          (do (ERR-clear-error)
                              (let [n (SSL-read ssl inbuf want)]
                                (if (pos? n)
                                  [n nil (ffi/read-array inbuf n) (drain-bytes c)]
                                  [n (SSL-get-error ssl n) nil (drain-bytes c)])))))]
                  [n e data (when-not (= e :released) (send-all! c out))]))]
          (cond
            (= e :released)         :eof
            (pos? n)                data
            (not sent?)             :eof
            (= e WANT-READ)  (let [b (read-cipher! c deadline buf)]
                               (if (and (bytes? b)
                                        (locking lock
                                          (when-not (:released? @state) (feed! c b) true)))
                                 (recur)
                                 :eof))
            (= e WANT-WRITE) (recur)
            :else :eof)))))
  (-write! [c bytes off len]
    (loop [o off left len]
      (if (<= left 0)
        true
        (let [k   (int (min left RECORD))
              ok? (locking wlock
                    (let [out (locking lock
                                (when-not (:released? @state)
                                  (ffi/write-array outbuf :uint8 bytes 0 o k)
                                  (ERR-clear-error)
                                  (when (= k (SSL-write ssl outbuf k))
                                    (or (drain-bytes c) (byte-array 0)))))]
                      (boolean (and out (send-cipher! c out)))))]
          (if ok?
            (recur (+ o k) (- left k))
            false)))))
  (-close! [_]
    (let [[old _] (swap-vals! state assoc :closed? true)]
      (when-not (:closed? old) (socket/close! sock))
      nil))
  (-release! [_]
    (locking lock
      (let [[old _] (swap-vals! state assoc :released? true)]
        (when-not (:released? old)
          (SSL-free ssl)                  ; frees both BIOs
          (ffi/free inbuf)
          (ffi/free outbuf)
          (swap! ssl-count dec)
          (when-let [cc (:client-ctx old)] (free-ctx! cc)))))
    nil)
  (-goodbye [c]
    (locking lock
      (let [[old _] (swap-vals! state assoc :goodbye-sent? true)]
        (when-not (or (:goodbye-sent? old) (:released? old))
          (ERR-clear-error)
          (SSL-shutdown ssl)
          (drain-bytes c)))))
  (-remote-addr [_] (socket/remote-addr sock))
  (-local-port [_] (socket/local-port sock)))

(defn- new-conn [sock ssl state]
  (let [rb (BIO-new (BIO-s-mem))
        wb (BIO-new (BIO-s-mem))]
    (SSL-set-bio ssl rb wb)
    (swap! ssl-count inc)
    (->TlsConn sock ssl rb wb (ffi/alloc BUF-SIZE) (ffi/alloc BUF-SIZE) (atom state) (Object.) (Object.))))

;; --- SNI ---------------------------------------------------------------------------
;; The certificate is picked before OpenSSL sees the ClientHello: the first TLS
;; record is read here, its server_name parsed in Clojure, and the SSL moved to
;; the matching context. An OpenSSL servername callback would do the same from
;; C, but jolt can preempt a fiber inside a foreign callback, which abandons
;; OpenSSL's C frames mid-handshake (reproduced in F.7's final review), so
;; OpenSSL never calls back into Clojure here.

(def ^:private MAX-RECORD (+ 5 16384 2048))

(defn record-length
  "For the first bytes of a connection: the length of the TLS handshake record
  they start (header included), nil when fewer than 5 bytes are in, or -1 when
  they don't start a handshake record (plain HTTP, SSLv2: OpenSSL refuses it)."
  [^bytes b]
  (cond
    (< (alength b) 5) nil
    (not= 0x16 (bit-and 0xff (aget b 0))) -1
    :else (+ 5 (bit-or (bit-shift-left (bit-and 0xff (aget b 3)) 8)
                       (bit-and 0xff (aget b 4))))))

(defn- u8-at [^bytes b i]
  (if (< i (alength b)) (bit-and 0xff (aget b i)) (throw (ex-info "short" {}))))

(defn- u16-at [b i]
  (bit-or (bit-shift-left (u8-at b i) 8) (u8-at b (inc i))))

(defn- hello-extensions
  "[first end] of the extension entries in the ClientHello that starts `b`,
  after checking the record and handshake lengths. Throws when `b` isn't a
  whole ClientHello or a length runs past its container."
  [^bytes b]
  (let [rec-end (+ 5 (u16-at b 3))
        _       (when (or (not= 0x16 (u8-at b 0)) (> rec-end (alength b)) (not= 1 (u8-at b 5)))
                  (throw (ex-info "no" {})))
        hs-end  (+ 9 (bit-or (bit-shift-left (u8-at b 6) 16) (u16-at b 7)))
        _       (when (> hs-end rec-end) (throw (ex-info "split" {})))
        i       (+ 9 2 32)                         ; version, random
        i       (+ i 1 (u8-at b i))                ; session id
        i       (+ i 2 (u16-at b i))               ; cipher suites
        i       (+ i 1 (u8-at b i))                ; compression methods
        ext-end (+ i 2 (u16-at b i))]
    (when (> ext-end hs-end) (throw (ex-info "ext" {})))
    [(+ i 2) ext-end]))

(defn- host-name-in
  "The host_name in the server_name extension body b[d..e), or nil: the
  server_name_list, then name_type 0, a length, the name."
  [^bytes b d e]
  (let [list-end (+ d 2 (u16-at b d))]
    (when (and (<= list-end e) (= 0 (u8-at b (+ d 2))))
      (let [nlen (u16-at b (+ d 3)) start (+ d 5)]
        (when (and (pos? nlen) (<= (+ start nlen) list-end))
          (String. b (int start) (int nlen) "UTF-8"))))))

(defn client-hello-sni
  "The host_name in the server_name extension of the ClientHello that starts
  `b` (one TLS record), or nil: no SNI, not a ClientHello, a ClientHello split
  across records, or any length that runs past its container. Never throws."
  [^bytes b]
  (try
    (let [[start ext-end] (hello-extensions b)]
      (loop [j start]
        (when (<= (+ j 4) ext-end)
          (let [t (u16-at b j) len (u16-at b (+ j 2)) d (+ j 4) e (+ d len)]
            (when (> e ext-end) (throw (ex-info "ext len" {})))
            (if (= t 0)
              (host-name-in b d e)
              (recur e))))))
    (catch Throwable _ nil)))

(defn- sni-name [^String n]
  (let [n (str/lower-case n)]
    (if (str/ends-with? n ".") (subs n 0 (dec (count n))) n)))

(defn- pick-ctx
  "The context of the first pair in `reg` whose certificate covers `name`."
  [reg name]
  (when (seq name)
    (some #(when (cert-matches? (:ctx %) name) (:ctx %)) @reg)))

(defn- hello-ctx
  "The registry context the SNI name in the first record `have` picks, nil when
  the record isn't a complete one of acceptable size (`need` is its length)."
  [reg have need]
  (when (and need (pos? need) (<= need MAX-RECORD))
    (some->> (client-hello-sni have) sni-name (pick-ctx reg))))

(defn- peek-hello!
  "Read the connection's first TLS record (before `deadline`), move the SSL to
  the context its SNI name picks, and hand the bytes to OpenSSL. Answers nil,
  or :timeout / :eof when the record didn't arrive."
  [c reg deadline buf]
  (let [out (java.io.ByteArrayOutputStream.)]
    (loop []
      (let [have (.toByteArray out)
            need (record-length have)]
        (if (or (and need (<= need (alength have)))
                (= -1 need)
                (and need (> need MAX-RECORD)))
          (let [ctx (hello-ctx reg have need)]
            (locking (:lock c)
              (when ctx (SSL-set-SSL-CTX (:ssl c) ctx))
              (feed! c have))
            nil)
          (let [b (read-cipher! c deadline buf)]
            (cond (bytes? b) (do (.write out ^bytes b 0 (alength ^bytes b)) (recur))
                  (>= (conn/now-ms) deadline) :timeout
                  :else :eof)))))))

(defn handshake!
  "Run the TLS handshake on `c` within `ms` milliseconds of the call: nil on
  success, else :timeout (the time ran out), :eof (the peer went away) or
  :protocol (anything OpenSSL refused). A server connection first reads the
  ClientHello and picks its certificate by SNI. Never throws."
  [c ms]
  (let [deadline (+ (conn/now-ms) ms)
        buf      (byte-array BUF-SIZE)
        ssl      (:ssl c)]
    (try
      (or (when-let [reg (:registry @(:state c))]
            (peek-hello! c reg deadline buf))
          (loop []
            (let [[r e out] (locking (:lock c)
                              (ERR-clear-error)
                              (let [r (SSL-do-handshake ssl)]
                                [r (when-not (= r 1) (SSL-get-error ssl r)) (drain-bytes c)]))
                  ok (send-all! c out)]
              (cond
                (= r 1)          (if ok nil :eof)
                (not ok)         :eof
                (= e WANT-READ)  (let [b (read-cipher! c deadline buf)]
                                   (cond (bytes? b) (do (locking (:lock c) (feed! c b)) (recur))
                                         (>= (conn/now-ms) deadline) :timeout
                                         :else :eof))
                (= e WANT-WRITE) (recur)
                :else            :protocol))))
      (catch Throwable _ :protocol))))

(defn registry
  "An atom of the vector of loaded `pairs` (load-pair's maps), in order: SNI
  picks the first whose certificate covers the name, and the first is the
  default."
  [pairs]
  (atom (vec pairs)))

(defn accept
  "A server-mode TlsConn over accepted socket `sock`, on the registry's first
  context (handshake! moves it to the SNI pick), or nil when the registry is
  empty (an ACME server before its first certificate) or SSL_new fails.
  `:write-until` (an atom) and `:write-ms` bound its TLS-layer writes the way
  plumeria.connection's deadline writer bounds a response."
  ([sock reg] (accept sock reg {}))
  ([sock reg {:keys [write-until write-ms]}]
   (when-let [p (first @reg)]
     (let [ssl (SSL-new (:ctx p))]
       (when-not (ffi/null? ssl)
         (SSL-set-accept-state ssl)
         (new-conn sock ssl (cond-> {:registry reg}
                              write-until (assoc :write-until write-until :write-ms write-ms))))))))

(defn client
  "A client TlsConn over connected socket `sock`, after its handshake.
  Certificates are not verified (TEST USE ONLY). `:servername` sets SNI,
  `:max-version` caps the protocol (e.g. 0x0302). Throws ex-info on failure."
  [sock {:keys [servername max-version]}]
  (let [ctx (SSL-CTX-new (TLS-client-method))]
    (when (ffi/null? ctx)
      (throw (ex-info "plumeria: SSL_CTX_new failed" {:reason :handshake})))
    (swap! ctx-count inc)
    (when max-version (SSL-CTX-ctrl ctx CTRL-SET-MAX-PROTO max-version ffi/null))
    (let [ssl (SSL-new ctx)]
      (SSL-set-connect-state ssl)
      (when servername
        (with-cstr servername #(SSL-ctrl ssl CTRL-SET-TLSEXT-HOSTNAME 0 %)))
      (let [c (new-conn sock ssl {:client-ctx ctx})]
        (if-let [r (handshake! c 5000)]
          (do (socket/close! c) (socket/release! c)
              (throw (ex-info "plumeria: TLS client handshake failed" {:reason r})))
          c)))))

(defn- ip-literal?
  "Whether `host` is an IPv4 dotted quad or an IPv6 literal."
  [host]
  (boolean (or (re-matches #"\d{1,3}(\.\d{1,3}){3}" host)
               (str/includes? host ":"))))

(defn- new-verifying-ssl
  "An SSL on `ctx` set to verify the peer against `ca-file`'s roots (the
  system store when nil), TLS 1.2 or newer. Throws on any failure; the caller
  frees `ctx`."
  [ctx ca-file]
  (SSL-CTX-ctrl ctx CTRL-SET-MIN-PROTO TLS1-2 ffi/null)
  (SSL-CTX-set-verify ctx VERIFY-PEER ffi/null)
  (when-not (if ca-file
              (= 1 (with-cstr ca-file #(SSL-CTX-load-verify-locations ctx % ffi/null)))
              (= 1 (SSL-CTX-set-default-verify-paths ctx)))
    (throw (ex-info "plumeria: TLS verification failed: cannot load trust roots"
                    {:reason :handshake :ca-file ca-file})))
  (let [ssl (SSL-new ctx)]
    (when (ffi/null? ssl)
      (throw (ex-info "plumeria: TLS verification failed: SSL_new" {:reason :handshake})))
    ssl))

(defn- bind-verified-host!
  "Put `ssl` in connect state, send `host` as SNI (names only) and make the
  certificate check cover it. Throws when the host can't be set."
  [ssl host]
  (SSL-set-connect-state ssl)
  ;; RFC 6066: SNI carries a host name, never an IP literal
  (when-not (ip-literal? host)
    (with-cstr host #(SSL-ctrl ssl CTRL-SET-TLSEXT-HOSTNAME 0 %)))
  ;; set1_host / set1_ip_asc answer 0 on failure; without the
  ;; check any certificate that chains to the roots would pass,
  ;; so fail closed. An IP literal is matched against the
  ;; certificate's IP SANs, a name against its DNS names.
  (when-not (= 1 (with-cstr host
                   (if (ip-literal? host)
                     #(X509-VERIFY-PARAM-set1-ip-asc (SSL-get0-param ssl) %)
                     #(SSL-set1-host ssl %))))
    (throw (ex-info (str "plumeria: TLS verification failed: cannot check host " (pr-str host))
                    {:reason :handshake :host host}))))

(defn verified-client
  "A client TlsConn over connected socket `sock`, after a handshake whose
  server certificate was verified against the trust roots and checked to cover
  `:host` (sent as SNI only when it is a name, not an IP literal). An IPv4/IPv6 literal `:host` is matched against
  the certificate's IP subject alternative names, any other against its DNS
  names. `:ca-file` is a PEM file of roots; nil uses the
  system store. `:handshake-ms` defaults to 10000. Throws ex-info
  \"plumeria: TLS verification failed ...\" with {:reason :handshake|:verify
  :verify-result n} (:verify when OpenSSL reported a certificate problem), and
  frees the SSL and context first."
  [sock {:keys [host ca-file handshake-ms] :or {handshake-ms 10000}}]
  (when-not (and (string? host) (not (str/blank? host)))
    (throw (ex-info "plumeria: TLS verification failed: :host must be a non-blank string"
                    {:reason :handshake :host host})))
  (let [ctx (SSL-CTX-new (TLS-client-method))]
    (when (ffi/null? ctx)
      (throw (ex-info "plumeria: TLS verification failed: SSL_CTX_new"
                      {:reason :handshake})))
    (swap! ctx-count inc)
    (let [ssl (try
                (new-verifying-ssl ctx ca-file)
                (catch Throwable t (free-ctx! ctx) (throw t)))
          c (try
              (bind-verified-host! ssl host)
              (new-conn sock ssl {:client-ctx ctx})
              (catch Throwable t (SSL-free ssl) (free-ctx! ctx) (throw t)))]
      (if-let [r (handshake! c handshake-ms)]
        (let [vr (locking (:lock c) (SSL-get-verify-result ssl))]
          (socket/close! c) (socket/release! c)
          (throw (ex-info (str "plumeria: TLS verification failed for " host
                               (if (= vr X509-V-OK) (str " (" (name r) ")") (str " (verify result " vr ")")))
                          {:reason (if (= vr X509-V-OK) :handshake :verify)
                           :verify-result vr
                           :host host})))
        c))))

(defn peer-matches?
  "Whether the peer's certificate covers host `name`."
  [c name]
  (let [x (SSL-get1-peer-cert (:ssl c))]
    (if (ffi/null? x)
      false
      (try (host-matches? x name) (finally (X509-free x))))))

;; --- the server handle -----------------------------------------------------------

(def ^:const RELOAD-MS 60000)
(def ^:const HANDSHAKE-MS 10000)

(defn- load-all
  "load-pair over `certs`, freeing the ones already loaded when one throws."
  [certs]
  (reduce (fn [acc p]
            (try (conj acc (load-pair p))
                 (catch Throwable e
                   (doseq [q acc] (free-ctx! (:ctx q)))
                   (throw e))))
          [] certs))

(defn- retire! [{:keys [retired]} ctx now]
  (swap! retired conj {:ctx ctx :at now}))

(defn- free-retired!
  "Free the retired contexts older than :handshake-ms (all of them when
  `all?`). The grace period covers an SNI pick or an accept that read the old
  context from the registry just before the swap: SSL_new and SSL_set_SSL_CTX
  take their own reference, so only that instant needs covering."
  [{:keys [retired handshake-ms]} now all?]
  (let [due?    (fn [r] (or all? (< (+ (:at r) handshake-ms) now)))
        [old _] (swap-vals! retired #(vec (remove due? %)))]
    (doseq [{:keys [ctx]} (filter due? old)]
      (free-ctx! ctx))))

(defn- report-reload-failure!
  "Send a :tls-reload-failed event for `cert` to the handle's :on-error, if it
  has one; a throw from the callback is dropped."
  [{:keys [on-error]} cert e]
  (when on-error
    (try (on-error {:type :tls-reload-failed
                    :file (or (:file (ex-data e)) cert)
                    :throwable e})
         (catch Throwable _ nil))))

(defn- reload-pair!
  "Reload pair `p` (at index `i`) if its files changed: nil when unchanged (or
  an ACME pair), else {:file cert :ok? bool}. A pair that loads replaces the
  old one in place and retires its context; a failure keeps the old pair."
  [{:keys [registry] :as h} i {:keys [cert key ctx] :as p} now]
  (when (and (not (:acme? p)) (not= (:stamp p) (stamp p)))
    (try
      (let [np (load-pair {:cert cert :key key})]
        (swap! registry assoc i np)
        (retire! h ctx now)
        {:file cert :ok? true})
      (catch Throwable e
        (report-reload-failure! h cert e)
        {:file cert :ok? false}))))

(defn check-reload!
  "Reload every pair whose files changed (size or mtime of either) since it
  was loaded, as of `now` (conn/now-ms). A pair that loads replaces the old
  one in place, and the old context is retired; one that fails keeps the old
  pair (and its stamp, so the next check tries again) and is reported as
  {:type :tls-reload-failed :file :throwable}. Then frees retired contexts
  past :handshake-ms. Answers [{:file cert :ok? bool}] for the changed pairs."
  [{:keys [registry lock] :as h} now]
  (locking lock
    (if (or @(:stopped h) (some-> (:reload-off h) deref))
      []
      (let [out (vec (keep-indexed #(reload-pair! h %1 %2 now) @registry))]
        (free-retired! h now false)
        out))))

(defn after-drop!
  "Run once the process has dropped privileges (H.17): try to open every
  cert and key file as the new user. If any can't be opened, reload is
  switched off for good (a restart then loads renewed certificates) and one
  {:type :tls-reload-disabled :files [paths]} event goes to the handle's
  :on-error. Answers the unreadable paths, [] when all can be read."
  [{:keys [registry reload-off on-error]}]
  (let [readable? (fn [path]
                    (try (.close (java.io.FileInputStream. ^String path)) true
                         (catch Throwable _ false)))
        bad (vec (distinct (for [{:keys [cert key acme?]} @registry
                                 :when (not acme?)
                                 f [cert key]
                                 :when (not (readable? f))]
                             f)))]
    (when (seq bad)
      (reset! reload-off true)
      (when on-error
        (try (on-error {:type :tls-reload-disabled :files bad})
             (catch Throwable _ nil))))
    bad))

(defn install-pair!
  "Put `pair` (a load-pair map) in the registry as the ACME pair, as of `now`
  (conn/now-ms): it replaces the existing :acme? pair in place (that context is
  retired the way reload retires one) or is appended when there is none. Runs
  under the handle's lock. Answers true, or false after freeing the pair's
  context when the handle is stopped."
  [{:keys [registry lock stopped] :as h} pair now]
  (locking lock
    (if @stopped
      (do (free-ctx! (:ctx pair)) false)
      (let [np (assoc pair :acme? true)
            i  (first (keep-indexed (fn [i p] (when (:acme? p) i)) @registry))]
        (if i
          (let [old (:ctx (nth @registry i))]
            (swap! registry assoc i np)
            (retire! h old now)
            (free-retired! h now false))
          (swap! registry conj np))
        true))))

(defn serving?
  "Whether the registry holds a pair, so a handshake can be answered."
  [{:keys [registry]}]
  (boolean (seq @registry)))

(defn- reload-loop!
  "Every `reload-ms`, until the handle is stopped, check-reload! it; a throw
  from one check is dropped."
  [h reload-ms]
  (loop []
    (Thread/sleep reload-ms)
    (when-not @(:stopped h)
      (try (check-reload! h (conn/now-ms)) (catch Throwable _ nil))
      (recur))))

(defn server
  "Load and validate every pair in `:certs` (before any port is bound) and
  answer the handle plumeria.server keeps:
  {:registry :wrap (fn [sock] conn-or-nil) :handshake (fn [conn] reason-or-nil)
   :handshake-ms n :retired :reload-off :stop (fn [])}. `on-error` takes one :on-error
  event (reload failures). A fiber checks the files every :reload-ms until
  :stop, which frees every context. Throws ex-info on an empty `:certs` or a
  bad pair. With `:acme` in the first map `:certs` is not needed: the registry
  starts as the second map's `:pairs` (0 or 1 loaded pairs, marked :acme?) and
  install-pair! fills it later."
  [{:keys [certs acme reload-ms handshake-ms]
    :or {reload-ms RELOAD-MS handshake-ms HANDSHAKE-MS}}
   {:keys [on-error pairs]}]
  (when (and (not acme) (empty? certs)) (throw (ex-info "plumeria: :tls needs :certs" {})))
  (let [reg (registry (if acme
                        (mapv #(assoc % :acme? true) pairs)
                        (load-all certs)))
        h   {:registry     reg
             :retired      (atom [])
             :stopped      (atom false)
             :reload-off   (atom false)
             :lock         (Object.)
             :reload-ms    reload-ms
             :handshake-ms handshake-ms
             :on-error     on-error
             :handshake    (fn [c] (handshake! c handshake-ms))}
        ;; under the lock and refused once stopped, so a socket the accept
        ;; loop took just before stop never reaches SSL_new on a freed context
        h   (assoc h :wrap (fn [sock opts]
                             (locking (:lock h)
                               (when-not @(:stopped h) (accept sock reg opts)))))
        h   (assoc h :stop (fn []
                             (locking (:lock h)
                               (when (compare-and-set! (:stopped h) false true)
                                 (doseq [{:keys [ctx]} @reg] (free-ctx! ctx))
                                 (free-retired! h 0 true)))
                             nil))]
    ;; reading PEM files is a short local read, like the stat calls that stay
    ;; on connection fibers (AGENTS.md invariant 1)
    (fib/spawn #(reload-loop! h reload-ms))
    h))
