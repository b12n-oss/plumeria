(ns plumeria.response-test
  "P3.T2 gate: the pure HTTP/1.1 response renderer."
  (:require [clojure.test :refer [deftest is run-tests]]
            [plumeria.response :as response]
            [clojure.string :as str]))

(deftest renders-map-and-string
  (let [out (response/render {:status 200 :body "hi"})]
    (is (str/includes? out "HTTP/1.1 200 OK\r\n"))
    (is (str/includes? out "content-length: 2\r\n"))
    (is (str/includes? out "connection: close\r\n"))
    (is (str/ends-with? out "\r\n\r\nhi")))
  (let [out (response/render "hi")]
    (is (str/includes? out "HTTP/1.1 200 OK\r\n"))
    (is (str/includes? out "content-length: 2\r\n"))
    (is (str/ends-with? out "\r\n\r\nhi"))))

(deftest content-length-is-utf8-bytes
  (is (str/includes? (response/render {:body "é"}) "content-length: 2\r\n")))

(deftest headers-merge-and-framing-wins
  (is (str/includes? (response/render {:body "x" :headers {"Content-Type" "text/html"}})
                     "content-type: text/html\r\n"))
  (let [out (response/render {:body "x" :headers {"Connection" "keep-alive" "Content-Length" "999"}})]
    (is (str/includes? out "connection: close\r\n"))
    (is (str/includes? out "content-length: 1\r\n"))
    (is (not (str/includes? out "keep-alive"))))
  ; regression: a caller-supplied Transfer-Encoding must not leak alongside
  ; render's Content-Length framing (double-framing bug class, cf. render-head)
  (let [out (response/render {:body "x" :headers {"Transfer-Encoding" "chunked"}})]
    (is (str/includes? out "content-length: 1\r\n"))
    (is (not (str/includes? out "transfer-encoding")))))

(deftest known-status-reason-phrases
  (is (str/includes? (response/render {:status 413 :body ""}) "HTTP/1.1 413 Payload Too Large\r\n"))
  (is (str/includes? (response/render {:status 431 :body ""}) "HTTP/1.1 431 Request Header Fields Too Large\r\n")))

(deftest status-501-reason
  (is (str/includes? (response/render {:status 501 :body ""}) "HTTP/1.1 501 Not Implemented\r\n")))

(deftest server-status-reasons-and-unknown-status
  ;; 408 and 505 are statuses the server itself sends; they rendered as "OK"
  (is (str/includes? (response/render {:status 408 :body ""}) "HTTP/1.1 408 Request Timeout\r\n"))
  (is (str/includes? (response/render {:status 505 :body ""}) "HTTP/1.1 505 HTTP Version Not Supported\r\n"))
  (is (str/includes? (response/render {:status 503 :body ""}) "HTTP/1.1 503 Service Unavailable\r\n"))
  (is (str/starts-with? (response/render {:status 299 :body ""}) "HTTP/1.1 299 \r\n"))
  (is (str/starts-with? (response/render-head {:status 299} "close") "HTTP/1.1 299 \r\n")))

