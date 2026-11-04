(ns plumeria.parse-test
  "P3.T1 gate: the pure HTTP request parser."
  (:require [clojure.test :refer [deftest is run-tests]]
            [clojure.string :as str]
            [plumeria.parse :as parse]))

(deftest parses-request
  (let [r (parse/request "GET /hi HTTP/1.1\r\nHost: x\r\nContent-Length: 3\r\n\r\nabc")]
    (is (= {:request-method :get :uri "/hi" :query-string nil :protocol "HTTP/1.1"
            :headers {"host" "x" "content-length" "3"}}
           (dissoc r :body)))
    (is (= "abc" (slurp (:body r)))))
  (let [r (parse/request "GET / HTTP/1.1\r\n\r\n")]
    (is (= {:request-method :get :uri "/" :query-string nil :protocol "HTTP/1.1" :headers {}}
           (dissoc r :body)))
    (is (= "" (slurp (:body r)))))
  (is (nil? (parse/request "garbage")))
  (is (= {"x-t" "12: 00"}
         (:headers (parse/request "GET / HTTP/1.1\r\nX-T: 12: 00\r\n\r\n"))))
  (is (= {"host" "x"}
         (:headers (parse/request "GET / HTTP/1.1\r\nbogus-line\r\nHost: x\r\n\r\n")))))

(deftest parses-head-without-body
  (is (= {:request-method :post :uri "/x" :query-string nil :protocol "HTTP/1.1"
          :headers {"content-length" "5"}}
         (parse/parse-head "POST /x HTTP/1.1\r\nContent-Length: 5")))
  (is (= {:request-method :get :uri "/" :query-string nil :protocol "HTTP/1.1" :headers {}}
         (parse/parse-head "GET / HTTP/1.1")))
  (is (nil? (parse/parse-head "garbage"))))

(deftest parse-head-ring-keys
  (let [p (parse/parse-head "POST /a/b?x=1&y=2 HTTP/1.1\r\nHost: h\r\nX-A: 1\r\nx-a: 2")]
    (is (= :post (:request-method p)))
    (is (= "/a/b" (:uri p)))
    (is (= "x=1&y=2" (:query-string p)))
    (is (= "HTTP/1.1" (:protocol p)))
    (is (= "1,2" (get-in p [:headers "x-a"])))          ; repeated lines joined in order
    (is (= "h" (get-in p [:headers "host"]))))
  (is (= :purge (:request-method (parse/parse-head "PURGE / HTTP/1.1")))))

(deftest split-target-cases
  (is (= ["/a" nil]       (parse/split-target "/a")))
  (is (= ["/a" ""]        (parse/split-target "/a?")))
  (is (= ["/a" "b=1?c"]   (parse/split-target "/a?b=1?c")))      ; Review Focus 1
  (is (= ["/x" "y"]       (parse/split-target "http://h:8080/x?y")))
  (is (= ["/" nil]        (parse/split-target "HTTP://h")))
  (is (= ["/" "x"]        (parse/split-target "?x")))
  (is (= ["*" nil]        (parse/split-target "*"))))

(deftest server-name-cases
  (is (= "localhost" (parse/server-name nil)))
  (is (= "localhost" (parse/server-name "")))
  (is (= "example.com" (parse/server-name "example.com:8080")))
  (is (= "example.com" (parse/server-name "example.com")))
  (is (= "[::1]" (parse/server-name "[::1]:8080"))))

(deftest request-body-is-a-stream
  (let [r (parse/request "POST / HTTP/1.1\r\nContent-Length: 3\r\n\r\nabc")]
    (is (instance? java.io.InputStream (:body r)))
    (is (= "abc" (slurp (:body r))))))

