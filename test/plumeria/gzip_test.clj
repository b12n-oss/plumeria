(ns plumeria.gzip-test
  "F.14: plumeria.gzip, the gzip middleware. Pure helpers, wrap-gzip called
  directly, then (further down) the same over a real server."
  (:require [clojure.test :refer [deftest is run-tests]]
            [plumeria.gzip :as gzip]))

;; ---- negotiation and header helpers ----

(deftest accepts-gzip-table
  (doseq [[h want] [[nil false] ["" false] ["identity" false] ["gzip" true] ["GZIP" true]
                    ["deflate, gzip" true] ["gzip;q=0.5" true] ["gzip;q=0" false]
                    ["gzip;q=0.0" false] ["gzip;q=0.000" false] ["*" true] ["*;q=0, gzip" true]
                    ["*, gzip;q=0" false] ["notgzip" false] ["x-gzip" true]
                    ["GZIP ; Q=0" false] [" deflate ,  gzip " true] ["gzip;q=abc" false]
                    ["gzip;q=abc, *" true]]]
    (is (= want (gzip/accepts-gzip? h)) (pr-str h))))

(deftest strip-gz-etags-cases
  (is (= "\"a\"" (gzip/strip-gz-etags "\"a-gz\"")))
  (is (= "W/\"a\"" (gzip/strip-gz-etags "W/\"a-gz\"")))
  (is (= "\"a\", \"b\", W/\"c\"" (gzip/strip-gz-etags "\"a-gz\", \"b\", W/\"c-gz\"")))
  (is (= "*" (gzip/strip-gz-etags "*")))
  (is (= "\"agz\"" (gzip/strip-gz-etags "\"agz\"")))
  (is (nil? (gzip/strip-gz-etags nil))))

(deftest compressible-defaults
  (doseq [ct ["text/html" "text/plain; charset=utf-8" "TEXT/CSS" "application/json"
              "application/javascript" "application/xml" "application/ld+json"
              "application/atom+xml" "image/svg+xml" "text/event-stream"]]
    (is (gzip/compressible? ct) ct))
  (doseq [ct [nil "" "image/png" "application/octet-stream" "application/jsonx" "video/mp4"]]
    (is (not (gzip/compressible? ct)) (pr-str ct))))

(deftest gz-etag-and-vary
  (is (= "\"abc-gz\"" (#'gzip/gz-etag "\"abc\"")))
  (is (= "W/\"abc-gz\"" (#'gzip/gz-etag "W/\"abc\"")))
  (is (= "abc" (#'gzip/gz-etag "abc")))
  (is (= "Accept-Encoding" (#'gzip/merge-vary nil)))
  (is (= "Cookie, Accept-Encoding" (#'gzip/merge-vary "Cookie")))
  (is (= "cookie, accept-encoding" (#'gzip/merge-vary "cookie, accept-encoding")))
  (is (= "*" (#'gzip/merge-vary "*"))))

(let [{:keys [fail error]} (run-tests 'plumeria.gzip-test)]
  (when (pos? (+ fail error)) (System/exit 1)))
