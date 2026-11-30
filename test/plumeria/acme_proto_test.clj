(ns plumeria.acme-proto-test
  "F.19 Task 5: the pure ACME pieces (options, timing, keys, JWS)."
  (:require [clojure.test :refer [deftest is run-tests]]
            [clojure.string :as str]
            [plumeria.acme.proto :as p]
            [plumeria.json :as json]
            [jolt.crypto.keys :as keys]
            [jolt.crypto.codecs :as codecs]
            [jolt.crypto.dsa :as dsa]
            [jolt.crypto.util.ecdsa :as ecdsa]))

(def example {:domains ["example.com" "www.example.com"]
              :directory :staging
              :dir "/var/lib/plumeria/acme"
              :agree-tos true
              :email "ops@example.com"})
(def rd {:port 80})

(defn- rejects? [acme rd*]
  (try (p/parse-opts acme {:redirect-http rd*}) false
       (catch Exception e (str/starts-with? (ex-message e) "plumeria: :acme "))))

(deftest parse-opts-accepts-the-spec-example
  (let [o (p/parse-opts example {:redirect-http rd})]
    (is (= p/STAGING (:directory o)))
    (is (= ["example.com" "www.example.com"] (:domains o)))
    (is (= "/var/lib/plumeria/acme" (:dir o)))
    (is (= "ops@example.com" (:email o)))
    (is (nil? (:ca-file o))))
  (is (= p/PRODUCTION (:directory (p/parse-opts (assoc example :directory :production) {:redirect-http rd}))))
  (is (= "https://localhost:14000/dir"
         (:directory (p/parse-opts (assoc example :directory "https://localhost:14000/dir" :ca-file "/x.pem")
                                   {:redirect-http rd}))))
  (is (nil? (:email (p/parse-opts (dissoc example :email) {:redirect-http rd})))))

(deftest parse-opts-rejects
  (is (rejects? (dissoc example :domains) rd))
  (is (rejects? (assoc example :domains []) rd))
  (is (rejects? (assoc example :domains "example.com") rd))
  (is (rejects? (assoc example :domains ["bad_name.com"]) rd))
  (is (rejects? (assoc example :domains ["*.example.com"]) rd))
  (is (rejects? (assoc example :domains ["192.0.2.1"]) rd))
  (is (rejects? (assoc example :domains ["2001:db8::1"]) rd))
  (is (rejects? (assoc example :domains ["[2001:db8::1]"]) rd))
  (is (rejects? (assoc example :domains [""]) rd))
  (is (rejects? (assoc example :domains [42]) rd))
  (is (rejects? (dissoc example :directory) rd))
  (is (rejects? (assoc example :directory :other) rd))
  (is (rejects? (assoc example :directory "http://x/dir") rd))
  (is (rejects? (assoc example :directory "https://") rd))
  (is (rejects? (assoc example :directory "https:///dir") rd))
  (is (rejects? (assoc example :directory nil) rd))
  (is (rejects? (dissoc example :agree-tos) rd))
  (is (rejects? (assoc example :agree-tos "yes") rd))
  (is (rejects? (assoc example :agree-tos false) rd))
  (is (rejects? (dissoc example :dir) rd))
  (is (rejects? (assoc example :dir "  ") rd))
  (is (rejects? (assoc example :bogus 1) rd))
  (is (rejects? example nil))
  (is (rejects? nil rd))
  (try (p/parse-opts example {:redirect-http nil})
       (catch Exception e (is (= "plumeria: :acme needs :redirect-http" (ex-message e))))))

