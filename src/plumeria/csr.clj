(ns plumeria.csr
  "PKCS#10 certificate signing requests over OpenSSL (F.19). Everything runs
  through memory BIOs, so the calls are CPU-only (AGENTS.md invariant 1).
  Every OpenSSL object made here is freed on every path, and a failure throws
  `ex-info \"plumeria: CSR ...\"` with `{:step kw}` and no key material."
  (:require [clojure.string :as str]
            [jolt.ffi :as ffi]
            [plumeria.tls :as tls])
  (:import (java.io ByteArrayOutputStream)))

(tls/load-openssl!)

(ffi/defcfn BIO-new-mem-buf "BIO_new_mem_buf" [:pointer :int] :pointer)
(ffi/defcfn BIO-new "BIO_new" [:pointer] :pointer)
(ffi/defcfn BIO-s-mem "BIO_s_mem" [] :pointer)
(ffi/defcfn BIO-read "BIO_read" [:pointer :pointer :int] :int)
(ffi/defcfn BIO-free "BIO_free" [:pointer] :int)
(ffi/defcfn PEM-read-bio-PrivateKey "PEM_read_bio_PrivateKey" [:pointer :pointer :pointer :pointer] :pointer)
(ffi/defcfn PEM-write-bio-PUBKEY "PEM_write_bio_PUBKEY" [:pointer :pointer] :int)
(ffi/defcfn EVP-PKEY-free "EVP_PKEY_free" [:pointer] :void)
(ffi/defcfn EVP-sha256 "EVP_sha256" [] :pointer)
(ffi/defcfn X509-REQ-new "X509_REQ_new" [] :pointer)
(ffi/defcfn X509-REQ-free "X509_REQ_free" [:pointer] :void)
(ffi/defcfn X509-REQ-set-version "X509_REQ_set_version" [:pointer :int64] :int)
(ffi/defcfn X509-REQ-get-subject-name "X509_REQ_get_subject_name" [:pointer] :pointer)
(ffi/defcfn X509-NAME-add-entry-by-txt "X509_NAME_add_entry_by_txt" [:pointer :pointer :int :pointer :int :int :int] :int)
(ffi/defcfn X509V3-EXT-conf-nid "X509V3_EXT_conf_nid" [:pointer :pointer :int :pointer] :pointer)
(ffi/defcfn X509-EXTENSION-free "X509_EXTENSION_free" [:pointer] :void)
(ffi/defcfn OPENSSL-sk-new-null "OPENSSL_sk_new_null" [] :pointer)
(ffi/defcfn OPENSSL-sk-push "OPENSSL_sk_push" [:pointer :pointer] :int)
(ffi/defcfn OPENSSL-sk-free "OPENSSL_sk_free" [:pointer] :void)
(ffi/defcfn X509-REQ-add-extensions "X509_REQ_add_extensions" [:pointer :pointer] :int)
(ffi/defcfn X509-REQ-set-pubkey "X509_REQ_set_pubkey" [:pointer :pointer] :int)
(ffi/defcfn X509-REQ-get-pubkey "X509_REQ_get_pubkey" [:pointer] :pointer)
(ffi/defcfn X509-REQ-sign "X509_REQ_sign" [:pointer :pointer :pointer] :int)
(ffi/defcfn i2d-X509-REQ-bio "i2d_X509_REQ_bio" [:pointer :pointer] :int)
(ffi/defcfn d2i-X509-REQ-bio "d2i_X509_REQ_bio" [:pointer :pointer] :pointer)
(ffi/defcfn ERR-clear-error "ERR_clear_error" [] :void)

(def ^:private MBSTRING-ASC 0x1001)
(def ^:private NID-subject-alt-name 85)

(defn- fail [step]
  ;; leave no queued OpenSSL errors for the next call on this thread
  (ERR-clear-error)
  (throw (ex-info (str "plumeria: CSR " (name step) " failed") {:step step})))

(defn- check! [ok step]
  (when-not (= 1 ok) (fail step)))

(defn- with-cstr [^String s f]
  (let [p (ffi/string->ptr s)]
    (try (f p) (finally (ffi/free p)))))

(defn- with-bytes
  "Call (f ptr) with a native copy of the byte array, freed afterwards."
  [^bytes b f]
  (let [p (ffi/alloc (max 1 (alength b)))]
    (try (when (pos? (alength b)) (ffi/write-array p :uint8 b 0 0 (alength b)))
         (f p)
         (finally
           ;; the copy may hold a private key: overwrite it before freeing
           (when (pos? (alength b))
             (ffi/write-array p :uint8 (byte-array (alength b)) 0 0 (alength b)))
           (ffi/free p)))))

(defn- with-resource
  "Make a resource with (make), fail with `step` when it is null, run (f r),
  and free it with (release r) on every path."
  [make release step f]
  (let [r (make)]
    (when (ffi/null? r) (fail step))
    (try (f r) (finally (release r)))))

