(ns plumeria.https
  "Helpers for serving HTTPS (F.7), pure: they never load OpenSSL.
  `redirect-handler` answers the plain-HTTP listener that `:redirect-http`
  starts, and `wrap-hsts` adds Strict-Transport-Security to HTTPS responses."
  (:require [clojure.string :as str]
            [plumeria.parse :as parse]))

;; A Host the redirect copies into Location: a DNS name (a trailing dot
;; allowed), an IPv4 address, or a bracketed IPv6 literal, then an optional
;; :port. Anything else (a path, userinfo, spaces, an underscore) answers 400
;; rather than a redirect to wherever the client pointed it.
(def ^:private label "[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?")
(def ^:private host-re
  (re-pattern (str "^(?:" label "(?:\\." label ")*\\.?|\\[[0-9A-Fa-f:.]+\\])(?::[0-9]*)?$")))

(defn- bad-request []
  {:status 400 :headers {"Content-Type" "text/plain; charset=utf-8"} :body "bad request"})

(def ^:private challenge-prefix "/.well-known/acme-challenge/")

(defn- challenge-answer
  "The answer to a GET or HEAD under the ACME challenge path: 200 with the key
  authorization of a pending token, else 404. nil for any other request."
  [challenges req]
  (let [uri (:uri req)]
    (when (and (string? uri) (str/starts-with? uri challenge-prefix)
               (#{:get :head} (:request-method req)))
      (if-let [auth (get @challenges (subs uri (count challenge-prefix)))]
        {:status 200 :headers {"Content-Type" "application/octet-stream"} :body auth}
        {:status 404 :headers {"Content-Type" "text/plain; charset=utf-8"} :body "not found"}))))

(defn- pending-answer [retry-after-s]
  {:status 503
   :headers {"Retry-After" (str (long (retry-after-s)))
             "Content-Type" "text/plain; charset=utf-8"}
   :body "certificate pending, try again later"})

(defn- respond-with
  "Call RESPOND with the value of (f), or RAISE with what f throws. RESPOND
  runs outside the try, so an error it throws is not sent to RAISE."
  [f respond raise]
  (let [out (try {:ok (f)} (catch Throwable e {:err e}))]
    (if (contains? out :err) (raise (:err out)) (respond (:ok out)))))

(defn redirect-handler
  "A Ring handler that answers every request with 301 to the same host, path
  and query over https on `:https-port` (no port in the URL for 443), or 400
  when the Host header is missing, blank or not a host name.

  With `:acme {:challenges atom :serving? fn :retry-after-s fn}` (F.19) it
  first answers GET/HEAD `/.well-known/acme-challenge/<token>` for any Host:
  200 with the atom's key authorization, 404 for an unknown token. While
  `(serving?)` is false every other request gets 503 with Retry-After."
  [{:keys [https-port acme]}]
  (letfn [(redirect [req]
            (let [host (some-> (get-in req [:headers "host"]) str/trim)]
              (if (or (str/blank? host) (not (re-find host-re host)))
                (bad-request)
                (let [loc (str "https://" (parse/server-name host)
                               (when-not (= 443 https-port) (str ":" https-port))
                               (:uri req)
                               (when-let [q (:query-string req)] (str "?" q)))]
                  {:status 301
                   :headers {"Location" loc "Content-Type" "text/plain; charset=utf-8"}
                   :body "moved permanently"}))))
          (answer [req]
            (if-let [{:keys [challenges serving? retry-after-s]} acme]
              (or (challenge-answer challenges req)
                  (if (serving?) (redirect req) (pending-answer retry-after-s)))
              (redirect req)))]
    ;; both Ring arities, since :async? reaches the redirect listener too
    (fn ([req] (answer req))
        ([req respond raise]
         ;; serving? and retry-after-s are caller code: a throw goes to raise
         (respond-with #(answer req) respond raise)))))

(defn- has-header? [headers ^String name]
  (some #(.equalsIgnoreCase name (str (if (keyword? %) (clojure.core/name %) %))) (keys headers)))

(defn wrap-hsts
  "Add `Strict-Transport-Security: max-age=<n>[; includeSubDomains][; preload]`
  to the responses of `:scheme :https` requests, unless the handler set one.
  Options: :max-age (seconds, default 31536000), :include-subdomains? and
  :preload? (default false). Browsers remember the header for max-age, so
  test with a small one first."
  ([handler] (wrap-hsts handler {}))
  ([handler {:keys [max-age include-subdomains? preload?] :or {max-age 31536000}}]
   (let [value (str "max-age=" max-age
                    (when include-subdomains? "; includeSubDomains")
                    (when preload? "; preload"))]
     (letfn [(add [req resp]
               (if (and (= :https (:scheme req)) (map? resp)
                        (not (has-header? (:headers resp) "strict-transport-security")))
                 (assoc-in resp [:headers "Strict-Transport-Security"] value)
                 resp))]
       (fn ([req] (add req (handler req)))
           ([req respond raise]
            (handler req
                     (fn [resp] (respond-with #(add req resp) respond raise))
                     raise)))))))
