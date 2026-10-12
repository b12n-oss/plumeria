(ns plumeria.proxy-test
  "F.11: trusted proxy addresses, Forwarded/X-Forwarded-* parsing and the
  rightmost-untrusted walk. Pure; no sockets."
  (:require [clojure.test :refer [deftest is run-tests]]
            [plumeria.proxy :as proxy]))

;; ---- addresses and ranges ---------------------------------------------------
(deftest parse-ipv4
  (is (= [1 2 3 4] (proxy/parse-ip "1.2.3.4")))
  (is (= [0 0 0 0] (proxy/parse-ip "0.0.0.0")))
  (is (= [255 255 255 255] (proxy/parse-ip "255.255.255.255")))
  (doseq [bad ["256.0.0.1" "1.2.3" "1.2.3.4.5" "01.2.3.4" "1..3.4" "+1.2.3.4" "" nil "a.b.c.d"]]
    (is (nil? (proxy/parse-ip bad)) (pr-str bad))))

(deftest parse-ipv6
  (is (= (vec (repeat 16 0)) (proxy/parse-ip "::")))
  (is (= (conj (vec (repeat 15 0)) 1) (proxy/parse-ip "::1")))
  (is (= (proxy/parse-ip "::1") (proxy/parse-ip "0:0:0:0:0:0:0:1")))
  (is (= (proxy/parse-ip "2001:db8::1") (proxy/parse-ip "2001:DB8::1")))
  (is (= (proxy/parse-ip "fe80::1") (proxy/parse-ip "fe80::1%en0")))
  (is (= [10 0 0 1] (proxy/parse-ip "::ffff:10.0.0.1")))
  (let [v (proxy/parse-ip "64:ff9b::1.2.3.4")]
    (is (= 16 (count v)))
    (is (= [1 2 3 4] (subvec v 12))))
  (doseq [bad ["1::2::3" "1:2:3:4:5:6:7:8:9" "12345::" ":1" "1:" "g::1"]]
    (is (nil? (proxy/parse-ip bad)) bad)))

(deftest parse-range-forms
  (is (= {:bytes [10 0 0 0] :len 8} (proxy/parse-range "10.0.0.0/8")))
  (is (= 32 (:len (proxy/parse-range "1.2.3.4"))))
  (is (= 128 (:len (proxy/parse-range "::1"))))
  (doseq [bad ["10.0.0.0/33" "::/129" "10.0.0.0/" "10.0.0.0/x"]]
    (is (nil? (proxy/parse-range bad)) bad)))

(deftest trusted-ranges-rejects-bad-entry
  (is (try (proxy/trusted-ranges ["127.0.0.1" "nope"]) false
           (catch IllegalArgumentException e
             (boolean (re-find #"nope" (.getMessage e))))))
  (is (nil? (proxy/trusted-ranges nil)))
  (is (nil? (proxy/trusted-ranges []))))

(deftest trusted-matching
  (let [rs (proxy/trusted-ranges ["10.0.0.0/8" "192.168.1.0/24" "fd00::/8" "172.16.0.0/12"])]
    (doseq [a ["10.200.1.1" "192.168.1.255" "fd12::5" "172.31.255.255" "::ffff:10.1.1.1"]]
      (is (proxy/trusted? rs a) a))
    (doseq [a ["11.0.0.1" "192.168.2.1" "fe00::1" "172.32.0.0" "garbage" nil]]
      (is (not (proxy/trusted? rs a)) (pr-str a))))
  (let [v4 (proxy/trusted-ranges ["0.0.0.0/0"])
        v6 (proxy/trusted-ranges ["::/0"])]
    (is (proxy/trusted? v4 "8.8.8.8"))
    (is (not (proxy/trusted? v4 "2001:db8::1")))
    (is (proxy/trusted? v6 "2001:db8::1"))
    (is (not (proxy/trusted? v6 "8.8.8.8"))))
  (is (not (proxy/trusted? nil "127.0.0.1"))))

(deftest trusted-full-form-ipv6
  (is (proxy/trusted? (proxy/trusted-ranges ["::1"]) "0:0:0:0:0:0:0:1")))

(let [{:keys [fail error]} (run-tests 'plumeria.proxy-test)]
  (when (pos? (+ fail error)) (System/exit 1)))
