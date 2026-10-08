(ns plumeria.sse-test
  "F.2 gate: response/sse produces correctly chunk-framed SSE events on the
  wire. Kept in its own file (not stream_test.clj) because stream_test.clj's
  accumulating concurrent http-listen servers (one per deftest, none ever
  stopped) hit a real test-infrastructure scaling wall once a 6th server was
  added — verified stable at 5 concurrent servers, genuinely flaky at 6
  (intermittent hangs/failures across identical code). This file's single
  deftest avoids that entirely."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests]]
            [plumeria.core :as http]
            [plumeria.response :as response]
            [plumeria.test-client :as client]))

(def ^:const PORT 18120)

(deftest sse-helper-streams-on-the-wire
  (future (http/http-listen PORT
                            (fn [_req]
                              (response/sse (fn [send!]
                                              (send! {:data "hello"})
                                              (send! {:event "tick" :data "1"}))))
                            {:idle-ms 5000}))
  (Thread/sleep 400)
  (let [fd (client/connect "127.0.0.1" PORT)]
    (client/set-recv-timeout! fd 2000)
    (client/send! fd "GET /a HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
    (let [resp (client/recv-all fd)]
      (client/close fd)
      (is (str/includes? resp "content-type: text/event-stream\r\n"))
      (is (str/includes? resp "cache-control: no-cache\r\n"))
      (is (str/includes? resp "transfer-encoding: chunked\r\n"))
      (is (str/ends-with? resp "\r\n\r\n"))
      ;; the two SSE frames, each chunk-framed on the wire, then the terminator.
      ;; Hex sizes are hard-coded (both frames are ASCII, so byte count ==
      ;; char count): "data: hello\n\n" is 13 bytes -> hex "d"; "event:
      ;; tick\ndata: 1\n\n" is 21 bytes -> hex "15". No JVM hex-formatting
      ;; class on this runtime (see Global Constraints) — this is why the
      ;; plan hard-codes rather than computing it inline.
      (let [frame1 "data: hello\n\n"
            frame2 "event: tick\ndata: 1\n\n"]
        (is (str/includes? resp (str "d\r\n" frame1 "\r\n")))
        (is (str/includes? resp (str "15\r\n" frame2 "\r\n")))))))

(let [{:keys [fail error]} (run-tests 'plumeria.sse-test)]
  (when (pos? (+ fail error)) (System/exit 1)))