(deftest bodyless-statuses-and-head
  ;; H.9: 1xx, 204 and 304 never carry a body or framing headers
  (doseq [s [204 304 101]]
    (let [out (response/render {:status s :body "stray"
                                :headers {"Content-Length" "5" "Transfer-Encoding" "chunked"}}
                               "keep-alive")]
      (is (str/ends-with? out "connection: keep-alive\r\n\r\n"))
      (is (not (str/includes? out "stray")))
      (is (not (str/includes? out "content-length")))
      (is (not (str/includes? out "transfer-encoding")))))
  ;; a HEAD response keeps GET's headers, Content-Length included, but no body
  (let [out (response/render {:status 200 :body "hello"} "keep-alive" true)]
    (is (str/includes? out "content-length: 5\r\n"))
    (is (str/ends-with? out "\r\n\r\n")))
  ;; a HEAD handler may skip building the body and give its length itself
  (let [out (response/render {:status 200 :headers {"Content-Length" "1234"}} "close" true)]
    (is (str/includes? out "content-length: 1234\r\n"))
    (is (= 1 (count (re-seq #"content-length" out)))))
  ;; ...but outside HEAD, or with a body, the framework's count still wins
  (is (str/includes? (response/render {:status 200 :body "ab" :headers {"Content-Length" "1234"}} "close" true)
                     "content-length: 2\r\n"))
  (is (str/includes? (response/render {:status 200 :headers {"Content-Length" "1234"}} "close")
                     "content-length: 0\r\n"))
  (let [out (response/render-head {:status 304} "close")]
    (is (not (str/includes? out "transfer-encoding")))
    (is (str/ends-with? out "connection: close\r\n\r\n")))
  (is (response/bodyless-status? 204))
  (is (response/bodyless-status? 304))
  (is (response/bodyless-status? 100))
  (is (not (response/bodyless-status? 200)))
  (is (not (response/bodyless-status? 404))))

(deftest unsafe-response-headers-are-dropped
  ;; H.11: a CR, LF or NUL in a header value, or a name that isn't a token,
  ;; would let a handler (or the data it echoes) split the response
  (doseq [out [(response/render {:body "x" :headers {"X-Evil" "a\r\nSet-Cookie: pwned=1"
                                                     "Bad Name" "v"
                                                     "X-Nul" (str "a" (char 0) "b")
                                                     "X-Lf" "a\nb"
                                                     "" "empty"
                                                     "X-Ok" "fine"}})
               (response/render-head {:status 200 :headers {"X-Evil" "a\r\nSet-Cookie: pwned=1"
                                                            "X-Ok" "fine"}}
                                     "close")]]
    (is (not (str/includes? out "pwned")))
    (is (not (str/includes? out "x-evil")))
    (is (not (str/includes? out "bad name")))
    (is (not (str/includes? out "x-nul")))
    (is (not (str/includes? out "x-lf")))
    (is (not (str/includes? out "empty")))
    (is (str/includes? out "x-ok: fine\r\n")))
  ;; a non-string value is rendered with str, and checked after that
  (is (str/includes? (response/render {:body "" :headers {"X-Count" 3}}) "x-count: 3\r\n"))
  ;; a keyword name is used by its name
  (is (str/includes? (response/render {:body "" :headers {:x-kw "v"}}) "x-kw: v\r\n"))
  ;; other control characters are refused too (RFC 9110 §5.5); HTAB is allowed
  (let [out (response/render {:body "" :headers {"X-Bell" (str "a" (char 7)) "X-Del" (str "a" (char 127))
                                                  "X-Tab" "a\tb"}})]
    (is (not (str/includes? out "x-bell")))
    (is (not (str/includes? out "x-del")))
    (is (str/includes? out "x-tab: a\tb\r\n"))))

(deftest render-connection-arity
  (is (str/includes? (response/render {:body "x"} "keep-alive") "connection: keep-alive\r\n"))
  (is (str/includes? (response/render {:body "x"} "close") "connection: close\r\n"))
  (is (str/includes? (response/render {:body "x"}) "connection: close\r\n")))

(deftest json-helper
  (let [out (response/render (response/json {:ok true}))]
    (is (str/includes? out "content-type: application/json\r\n"))
    (is (str/includes? out "\r\n\r\n{\"ok\":true}")))
  (is (= 201 (:status (response/json 201 {:id 1})))))

(deftest chunk-encodes-and-skips-empty
  (is (= "2\r\nhi\r\n" (String. (response/chunk "hi") "UTF-8")))
  (is (= "3\r\nfoo\r\n" (String. (response/chunk "foo") "UTF-8")))
  (is (= "ff\r\n" (subs (String. (response/chunk (apply str (repeat 255 "x"))) "UTF-8") 0 4)))
  (is (= "100\r\n" (subs (String. (response/chunk (apply str (repeat 256 "x"))) "UTF-8") 0 5)))
  (is (nil? (response/chunk "")))
  (is (nil? (response/chunk nil)))
  (is (= "0\r\n\r\n" (String. response/chunk-end "UTF-8"))))

(deftest render-head-emits-chunked-framing
  (let [out (response/render-head {:status 200} "close")]
    (is (str/includes? out "HTTP/1.1 200 OK\r\n"))
    (is (str/includes? out "transfer-encoding: chunked\r\n"))
    (is (str/includes? out "connection: close\r\n"))
    (is (not (str/includes? out "content-length")))
    (is (str/ends-with? out "\r\n\r\n")))
  (let [out (response/render-head {:status 200 :headers {"Content-Type" "text/event-stream"
                                                         "Transfer-Encoding" "identity"}}
                                  "keep-alive")]
    (is (str/includes? out "content-type: text/event-stream\r\n"))
    (is (str/includes? out "transfer-encoding: chunked\r\n"))    ; framework framing wins
    (is (not (str/includes? out "identity")))
    (is (str/includes? out "connection: keep-alive\r\n")))
  (is (str/includes? (response/render-head {:status 404} "close") "HTTP/1.1 404 Not Found\r\n"))
  ; regression: caller-supplied Content-Length is stripped
  (let [out (response/render-head {:status 200 :headers {"Content-Length" "42"}} "close")]
    (is (not (str/includes? out "content-length")))))

(deftest render-head-unchunked-for-a-close-delimited-body
  ;; F.2b: an HTTP/1.0 stream has no framing header at all; closing the
  ;; connection ends the body.
  (let [out (response/render-head {:status 200 :headers {"Transfer-Encoding" "chunked"
                                                         "Content-Length" "42"
                                                         "Content-Type" "text/plain"}}
                                  "close" false)]
    (is (str/includes? out "HTTP/1.1 200 OK\r\n"))
    (is (str/includes? out "connection: close\r\n"))
    (is (str/includes? out "content-type: text/plain\r\n"))
    (is (not (str/includes? out "transfer-encoding")))
    (is (not (str/includes? out "content-length")))
    (is (str/ends-with? out "\r\n\r\n")))
  (is (= (response/render-head {:status 200} "close")
         (response/render-head {:status 200} "close" true))))             ; default stays chunked

(deftest sse-frames-events-and-sets-headers
  (let [calls (atom [])
        resp  (response/sse (fn [send!]
                              (send! {:data "hello"})
                              (send! {:event "tick" :id "1" :data "a\nb"})))]
    (is (= 200 (:status resp)))
    (is (= "text/event-stream" (get (:headers resp) "Content-Type")))
    (is (= "no-cache" (get (:headers resp) "Cache-Control")))
    ((:stream resp) (fn [data] (swap! calls conj data)))
    (is (= "data: hello\n\n" (first @calls)))
    (is (= "event: tick\nid: 1\ndata: a\ndata: b\n\n" (second @calls)))))

(let [{:keys [fail error]} (run-tests 'plumeria.response-test)]
  (when (pos? (+ fail error)) (System/exit 1)))
