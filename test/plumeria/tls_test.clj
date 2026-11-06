(ns plumeria.tls-test
  (:require [clojure.test :refer [deftest is testing run-tests]]
            [clojure.string :as str]
            [plumeria.tls :as tls]))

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

(let [{:keys [fail error]} (run-tests 'plumeria.tls-test)]
  (when (pos? (+ fail error)) (System/exit 1)))
