(ns plumeria.fake-acme
  "A small fake ACME CA for tests (F.19): a run-server over TLS on the
  localhost test pair. It checks every JWS (nonce, url, signature), keeps
  orders in an atom and issues certificates signed by the test CA.
  (start! {:validate (fn [token keyauth] bool) :script kw}) answers
  {:directory url :ca-file path :stop fn :requests atom :accounts atom}.
  :script is one of :bad-nonce-once :rate-limited :invalid-authorization
  :stall-finalize (32 s) :stall-finalize-short (5 s) :garbled-chain
  :wrong-key-chain :pending-forever :server-error :rate-limited-plain (a 429
  with an HTML body and no Retry-After) :no-nonce-once / :blank-nonce-once
  (the newAccount reply has no / an empty Replay-Nonce) :no-nonce-from-account
  (that, and every newNonce after the first answers without one),
  or {:pending-polls n :retry-after s} (:retry-after, optional, is sent as
  Retry-After on a pending authorization; the authorization shows pending for n polls after
  the challenge, then valid), or {:authz-status s} / {:authz-status-after-challenge s}
  (the authorization reads s always / once the challenge was answered).
  A nonce is consumed as soon as its JWS has a known account, even when the
  signature then fails. newAccount must carry termsOfServiceAgreed true.
  (The CSR's names are not compared with the order's: there is no CSR reader.) :script may also be an atom holding one of
  these, read on every request, so a test can swap the CA's behavior."
  (:require [clojure.string :as str]
            [plumeria.acme.proto :as proto]
            [plumeria.core :as http]
            [plumeria.csr :as csr]
            [plumeria.json :as json]
            [jolt.crypto.certificates :as certs]
            [jolt.crypto.codecs :as codecs]
            [jolt.crypto.dsa :as dsa]
            [jolt.crypto.keys :as keys]
            [jolt.crypto.util.ecdsa :as ecdsa]
            [jolt.crypto.x509 :as x509]))

(def res (str (or (System/getenv "JOLT_PWD") (System/getProperty "user.dir")) "/test/resources/tls/"))
(def ca-file (str res "ca-cert.pem"))
(def ^:private ca-cert (certs/certificate ca-file))
(def ^:private ca-key (keys/private-key (str res "ca-key.pem")))

(defn- b64u->str [s] (String. ^bytes (codecs/b64u->bytes (codecs/str->bytes s)) "UTF-8"))
(defn- b64u->bytes [s] (codecs/b64u->bytes (codecs/str->bytes s)))

(defn- reply
  ([status body] (reply status body {}))
  ([status body headers]
   {:status status :headers (merge {"Content-Type" "application/json"} headers) :body body}))

(defn- problem [status type detail & [headers]]
  (reply status (json/encode {"type" (str "urn:ietf:params:acme:error:" type) "detail" detail})
         (merge {"Content-Type" "application/problem+json"} headers)))

(defn- issue-pem [der names wrong-key?]
  (let [leaf (x509/certificate {:subject (str "CN=" (first names))
                                :public-key (if wrong-key?
                                              (:public (proto/new-key))
                                              (keys/str->public-key (csr/public-key-pem der)))
                                :signing-key ca-key :issuer ca-cert
                                :san (mapv (fn [n] [:dns n]) names) :days 90})]
    (str (x509/pem leaf) (x509/pem ca-cert))))