(defn- bio-bytes
  "Drain a memory BIO into a byte array."
  [bio]
  (let [buf (ffi/alloc 4096)
        out (ByteArrayOutputStream.)]
    (try
      (loop []
        (let [n (BIO-read bio buf 4096)]
          (when (pos? n)
            (.write out ^bytes (ffi/read-array buf n) 0 (int n))
            (recur))))
      (.toByteArray out)
      (finally (ffi/free buf)))))

(defn- read-private-key [^String pem f]
  ;; with a null password callback OpenSSL would prompt on a tty for an
  ;; encrypted key, a blocking call, so refuse one up front
  (when (str/includes? pem "ENCRYPTED") (fail :key))
  (let [b (.getBytes pem "UTF-8")]
    (with-bytes b
      (fn [p]
        (with-resource #(BIO-new-mem-buf p (alength b)) BIO-free :read-key-bio
          (fn [bio]
            (let [k (PEM-read-bio-PrivateKey bio ffi/null ffi/null ffi/null)]
              (when (ffi/null? k) (fail :read-key))
              (try (f k) (finally (EVP-PKEY-free k))))))))))

(defn- set-subject-cn!
  "X509_NAME bounds a CN at 64 bytes; a longer first domain leaves the
  subject empty and the SAN carries every name."
  [req domains]
  (when (<= (count (.getBytes ^String (first domains) "UTF-8")) 64)
    (let [name (X509-REQ-get-subject-name req)]
      (when (ffi/null? name) (fail :subject))
      (check! (with-cstr "CN"
                (fn [cn]
                  (with-cstr (first domains)
                    (fn [v] (X509-NAME-add-entry-by-txt name cn MBSTRING-ASC v -1 -1 0)))))
              :subject))))

(defn- add-san!
  "A subjectAltName extension of DNS: entries, added to `req` through a stack
  that is freed on every path."
  [req domains]
  (let [sk (OPENSSL-sk-new-null)]
    (when (ffi/null? sk) (fail :san))
    (try
      (let [ext (with-cstr (str/join "," (map #(str "DNS:" %) domains))
                  #(X509V3-EXT-conf-nid ffi/null ffi/null NID-subject-alt-name %))]
        (when (ffi/null? ext) (fail :san))
        (try
          (when (neg? (OPENSSL-sk-push sk ext)) (fail :san))
          ;; add_extensions copies, so the extension is freed here either way
          (check! (X509-REQ-add-extensions req sk) :extensions)
          (finally (X509-EXTENSION-free ext))))
      (finally (OPENSSL-sk-free sk)))))

(defn- build-req! [req pkey domains]
  (check! (X509-REQ-set-version req 0) :version)
  (set-subject-cn! req domains)
  (add-san! req domains)
  (check! (X509-REQ-set-pubkey req pkey) :pubkey)
  (when-not (pos? (X509-REQ-sign req pkey (EVP-sha256))) (fail :sign)))

(def ^:private dns-name-re
  #"[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*")

(defn dns-name? [d]
  (and (string? d) (<= (count d) 253) (some? (re-matches dns-name-re d))))

(defn csr-der
  "DER bytes of a PKCS#10 request (version 1, subject CN=<first domain> when
  that is at most 64 bytes, else an empty subject, a subjectAltName of DNS:
  entries for every domain), signed SHA-256 with the
  private key in `:key-pem`. Throws ex-info \"plumeria: CSR ...\" with
  {:step kw} on any OpenSSL failure."
  [{:keys [key-pem domains]}]
  (when-not (and (string? key-pem) (seq domains) (every? dns-name? domains))
    (throw (ex-info "plumeria: CSR needs :key-pem and plain DNS :domains (no wildcard, no list syntax)"
                    {:step :args})))
  (ERR-clear-error)
  (read-private-key key-pem
    (fn [pkey]
      (with-resource X509-REQ-new X509-REQ-free :new
        (fn [req]
          (build-req! req pkey domains)
          (with-resource #(BIO-new (BIO-s-mem)) BIO-free :bio
            (fn [bio]
              (check! (i2d-X509-REQ-bio bio req) :encode)
              (bio-bytes bio))))))))

(defn public-key-pem
  "The request's public key as a PUBLIC KEY PEM string."
  [^bytes der]
  (ERR-clear-error)
  (with-bytes der
    (fn [p]
      (with-resource #(BIO-new-mem-buf p (alength der)) BIO-free :read-bio
        (fn [in]
          (let [req (d2i-X509-REQ-bio in ffi/null)]
            (when (ffi/null? req) (fail :decode))
            (try
              (let [k (X509-REQ-get-pubkey req)]
                (when (ffi/null? k) (fail :pubkey))
                (try
                  (with-resource #(BIO-new (BIO-s-mem)) BIO-free :bio
                    (fn [out]
                      (check! (PEM-write-bio-PUBKEY out k) :pem)
                      (String. ^bytes (bio-bytes out) "UTF-8")))
                  (finally (EVP-PKEY-free k))))
              (finally (X509-REQ-free req)))))))))
