(ns plumeria.tls
  "HTTPS for plumeria (F.7): OpenSSL 3 over memory BIOs. OpenSSL never touches
  a file descriptor. The ciphertext moves through plumeria.socket's read!/write!,
  so every wait parks the connection's fiber, and the OpenSSL calls themselves
  are CPU-only (AGENTS.md invariant 1).

  Loaded only when a server is given `:tls` (plumeria.core reaches it with
  requiring-resolve), so a plaintext-only program never loads libssl.

  The memory-BIO shape and the OpenSSL pinning are adapted from
  jolt-lang/http-client's `jolt.http.tls` (EPL-2.0). Unlike that list, this
  one never falls back to /usr/lib on macOS, which is LibreSSL."
  (:require [clojure.string :as str]
            [jolt.ffi :as ffi])
  (:import (java.io File)))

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

(def ^:private FILETYPE-PEM 1)
(def ^:private CTRL-SET-MIN-PROTO 123)
(def ^:private CTRL-SET-MAX-PROTO 124)
(def ^:private TLS1-2 0x0303)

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