(defn start!
  [{:keys [validate] script0 :script}]
  (let [base (atom nil)
        nonces (atom #{})
        counter (atom 0)
        requests (atom [])
        accounts (atom {})            ; account url -> jwk
        orders (atom {})              ; id -> order map
        bad-nonce-sent (atom false)
        nonce-hits (atom 0)
        nonce-dropped (atom false)
        fresh! (fn [] (let [n (str "n" (swap! counter inc))] (swap! nonces conj n) n))
        url (fn [& parts] (apply str @base parts))
        verify (fn [uri req]
                 ;; answers {:payload map-or-nil :jwk jwk} or an error response.
                 ;; Enforces what a real CA does: jose+json, jwk only for
                 ;; newAccount, kid of a known account elsewhere, POST-as-GET
                 ;; (payload "") for reads.
                 (let [body (json/decode (slurp (:body req)))
                       prot (json/decode (b64u->str (get body "protected")))
                       nonce (get prot "nonce")
                       account? (= uri "/account")
                       read? (boolean (re-matches #"/(?:authz|order|cert)/.*" uri))
                       j (if account? (get prot "jwk") (get @accounts (get prot "kid")))]
                   (cond
                     (not= "application/jose+json" (get-in req [:headers "content-type"]))
                     (problem 415 "malformed" "content-type must be application/jose+json")
                     (not (contains? @nonces nonce))
                     (problem 400 "badNonce" "the nonce was not issued here")
                     (not= (url uri) (get prot "url"))
                     (problem 400 "malformed" "url does not match the request")
                     (and account? (or (nil? (get prot "jwk")) (contains? prot "kid")))
                     (problem 400 "malformed" "newAccount needs a jwk and no kid")
                     (and (not account?) (or (contains? prot "jwk") (nil? (get prot "kid"))))
                     (problem 400 "malformed" "this request needs a kid and no jwk")
                     (nil? j) (problem 400 "accountDoesNotExist" "unknown account")
                     (and read? (not= "" (get body "payload")))
                     (problem 400 "malformed" "reads must be POST-as-GET")
                     :else
                     (let [_ (swap! nonces disj nonce)
                           ok (try (dsa/verify (codecs/str->bytes (str (get body "protected") "." (get body "payload")))
                                               (ecdsa/transcode-to-der (b64u->bytes (get body "signature")))
                                               {:alg :ecdsa+sha256 :key (keys/jwk->public-key
                                                                         (into {} (map (fn [[k v]] [(keyword k) v]) j)))})
                                   (catch Throwable e ::threw))]
                       (cond
                         (= ok ::threw) (problem 400 "malformed" "the fake CA's own signature check threw")
                         ok {:payload (let [p (get body "payload")]
                                            (when-not (= "" p) (json/decode (b64u->str p))))
                                 :jwk j}
                         :else (problem 400 "malformed" "bad signature"))))))
        order-json (fn [id]
                     (let [o (get @orders id)
                           n (count (:names o))]
                       (json/encode
                        (cond-> {"status" (:status o)
                                 "identifiers" (mapv (fn [d] {"type" "dns" "value" d}) (:names o))
                                 "authorizations" (mapv (fn [i] (url "/authz/" id "-" i)) (range n))
                                 "finalize" (url "/finalize/" id)}
                          (= "valid" (:status o)) (assoc "certificate" (url "/cert/" id))))))
        authz-json (fn [id i st]
                     (let [o (get @orders id)]
                       (json/encode
                        {"status" st
                         "identifier" {"type" "dns" "value" (nth (:names o) i)}
                         "challenges" [(cond-> {"type" "http-01" "status" st
                                                "url" (url "/chall/" id "-" i)
                                                "token" (str "tok" id "x" i)}
                                         (= "invalid" st)
                                         (assoc "error" {"type" "urn:ietf:params:acme:error:unauthorized"
                                                         "detail" "the fake CA could not fetch the challenge"}))]})))
        route (fn [req]
                (let [script (if (or (nil? script0) (keyword? script0) (map? script0)) script0 @script0)
                      uri (:uri req) method (:request-method req)
                      rest-id (second (re-matches #"/(?:authz|chall|finalize|order|cert)/([\d-]+)" uri))]
                  (swap! requests conj {:method method :uri uri})
                  (cond
                    (= uri "/directory")
                    (reply 200 (json/encode {"newNonce" (url "/nonce") "newAccount" (url "/account")
                                             "newOrder" (url "/new-order")}))
                    (= uri "/nonce") (reply 200 "" (if (and (= script :no-nonce-from-account) (> (swap! nonce-hits inc) 1))
                                                     {}
                                                     {"Replay-Nonce" (fresh!)}))
                    (not= method :post) (reply 404 "no")
                    :else
                    (let [v (verify uri req)
                          drop? (and (= uri "/account")
                                     (or (= script :no-nonce-from-account)
                                         (and (#{:no-nonce-once :blank-nonce-once} script)
                                              (not @nonce-dropped))))
                          _ (when drop? (reset! nonce-dropped true))
                          nh (cond
                               (and drop? (= script :blank-nonce-once)) {"Replay-Nonce" ""}
                               drop? {}
                               :else {"Replay-Nonce" (fresh!)})]
                      (if (:status v)
                        (update v :headers merge nh)
                        (let [{:keys [payload jwk]} v
                              prefix (second (re-matches #"/([a-z-]+)(?:/.*)?" uri))]
                          (update
                           (case prefix
                             "account"
                             (if-not (true? (get payload "termsOfServiceAgreed"))
                               (problem 400 "malformed" "termsOfServiceAgreed must be true")
                               (let [acct (url "/acct/" (proto/thumbprint (into {} (map (fn [[k v]] [(keyword k) v]) jwk))))
                                   fresh? (not (contains? @accounts acct))]
                               (swap! accounts assoc acct jwk)
                               (reply (if fresh? 201 200) "{\"status\":\"valid\"}" {"Location" acct})))

                             "new-order"
                             (cond
                               (= script :server-error)
                               (reply 500 "<html><body>Internal Server Error</body></html>" {"Content-Type" "text/html"})
                               (= script :server-error-retry-zero)
                               (problem 500 "serverInternal" "try later" {"Retry-After" "0"})
                               (= script :rate-limited-plain)
                               (reply 429 "<html>slow down</html>" {"Content-Type" "text/html"})
                               (= script :rate-limited)
                               (problem 429 "rateLimited" "too many new orders" {"Retry-After" "3600"})
                               (and (= script :bad-nonce-once) (not @bad-nonce-sent))
                               (do (reset! bad-nonce-sent true)
                                   (problem 400 "badNonce" "try again with this nonce"))
                               :else
                               (let [id (swap! counter inc)
                                     names (mapv #(get % "value") (get payload "identifiers"))]
                                 (swap! orders assoc id {:names names :status "pending"
                                                         :authz (vec (repeat (count names) "pending"))})
                                 (reply 201 (order-json id) {"Location" (url "/order/" id)})))

                             "authz"
                             (let [[id i] (map parse-long (str/split rest-id #"-"))]
                               (let [real (get-in @orders [id :authz i])
                                     n (if (= script :pending-forever) ##Inf (when (map? script) (:pending-polls script)))
                                     seen (when (and n (= real "valid"))
                                            (get-in (swap! orders update-in [id :polls i] (fnil inc 0)) [id :polls i]))
                                     shown (cond
                                             (and (map? script) (:authz-status script)) (:authz-status script)
                                             (and (map? script) (:authz-status-after-challenge script) (not= real "pending"))
                                             (:authz-status-after-challenge script)
                                             (and seen (<= seen n)) "pending"
                                             :else real)]
                                 (reply 200 (authz-json id i shown)
                                       (when (and (= shown "pending") (map? script) (:retry-after script))
                                         {"Retry-After" (:retry-after script)}))))

                             "chall"
                             (let [[id i] (map parse-long (str/split rest-id #"-"))
                                   token (str "tok" id "x" i)
                                   thumb (proto/thumbprint (into {} (map (fn [[k v]] [(keyword k) v]) jwk)))
                                   ok (and (not= script :invalid-authorization)
                                           (validate token (proto/key-authorization token thumb)))]
                               (swap! orders assoc-in [id :authz i] (if ok "valid" "invalid"))
                               (reply 200 (json/encode {"type" "http-01" "status" "pending"
                                                        "url" (url uri) "token" token})))

                             "finalize"
                             (let [id (parse-long rest-id)]
                               (when (= script :stall-finalize) (Thread/sleep 32000))
                               (when (= script :stall-finalize-short) (Thread/sleep 5000))
                               (let [der (b64u->bytes (get payload "csr"))
                                     pem (if (= script :garbled-chain)
                                           "-----BEGIN CERTIFICATE-----\nnot a certificate\n-----END CERTIFICATE-----\n"
                                           (issue-pem der (get-in @orders [id :names]) (= script :wrong-key-chain)))]
                                 (swap! orders update id assoc :status "processing" :chain pem)
                                 (reply 200 (order-json id) {"Location" (url "/order/" id)})))

                             "order"
                             (let [id (parse-long rest-id)]
                               (when (= "processing" (get-in @orders [id :status]))
                                 (swap! orders assoc-in [id :status] "valid"))
                               (reply 200 (order-json id)))

                             "cert"
                             (reply 200 (get-in @orders [(parse-long rest-id) :chain])
                                    {"Content-Type" "application/pem-certificate-chain"})

                             (reply 404 "no"))
                           :headers merge nh)))))))
        srv (http/run-server route {:port 0 :tls {:certs [{:cert (str res "localhost-cert.pem")
                                                           :key (str res "localhost-key.pem")}]}})]
    (reset! base (str "https://localhost:" (:port srv)))
    {:directory (url "/directory") :ca-file ca-file
     :stop (fn [] (http/stop-server srv))
     :requests requests :accounts accounts}))
