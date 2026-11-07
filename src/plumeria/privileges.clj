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
(ffi/defcfn c-getgroups "getgroups" [:int :pointer] :int)
(ffi/defcfn c-initgroups "initgroups" [:string :uint32] :int)
(ffi/defcfn c-setgid "setgid" [:uint32] :int)
(ffi/defcfn c-setuid "setuid" [:uint32] :int)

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

(defn- groups []
  (let [n (c-getgroups 0 ffi/null)]
    (if (<= n 0)
      #{}
      (let [buf (ffi/alloc (* 4 n))]
        (try
          (let [m (c-getgroups n buf)]
            (into #{} (map #(ffi/read buf :uint32 (* 4 %))) (range (max 0 m))))
          (finally (ffi/free buf)))))))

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

(defn- task-ids
  "On Linux, each thread's [uids gids] from /proc/self/task/*/status (four
  fields each: real, effective, saved, filesystem); nil elsewhere."
  []
  (let [dir (File. "/proc/self/task")]
    (when (.isDirectory dir)
      (vec
       (for [t (.listFiles dir)
             :let [status (try (slurp (File. ^File t "status")) (catch Throwable _ nil))]
             :when status]
         (let [field (fn [k] (some->> (str/split-lines status)
                                      (some #(when (str/starts-with? % k) %))
                                      (re-seq #"\d+")
                                      (mapv parse-long)))]
           [(.getName ^File t) (field "Uid:") (field "Gid:")]))))))

(defn check!
  "Throw unless the process is exactly `target` (check-ids), cannot get uid 0
  or gid 0 back, and (on Linux) every thread shows the target's ids."
  [{:keys [uid gid] :as target}]
  (let [bad (fn [why] (throw (ex-info (str "plumeria: privilege drop check failed: " why)
                                      {:run-as target})))]
    (when-let [why (check-ids target (current-ids))] (bad why))
    (when (zero? (c-setuid 0)) (bad "setuid(0) succeeded"))
    (when (zero? (c-setgid 0)) (bad "setgid(0) succeeded"))
    (doseq [[tid uids gids] (task-ids)]
      (when-not (and (= [uid uid uid uid] uids) (= [gid gid gid gid] gids))
        (bad (str "thread " tid " has Uid " uids " Gid " gids))))
    nil))

(defn drop!
  "Become `target` (resolve-run-as' map). Answers :already when the process
  already is exactly that user and group (no calls made), else needs euid 0:
  initgroups(name, gid), setgid(gid), setuid(uid), then check!. Throws on
  any failure."
  [{:keys [uid gid name] :as target}]
  (let [{:keys [euid] :as ids} (current-ids)]
    (cond
      (and (= uid (:uid ids) euid) (= gid (:gid ids) (:egid ids)))
      :already

      (not (zero? euid))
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
