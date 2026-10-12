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

;; ---- Forwarded and X-Forwarded-* ---------------------------------------------
(deftest parse-forwarded-forms
  (is (= [{:for "1.2.3.4"}] (proxy/parse-forwarded "for=1.2.3.4")))
  (is (= [{:for "1.2.3.4" :proto "https" :host "ex.com"} {:for "5.6.7.8"}]
         (proxy/parse-forwarded "for=1.2.3.4;proto=https;host=ex.com, for=5.6.7.8")))
  (is (= [{:for "1.2.3.4" :proto "http"}] (proxy/parse-forwarded "For=1.2.3.4;PROTO=http")))
  (is (= [{:for "[2001:db8::1]:4711"}] (proxy/parse-forwarded "for=\"[2001:db8::1]:4711\"")))
  (is (= [{:for "a\"b"}] (proxy/parse-forwarded "for=\"a\\\"b\"")))
  (is (= [{:host "a,b;c"}] (proxy/parse-forwarded "host=\"a,b;c\"")))
  (is (= [{:for "unknown"} {:for "_hidden"}] (proxy/parse-forwarded "for=unknown, for=_hidden")))
  (is (= [{:for "1.2.3.4"}] (proxy/parse-forwarded "for=1.2.3.4;by=x")))
  (doseq [bad ["for" "for=\"1.2.3.4" "" "  "]]
    (is (nil? (proxy/parse-forwarded bad)) (pr-str bad))))

(def ^:private ranges (proxy/trusted-ranges ["127.0.0.1" "10.0.0.0/8"]))

(defn- req-from [peer headers]
  {:remote-addr peer :scheme :http :server-name "localhost" :server-port 8080 :headers headers})

(defn- fwd [peer headers] (proxy/forwarded-request (req-from peer headers) {:ranges ranges}))

(deftest untrusted-peer-changes-nothing
  (let [r (req-from "8.8.8.8" {"x-forwarded-for" "1.2.3.4" "forwarded" "for=5.6.7.8;proto=https"})]
    (is (= r (proxy/forwarded-request r {:ranges ranges})))))

(deftest xff-one-proxy
  (is (= {:remote-addr "1.2.3.4" :scheme :https :server-name "ex.com" :server-port 443}
         (select-keys (fwd "127.0.0.1" {"x-forwarded-for" "1.2.3.4" "x-forwarded-proto" "https"
                                        "x-forwarded-host" "ex.com"})
                      [:remote-addr :scheme :server-name :server-port]))))

(deftest xff-forged-leftmost
  (is (= "1.2.3.4" (:remote-addr (fwd "127.0.0.1" {"x-forwarded-for" "6.6.6.6, 1.2.3.4"})))))

(deftest xff-two-trusted-proxies
  (is (= "1.2.3.4" (:remote-addr (fwd "127.0.0.1" {"x-forwarded-for" "1.2.3.4, 10.0.0.7"})))))

(deftest walk-all-trusted-uses-leftmost
  (is (= "10.0.0.5" (:remote-addr (fwd "127.0.0.1" {"x-forwarded-for" "10.0.0.5, 10.0.0.7"})))))

(deftest walk-stops-at-non-ip
  (is (= "10.0.0.7" (:remote-addr (fwd "127.0.0.1" {"x-forwarded-for" "1.2.3.4, unknown, 10.0.0.7"}))))
  (is (= "127.0.0.1" (:remote-addr (fwd "127.0.0.1" {"forwarded" "for=_hidden"})))))

(deftest xff-items-with-ports-and-brackets
  (is (= "1.2.3.4" (:remote-addr (fwd "127.0.0.1" {"x-forwarded-for" "1.2.3.4:5678"}))))
  (is (= "2001:db8::1" (:remote-addr (fwd "127.0.0.1" {"x-forwarded-for" "[2001:db8::1]"})))))

(deftest forwarded-wins
  (is (= {:remote-addr "1.2.3.4" :scheme :https :server-name "a.example" :server-port 443}
         (select-keys (fwd "127.0.0.1" {"forwarded" "for=1.2.3.4;proto=https;host=a.example"
                                        "x-forwarded-for" "9.9.9.9"})
                      [:remote-addr :scheme :server-name :server-port]))))

(deftest forwarded-rightmost-proto-host
  (is (= {:scheme :https :server-name "new.example" :server-port 8443}
         (select-keys (fwd "127.0.0.1" {"forwarded" (str "for=1.2.3.4;proto=http;host=old, "
                                                         "for=10.0.0.7;proto=https;host=new.example:8443")})
                      [:scheme :server-name :server-port]))))

(deftest malformed-forwarded-falls-back
  (is (= "5.6.7.8" (:remote-addr (fwd "127.0.0.1" {"forwarded" "for=\"1.2.3.4"
                                                  "x-forwarded-for" "5.6.7.8"})))))

(deftest port-selection
  (let [port (fn [h] (:server-port (fwd "127.0.0.1" h)))]
    (is (= 8443 (port {"x-forwarded-proto" "https" "x-forwarded-port" "8443"})))
    (is (= 80 (port {"x-forwarded-proto" "http"})))
    (is (= 443 (port {"x-forwarded-proto" "https" "x-forwarded-port" "99999"})))
    (let [r (fwd "127.0.0.1" {"x-forwarded-proto" "ftp"})]
      (is (= [:http 8080] [(:scheme r) (:server-port r)])))
    (is (= :https (:scheme (fwd "127.0.0.1" {"x-forwarded-proto" "a, HTTPS"}))))))

(deftest blank-headers-change-nothing
  (let [r (req-from "127.0.0.1" {"x-forwarded-for" " " "x-forwarded-proto" ""})]
    (is (= r (proxy/forwarded-request r {:ranges ranges})))))

(deftest no-ranges-changes-nothing
  (let [r (req-from "127.0.0.1" {"x-forwarded-for" "1.2.3.4"})]
    (is (= r (proxy/forwarded-request r {:ranges nil})))))

(deftest forwarded-trailing-backslash
  ;; a backslash closing the header inside quotes is malformed, never a throw
  (is (nil? (proxy/parse-forwarded "for=\"\\")))
  (is (= "9.9.9.9" (:remote-addr (fwd "127.0.0.1" {"forwarded" "for=\"\\"
                                                  "x-forwarded-for" "9.9.9.9"})))))

(deftest forwarded-host-alone-gets-default-port
  ;; a Host without a port means the scheme's default, never the backend's port
  (let [r (fwd "127.0.0.1" {"x-forwarded-host" "example.com"})]
    (is (= ["example.com" :http 80] [(:server-name r) (:scheme r) (:server-port r)])))
  (is (= 8443 (:server-port (fwd "127.0.0.1" {"x-forwarded-host" "example.com"
                                              "x-forwarded-port" "8443"}))))
  (is (= 443 (:server-port (fwd "127.0.0.1" {"forwarded" "host=example.com;proto=https"})))))

(let [{:keys [fail error]} (run-tests 'plumeria.proxy-test)]
  (when (pos? (+ fail error)) (System/exit 1)))
