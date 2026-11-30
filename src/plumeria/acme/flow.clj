(ns plumeria.acme.flow
  "One RFC 8555 certificate order, start to finish (F.19). `issue!` runs on the
  :plumeria-acme pool only: it resolves DNS and does file I/O. It writes
  nothing to the ACME directory except the account URL (store/save-account-url!);
  the caller saves the returned pair. Needs jolt-lang/crypto, like proto."
  (:require [clojure.string :as str]
            [plumeria.acme.http :as ah]
            [plumeria.acme.proto :as proto]
            [plumeria.acme.store :as store]
            [plumeria.csr :as csr]
            [plumeria.json :as json]
            [plumeria.tls :as tls]
            [jolt.crypto.certificates :as certs]
            [jolt.crypto.x509 :as x509])
  (:import (java.io File)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(def ^:private max-badnonce-retries 3)
(def ^:private poll-ms 2000)
(def ^:private poll-budget-ms 120000)
(def ^:private poll-cap-ms 10000)
;; a Retry-After of 0 or a past date still waits this long between polls
(def ^:private min-pause-ms 1000)

(defn- fail
  "Throws the flow's failure: step, kind (:invalid :rate-limited :error), the
  CA's problem (type and detail only) and a Retry-After in ms or nil."
  [step kind problem retry-ms]
  (throw (ex-info (str "plumeria: ACME " (name step) " failed")
                  {:acme/step step :acme/kind kind
                   :acme/problem (select-keys problem ["type" "detail"])
                   :acme/retry-after-ms retry-ms})))

(defn- fail-error [step detail]
  (fail step :error {"type" "plumeria:error" "detail" detail} nil))

(defn- text [^bytes b] (String. b "UTF-8"))

(defn- decode-json
  "The JSON object in a response body, or nil when it isn't one."
  [resp]
  (try (let [m (json/decode (text (:body resp)))] (when (map? m) m))
       (catch Throwable _ nil)))

(defn- problem-of [resp]
  (or (when (str/includes? (str (get-in resp [:headers "content-type"])) "json")
        (let [m (decode-json resp)] (when (get m "type") m)))
      {"type" "plumeria:http-status" "detail" (str "HTTP " (:status resp))}))

(defn- fail-response [ctx step resp]
  (let [p (problem-of resp)
        rate? (or (= 429 (:status resp))
                  (= "urn:ietf:params:acme:error:rateLimited" (get p "type")))]
    (fail step (if rate? :rate-limited :error) p
          (proto/retry-after-ms (get-in resp [:headers "retry-after"]) ((:now-wall ctx))))))

(defn- call
  "One http call; a throw from the HTTP layer becomes an :error at `step`."
  [ctx step req]
  (try ((:http ctx) (cond-> (assoc req :ca-file (get-in ctx [:cfg :ca-file]))
                      (:http-timeout-ms ctx) (assoc :timeout-ms (:http-timeout-ms ctx))))
       (catch clojure.lang.ExceptionInfo e
         (if (= :http (:acme/step (ex-data e)))
           (fail-error step (str "HTTP client: " (name (or (:reason (ex-data e)) :error))))
           (throw e)))))

(defn- get-json! [ctx step url]
  (let [resp (call ctx step {:method :get :url url})]
    (if (= 200 (:status resp))
      (or (decode-json resp) (fail-error step "response is not a JSON object"))
      (fail-response ctx step resp))))

(defn- fresh-nonce!
  "Fetches a nonce through newNonce and answers it (also kept in st). Failures
  are reported at `step`, the step that needed the nonce."
  [ctx st step]
  (let [resp (call ctx step {:method :head :url (get-in st [:dir "newNonce"])})
        n (get-in resp [:headers "replay-nonce"])]
    (when-not (<= 200 (:status resp) 299) (fail-response ctx step resp))
    (when (str/blank? n) (fail-error step "no Replay-Nonce from newNonce"))
    (reset! (:nonce st) n)))

(defn- nonce-of
  "The Replay-Nonce a response carried, or nil when it is missing or blank."
  [resp]
  (let [n (get-in resp [:headers "replay-nonce"])]
    (when-not (str/blank? n) n)))

(defn- post!
  "A signed POST (payload nil is POST-as-GET). Answers the 2xx response;
  retries a badNonce problem with the nonce it carried, up to 3 times."
  [ctx st step url payload {:keys [accept]}]
  (let [acct (:account ctx)]
    (loop [n 0]
      (let [nonce (or @(:nonce st) (fresh-nonce! ctx st step))
            body (json/encode (proto/jws (cond-> {:key (:private acct) :nonce nonce
                                                  :url url :payload payload}
                                           @(:kid st) (assoc :kid @(:kid st))
                                           (nil? @(:kid st)) (assoc :jwk (proto/jwk (:public acct))))))
            resp (call ctx step {:method :post :url url
                                 :headers (cond-> {"content-type" "application/jose+json"}
                                            accept (assoc "accept" accept))
                                 :body (.getBytes ^String body "UTF-8")})]
        (reset! (:nonce st) (nonce-of resp))
        (cond
          (<= 200 (:status resp) 299) resp
          (and (< n max-badnonce-retries)
               (= "urn:ietf:params:acme:error:badNonce" (get (problem-of resp) "type")))
          (recur (inc n))
          :else (fail-response ctx step resp))))))

(defn- post-json! [ctx st step url payload]
  (let [resp (post! ctx st step url payload {})]
    [resp (or (decode-json resp) (fail-error step "response is not a JSON object"))]))

(defn- pause-ms [ctx resp]
  (let [ra (proto/retry-after-ms (get-in resp [:headers "retry-after"]) ((:now-wall ctx)))]
    (if ra (min poll-cap-ms (max min-pause-ms ra)) poll-ms)))

(defn- poll!
  "POST-as-GET `url` until (done? json) answers non-nil. Sleeps between tries
  and gives up when poll-budget-ms of the injected :now-wall clock is spent
  (without a request after the last sleep); each sleep and each request's
  :timeout-ms is clamped to what remains of the budget."
  [ctx st step url done?]
  (let [start ((:now-wall ctx))
        remaining #(- poll-budget-ms (- ((:now-wall ctx)) start))]
    (loop []
      (let [req-ctx (assoc ctx :http-timeout-ms
                           (long (max 1 (min (or (:http-timeout-ms ctx) 30000) (remaining)))))
            [resp j] (post-json! req-ctx st step url nil)]
        (if-some [r (done? j)]
          r
          (let [timed-out #(fail-error step (str "timed out waiting for the CA (last status: "
                                                 (get j "status" "unknown") ")"))
                left (remaining)]
            (when (<= left 0) (timed-out))
            ((:sleep ctx) (min left (pause-ms ctx resp)))
            (when (<= (remaining) 0) (timed-out))
            (recur)))))))

;; ---- account, order, authorizations ----

(defn- ensure-account!
  "Always POSTs newAccount with the jwk: the CA answers 200 with the existing
  account's Location (201 for a new one), so a saved URL the CA no longer
  knows is corrected rather than trusted."
  [ctx st]
  (let [acct (:account ctx)
        email (get-in ctx [:cfg :email])
        payload (cond-> {"termsOfServiceAgreed" true}
                  email (assoc "contact" [(str "mailto:" email)]))
        [resp _] (post-json! ctx st :account (get-in st [:dir "newAccount"]) payload)
        loc (get-in resp [:headers "location"])]
    (when-not loc (fail-error :account "no Location for the account"))
    (when (not= loc (:url acct)) (store/save-account-url! acct loc))
    (reset! (:kid st) loc)))

(def ^:private dead-authorization #{"expired" "revoked" "deactivated"})

(defn- fail-dead-authorization [status]
  (fail :authorization :invalid
        {"type" "plumeria:authorization" "detail" (str "the authorization is " status)}
        nil))

(defn- invalid-authorization [j]
  (let [err (some #(get % "error") (get j "challenges"))]
    (fail :authorization :invalid
          (or err {"type" "plumeria:invalid"
                   "detail" "the CA marked the authorization invalid"})
          nil)))

(defn- authorization-done
  "The poll predicate: :valid when the authorization is valid, a failure when
  it is dead or invalid, nil while it is pending."
  [j]
  (case (get j "status")
    "valid" :valid
    ("expired" "revoked" "deactivated") (fail-dead-authorization (get j "status"))
    "invalid" (invalid-authorization j)
    nil))

(defn- usable-challenge
  "The http-01 challenge of authorization `a` with its token; otherwise an
  :authorization :error."
  [a]
  (let [c (some #(when (= "http-01" (get % "type")) %) (get a "challenges"))
        token (get c "token")]
    (when-not (and c (string? token) (re-matches #"[A-Za-z0-9_-]+" token) (get c "url"))
      (fail-error :authorization "no usable http-01 challenge"))
    [c token]))

(defn- authorize-challenge! [ctx st added auth-url a]
  (let [thumb (proto/thumbprint (proto/jwk (:public (:account ctx))))
        [c token] (usable-challenge a)]
    (swap! (:challenges ctx) assoc token (proto/key-authorization token thumb))
    (swap! added conj token)
    (post-json! ctx st :challenge (get c "url") {})
    (poll! ctx st :authorization auth-url authorization-done)))

(defn- authorization! [ctx st added auth-url]
  (let [[_ a] (post-json! ctx st :authorization auth-url nil)]
    (when (dead-authorization (get a "status"))
      (fail-dead-authorization (get a "status")))
    (when-not (= "valid" (get a "status"))
      (authorize-challenge! ctx st added auth-url a))))

;; ---- the certificate ----

(defn- check-chain!
  "The chain's first block parses and its certificate matches `key-pem`;
  otherwise a :certificate :error. Temp files go in a fresh directory under
  java.io.tmpdir named with `(:tmp-prefix ctx)` (default \"plumeria-acme-chk\");
  the key file is written 0600."
  [ctx chain-pem key-pem]
  (let [tmp (Files/createTempDirectory (or (:tmp-prefix ctx) "plumeria-acme-chk") (make-array FileAttribute 0))
        cf (File. (.toFile tmp) "chain.pem")
        kf (File. (.toFile tmp) "key.pem")]
    (try
      (try (certs/str->certificate chain-pem)
           (catch Throwable _ (fail-error :certificate "the chain does not parse")))
      (spit cf chain-pem)
      (store/write-atomic! (.getPath (.toFile tmp)) "key.pem" key-pem {:mode "rw-------"})
      (let [p (try (tls/load-pair {:cert (.getPath cf) :key (.getPath kf)})
                   (catch Throwable _ (fail-error :certificate "the chain does not match the new key")))]
        (tls/free-ctx! (:ctx p)))
      (finally
        (.delete cf) (.delete kf) (.delete (.toFile tmp))))))

(defn- finalize-and-fetch! [ctx st order-url order]
  (let [domains (get-in ctx [:cfg :domains])
        k (proto/new-key)
        key-pem (x509/pem (:private k))
        der (csr/csr-der {:key-pem key-pem :domains domains})
        _ (post-json! ctx st :finalize (get order "finalize")
                          {"csr" (proto/b64u der)})
        cert-url (poll! ctx st :finalize order-url
                        (fn [j]
                          (case (get j "status")
                            "valid" (or (get j "certificate")
                                        (fail-error :finalize "order is valid without a certificate"))
                            "invalid" (fail :finalize :error (or (get j "error") {"detail" "order is invalid"}) nil)
                            nil)))
        resp (post! ctx st :certificate cert-url nil {:accept "application/pem-certificate-chain"})
        chain (text (:body resp))]
    (check-chain! ctx chain key-pem)
    {:key-pem key-pem :chain-pem chain}))

;; ---- entry point ----

(defn- open-session!
  "Reads the directory, fetches the first nonce and makes sure the account
  exists; answers the session map {:nonce :kid :dir}."
  [ctx]
  (let [dir (get-json! ctx :directory (get-in ctx [:cfg :directory]))]
    (doseq [k ["newNonce" "newAccount" "newOrder"]]
      (when-not (string? (get dir k)) (fail-error :directory (str "no " k " in the directory"))))
    (let [st {:nonce (atom nil) :kid (atom nil) :dir dir}]
      (fresh-nonce! ctx st :nonce)
      (ensure-account! ctx st)
      st)))

(defn- place-order!
  "Posts the order for the configured domains; answers [order-url order]."
  [ctx st]
  (let [[resp order] (post-json! ctx st :order (get-in st [:dir "newOrder"])
                                 {"identifiers" (mapv (fn [d] {"type" "dns" "value" d})
                                                      (get-in ctx [:cfg :domains]))})
        order-url (get-in resp [:headers "location"])]
    (when-not (and order-url (string? (get order "finalize")) (sequential? (get order "authorizations")))
      (fail-error :order "the order is incomplete"))
    [order-url order]))

(defn issue!
  "One order for (:domains cfg): {:cfg cfg :account acct :challenges atom
  :http request-fn :sleep (fn [ms]) :now-wall (fn [] ms)}, optional
  :http-timeout-ms (per request, default 30000) and :tmp-prefix (the name
  prefix of the chain check's temp directory). Answers {:key-pem :chain-pem}. Every token it put in
  `challenges` is removed on every path. Failures throw ex-info
  \"plumeria: ACME <step> failed\" with :acme/step, :acme/kind
  (:invalid :rate-limited :error), :acme/problem and :acme/retry-after-ms."
  [ctx0]
  (let [ctx (merge {:http ah/request
                    :sleep (fn [ms] (Thread/sleep (long ms)))
                    :now-wall (fn [] (System/currentTimeMillis))}
                   ctx0)
        added (atom [])]
    (try
      (let [st (open-session! ctx)
            [order-url order] (place-order! ctx st)]
        (doseq [a (get order "authorizations")]
          (authorization! ctx st added a))
        (finalize-and-fetch! ctx st order-url order))
      (finally
        (when (seq @added)
          (apply swap! (:challenges ctx) dissoc @added))))))