(deftest parse-opts-messages-and-order
  (let [msg (fn [a r] (try (p/parse-opts a {:redirect-http r}) nil (catch Exception e (ex-message e))))]
    (is (= "plumeria: :acme must be a map" (msg 1 rd)))
    (is (= "plumeria: :acme has unknown option(s) [:bogus]" (msg (assoc example :bogus 1) rd)))
    (is (= "plumeria: :acme :domains must be a non-empty vector of DNS names" (msg (dissoc example :domains) rd)))
    (is (= "plumeria: :acme :domains takes plain DNS names (no wildcards or IP addresses), got \"a_b\""
           (msg (assoc example :domains ["a_b"]) rd)))
    (is (= "plumeria: :acme :directory must be :staging, :production or an https:// URL"
           (msg (assoc example :directory :x) rd)))
    (is (= "plumeria: :acme :agree-tos must be true" (msg (assoc example :agree-tos 1) rd)))
    (is (= "plumeria: :acme :dir must be a directory path" (msg (assoc example :dir " ") rd)))
    (is (= "plumeria: :acme :email must be a string" (msg (assoc example :email 1) rd)))
    (is (= "plumeria: :acme :ca-file must be a path" (msg (assoc example :ca-file 1) rd)))
    (is (= "plumeria: :acme needs :redirect-http" (msg example nil)))
    ;; with several faults the first in this order is the one reported
    (is (= "plumeria: :acme :directory must be :staging, :production or an https:// URL"
           (msg (assoc example :directory :x :agree-tos 1 :dir " " :email 1 :ca-file 1) nil)))
    (is (= "plumeria: :acme :agree-tos must be true"
           (msg (assoc example :agree-tos 1 :dir " " :email 1 :ca-file 1) nil)))
    (is (= "plumeria: :acme :dir must be a directory path"
           (msg (assoc example :dir " " :email 1 :ca-file 1) nil)))
    (is (= "plumeria: :acme :email must be a string" (msg (assoc example :email 1 :ca-file 1) nil)))
    (is (= "plumeria: :acme :ca-file must be a path" (msg (assoc example :ca-file 1) nil)))))

(deftest renewal-at-a-third-left
  (let [day 86400000]
    (is (= (* 60 day) (p/renew-at-ms 0 (* 90 day))))
    (is (= (* 4 day) (p/renew-at-ms 0 (* 6 day))))))

(deftest backoff-grows-and-caps
  (is (= 60000 (p/backoff-ms 1 :error)))
  (is (= 120000 (p/backoff-ms 2 :error)))
  (is (= 14400000 (p/backoff-ms 10 :error)))
  (is (= 900000 (p/backoff-ms 1 :invalid)))
  (is (= 14400000 (p/backoff-ms 10 :invalid))))

(deftest retry-after-forms
  (is (= 120000 (p/retry-after-ms "120" 0)))
  (is (= 60000 (p/retry-after-ms "Wed, 21 Oct 2015 07:28:00 GMT"
                                 (- 1445412480000 60000))))
  (is (nil? (p/retry-after-ms "soon" 0)))
  (is (nil? (p/retry-after-ms nil 0)))
  (is (= 0 (p/retry-after-ms "Wed, 21 Oct 2015 07:28:00 GMT" 1445412480000))))

(deftest rfc7638-thumbprint
  (is (= "NzbLsXh8uDCcd-6MNwXF4W_7noWXFZAfHkxZsRGC9Xs"
         (p/thumbprint
          {:kty "RSA" :e "AQAB"
           :n "0vx7agoebGcQSuuPiLJXZptN9nndrQmbXEps2aiAFbWhM78LhWx4cbbfAAtVT86zwu1RK7aPFFxuhDR1L6tSoc_BJECPebWKRXjBZCiFV4n3oknjhMstn64tZ_2W-5JsGY4Hc5n9yBXArwl93lqt7_RN5w6Cf0h4QyQ5v-65YGjQR0_FDW2QvzqY368QQMicAtaSqzs8KJZgnYb9c7d0zgdAZHzu6qMQvRL5hajrn1n91CbOpbISD08qNLyrdkt-bFTWhAI4vMQFh6WeZu0fM4lFd2NcRwr3XPksINHaQ-G_xBniIqbw0Ls1jF44-csFCur-kEgU8awapJzKnqDKgw"}))))

(deftest key-authorization-joins
  (is (= "tok.thumb" (p/key-authorization "tok" "thumb"))))

(defn- decode-part [s]
  (json/decode (codecs/bytes->str (codecs/b64u->bytes (codecs/str->bytes s)))))

(defn- verifies? [kp j]
  (let [sig (codecs/b64u->bytes (codecs/str->bytes (get j "signature")))
        der (ecdsa/transcode-to-der sig)
        input (codecs/str->bytes (str (get j "protected") "." (get j "payload")))]
    (and (= 64 (alength sig))
         (true? (dsa/verify input der {:alg :ecdsa+sha256 :key (:public kp)})))))

