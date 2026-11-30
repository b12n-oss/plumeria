(ns plumeria.acme-store-test
  "F.19 Task 6: the ACME directory on disk."
  (:require [clojure.test :refer [deftest is run-tests]]
            [clojure.string :as str]
            [plumeria.acme.proto :as proto]
            [plumeria.acme.store :as store]
            [plumeria.privileges :as priv]
            [plumeria.tls :as tls]
            [jolt.crypto.keys :as keys]
            [jolt.crypto.certificates :as certs]
            [jolt.crypto.x509 :as x509])
  (:import (java.io File)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute PosixFilePermissions)
           (java.util Date)))

(def res (str (or (System/getenv "JOLT_PWD") (System/getProperty "user.dir")) "/test/resources/tls/"))
(def ca-cert (certs/certificate (str res "ca-cert.pem")))
(def ca-key (keys/private-key (str res "ca-key.pem")))
(def DAY 86400000)

(defn- tmp-dir []
  (str (Files/createTempDirectory "plumeria-acme" (make-array FileAttribute 0))))

(defn- perms [p] (PosixFilePermissions/toString (Files/getPosixFilePermissions (.toPath (File. ^String p)) (make-array java.nio.file.LinkOption 0))))

(defn- names [dir] (set (.list (File. ^String dir))))

(defn- cert-pem
  "A CA-signed certificate for `sans` valid from now+nb to now+na (days), and
  the PEM of its key, as {:chain-pem :key-pem}."
  [sans nb na]
  (let [k (proto/new-key) now (System/currentTimeMillis)
        c (x509/certificate {:subject (str "CN=" (first sans)) :public-key (:public k)
                             :signing-key ca-key :issuer ca-cert
                             :san (mapv (fn [s] [:dns s]) sans)
                             :not-before (Date. (long (+ now (* nb DAY))))
                             :not-after (Date. (long (+ now (* na DAY))))})]
    {:chain-pem (x509/pem c) :key-pem (x509/pem (:private k))}))

(defn- cfg [domains directory] {:domains domains :directory directory})

(defn- judge
  "Saves `pair` (nil for nothing) in a fresh dir, answers stored-pair's result
  after freeing a served context."
  [pair directory domains]
  (let [dir (tmp-dir)]
    (when pair (store/save-cert! dir (assoc pair :directory directory)))
    (let [r (store/stored-pair dir (cfg domains proto/STAGING) (System/currentTimeMillis))]
      (when-let [p (:pair r)] (tls/free-ctx! (:ctx p)))
      r)))

(deftest key-files-are-private
  (let [dir (str (tmp-dir) "/sub")]
    (store/ensure-dir! dir nil)
    (store/account dir proto/STAGING)
    (is (= "rwx------" (perms dir)))
    (is (= "rw-------" (perms (str dir "/account.key"))))
    (is (= "rw-r--r--" (perms (str dir "/account.pub"))))))