(deftest frame-body-rfc-rules
  (is (= {:length 0}   (parse/frame-body "GET / HTTP/1.1\r\nHost: x")))
  (is (= {:length 5}   (parse/frame-body "POST / HTTP/1.1\r\nContent-Length: 5")))
  (is (= {:length 5}   (parse/frame-body "POST / HTTP/1.1\r\nContent-Length:  5")))   ; OWS-trimmed
  (is (= {:length 3}   (parse/frame-body "POST / HTTP/1.1\r\ncontent-length: 3")))    ; case-insensitive
  (is (= {:reject 400} (parse/frame-body "POST / HTTP/1.1\r\nContent-Length: abc")))
  (is (= {:reject 400} (parse/frame-body "POST / HTTP/1.1\r\nContent-Length: -5")))
  (is (= {:reject 400} (parse/frame-body "POST / HTTP/1.1\r\nContent-Length: 5 x")))
  (is (= {:reject 400} (parse/frame-body "POST / HTTP/1.1\r\nContent-Length: 5\r\nContent-Length: 6")))
  (is (= {:chunked true} (parse/frame-body "POST / HTTP/1.1\r\nTransfer-Encoding: chunked")))
  (is (= {:reject 400} (parse/frame-body "POST / HTTP/1.1\r\nTransfer-Encoding: chunked\r\nContent-Length: 5")))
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
  (is (= :patch (:request-method (parse/parse-head "PATCH /x?y=1 HTTP/1.0"))))
  (is (= "/x" (:uri (parse/parse-head "PATCH /x?y=1 HTTP/1.0"))))
  (is (= "y=1" (:query-string (parse/parse-head "PATCH /x?y=1 HTTP/1.0"))))
  (is (= "HTTP/9.9" (:protocol (parse/parse-head "GET / HTTP/9.9")))))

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

(deftest expects-continue
  (let [req (fn [proto v] {:protocol proto :headers (if v {"expect" v} {})})]
    (is (true? (parse/expects-continue? (req "HTTP/1.1" "100-continue"))))
    (is (true? (parse/expects-continue? (req "HTTP/1.1" " 100-Continue "))))
    (is (true? (parse/expects-continue? (req "HTTP/1.1" "foo,100-continue"))))
    (is (false? (parse/expects-continue? (req "HTTP/1.0" "100-continue"))))
    (is (false? (parse/expects-continue? (req "HTTP/1.1" "200-ok"))))
    (is (false? (parse/expects-continue? (req "HTTP/1.1" nil))))))

