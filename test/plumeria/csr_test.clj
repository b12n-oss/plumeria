(ns plumeria.csr-test
  (:require [clojure.test :refer [deftest is run-tests]]
            [clojure.string :as str]
            [plumeria.csr :as csr])
  (:import (java.io File)
           (java.nio.file Files)))

(def key-path (str (or (System/getenv "JOLT_PWD") (System/getProperty "user.dir"))
                   "/test/resources/tls/localhost-key.pem"))

(def openssl
  (some #(when (.exists (File. ^String %)) %)
        ["/opt/homebrew/opt/openssl@3/bin/openssl" "/usr/local/opt/openssl@3/bin/openssl"
         "/usr/bin/openssl" "/usr/local/bin/openssl" "/opt/homebrew/bin/openssl"]))


(deftest csr-names-every-domain
  (if-not openssl
    (println "csr-names-every-domain: skipped, no openssl CLI")
    (let [der (csr/csr-der {:key-pem (slurp key-path) :domains ["a.example" "b.example"]})
          f (File/createTempFile "plumeria-csr" ".der")]
      (try
        (Files/write (.toPath f) ^bytes der (make-array java.nio.file.OpenOption 0))
        (let [out ((requiring-resolve 'clojure.java.shell/sh)
                   openssl "req" "-inform" "DER" "-in" (str f) "-noout" "-text" "-verify")
              txt (str (:out out) (:err out))]
          (is (str/includes? txt "verify OK"))
          (is (re-find #"CN ?= ?a\.example" txt))
          (is (str/includes? txt "DNS:a.example"))
          (is (str/includes? txt "DNS:b.example"))
          (is (str/includes? txt "Version: 1 (0x0)"))
          (is (str/includes? txt "ecdsa-with-SHA256")))
        (finally (.delete f))))))

(deftest csr-key-matches
  (if-not openssl
    (println "csr-key-matches: skipped, no openssl CLI")
    (let [der (csr/csr-der {:key-pem (slurp key-path) :domains ["a.example"]})
          want (:out ((requiring-resolve 'clojure.java.shell/sh)
                      openssl "pkey" "-in" key-path "-pubout"))]
      (is (str/includes? want "BEGIN PUBLIC KEY"))
      (is (= (str/trim want) (str/trim (csr/public-key-pem der)))))))

(deftest csr-bad-key-throws
  (let [e (try (csr/csr-der {:key-pem "nope" :domains ["a"]}) nil
               (catch Throwable t t))]
    (is (some? e))
    (is (str/starts-with? (ex-message e) "plumeria: CSR"))
    (is (= :read-key (:step (ex-data e))))))

(deftest csr-rejects-non-dns-names
  (doseq [d ["a.example,IP:1.2.3.4" "*.a.example" "a..example" "-a.example" "a b" ""]]
    (let [e (try (csr/csr-der {:key-pem (slurp key-path) :domains ["ok.example" d]}) nil
                 (catch Throwable t t))]
      (is (some? e) d)
      (is (str/starts-with? (ex-message e) "plumeria: CSR") d)
      (is (= :args (:step (ex-data e))) d))))

(deftest csr-long-first-domain-has-no-cn
  (if-not openssl
    (println "csr-long-first-domain-has-no-cn: skipped, no openssl CLI")
    (let [d (str (apply str (repeat 40 "a")) "." (apply str (repeat 29 "b")))
          der (csr/csr-der {:key-pem (slurp key-path) :domains [d "b.example"]})
          f (File/createTempFile "plumeria-csr" ".der")]
      (is (= 70 (count d)))
      (try
        (Files/write (.toPath f) ^bytes der (make-array java.nio.file.OpenOption 0))
        (let [out ((requiring-resolve 'clojure.java.shell/sh)
                   openssl "req" "-inform" "DER" "-in" (str f) "-noout" "-text" "-verify")
              txt (str (:out out) (:err out))]
          (is (str/includes? txt "verify OK"))
          (is (str/includes? txt (str "DNS:" d)))
          (is (not (re-find #"CN ?=" txt))))
        (finally (.delete f))))))

(deftest csr-bad-der-throws
  (let [e (try (csr/public-key-pem (byte-array [1 2 3])) nil (catch Throwable t t))]
    (is (str/starts-with? (ex-message e) "plumeria: CSR"))))

(let [{:keys [fail error]} (run-tests 'plumeria.csr-test)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
