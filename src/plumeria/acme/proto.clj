(ns plumeria.acme.proto
  "The pure parts of ACME (F.19): option validation, renewal timing, backoff,
  Retry-After, account keys, the JWK thumbprint and JWS signing (RFC 7515,
  RFC 8555 section 6). Needs jolt-lang/crypto, which an app that uses :acme
  adds; nothing outside plumeria.acme* requires this namespace."
  (:require [clojure.string :as str]
            [plumeria.csr :as csr]
            [plumeria.files :as files]
            [plumeria.json :as json]
            [jolt.crypto.keys :as keys]
            [jolt.crypto.codecs :as codecs]
            [jolt.crypto.dsa :as dsa]
            [jolt.crypto.util.ecdsa :as ecdsa])
  (:import (java.security KeyPairGenerator)))

(def STAGING "https://acme-staging-v02.api.letsencrypt.org/directory")
(def PRODUCTION "https://acme-v02.api.letsencrypt.org/directory")

;; ---- options ----

(def ^:private known-keys #{:domains :directory :dir :agree-tos :email :ca-file})

(defn- bad [msg]
  (throw (ex-info (str "plumeria: :acme " msg) {:acme/step :options})))

(defn- parse-directory [d]
  (cond
    (= d :staging) STAGING
    (= d :production) PRODUCTION
    (and (string? d) (re-find #"^https://[^/?#\s]" d)) d
    :else (bad ":directory must be :staging, :production or an https:// URL")))

;; csr/dns-name? takes "192.0.2.1" as a name made of numeric labels; a CA
;; won't issue for an IP literal over HTTP-01 DNS names, so refuse it here
(defn- ipv4-literal? [d]
  (boolean (re-matches #"\d{1,3}(?:\.\d{1,3}){3}" d)))

(defn- check-domains! [domains]
  (when-not (and (sequential? domains) (seq domains))
    (bad ":domains must be a non-empty vector of DNS names"))
  (doseq [d domains]
    (when-not (and (csr/dns-name? d) (not (ipv4-literal? d)))
      (bad (str ":domains takes plain DNS names (no wildcards or IP addresses), got " (pr-str d))))))

(defn- check-optional-strings! [{:keys [agree-tos dir email ca-file]}]
  (when-not (true? agree-tos)
    (bad ":agree-tos must be true"))
  (when-not (and (string? dir) (not (str/blank? dir)))
    (bad ":dir must be a directory path"))
  (when-not (or (nil? email) (string? email))
    (bad ":email must be a string"))
  (when-not (or (nil? ca-file) (string? ca-file))
    (bad ":ca-file must be a path")))

(defn parse-opts
  "Validates the :acme map and the server's :redirect-http. Answers
  {:domains :directory :dir :email :ca-file}; throws ex-info
  \"plumeria: :acme ...\" on anything else."
  [acme {:keys [redirect-http]}]
  (when-not (map? acme) (bad "must be a map"))
  (when-let [extra (seq (remove known-keys (keys acme)))]
    (bad (str "has unknown option(s) " (pr-str (vec extra)))))
  (let [{:keys [domains directory dir email ca-file]} acme]
    (check-domains! domains)
    (let [directory (parse-directory directory)]
      (check-optional-strings! acme)
      (when (nil? redirect-http)
        (bad "needs :redirect-http"))
      {:domains (vec domains) :directory directory :dir dir :email email :ca-file ca-file})))

;; ---- timing ----

(defn renew-at-ms
  "Wall-clock ms at which to renew: when a third of the lifetime is left."
  [not-before-ms not-after-ms]
  (- not-after-ms (quot (- not-after-ms not-before-ms) 3)))

(defn backoff-ms
  "Delay after `failures` (>= 1) failed attempts: 60 s doubling to 4 h; after an
  :invalid authorization at least 15 min."
  [failures kind]
  (let [e (min (* 60000 (bit-shift-left 1 (min 20 (dec (max 1 failures))))) 14400000)]
    (if (= kind :invalid) (max 900000 e) e)))

(defn retry-after-ms
  "Ms to wait for a Retry-After of seconds or an HTTP date, or nil."
  [header-value now-wall-ms]
  (when (string? header-value)
    (let [s (str/trim header-value)]
      (if (re-matches #"\d{1,9}" s)
        (* 1000 (parse-long s))
        (when-let [at (files/parse-http-date s)]
          (max 0 (- at now-wall-ms)))))))

;; ---- keys and JWS ----

(defn b64u
  "Unpadded base64url of a byte array, as a string."
  [bs]
  (codecs/bytes->str (codecs/bytes->b64u bs)))

(defn new-key
  "A fresh P-256 account key: {:private k :public k}."
  []
  (let [kp (.generateKeyPair (KeyPairGenerator/getInstance "EC"))]
    {:private (.getPrivate kp) :public (.getPublic kp)}))

(defn jwk
  "The public JWK {:kty :crv :x :y} of a public key."
  [public]
  (select-keys (keys/public-key->jwk public) [:kty :crv :x :y]))

(defn thumbprint
  "The RFC 7638 thumbprint of a JWK, base64url."
  [j]
  ;; the required members by key type (RFC 7638 section 3.2), as keywords: a
  ;; string-keyed map would hash nulls
  (when-not (every? #(some? (get j %))
                    (case (get j :kty) "RSA" [:kty :e :n] [:kty :crv :x :y]))
    (throw (ex-info "plumeria: thumbprint needs a JWK with keyword members (EC: :kty :crv :x :y)"
                    {:acme/step :jws})))
  (b64u (keys/jwk-thumbprint j)))

(defn key-authorization [token thumb]
  (str token "." thumb))

(defn jws
  "A flattened JWS (RFC 8555 section 6.2) as {\"protected\" \"payload\" \"signature\"}.
  Exactly one of :jwk and :kid. A nil :payload is POST-as-GET (\"\")."
  [{:keys [key jwk kid nonce url payload]}]
  (when (or (not (string? nonce)) (str/blank? nonce) (not (string? url)) (str/blank? url))
    (throw (ex-info "plumeria: JWS needs a :nonce and a :url" {:acme/step :jws})))
  (when-not (if jwk (nil? kid) (some? kid))
    (throw (ex-info "plumeria: JWS needs exactly one of :jwk and :kid" {:acme/step :jws})))
  (let [header (cond-> {"alg" "ES256" "nonce" nonce "url" url}
                 jwk (assoc "jwk" jwk)
                 kid (assoc "kid" kid))
        protected (b64u (codecs/str->bytes (json/encode header)))
        body (if (nil? payload) "" (b64u (codecs/str->bytes (json/encode payload))))
        der (dsa/sign (codecs/str->bytes (str protected "." body))
                      {:alg :ecdsa+sha256 :key key})]
    {"protected" protected
     "payload" body
     "signature" (b64u (ecdsa/transcode-to-concat der 64))}))