(defn- hget [m k] (or (get m k) (get m (keyword k))))

(deftest jws-verifies
  (let [kp (p/new-key)
        jw (p/jwk (:public kp))
        j (p/jws {:key (:private kp) :jwk jw :kid nil :nonce "n1" :url "https://ca/new-acct"
                  :payload {"termsOfServiceAgreed" true}})
        h (decode-part (get j "protected"))
        body (decode-part (get j "payload"))]
    (is (= "ES256" (hget h "alg")))
    (is (= "n1" (hget h "nonce")))
    (is (= "https://ca/new-acct" (hget h "url")))
    ;; the decoded header's own string keys, not keywordized
    (is (= #{"crv" "kty" "x" "y"} (set (keys (get h "jwk")))))
    (is (= jw (into {} (map (fn [[k v]] [(keyword k) v])) (get h "jwk"))))
    (is (nil? (hget h "kid")))
    (is (true? (hget body "termsOfServiceAgreed")))
    (is (verifies? kp j))
    (let [j2 (p/jws {:key (:private kp) :jwk nil :kid "https://ca/acct/1" :nonce "n2"
                     :url "https://ca/order" :payload {"a" 1}})
          h2 (decode-part (get j2 "protected"))]
      (is (= "https://ca/acct/1" (hget h2 "kid")))
      (is (nil? (hget h2 "jwk")))
      (is (verifies? kp j2)))
    (let [j3 (p/jws {:key (:private kp) :jwk nil :kid "https://ca/acct/1" :nonce "n3"
                     :url "https://ca/authz/1" :payload nil})]
      (is (= "" (get j3 "payload")))
      (is (verifies? kp j3)))))

(deftest jws-needs-exactly-one-of-jwk-and-kid
  (let [kp (p/new-key)]
    (is (thrown? Exception (p/jws {:key (:private kp) :jwk nil :kid nil :nonce "n" :url "u" :payload nil})))
    (is (thrown? Exception (p/jws {:key (:private kp) :jwk (p/jwk (:public kp)) :kid "k" :nonce "n" :url "u" :payload nil})))))

(deftest jws-needs-a-nonce-and-a-url
  (let [kp (p/new-key)
        base {:key (:private kp) :jwk (p/jwk (:public kp)) :kid nil :payload nil}
        step #(try (p/jws (merge base %)) nil (catch Exception e (:acme/step (ex-data e))))]
    (is (= :jws (step {:nonce nil :url "u"})))
    (is (= :jws (step {:nonce "  " :url "u"})))
    (is (= :jws (step {:nonce "n" :url nil})))
    (is (= :jws (step {:nonce "n" :url ""})))
    (is (nil? (step {:nonce "n" :url "u"})))))

(deftest thumbprint-needs-keyword-members
  (let [j (p/jwk (:public (p/new-key)))]
    (is (string? (p/thumbprint j)))
    (is (thrown? Exception (p/thumbprint {"kty" "EC" "crv" "P-256" "x" "a" "y" "b"})))
    (is (thrown? Exception (p/thumbprint (dissoc j :y))))))

(deftest no-key-in-jws
  (let [kp (p/new-key)
        d (:d (keys/jwk (:private kp) (:public kp)))
        j (p/jws {:key (:private kp) :jwk (p/jwk (:public kp)) :kid nil :nonce "n" :url "u" :payload {"x" 1}})
        decoded (str (decode-part (get j "protected")))]
    (is (string? d))
    (is (not (str/includes? (pr-str j) d)))
    (is (not (str/includes? decoded d)))))

(deftest jwk-is-public-only
  (let [kp (p/new-key)
        j (p/jwk (:public kp))]
    (is (= #{:kty :crv :x :y} (set (keys j))))
    (is (= "EC" (:kty j)))
    (is (= "P-256" (:crv j)))))

(let [{:keys [fail error]} (run-tests 'plumeria.acme-proto-test)]
  (shutdown-agents)
  (System/exit (if (pos? (+ fail error)) 1 0)))