(deftest connection-tokens
  ;; H.10: Connection is a comma-separated token list, case-insensitive, and
  ;; repeated Connection lines combine (RFC 9110 §5.3, §7.6.1)
  (is (= #{"close" "te"} (parse/connection-tokens "GET / HTTP/1.1\r\nConnection: close, TE")))
  (is (= #{"keep-alive"} (parse/connection-tokens "GET / HTTP/1.0\r\nConnection: Keep-Alive")))
  (is (= #{"keep-alive" "close"}
         (parse/connection-tokens "GET / HTTP/1.1\r\nConnection: close\r\nHost: x\r\nconnection:keep-alive")))
  (is (= #{"upgrade"} (parse/connection-tokens "GET / HTTP/1.1\r\nConnection: ,, Upgrade ,")))
  (is (= #{} (parse/connection-tokens "GET / HTTP/1.1\r\nHost: x"))))

(deftest frame-body-transfer-encoding
  (let [fb (fn [& lines] (parse/frame-body (str/join "\r\n" (cons "POST / HTTP/1.1" lines))))]
    (is (= {:chunked true} (fb "Transfer-Encoding: chunked")))
    (is (= {:chunked true} (fb "Transfer-Encoding: Chunked")))          ; case-insensitive
    (is (= {:chunked true} (fb "Transfer-Encoding:  chunked ")))        ; OWS
    (is (= {:reject 400}  (fb "Transfer-Encoding: chunked" "Content-Length: 5")))
    (is (= {:reject 400}  (fb "Content-Length: 5" "Transfer-Encoding: chunked")))
    (is (= {:reject 400}  (parse/frame-body "POST / HTTP/1.0\r\nTransfer-Encoding: chunked")))
    (is (= {:reject 400}  (fb "Transfer-Encoding: ")))                  ; empty list
    (is (= {:reject 400}  (fb "Transfer-Encoding: chunked,")))          ; empty element
    (is (= {:reject 400}  (fb "Transfer-Encoding: , chunked")))
    (is (= {:reject 400}  (fb "Transfer-Encoding: gzip")))              ; last isn't chunked
    (is (= {:reject 400}  (fb "Transfer-Encoding: chunked, gzip")))
    (is (= {:reject 400}  (fb "Transfer-Encoding: chunked, chunked")))  ; chunked twice
    (is (= {:reject 400}  (fb "Transfer-Encoding: chunked" "Transfer-Encoding: chunked")))
    (is (= {:reject 501}  (fb "Transfer-Encoding: gzip, chunked")))     ; another coding first
    (is (= {:reject 501}  (fb "Transfer-Encoding: gzip" "Transfer-Encoding: chunked")))))

(deftest frame-body-trims-only-ows
  ;; OWS is SP/HTAB (RFC 9110 §5.6.3); a VT/FF/FS around a coding or a length
  ;; must not vanish, or a front proxy and plumeria frame the body differently
  (doseq [v [(str "chunked" (char 11)) (str (char 11) "chunked") (str "chunked" (char 12))
             (str "chunked" (char 28)) "chu nked"]]
    (is (= {:reject 400} (parse/frame-body (str "POST / HTTP/1.1\r\nTransfer-Encoding: " v)))
        (pr-str v)))
  (is (= {:reject 400} (parse/frame-body (str "POST / HTTP/1.1\r\nContent-Length: 5" (char 11)))))
  (is (= {:chunked true} (parse/frame-body "POST / HTTP/1.1\r\nTransfer-Encoding: \tchunked\t")))
  (is (= {:length 5} (parse/frame-body "POST / HTTP/1.1\r\nContent-Length: \t5 "))))

;; P.3 pins: the loop rewrites of ows-trim, bare-eol? and split-target must
;; answer exactly as the regex/nth versions did
(deftest ows-trim-edges
  (is (= "" (get-in (parse/parse-head "GET / HTTP/1.1\r\nX: \t ") [:headers "x"])))
  (is (= "a\u000Bb" (get-in (parse/parse-head "GET / HTTP/1.1\r\nX:  a\u000Bb\t") [:headers "x"]))))

(deftest bare-cr-at-end-rejects
  (is (= {:reject 400} (parse/frame-body "GET / HTTP/1.1\r\nHost: x\r"))))

(deftest absolute-form-any-case
  (is (= ["/p" "q"] (parse/split-target "HtTpS://h/p?q")))
  (is (= ["/" nil] (parse/split-target "HTTP://h"))))

;; P.3: analyze is one pass over the head answering what the three views do
(deftest analyze-agrees-with-the-views
  (doseq [h ["GET / HTTP/1.1\r\nHost: x"
             "POST /a?b HTTP/1.1\r\nContent-Length: 5\r\nConnection: close"
             "POST / HTTP/1.1\r\nTransfer-Encoding: gzip, chunked"
             "POST / HTTP/1.0\r\nTransfer-Encoding: chunked"
             "GET / HTTP/2.0\r\nHost: x"
             "GET  / HTTP/1.1"
             ""
             "GET / HTTP/1.1\r\nBad Name: x"
             "GET / HTTP/1.1\r\nX: a\nY: b"
             "GET / HTTP/1.1\r\nContent-Length: 1\r\nContent-Length: 1"
             "GET / HTTP/1.0\r\nConnection: Keep-Alive, Foo\r\nConnection: ,TE"]]
    (let [a (parse/analyze h)]
      (is (= (parse/parse-head h) (:request a)) h)
      (is (= (parse/frame-body h) (:framing a)) h)
      (is (= (parse/connection-tokens h) (:connection a)) h))))

(deftest analyze-repeated-connection-lines-close
  (is (contains? (:connection (parse/analyze "GET / HTTP/1.1\r\nConnection: keep-alive\r\nConnection: close"))
                 "close")))

;; final review: connection-tokens never needed a request line, so a head with
;; none answers #{} as before analyze; and SP before a Unicode line terminator
;; is inner whitespace now (the old regex's $ stripped it), pinned on purpose
(deftest connection-tokens-without-a-request-line
  (is (= #{} (parse/connection-tokens "\r\n"))))

(deftest ows-before-a-unicode-line-terminator-is-kept
  (is (= "a \u0085" (get-in (parse/parse-head "GET / HTTP/1.1\r\nX: a \u0085") [:headers "x"])))
  (is (= "a  " (get-in (parse/parse-head "GET / HTTP/1.1\r\nX: a  ") [:headers "x"]))))

(let [{:keys [fail error]} (run-tests 'plumeria.parse-test)]
  (when (pos? (+ fail error)) (System/exit 1)))
