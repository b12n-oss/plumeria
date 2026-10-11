(ns plumeria.conn-test
  (:require [clojure.test :refer [deftest is run-tests]]
            [plumeria.conn :as conn]))

(defn- b [s] (.getBytes s "UTF-8"))
(defn- s [ba] (String. ba "UTF-8"))
(defn- fake
  "A fill fn yielding the given byte-array chunks in order, then :eof."
  [& chunks]
  (let [remaining (atom (vec chunks))]
    (fn [] (if (seq @remaining)
             (let [c (first @remaining)] (swap! remaining subvec 1) c)
             :eof))))

(deftest head-in-one-chunk
  (let [r (conn/reader (fake (b "GET / HTTP/1.1\r\nHost: x\r\n\r\nLEFT")))]
    (is (= "GET / HTTP/1.1\r\nHost: x" (s (conn/read-head! r 8192))))))

(deftest head-split-across-chunks
  (let [r (conn/reader (fake (b "GET / HTTP/1.1\r\nHo") (b "st: x\r\n") (b "\r\nBODY")))]
    (is (= "GET / HTTP/1.1\r\nHost: x" (s (conn/read-head! r 8192))))))

(deftest body-follows-head-with-leftover
  (let [r (conn/reader (fake (b "GET / HTTP/1.1\r\n\r\nabcde")))]
    (is (= "GET / HTTP/1.1" (s (conn/read-head! r 8192))))
    (is (= "abc" (s (conn/read-body! r 3 8192))))))            ; leftover "de" stays buffered

(deftest body-split-across-chunks
  (let [r (conn/reader (fake (b "P / HTTP/1.1\r\n\r\nab") (b "cd") (b "ef")))]
    (is (= "P / HTTP/1.1" (s (conn/read-head! r 8192))))
    (is (= "abcdef" (s (conn/read-body! r 6 8192))))))

(deftest binary-body-split-across-many-fills
  ;; every byte value, delivered 7 bytes at a time after the head: framing and
  ;; leftover handling must stay byte-exact across many small fills
  (let [body   (byte-array (map unchecked-byte (range 256)))
        all    (byte-array (concat (seq (b "P / HTTP/1.1\r\n\r\n")) (seq body) (seq (b "NEXT"))))
        chunks (map byte-array (partition-all 7 all))
        r      (conn/reader (apply fake chunks))]
    (is (= "P / HTTP/1.1" (s (conn/read-head! r 8192))))
    (is (= (vec body) (vec (conn/read-body! r 256 8192))))
    (is (= "NEXT" (s (conn/read-body! r 4 8192))))))

(deftest eof-before-full-head
  (let [r (conn/reader (fake (b "GET / HTTP/1.1\r\nno-terminator")))]
    (is (= :eof (conn/read-head! r 8192)))))

(deftest eof-mid-body
  (let [r (conn/reader (fake (b "G / H\r\n\r\nab")))]
    (conn/read-head! r 8192)
    (is (= :eof (conn/read-body! r 5 8192)))))

(deftest head-too-large
  (let [r (conn/reader (fake (b "GET /aaaaaaaaaa HTTP/1.1 no terminator here")))]
    (is (= :too-large (conn/read-head! r 8)))))

(deftest body-too-large
  (let [r (conn/reader (fake (b "G / H\r\n\r\n")))]
    (conn/read-head! r 8192)
    (is (= :too-large (conn/read-body! r 100 10)))))

;; The keep-alive-critical property: after a complete head+body cycle, the
;; buffered leftover becomes the NEXT request. Two pipelined zero-body requests
;; in ONE chunk — the second read-head! must parse from the leftover.
(deftest pipelined-second-request-from-leftover
  (let [r (conn/reader (fake (b "GET /a HTTP/1.1\r\n\r\nGET /b HTTP/1.1\r\n\r\n")))]
    (is (= "GET /a HTTP/1.1" (s (conn/read-head! r 8192))))
    (is (= "" (s (conn/read-body! r 0 8192))))            ; zero-body, buffer preserved
    (is (= "GET /b HTTP/1.1" (s (conn/read-head! r 8192)))))) ; parsed from leftover

;; from-client's 2-arity closes over a window atom; the fill fn is a thunk, so
;; building the reader never touches the socket (no real client is needed).
(deftest from-client-two-arity-builds-reader
  (let [r (conn/from-client :fake-client (atom nil))]
    (is (fn? (:fill r)))
    (is (= [] (vec @(:buf r))))))

;; an expired window answers :timeout without touching the socket: the idle
;; deadline before a request starts, the request deadline after
(deftest from-client-expired-window-is-timeout
  (let [now (conn/now-ms)]
    (is (= :timeout ((:fill (conn/from-client :fake-client
                                              (atom {:idle-until (- now 1) :request-ms 1000 :started-at nil}))))))
    (is (= :timeout ((:fill (conn/from-client :fake-client
                                              (atom {:idle-until (+ now 60000) :request-ms 100
                                                     :started-at (- now 1000)}))))))))

;; deadlines run on the monotonic clock, not the wall clock
(deftest now-ms-is-the-monotonic-clock
  (let [before (quot (System/nanoTime) 1000000)
        t      (conn/now-ms)
        after  (quot (System/nanoTime) 1000000)]
    (is (<= before t after))))

;; buffered? reports pipelined bytes left over in the reader
(deftest buffered-reports-leftover-bytes
  (let [r (conn/reader (let [chunks (atom [(b "GET / HTTP/1.1\r\n\r\nGET /b")])]
                         (fn [] (let [c (first @chunks)] (swap! chunks rest) (or c :eof)))))]
    (is (not (conn/buffered? r)))
    (conn/read-head! r 1024)
    (is (conn/buffered? r))))

(deftest many-pipelined-heads-one-fill
  ;; 2000 pipelined requests in one fill, each with a 1-byte body, then "TAIL"
  (let [one  "P / HTTP/1.1\r\n\r\nx"
        r    (conn/reader (fake (b (str (apply str (repeat 2000 one)) "TAIL"))))
        t0   (System/currentTimeMillis)]
    (dotimes [_ 2000]
      (is (= "P / HTTP/1.1" (s (conn/read-head! r 8192))))
      (is (= "x" (s (conn/read-body! r 1 8192)))))
    (is (conn/buffered? r))
    (is (= "TAIL" (s (conn/read-body! r 4 8192))))
    (is (not (conn/buffered? r)))
    (let [ms (- (System/currentTimeMillis) t0)]
      (println "many-pipelined-heads-one-fill:" ms "ms")
      (is (< ms 2000) (str "2000 pipelined reads took " ms " ms")))))

(let [{:keys [fail error]} (run-tests 'plumeria.conn-test)]
  (System/exit (if (pos? (+ fail error)) 1 0)))
