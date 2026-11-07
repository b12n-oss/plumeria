(ns plumeria.privileges-test
  "H.17: resolving, dropping to and checking a :run-as user. The real drop
  needs root; that runs in `bb drop-check` (script/drop_check.clj)."
  (:require [clojure.test :refer [deftest is run-tests]]
            [plumeria.privileges :as p]))

(def me (p/current-ids))
(def my-name (System/getProperty "user.name"))
(def mac? (= "Mac OS X" (System/getProperty "os.name")))

(deftest resolves-a-name-and-a-uid
  (is (= {:uid (:uid me) :gid (:gid me) :name my-name} (p/resolve-run-as {:user my-name})))
  (is (= my-name (:name (p/resolve-run-as {:user (:uid me)})))))

(deftest resolves-a-group-override
  (when mac?
    (is (= 20 (:gid (p/resolve-run-as {:user my-name :group "staff"})))))
  (is (= (:gid me) (:gid (p/resolve-run-as {:user my-name :group (:gid me)})))))

(deftest unknown-names-throw
  (is (thrown-with-msg? Exception #"no such user" (p/resolve-run-as {:user "no-such-user-xyz"})))
  (is (thrown-with-msg? Exception #"no such user" (p/resolve-run-as {:user 2000000000})))
  (is (thrown-with-msg? Exception #"no such group" (p/resolve-run-as {:user my-name :group "no-such-group-xyz"})))
  (is (thrown-with-msg? Exception #"needs :user" (p/resolve-run-as {}))))

(deftest refuses-root-targets
  (doseq [o [{:user "root"} {:user 0} {:user my-name :group 0}]]
    (is (thrown-with-msg? Exception #"refuses root" (p/resolve-run-as o)))))

(deftest check-rejects-group-zero
  (let [t  {:uid 501 :gid 20 :name "x"}
        ok {:uid 501 :euid 501 :gid 20 :egid 20 :groups #{20 12}}]
    (is (nil? (p/check-ids t ok)))
    (is (re-find #"group 0" (p/check-ids t (assoc ok :groups #{20 0}))))
    (is (p/check-ids t (assoc ok :euid 0)))
    (is (p/check-ids t (assoc ok :uid 0)))
    (is (p/check-ids t (assoc ok :egid 0)))
    (is (p/check-ids t (assoc ok :gid 0)))))

(deftest already-the-target-is-a-no-op
  (is (= :already (p/drop! (p/resolve-run-as {:user my-name}))))
  (is (= me (p/current-ids))))

(deftest another-user-without-root-throws
  (is (thrown-with-msg? Exception #"needs root" (p/drop! (p/resolve-run-as {:user "nobody"})))))

(let [{:keys [fail error]} (run-tests 'plumeria.privileges-test)]
  (shutdown-agents)
  (System/exit (if (pos? (+ fail error)) 1 0)))
