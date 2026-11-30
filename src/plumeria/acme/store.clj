(ns plumeria.acme.store
  "The ACME directory on disk (F.19): account keys per CA directory, the
  certificate pair and state.edn. Every write goes to a temporary file in the
  same directory with its permissions already set, then an atomic rename.
  Needs jolt-lang/crypto, like plumeria.acme.proto."
  (:require [clojure.edn :as edn]
            [plumeria.acme.proto :as proto]
            [plumeria.privileges :as priv]
            [plumeria.tls :as tls]
            [jolt.crypto.keys :as keys]
            [jolt.crypto.codecs :as codecs]
            [jolt.crypto.hash :as hash]
            [jolt.crypto.certificates :as certs]
            [jolt.crypto.x509 :as x509])
  (:import (java.io File)
           (java.nio.channels FileChannel)
           (java.nio.file Files LinkOption OpenOption StandardCopyOption StandardOpenOption)
           (java.nio.file.attribute FileAttribute PosixFilePermission PosixFilePermissions)))

(def ^:private no-attrs (make-array FileAttribute 0))

(defn- perms [^String s] (PosixFilePermissions/fromString s))

(defn- path [^String dir ^String name] (.toPath (File. dir name)))

(def ^:private other-bits
  #{PosixFilePermission/GROUP_READ PosixFilePermission/GROUP_WRITE PosixFilePermission/GROUP_EXECUTE
    PosixFilePermission/OTHERS_READ PosixFilePermission/OTHERS_WRITE PosixFilePermission/OTHERS_EXECUTE})

(defn- no-links [] (make-array LinkOption 0))

(defn- loose? [^String dir]
  (boolean (some other-bits (Files/getPosixFilePermissions (.toPath (File. dir)) (no-links)))))

(defn ensure-dir!
  "Creates `dir` with mode 0700 when it is missing, and gives a directory
  created in this call to the `{:uid :gid}` in `owner` when that is not nil.
  An existing directory is never chmodded or chowned: writable-problem reports
  one that is loose or not writable. Answers nil."
  [dir owner]
  (let [p (.toPath (File. ^String dir))]
    (when-let [parent (.getParent (.toAbsolutePath p))]
      (Files/createDirectories parent no-attrs))
    ;; createDirectory, not createDirectories: it fails for an existing
    ;; directory (or a symlink to one) that appeared since any check, and only
    ;; a directory this call created is chmodded and chowned
    (when (try (Files/createDirectory p no-attrs) true
               (catch java.nio.file.FileAlreadyExistsException _ false))
      (Files/setPosixFilePermissions p (perms "rwx------"))
      (when owner (priv/chown! dir (:uid owner) (:gid owner))))
    nil))

(defn writable-problem
  "nil when the process can use `dir` for ACME, else a string naming the
  problem."
  [dir]
  (let [f (File. ^String dir)]
    (cond
      (not (.isDirectory f)) (str dir " is not a directory")
      (not (and (.canWrite f) (.canExecute f)))
      (str dir " is not writable by uid " (:euid (priv/current-ids))
           ": make it writable by that user")
      (loose? dir) (str dir " is readable by others (group or other permission bits are set): run chmod 700 " dir)
      :else
      (some (fn [n] (let [k (File. f ^String n)]
                      (when (and (.exists k) (not (.canRead k)))
                        (str (.getPath k) " is not readable"))))
            ["account.key" "cert.key"]))))

