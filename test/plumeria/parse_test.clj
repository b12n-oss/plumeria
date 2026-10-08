(ns plumeria.parse-test
  "P3.T1 gate: the pure HTTP request parser."
  (:require [clojure.test :refer [deftest is run-tests]]
            [plumeria.parse :as parse]))

(deftest parses-request
  (is (= {:method "GET" :path "/hi" :version "HTTP/1.1"
          :headers {"host" "x" "content-length" "3"} :body "abc"}
         (parse/request "GET /hi HTTP/1.1\r\nHost: x\r\nContent-Length: 3\r\n\r\nabc")))
  (is (= {:method "GET" :path "/" :version "HTTP/1.1" :headers {} :body ""}
         (parse/request "GET / HTTP/1.1\r\n\r\n")))
  (is (nil? (parse/request "garbage")))
  (is (= {"x-t" "12: 00"}
         (:headers (parse/request "GET / HTTP/1.1\r\nX-T: 12: 00\r\n\r\n"))))
  (is (= {"host" "x"}
         (:headers (parse/request "GET / HTTP/1.1\r\nbogus-line\r\nHost: x\r\n\r\n")))))

(deftest parses-head-without-body
  (is (= {:method "POST" :path "/x" :version "HTTP/1.1"
          :headers {"content-length" "5"}}
         (parse/parse-head "POST /x HTTP/1.1\r\nContent-Length: 5")))
  (is (= {:method "GET" :path "/" :version "HTTP/1.1" :headers {}}
         (parse/parse-head "GET / HTTP/1.1")))
  (is (nil? (parse/parse-head "garbage"))))

(deftest frame-body-rfc-rules
  (is (= {:length 0}   (parse/frame-body "GET / HTTP/1.1\r\nHost: x")))
  (is (= {:length 5}   (parse/frame-body "POST / HTTP/1.1\r\nContent-Length: 5")))
  (is (= {:length 5}   (parse/frame-body "POST / HTTP/1.1\r\nContent-Length:  5")))   ; OWS-trimmed
  (is (= {:length 3}   (parse/frame-body "POST / HTTP/1.1\r\ncontent-length: 3")))    ; case-insensitive
  (is (= {:reject 400} (parse/frame-body "POST / HTTP/1.1\r\nContent-Length: abc")))
  (is (= {:reject 400} (parse/frame-body "POST / HTTP/1.1\r\nContent-Length: -5")))
  (is (= {:reject 400} (parse/frame-body "POST / HTTP/1.1\r\nContent-Length: 5 x")))
  (is (= {:reject 400} (parse/frame-body "POST / HTTP/1.1\r\nContent-Length: 5\r\nContent-Length: 6")))
  (is (= {:reject 501} (parse/frame-body "POST / HTTP/1.1\r\nTransfer-Encoding: chunked")))
  (is (= {:reject 501} (parse/frame-body "POST / HTTP/1.1\r\nTransfer-Encoding: chunked\r\nContent-Length: 5")))
  ;; H.6 — a malformed field-name (whitespace before the colon, or empty) rejects
  ;; 400; a whitespace-colon Transfer-Encoding is 400 (malformed), NOT 501.
  (is (= {:reject 400} (parse/frame-body "POST / HTTP/1.1\r\nTransfer-Encoding : chunked")))
  (is (= {:reject 400} (parse/frame-body "POST / HTTP/1.1\r\nContent-Length : 5")))
  (is (= {:reject 400} (parse/frame-body "POST / HTTP/1.1\r\n:leading")))
  ;; H.6 — no space after the colon now parses (was silently dropped -> {:length 0})
  (is (= {:length 5}   (parse/frame-body "POST / HTTP/1.1\r\nContent-Length:5")))
  ;; H.7 — a field-name char outside RFC-7230 tchar (1*tchar) rejects 400
  (is (= {:reject 400} (parse/frame-body (str "POST / HTTP/1.1\r\nX" (char 11) "Y: v"))))  ; VT in name
  (is (= {:reject 400} (parse/frame-body (str "POST / HTTP/1.1\r\nX" (char 12) "Y: v"))))  ; FF in name
  (is (= {:reject 400} (parse/frame-body (str "POST / HTTP/1.1\r\nX" (char 0)  "Y: v"))))  ; NUL in name
  (is (= {:reject 400} (parse/frame-body "POST / HTTP/1.1\r\nX@Y: v")))                     ; separator @ in name
  ;; H.7 regression — every tchar special (- _ ! etc.) is a VALID name char
  (is (= {:length 0}   (parse/frame-body "GET / HTTP/1.1\r\nX-Custom_Header!: v")))
  ;; H.7 — a bare LF or bare CR anywhere in the head rejects 400 (line-terminator
  ;; smuggling); the CRLFCRLF-terminated head still holds the bare byte internally.
  (is (= {:reject 400} (parse/frame-body "GET / HTTP/1.1\r\nHost: a\nb")))   ; internal bare LF
  (is (= {:reject 400} (parse/frame-body "GET / HTTP/1.1\r\nHost: a\rb")))   ; internal bare CR
  ;; regression: a colon INSIDE the value must not confuse framing
  (is (= {:length 0}   (parse/frame-body "GET / HTTP/1.1\r\nX-Time: 12:00"))))