(deftest account-reused-per-directory
  (let [dir (tmp-dir)
        a (store/account dir proto/STAGING)
        b (store/account dir proto/STAGING)
        c (store/account dir proto/PRODUCTION)
        before (slurp (str dir "/account.key"))]
    (is (= (proto/jwk (:public a)) (proto/jwk (:public b))))
    (is (not= (proto/jwk (:public a)) (proto/jwk (:public c))))
    (is (= before (slurp (str dir "/account.key"))))
    (is (some #(re-matches #"account-[0-9a-f]{8}\.key" %) (names dir)))
    (is (= (proto/jwk (:public c)) (proto/jwk (:public (store/account dir proto/PRODUCTION)))))
    (is (= (proto/jwk (:public a)) (proto/jwk (:public (store/account dir proto/STAGING)))))))

(deftest account-url-is-saved
  (let [dir (tmp-dir) a (store/account dir proto/STAGING)]
    (is (nil? (:url a)))
    (store/save-account-url! a "https://ca.example/acct/1")
    (is (= "https://ca.example/acct/1" (:url (store/account dir proto/STAGING))))
    (let [c (store/account dir proto/PRODUCTION)]
      (store/save-account-url! c "https://ca.example/acct/2")
      (is (= "https://ca.example/acct/2" (:url (store/account dir proto/PRODUCTION))))
      (is (= "https://ca.example/acct/1" (:url (store/account dir proto/STAGING)))))))

(deftest corrupt-account-edn-throws
  (let [dir (tmp-dir)]
    (store/account dir proto/STAGING)
    (spit (str dir "/account.edn") "{:directory ")
    (is (thrown-with-msg? Exception #"plumeria: :acme can't read .*account\.edn"
          (store/account dir proto/STAGING)))
    (is (= #{"account.key" "account.pub" "account.edn"} (names dir)))))

(deftest write-atomic-leaves-no-temp-files
  (let [dir (tmp-dir)]
    (dotimes [i 3] (store/write-atomic! dir "a.txt" (str "v" i) {:mode "rw-------"}))
    (store/write-atomic! dir "b.txt" "x" {:mode "rw-r--r--"})
    (is (= #{"a.txt" "b.txt"} (names dir)))
    (is (= "v2" (slurp (str dir "/a.txt"))))
    (is (= "rw-------" (perms (str dir "/a.txt"))))))

(deftest stored-pair-reasons
  (let [start (tls/live-ctx-count)
        good (cert-pem ["a.example"] -1 30)
        other (cert-pem ["a.example"] -1 30)]
    (is (= :missing (:problem (judge nil proto/STAGING ["a.example"]))))
    (is (= :bad-pair (:problem (judge (assoc good :key-pem (:key-pem other)) proto/STAGING ["a.example"]))))
    (is (= :expired (:problem (judge (cert-pem ["a.example"] -10 -2) proto/STAGING ["a.example"]))))
    (let [r (judge good proto/STAGING ["a.example" "www.a.example"])]
      (is (some? (:pair r)))
      (is (= :names (:reissue r))))
    (let [r (judge good proto/PRODUCTION ["a.example"])]
      (is (some? (:pair r)))
      (is (= :directory (:reissue r))))
    (let [dir (tmp-dir)]
      (store/save-cert! dir (assoc good :directory proto/STAGING))
      (.delete (File. ^String (str dir "/cert.edn")))
      (let [r (store/stored-pair dir (cfg ["a.example"] proto/STAGING) (System/currentTimeMillis))]
        (is (= :unknown-directory (:reissue r)))
        (tls/free-ctx! (:ctx (:pair r)))))
    (let [dir (tmp-dir)]
      (store/save-cert! dir (assoc good :directory proto/STAGING))
      (let [r (store/stored-pair dir (cfg ["a.example"] proto/STAGING) (System/currentTimeMillis))]
        (is (true? (:acme? (:pair r))))
        (is (nil? (:reissue r)))
        (is (nil? (:problem r)))
        (is (= (.getTime (certs/not-after (certs/str->certificate (:chain-pem good)))) (:not-after r)))
        (is (< (:not-before r) (:not-after r)))
        (tls/free-ctx! (:ctx (:pair r)))))
    (is (= start (tls/live-ctx-count)))))

(deftest save-cert-writes-private-key
  (let [dir (tmp-dir)]
    (store/save-cert! dir (assoc (cert-pem ["a.example"] -1 30) :directory proto/STAGING))
    (is (= "rw-------" (perms (str dir "/cert.key"))))
    (is (= #{"cert.key" "fullchain.pem" "cert.edn"} (names dir)))))

(deftest state-round-trip
  (let [dir (tmp-dir) m {:next-attempt-ms 12345 :failures 2}]
    (store/save-state! dir m)
    (is (= m (store/load-state dir)))))

(deftest state-missing-is-zero
  (let [dir (tmp-dir)]
    (is (= {:next-attempt-ms 0 :failures 0} (store/load-state dir)))
    (spit (str dir "/state.edn") "{:next-attempt-ms ")
    (is (= {:next-attempt-ms 0 :failures 0} (store/load-state dir)))
    (spit (str dir "/state.edn") "[1 2]")
    (is (= {:next-attempt-ms 0 :failures 0} (store/load-state dir)))))

(deftest writable-problem-names-the-dir
  (let [dir (tmp-dir)]
    (is (nil? (store/writable-problem dir)))
    (is (str/includes? (store/writable-problem (str dir "/nope")) (str dir "/nope")))
    (when-not (zero? (:euid (priv/current-ids)))
      (Files/setPosixFilePermissions (.toPath (File. ^String dir)) (PosixFilePermissions/fromString "r-x------"))
      (is (str/includes? (store/writable-problem dir) dir))
      (Files/setPosixFilePermissions (.toPath (File. ^String dir)) (PosixFilePermissions/fromString "rwx------")))
    (store/write-atomic! dir "cert.key" "k" {:mode "rw-------"})
    (Files/setPosixFilePermissions (.toPath (File. ^String (str dir "/cert.key"))) (PosixFilePermissions/fromString "---------"))
    (when-not (zero? (:euid (priv/current-ids)))
      (is (str/includes? (store/writable-problem dir) "cert.key is not readable")))))

(deftest ensure-dir-creates-private-dir
  (let [dir (str (tmp-dir) "/a")
        ids (priv/current-ids)]
    (is (nil? (store/ensure-dir! dir {:uid (:uid ids) :gid (:gid ids)})))
    (is (= "rwx------" (perms dir)))
    (is (nil? (store/ensure-dir! dir nil)))))

(deftest ensure-dir-chowns-only-a-directory-it-creates
  (let [dir (str (tmp-dir) "/b")
        ids (priv/current-ids)
        owner {:uid (:uid ids) :gid (:gid ids)}
        calls (atom [])]
    (with-redefs [priv/chown! (fn [p u g] (swap! calls conj [p u g]))]
      (store/ensure-dir! dir owner)
      (is (= [[dir (:uid ids) (:gid ids)]] @calls) "a new directory is given to the owner")
      (store/ensure-dir! dir owner)
      (is (= 1 (count @calls)) "an existing directory is left alone")
      (store/ensure-dir! (tmp-dir) owner)
      (is (= 1 (count @calls)) "so is an existing one made elsewhere"))))

(defn- chmod [p m] (Files/setPosixFilePermissions (.toPath (File. ^String p)) (PosixFilePermissions/fromString m)))

(deftest ensure-dir-leaves-an-existing-dir-or-symlink-alone
  (let [ids (priv/current-ids)
        owner {:uid (:uid ids) :gid (:gid ids)}
        calls (atom [])
        base (tmp-dir)
        real (str base "/real")
        link (str base "/link")]
    (Files/createDirectories (.toPath (File. ^String real)) (make-array java.nio.file.attribute.FileAttribute 0))
    (chmod real "rwxr-xr-x")
    (Files/createSymbolicLink (.toPath (File. ^String link)) (.toPath (File. ^String real))
                              (make-array java.nio.file.attribute.FileAttribute 0))
    (with-redefs [priv/chown! (fn [& a] (swap! calls conj a))]
      (is (nil? (store/ensure-dir! real owner)))
      (is (nil? (store/ensure-dir! link owner))))
    (is (= "rwxr-xr-x" (perms real)) "mode untouched, directly and through the link")
    (is (empty? @calls) "never chowned")
    (let [nested (str base "/a/b/c")]
      (with-redefs [priv/chown! (fn [& a] (swap! calls conj a))]
        (store/ensure-dir! nested owner))
      (is (= "rwx------" (perms nested)))
      (is (= [[nested (:uid ids) (:gid ids)]] (mapv vec @calls))
          "only the created leaf is chowned"))))

(deftest ensure-dir-never-chmods-an-existing-directory
  (let [dir (tmp-dir)]
    (chmod dir "rwxr-xr-x")
    (is (nil? (store/ensure-dir! dir nil)))
    (is (= "rwxr-xr-x" (perms dir)) "a loose existing directory is not tightened")
    (let [problem (store/writable-problem dir)]
      (is (str/includes? problem "readable by others"))
      (is (str/includes? problem (str "chmod 700 " dir))))))

(deftest ensure-dir-leaves-a-directory-it-does-not-own-and-writable-problem-reports-it
  (when-not (zero? (:euid (priv/current-ids)))
    (let [before (perms "/tmp")]
      (is (nil? (store/ensure-dir! "/tmp" nil)))
      (is (= before (perms "/tmp")))
      (is (str/includes? (store/writable-problem "/tmp") "/tmp is readable by others")))))

(deftest stored-pair-frees-the-context-when-judging-throws
  (let [dir (tmp-dir)
        start (tls/live-ctx-count)]
    (store/save-cert! dir (assoc (cert-pem ["a.example"] -1 30) :directory proto/STAGING))
    (with-redefs [certs/not-before (fn [_] (throw (ex-info "boom" {})))]
      (is (thrown-with-msg? Exception #"boom"
            (store/stored-pair dir (cfg ["a.example"] proto/STAGING) (System/currentTimeMillis)))))
    (is (= start (tls/live-ctx-count)))))

(deftest stored-pair-accepts-a-leaf-plus-ca-fullchain
  (let [dir (tmp-dir)
        leaf (cert-pem ["a.example"] -1 30)
        chain (str (:chain-pem leaf) (x509/pem ca-cert))
        start (tls/live-ctx-count)]
    (store/save-cert! dir {:key-pem (:key-pem leaf) :chain-pem chain :directory proto/STAGING})
    (is (= 2 (count (re-seq #"BEGIN CERTIFICATE" (slurp (str dir "/fullchain.pem"))))))
    (let [r (store/stored-pair dir (cfg ["a.example"] proto/STAGING) (System/currentTimeMillis))]
      (is (nil? (:problem r)))
      (is (nil? (:reissue r)))
      (is (true? (:acme? (:pair r))))
      (is (= (.getTime (certs/not-after (certs/str->certificate (:chain-pem leaf)))) (:not-after r)) "the leaf's dates, not the CA's")
      (tls/free-ctx! (:ctx (:pair r))))
    (is (= start (tls/live-ctx-count)))))

(deftest account-load-failure-keeps-its-cause
  (let [dir (tmp-dir)]
    (store/account dir proto/STAGING)
    (spit (str dir "/account.key") "not a key")
    (let [e (try (store/account dir proto/STAGING) (catch Exception e e))]
      (is (str/includes? (ex-message e) "account.key"))
      (is (some? (ex-cause e))))))

(deftest hashed-account-for-another-directory-is-refused
  (let [dir (tmp-dir)]
    (store/account dir proto/STAGING)
    (store/account dir proto/PRODUCTION)
    (let [hashed (first (filter #(re-matches #"account-[0-9a-f]{8}\.edn" %) (names dir)))]
      (spit (str dir "/" hashed) (pr-str {:directory "https://other.example/dir" :url nil}))
      (is (thrown-with-msg? Exception #"plumeria: :acme .* another directory"
            (store/account dir proto/PRODUCTION))))))

(deftest write-atomic-survives-the-fsync-path
  (let [dir (tmp-dir)]
    (store/write-atomic! dir "a.txt" "héllo" {:mode "rw-------"})
    (is (= "héllo" (slurp (str dir "/a.txt"))))
    (is (= #{"a.txt"} (names dir)))))

(let [{:keys [fail error]} (run-tests 'plumeria.acme-store-test)]
  (shutdown-agents)
  (System/exit (if (pos? (+ fail error)) 1 0)))