(defn- fsync-file!
  "Writes `bytes` to the existing file `p`, then forces it to disk through a
  FileChannel (jolt's FileChannel has no ByteBuffer write)."
  [p ^bytes bytes]
  (Files/write p bytes (make-array OpenOption 0))
  (with-open [ch (FileChannel/open p (into-array OpenOption [StandardOpenOption/WRITE]))]
    (.force ch true)))

(defn- fsync-dir!
  "Forces a directory entry (the rename) to disk. A platform that can't open a
  directory for reading skips it: the rename has happened either way."
  [^String dir]
  (try (with-open [ch (FileChannel/open (.toPath (File. dir)) (into-array OpenOption [StandardOpenOption/READ]))]
         (.force ch true))
       (catch Throwable _ nil)))

(defn write-atomic!
  "Writes `content` to `dir/name` through a temporary file in `dir` whose mode
  (`:mode`, \"rw-------\" or \"rw-r--r--\") is set before the content goes in,
  forces the file to disk, renames it atomically over the target, then forces
  the directory."
  [dir name ^String content {:keys [mode]}]
  (let [tmp (Files/createTempFile (.toPath (File. ^String dir)) ".tmp-" ".part" no-attrs)]
    (try
      (Files/setPosixFilePermissions tmp (perms mode))
      (fsync-file! tmp (.getBytes content "UTF-8"))
      (Files/move tmp (path dir name)
                  (into-array java.nio.file.CopyOption
                              [StandardCopyOption/ATOMIC_MOVE StandardCopyOption/REPLACE_EXISTING]))
      (fsync-dir! dir)
      (catch Throwable t
        (Files/deleteIfExists tmp)
        (throw t)))
    nil))

(defn- read-edn
  "The EDN in `dir/name`: nil when the file is missing, :corrupt when it can't
  be read."
  [dir name]
  (let [f (File. ^String dir ^String name)]
    (when (.exists f)
      (try (edn/read-string (slurp f)) (catch Throwable _ :corrupt)))))

;; ---- accounts ----

(defn- dir-hash [directory]
  (subs (codecs/bytes->hex (hash/sha256 directory)) 0 8))

(defn- file-names [base]
  {:key (str base ".key") :pub (str base ".pub") :edn (str base ".edn")})

(defn- cant-read
  ([dir name] (cant-read dir name nil))
  ([dir name cause]
   (ex-info (str "plumeria: :acme can't read " (.getPath (File. ^String dir ^String name)))
            {:file name} cause)))

(defn- load-account [dir directory fns]
  (let [meta (read-edn dir (:edn fns))]
    (when (or (= :corrupt meta) (and (some? meta) (not (map? meta))))
      (throw (cant-read dir (:edn fns))))
    (when (and (map? meta) (not= directory (:directory meta)))
      (throw (ex-info (str "plumeria: :acme " (:edn fns) " belongs to another directory (" (:directory meta)
                           "), not " directory)
                      {:file (:edn fns)})))
    (try
      {:private (keys/str->private-key (slurp (File. ^String dir ^String (:key fns))))
       :public (keys/str->public-key (slurp (File. ^String dir ^String (:pub fns))))
       :url (:url meta) :dir dir :directory directory :files fns}
      (catch Throwable t (throw (cant-read dir (:key fns) t))))))

(defn account
  "The ACME account for CA `directory` (a URL) as `{:private :public :url
  :dir :files}`. The first account uses account.key/.pub/.edn; an account for
  another directory is kept beside it as account-<8 hex of SHA-256 of the
  URL>.*. A missing account is made and saved. An unreadable account.edn
  throws instead of starting a second account."
  [dir directory]
  (let [plain (file-names "account")
        hashed (file-names (str "account-" (dir-hash directory)))
        plain-meta (read-edn dir (:edn plain))]
    (cond
      (= :corrupt plain-meta) (throw (cant-read dir (:edn plain)))
      (and (map? plain-meta) (= directory (:directory plain-meta))) (load-account dir directory plain)
      (.exists (File. ^String dir ^String (:edn hashed))) (load-account dir directory hashed)
      :else
      (let [fns (if (nil? plain-meta) plain hashed)
            k (proto/new-key)]
        (write-atomic! dir (:key fns) (x509/pem (:private k)) {:mode "rw-------"})
        (write-atomic! dir (:pub fns) (x509/pem (:public k)) {:mode "rw-r--r--"})
        (write-atomic! dir (:edn fns) (pr-str {:directory directory :url nil}) {:mode "rw-r--r--"})
        (assoc k :url nil :dir dir :directory directory :files fns)))))

(defn save-account-url!
  "Records the account URL `url` in the account's .edn."
  [acct url]
  (write-atomic! (:dir acct) (get-in acct [:files :edn])
                 (pr-str {:directory (:directory acct) :url url}) {:mode "rw-r--r--"}))

;; ---- the certificate pair ----

(defn save-cert!
  "Writes cert.key (0600), fullchain.pem, then cert.edn, in that order."
  [dir {:keys [key-pem chain-pem directory]}]
  (write-atomic! dir "cert.key" key-pem {:mode "rw-------"})
  (write-atomic! dir "fullchain.pem" chain-pem {:mode "rw-r--r--"})
  (write-atomic! dir "cert.edn" (pr-str {:directory directory}) {:mode "rw-r--r--"}))

(defn- reissue-reason
  "Why a new order is due at once for the loaded pair, or nil."
  [loaded cfg meta]
  (cond
    (not (every? #(tls/cert-matches? (:ctx loaded) %) (:domains cfg))) :names
    (not (map? meta)) :unknown-directory
    (not= (:directory cfg) (:directory meta)) :directory))

(defn- judge-pair
  "The stored-pair answer for a loaded pair whose certificate `c` parsed."
  [dir cfg now-wall-ms loaded c]
  (let [nb (.getTime (certs/not-before c))
        na (.getTime (certs/not-after c))]
    (if (> now-wall-ms na)
      (do (tls/free-ctx! (:ctx loaded))
          {:pair nil :not-before nb :not-after na :problem :expired})
      {:pair (assoc loaded :acme? true)
       :not-before nb
       :not-after na
       :reissue (reissue-reason loaded cfg (read-edn dir "cert.edn"))})))

(defn- load-stored
  "[loaded c]: the pair at `cert`/`key` (nil when it won't load) and its
  parsed certificate (nil when either failed)."
  [cert key]
  (let [loaded (try (tls/load-pair {:cert cert :key key}) (catch Throwable _ nil))
        c (when loaded
            (try (certs/str->certificate (slurp (File. ^String cert))) (catch Throwable _ nil)))]
    [loaded c]))

(defn stored-pair
  "What startup finds in `dir`, judged against `cfg` (proto/parse-opts) at
  wall-clock `now-wall-ms`:
  {:pair p-or-nil :not-before ms :not-after ms :reissue kw-or-nil :problem kw-or-nil}.
  :problem means no pair is served (:missing, :bad-pair, :expired) and no
  context is left loaded. With a :pair (marked :acme? true) the caller owns
  its context; :reissue says why a new order is due at once (:names,
  :directory, :unknown-directory)."
  [dir cfg now-wall-ms]
  (let [cert (str dir "/fullchain.pem") key (str dir "/cert.key")]
    (if-not (and (.exists (File. ^String cert)) (.exists (File. ^String key)))
      {:pair nil :problem :missing}
      (let [[loaded c] (load-stored cert key)]
        (try
          (if (nil? c)
            (do (when loaded (tls/free-ctx! (:ctx loaded)))
                {:pair nil :problem :bad-pair})
            (judge-pair dir cfg now-wall-ms loaded c))
          (catch Throwable t
            ;; a throw after load-pair must not leak the context
            (when loaded (tls/free-ctx! (:ctx loaded)))
            (throw t)))))))

;; ---- state ----

(def ^:private zero-state {:next-attempt-ms 0 :failures 0})

(defn load-state
  "state.edn as a map, or {:next-attempt-ms 0 :failures 0} when it is missing
  or unreadable."
  [dir]
  (let [m (read-edn dir "state.edn")]
    (if (map? m) m zero-state)))

(defn save-state! [dir m]
  (write-atomic! dir "state.edn" (pr-str m) {:mode "rw-r--r--"}))