(deftest parse-head-header-line-rules
  ;; no space after the colon parses (RFC-7230 §3.2 OWS after ':' is optional)
  (is (= {"content-length" "5"}
         (:headers (parse/parse-head "POST / HTTP/1.1\r\nContent-Length:5"))))
  ;; whitespace before the colon -> the malformed line is dropped from the map
  ;; (frame-body is the layer that turns it into a 400)
  (is (= {}
         (:headers (parse/parse-head "GET / HTTP/1.1\r\nFoo : bar"))))
  ;; OWS on both sides of the value is trimmed
  (is (= {"x-y" "z"}
         (:headers (parse/parse-head "GET / HTTP/1.1\r\nX-Y:   z  "))))
  ;; H.7 — tchar specials are valid name chars; name is lowercased
  (is (= {"x-custom_header!" "v"}
         (:headers (parse/parse-head "GET / HTTP/1.1\r\nX-Custom_Header!: v"))))
  ;; H.7 — a non-tchar name is dropped from the map (frame-body turns it into 400)
  (is (= {}
         (:headers (parse/parse-head "GET / HTTP/1.1\r\nX@Y: v")))))

;; H.8 — the request line is exactly method SP target SP version: one space
;; between three non-empty tokens, a token (tchar) method, and an HTTP/d.d version
(deftest parse-head-strict-request-line
  (is (nil? (parse/parse-head "GET  / HTTP/1.1")))          ; two spaces
  (is (nil? (parse/parse-head " GET / HTTP/1.1")))          ; leading space
  (is (nil? (parse/parse-head "GET / HTTP/1.1 ")))          ; trailing space
  (is (nil? (parse/parse-head "GET / HTTP/1.1 extra")))     ; four tokens
  (is (nil? (parse/parse-head "GET /")))                    ; two tokens
  (is (nil? (parse/parse-head "GET\t/ HTTP/1.1")))          ; tab is not the separator
  (is (nil? (parse/parse-head "G@T / HTTP/1.1")))           ; method is not a token
  (is (nil? (parse/parse-head "GET / HTTP/1")))             ; malformed version
  (is (nil? (parse/parse-head "GET / http/1.1")))           ; HTTP-name is case-sensitive
  (is (nil? (parse/parse-head "GET / HTTP/1.1x")))          ; trailing junk on the version
  ;; well-formed requests, including a method the server doesn't route and an
  ;; unsupported-but-well-formed version (frame-body answers that one 505)
  (is (= "PATCH" (:method (parse/parse-head "PATCH /x?y=1 HTTP/1.0"))))
  (is (= "/x?y=1" (:path (parse/parse-head "PATCH /x?y=1 HTTP/1.0"))))
  (is (= "HTTP/9.9" (:version (parse/parse-head "GET / HTTP/9.9")))))

;; H.8 — head-level rejections: a header line with no colon (including an
;; obs-fold continuation) is 400, and a well-formed but unsupported HTTP version
;; is 505, checked after the structural rules (a malformed header still wins 400)
(deftest frame-body-h8-rules
  (is (= {:reject 400} (parse/frame-body "GET / HTTP/1.1\r\nbogus-line")))
  (is (= {:reject 400} (parse/frame-body "GET / HTTP/1.1\r\nX-A: 1\r\n continued")))
  (is (= {:reject 400} (parse/frame-body "GET / HTTP/1.1\r\nX-A: 1\r\n\tcontinued: x")))
  (is (= {:reject 505} (parse/frame-body "GET / HTTP/9.9\r\nHost: x")))
  (is (= {:reject 505} (parse/frame-body "GET / HTTP/2.0")))
  (is (= {:reject 400} (parse/frame-body "GET / HTTP/2.0\r\nbogus-line")))
  (is (= {:length 0}   (parse/frame-body "GET / HTTP/1.0\r\nHost: x")))
  (is (= {:length 0}   (parse/frame-body "GET / HTTP/1.1\r\nHost: x"))))

(deftest connection-tokens
  ;; H.10: Connection is a comma-separated token list, case-insensitive, and
  ;; repeated Connection lines combine (RFC 9110 §5.3, §7.6.1)
  (is (= #{"close" "te"} (parse/connection-tokens "GET / HTTP/1.1\r\nConnection: close, TE")))
  (is (= #{"keep-alive"} (parse/connection-tokens "GET / HTTP/1.0\r\nConnection: Keep-Alive")))
  (is (= #{"keep-alive" "close"}
         (parse/connection-tokens "GET / HTTP/1.1\r\nConnection: close\r\nHost: x\r\nconnection:keep-alive")))
  (is (= #{"upgrade"} (parse/connection-tokens "GET / HTTP/1.1\r\nConnection: ,, Upgrade ,")))
  (is (= #{} (parse/connection-tokens "GET / HTTP/1.1\r\nHost: x"))))

(let [{:keys [fail error]} (run-tests 'plumeria.parse-test)]
  (when (pos? (+ fail error)) (System/exit 1)))
