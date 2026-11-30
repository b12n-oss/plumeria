(ns plumeria.privileges
  "H.17: becoming an unprivileged user after binding. libc through jolt.ffi,
  never a raw syscall: on Linux only glibc's setuid/setgid wrappers change
  every thread, and the carriers already exist when the drop runs.

  uid_t and gid_t go through as :uint32 (macOS's nobody is 4294967294). The
  struct offsets below hold on macOS and 64-bit glibc: passwd has pw_name at
  0, pw_uid at 16 and pw_gid at 20; group has gr_name at 0 and gr_gid at 16.
  getpwnam and friends answer a static buffer, so each result is read at
  once; they run at startup only."
  (:require [clojure.string :as str]
            [jolt.ffi :as ffi])
  (:import (java.io File)))

(ffi/defcfn c-getpwnam "getpwnam" [:string] :pointer)
(ffi/defcfn c-getpwuid "getpwuid" [:uint32] :pointer)
(ffi/defcfn c-getgrnam "getgrnam" [:string] :pointer)
(ffi/defcfn c-getuid "getuid" [] :uint32)
(ffi/defcfn c-geteuid "geteuid" [] :uint32)
(ffi/defcfn c-getgid "getgid" [] :uint32)
(ffi/defcfn c-getegid "getegid" [] :uint32)
(def ^:private mac? (= "Mac OS X" (System/getProperty "os.name")))
(def ^:private linux? (= "Linux" (System/getProperty "os.name")))
;; macOS's plain getgroups is the legacy one, capped at 16 groups; the
;; $DARWIN_EXTSN variant answers them all (18 on the dev Mac, 2026-11-07)
(if mac?
  (ffi/defcfn c-getgroups "getgroups$DARWIN_EXTSN" [:int :pointer] :int)
  (ffi/defcfn c-getgroups "getgroups" [:int :pointer] :int))
(ffi/defcfn c-initgroups "initgroups" [:string :uint32] :int)
(ffi/defcfn c-setgid "setgid" [:uint32] :int)
(ffi/defcfn c-setuid "setuid" [:uint32] :int)
(ffi/defcfn c-chown "chown" [:string :uint32 :uint32] :int)

(defn- passwd [p]
  (when-not (ffi/null? p)
    {:name (ffi/ptr->string (ffi/read p :pointer 0))
     :uid  (ffi/read p :uint32 16)
     :gid  (ffi/read p :uint32 20)}))

(defn- group-gid [p]
  (when-not (ffi/null? p) (ffi/read p :uint32 16)))

(defn- fail [msg opts] (throw (ex-info msg {:run-as opts})))

(defn resolve-run-as
  "Resolve `{:user u :group g}` to `{:uid :gid :name}`. :user is a name or a
  uid that exists in the user database (the name is needed for initgroups);
  :group, optional, a name (which must exist) or a gid (taken as given: a
  directory-service gid may have no group entry), defaults to the user's
  primary group.
  Throws ex-info for a missing :user, an unknown user or group, or a target
  of uid 0 or gid 0."
  [{:keys [user group] :as opts}]
  (when (nil? user) (fail "plumeria: :run-as needs :user" opts))
  (let [pw  (if (integer? user) (passwd (c-getpwuid user)) (passwd (c-getpwnam (str user))))
        _   (when-not pw (fail (str "plumeria: no such user " user) opts))
        gid (cond (nil? group)     (:gid pw)
                  (integer? group) group
                  :else            (group-gid (c-getgrnam (str group))))]
    (when (nil? gid) (fail (str "plumeria: no such group " group) opts))
    (when (or (zero? (:uid pw)) (zero? gid))
      (fail "plumeria: :run-as refuses root" opts))
    {:uid (:uid pw) :gid gid :name (:name pw)}))

(defn groups-with
  "The supplementary gids from `getgroups` (a fn of [size ptr] -> int, the C
  call's shape). Throws when either call fails: a group check must not read
  a failure as \"no groups\"."
  [getgroups]
  (let [bad (fn [] (throw (ex-info "plumeria: getgroups failed" {})))
        n   (getgroups 0 ffi/null)]
    (cond
      (neg? n)  (bad)
      (zero? n) #{}
      :else
      (let [buf (ffi/alloc (* 4 n))]
        (try
          (let [m (getgroups n buf)]
            (when (neg? m) (bad))
            (into #{} (map #(ffi/read buf :uint32 (* 4 %))) (range m)))
          (finally (ffi/free buf)))))))

(defn- groups [] (groups-with c-getgroups))

(defn chown!
  "Gives `path` to `uid` and `gid` through libc chown; throws ex-info when it
  fails (a change of owner needs root)."
  [path uid gid]
  (when (= -1 (c-chown (str path) uid gid))
    (throw (ex-info (str "plumeria: chown failed for " path) {:path (str path) :uid uid :gid gid})))
  nil)

(defn current-ids
  "The process's {:uid :euid :gid :egid :groups #{supplementary gids}}."
  []
  {:uid (c-getuid) :euid (c-geteuid) :gid (c-getgid) :egid (c-getegid) :groups (groups)})

(defn check-ids
  "nil when `ids` (current-ids' shape) are exactly the `target`'s with no
  group 0 among the supplementary groups, else a reason string."
  [{:keys [uid gid]} ids]
  (cond
    (not= uid (:uid ids))       (str "uid " (:uid ids) ", expected " uid)
    (not= uid (:euid ids))      (str "euid " (:euid ids) ", expected " uid)
    (not= gid (:gid ids))       (str "gid " (:gid ids) ", expected " gid)
    (not= gid (:egid ids))      (str "egid " (:egid ids) ", expected " gid)
    (contains? (:groups ids) 0) "still in group 0"
    :else nil))

(defn- status-field
  "The numbers on the `k` line of a /proc status text (nil without one)."
  [status k]
  (some->> status str/split-lines
           (some #(when (str/starts-with? % k) %))
           (re-seq #"\d+")
           (mapv parse-long)))

(defn- thread-problem
  "A reason when thread dir `t` doesn't show the target's ids, else nil. A
  thread that exited since the listing (no status, no dir) is skipped."
  [{:keys [uid gid]} ^File t]
  (let [status (try (slurp (File. t "status")) (catch Throwable _ nil))]
    (cond
      (and (nil? status) (.exists t)) (str "thread " (.getName t) " status unreadable")
      (nil? status) nil
      (not (and (= [uid uid uid uid] (status-field status "Uid:"))
                (= [gid gid gid gid] (status-field status "Gid:"))))
      (str "thread " (.getName t) " has Uid " (status-field status "Uid:")
           " Gid " (status-field status "Gid:"))
      :else nil)))

(defn thread-ids-problem
  "nil when every thread under `dir` (/proc/self/task's shape) shows the
  target's uid and gid in all four fields (real, effective, saved,
  filesystem), else a reason. Only `linux?` checks; there a missing or empty
  dir is a failure, and so is a thread whose status can't be read while it
  still exists (one that exited in between is skipped)."
  [target {:keys [linux? dir]}]
  (when linux?
    (let [d     (File. ^String dir)
          tasks (when (.isDirectory d) (.listFiles d))]
      (if (empty? tasks)
        (str "can't read " dir " (is /proc mounted?)")
        (some #(thread-problem target %) tasks)))))

(defn check!
  "Throw unless the process is exactly `target` (check-ids), cannot get uid 0
  or gid 0 back, and (on Linux) every thread shows the target's ids."
  [target]
  (let [bad (fn [why] (throw (ex-info (str "plumeria: privilege drop check failed: " why)
                                      {:run-as target})))]
    (when-let [why (check-ids target (current-ids))] (bad why))
    (when (zero? (c-setuid 0)) (bad "setuid(0) succeeded"))
    (when (zero? (c-setgid 0)) (bad "setgid(0) succeeded"))
    (when-let [why (thread-ids-problem target {:linux? linux? :dir "/proc/self/task"})]
      (bad why))
    nil))

(defn- already? [{:keys [uid gid]} ids]
  (and (= uid (:uid ids) (:euid ids)) (= gid (:gid ids) (:egid ids))))

(defn assert-can-drop!
  "Throw unless drop! could succeed: the process is root, or already exactly
  the target. Run before anything binds."
  [target]
  (let [ids (current-ids)]
    (when-not (or (zero? (:euid ids)) (already? target ids))
      (throw (ex-info "plumeria: :run-as needs root to change user" {:run-as target})))))

(defn drop!
  "Become `target` (resolve-run-as' map), then check!. Answers :already when
  the process already is exactly that user and group (no set* calls, but the
  check still runs, so a group-0 user is refused here too), else needs euid
  0: initgroups(name, gid), setgid(gid), setuid(uid). Throws on any failure."
  [{:keys [uid gid name] :as target}]
  (let [ids (current-ids)]
    (cond
      (already? target ids)
      (do (check! target) :already)

      (not (zero? (:euid ids)))
      (throw (ex-info "plumeria: :run-as needs root to change user" {:run-as target}))

      :else
      (let [call (fn [what r]
                   (when-not (zero? r)
                     (throw (ex-info (str "plumeria: " what " failed") {:run-as target}))))]
        (call "initgroups" (c-initgroups name gid))
        (call "setgid" (c-setgid gid))
        (call "setuid" (c-setuid uid))
        (check! target)
        :dropped))))
