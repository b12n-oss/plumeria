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

(deftest large-body-across-many-fills-keeps-the-overrun
  ;; 100 chunks of 1000 bytes; the body is 64 500 bytes, so the 65th chunk
  ;; overruns by 500 and those 500 plus the rest must be readable next
  (let [chunk  (fn [i] (byte-array (repeat 1000 (unchecked-byte i))))
        chunks (map chunk (range 100))
        r      (conn/reader (apply fake chunks))
        body   (conn/read-body! r 64500 100000)]
    (is (= 64500 (alength body)))
    (is (= (unchecked-byte 0) (aget body 0)))
    (is (= (unchecked-byte 64) (aget body 64499)))
    (let [rest (conn/read-body! r 35500 100000)]
      (is (= 35500 (alength rest)))
      (is (= (unchecked-byte 64) (aget rest 0)) "the overrun's first byte")
      (is (= (unchecked-byte 99) (aget rest 35499))))
    (is (= :eof (conn/read-body! r 1 100000)))))

(deftest body-buffer-grows-with-the-bytes-received
  ;; a Content-Length is a claim: the buffer starts at 64 KB and doubles as
  ;; bytes arrive, so an idle client that only sent a header reserves 64 KB,
  ;; not :max-body
  (let [grow #'conn/grown-capacity]
    (is (= 131072 (grow 65536 65537 10000000)) "doubles")
    (is (= 500000 (grow 65536 500000 10000000)) "or jumps to what a big chunk needs")
    (is (= 70000 (grow 65536 65537 70000)) "never past n")))

(deftest body-grows-to-exactly-n
  (let [r    (conn/reader (fake (byte-array (repeat 50000 (unchecked-byte 1)))
                                (byte-array (repeat 50000 (unchecked-byte 2)))))
        body (conn/read-body! r 100000 200000)]
    (is (= 100000 (alength body)))
    (is (= (unchecked-byte 1) (aget body 49999)))
    (is (= (unchecked-byte 2) (aget body 50000)))
    (is (= :eof (conn/read-body! r 1 200000)))))

(deftest body-exactly-buffered-takes-the-fast-path
  (let [r (conn/reader (fake (b "G / H\r\n\r\nabc") (b "NEXT")))]
    (conn/read-head! r 8192)
    (is (= "abc" (s (conn/read-body! r 3 8192))))
    (is (= "NEXT" (s (conn/read-body! r 4 8192))))))

(deftest zero-length-body-does-not-fill
  (let [calls (atom 0)
        r     (conn/reader (fn [] (swap! calls inc) :eof))]
    (is (= 0 (alength (conn/read-body! r 0 8192))))
    (is (= 0 @calls))))

(deftest timeout-mid-body-is-timeout
  (let [fills (atom [(b "G / H\r\n\r\nab") :timeout])
        r     (conn/reader (fn [] (let [f (first @fills)] (swap! fills subvec 1) (or f :eof))))]
    (conn/read-head! r 8192)
    (is (= :timeout (conn/read-body! r 5 8192)))))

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

;; H.16: a head that arrives whole, terminator and all, is held to max-head too
(deftest head-whole-past-max-head
  (let [head "GET / HTTP/1.1\r\nX: aaaa"                                  ; 24 bytes
        n    (count head)]
    (is (= :too-large (conn/read-head! (conn/reader (fake (b (str head "\r\n\r\n")))) (dec n))))
    (is (= head (s (conn/read-head! (conn/reader (fake (b (str head "\r\n\r\n")))) n)))
        "exactly max-head is accepted")
    (is (= :too-large (conn/read-head! (conn/reader (fake (b (str head "\n\n")))) (dec n)))
        "the size check comes before the bare-LF terminator check")))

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

;; a per-read window (F.12) times each fill from its own start; :read-ms 0
;; has no time left, so the fill answers :timeout without touching the socket
(deftest from-client-read-ms-window
  (is (= :timeout ((:fill (conn/from-client :fake-client (atom {:read-ms 0})))))))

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

(def ^:private chunked-wire "5\r\nhello\r\n3;x=y\r\nabc\r\n0\r\nX-T: 1\r\n\r\nNEXT")

(deftest chunked-split-at-every-byte
  (let [all (b chunked-wire)]
    (doseq [i (range 1 (alength all))]
      (let [r (conn/reader (fake (java.util.Arrays/copyOfRange all 0 i)
                                 (java.util.Arrays/copyOfRange all i (alength all))))]
        (is (= "helloabc" (s (conn/read-chunked! r 1024))) (str "split at " i))
        (is (= "NEXT" (s (conn/read-body! r 4 1024))) (str "leftover, split at " i))))))

(defn- chunked [wire & [max-body]]
  (let [r (conn/reader (fake (b wire)))]
    (conn/read-chunked! r (or max-body 1024))))

(deftest chunked-sizes
  (is (= "0123456789" (s (chunked "A\r\n0123456789\r\n0\r\n\r\n"))))
  (is (= "0123456789" (s (chunked "a\r\n0123456789\r\n0\r\n\r\n"))))
  (is (= "hello"      (s (chunked "000005\r\nhello\r\n0\r\n\r\n"))))
  (is (= ""           (s (chunked "0\r\n\r\n"))))
  (is (= :too-large   (chunked "ffffffffffffffffffff\r\n")))          ; absurd size, no overflow
  (is (= :too-large   (chunked "11\r\n" 16)))                          ; 17 > 16
  (is (= :too-large   (chunked "8\r\naaaaaaaa\r\n8\r\nbbbbbbbb\r\n1\r\nc\r\n0\r\n\r\n" 16)))
  (is (= :bad (chunked "\r\nhello\r\n0\r\n\r\n")))                     ; empty size
  (is (= :bad (chunked "g\r\n")))
  (is (= :bad (chunked "5 \r\nhello\r\n0\r\n\r\n")))                   ; space before CRLF
  (is (= :bad (chunked "3\nabc\r\n0\r\n\r\n")))                        ; bare LF
  (is (= :bad (chunked "3\rabc\r\n0\r\n\r\n")))                        ; bare CR
  (is (= :bad (chunked "3\r\nabcX\r\n0\r\n\r\n"))))                    ; no CRLF after data

(deftest chunked-line-limit
  (let [ext (fn [n] (apply str (repeat n "a")))]
    (is (= "x" (s (chunked (str "1;" (ext 4094) "\r\nx\r\n0\r\n\r\n")))))   ; 4096-byte line ok
    (is (= :bad (chunked (str "1;" (ext 4095) "\r\nx\r\n0\r\n\r\n"))))      ; 4097 bytes
    (is (= :bad (chunked (str "1;" (ext 5000)))))))                         ; no CRLF yet, then :eof

(deftest chunked-count-limit
  ;; max-body 1048576 -> limit 16384 data chunks
  (let [ok  (str (apply str (repeat 16384 "1\r\nx\r\n")) "0\r\n\r\n")
        bad (str (apply str (repeat 16385 "1\r\nx\r\n")) "0\r\n\r\n")
        t0  (System/currentTimeMillis)
        out (chunked ok 1048576)
        ms  (- (System/currentTimeMillis) t0)]
    (println "chunked-count-limit: 16384 one-byte chunks in" ms "ms")
    (is (bytes? out))
    (is (= 16384 (when (bytes? out) (alength out))))
    (is (< ms 3000) (str "16384 one-byte chunks took " ms " ms"))
    (is (= :too-large (chunked bad 1048576)))))

(deftest chunked-overhead-limit
  ;; max-body 100: 17 one-byte chunks with 4000-byte extensions are 68119 wire
  ;; bytes > 100 + 65536, while only 17 bytes decode
  (let [one (str "1;" (apply str (repeat 4000 "a")) "\r\nx\r\n")]
    (is (= :too-large (chunked (str (apply str (repeat 17 one)) "0\r\n\r\n") 100)))
    (is (= 16 (let [r (chunked (str (apply str (repeat 16 one)) "0\r\n\r\n") 100)]
                (when (bytes? r) (alength r)))))))

(deftest chunked-trailers
  (is (= "hi" (s (chunked "2\r\nhi\r\n0\r\nX-A: 1\r\nX-B: 2\r\n\r\n"))))
  (doseq [t ["Content-Length: 5" "transfer-encoding: chunked" "Host: x" "Connection: close"
             "Trailer: x" "Upgrade: h2c" "Expect: 100-continue" "Bogus" ": v" "X@Y: v"]]
    (is (= :bad (chunked (str "2\r\nhi\r\n0\r\n" t "\r\n\r\n"))) t))
  (is (= :trailers-too-large
         (chunked (str "2\r\nhi\r\n0\r\nX-A: " (apply str (repeat 9000 "a")) "\r\n\r\n")))))

(deftest chunked-fill-outcomes
  (is (= :eof (chunked "5\r\nhel")))                                    ; peer closed mid-chunk
  (let [r (conn/reader (let [n (atom 0)]
                         (fn [] (if (= 1 (swap! n inc)) (b "5\r\nhel") :timeout))))]
    (is (= :timeout (conn/read-chunked! r 1024)))))

(deftest read-body-releases-the-buffer
  ;; a 200 KB body over 4 KB fills: once read, the reader holds only what's
  ;; left, not a copy of the whole body until the next request
  (let [body   (byte-array 204800 (byte 97))
        chunks (map byte-array (partition-all 4096 (concat (seq (b "P / HTTP/1.1\r\n\r\n")) (seq body))))
        r      (conn/reader (apply fake chunks))]
    (conn/read-head! r 8192)
    (is (= 204800 (alength (conn/read-body! r 204800 1048576))))
    (is (zero? (alength @(:buf r))) "nothing left: the buffer is released"))
  (let [big (apply str (repeat 100000 "a"))
        r   (conn/reader (fake (b (str "P / HTTP/1.1\r\n\r\n" big "NEXT"))))]
    (conn/read-head! r 8192)
    (conn/read-body! r 100000 1048576)
    (is (< (alength @(:buf r)) 65536) "a large consumed prefix is dropped")
    (is (= "NEXT" (s (conn/read-body! r 4 8192))))))

;; ---- streamed request bodies (F.12) ----------------------------------------
(defn- stream-of [fill framing & [opts]]
  (let [r (conn/reader fill)]
    [r (conn/body-stream r framing (merge {:max-body 1024 :on-first-read (fn [])} opts))]))

(defn- drain-stream
  "Read `in` 3 bytes at a time until -1; the bytes read."
  [^java.io.InputStream in]
  (let [out (java.io.ByteArrayOutputStream.) buf (byte-array 3)]
    (loop []
      (let [n (.read in buf 0 3)]
        (when (pos? n) (.write out buf 0 n) (recur))))
    (.toByteArray out)))

(defn- throws-io? [f]
  (try (f) false (catch java.io.IOException _ true)))

(deftest body-stream-length-split-at-every-byte
  (let [all (b "hello worldNEXT")]
    (doseq [i (range 1 (alength all))]
      (let [[r {:keys [stream state]}]
            (stream-of (fake (java.util.Arrays/copyOfRange all 0 i)
                             (java.util.Arrays/copyOfRange all i (alength all)))
                       {:length 11})
            buf (byte-array 3)]
        (is (= "hello world" (s (drain-stream stream))) (str "split at " i))
        (is (= [-1 -1] [(.read stream buf 0 3) (.read stream buf 0 3)]))
        (is (:done? @state))
        (is (= "NEXT" (s (conn/read-body! r 4 1024))) (str "leftover, split at " i))))))

(deftest body-stream-chunked-split-at-every-byte
  (let [all (b chunked-wire)]
    (doseq [i (range 1 (alength all))]
      (let [[r {:keys [stream state]}]
            (stream-of (fake (java.util.Arrays/copyOfRange all 0 i)
                             (java.util.Arrays/copyOfRange all i (alength all)))
                       {:chunked true})]
        (is (= "helloabc" (s (drain-stream stream))) (str "split at " i))
        (is (= -1 (.read stream (byte-array 3) 0 3)))
        (is (:done? @state))
        (is (= "NEXT" (s (conn/read-body! r 4 1024))) (str "leftover, split at " i))))))

(deftest body-stream-offset-reads
  (let [[_ {:keys [stream]}] (stream-of (fake (b "0123456789")) {:length 10})
        buf (byte-array 8)]
    (is (= 4 (.read stream buf 2 4)))
    (is (= [0 0] [(aget buf 0) (aget buf 1)]))
    (is (= "0123" (String. buf 2 4 "UTF-8")))))

(deftest body-stream-single-byte-reads
  (let [[_ {:keys [stream]}] (stream-of (fake (byte-array (map unchecked-byte [200 0 255]))) {:length 3})]
    (is (= [200 0 255 -1] (vec (repeatedly 4 #(.read stream)))))))

(deftest body-stream-one-arity-read
  (let [[_ {:keys [stream]}] (stream-of (fake (b "abc")) {:length 3})]
    (is (pos? (.read stream (byte-array 4))))))

(deftest body-stream-zero-len
  (let [[_ {:keys [stream]}] (stream-of (fake (b "abc")) {:length 3})]
    (is (= 0 (.read stream (byte-array 4) 0 0)))
    (is (= "abc" (s (drain-stream stream))))))

(deftest body-stream-failures
  (doseq [[label fill framing opts cause]
          [["bad chunk" (fake (b "zz\r\n")) {:chunked true} nil :bad]
           ["eof mid-body" (fake (b "abc")) {:length 10} nil :eof]
           ["timeout" (let [n (atom 0)] (fn [] (if (= 1 (swap! n inc)) (b "abc") :timeout))) {:length 10} nil :timeout]
           ["too large" (fake (b "11\r\naaaaaaaaaaaaaaaaa\r\n0\r\n\r\n")) {:chunked true} {:max-body 16} :too-large]
           ["trailers" (fake (b (str "2\r\nhi\r\n0\r\nX-A: " (apply str (repeat 9000 "a")) "\r\n\r\n")))
            {:chunked true} nil :trailers-too-large]]]
    (let [[_ {:keys [stream state]}] (stream-of fill framing opts)]
      (is (throws-io? #(drain-stream stream)) label)
      (is (= cause (:failure @state)) label)
      (is (throws-io? #(.read stream)) (str label ", read again")))))

(deftest body-stream-on-first-read-once
  (let [n (atom 0)
        [_ {:keys [stream]}] (stream-of (fake (b "abcdef")) {:length 6} {:on-first-read #(swap! n inc)})]
    (dotimes [_ 3] (.read stream (byte-array 2) 0 2))
    (is (= 1 @n)))
  (let [n (atom 0)]
    (stream-of (fake (b "abc")) {:length 3} {:on-first-read #(swap! n inc)})
    (is (= 0 @n))))

(deftest body-stream-close-and-finish
  (let [fills (atom 0)
        fill  (fn [] (swap! fills inc) (b "abc"))
        [_ {:keys [stream state]}] (stream-of fill {:length 10})]
    (.close stream)
    (is (:closed? @state))
    (is (throws-io? #(.read stream)))
    (is (= 0 @fills) "close never reads the socket"))
  (let [[_ body] (stream-of (fake (b "abc")) {:length 3})]
    (conn/finish! body)
    (is (throws-io? #(.read (:stream body))))))

(deftest body-stream-drain
  (let [[r body] (stream-of (fake (b (str (apply str (repeat 100 "x")) "NEXT"))) {:length 100})]
    (is (true? (conn/drain! body {:limit 65536})))
    (is (:done? @(:state body)))
    (is (= "NEXT" (s (conn/read-body! r 4 1024)))))
  (let [[_ body] (stream-of (fake (byte-array 100000)) {:length 100000})]
    (is (false? (conn/drain! body {:limit 65536}))))
  (let [[_ body] (stream-of (fake (byte-array 65536)) {:length 65536})]
    (is (true? (conn/drain! body {:limit 65536})) "exactly the limit is drained"))
  (let [[_ body] (stream-of (fake (b "abcde")) {:length 5})]
    (conn/finish! body)
    (is (true? (conn/drain! body {:limit 65536})))))

(deftest body-stream-bounds-checked-before-reading
  ;; an off/len past the array throws before any body byte is consumed
  (let [[_ body] (stream-of (fake (b "abcdefgh")) {:length 8})
        in (:stream body)]
    (is (try (.read in (byte-array 4) 0 8) false
             (catch IndexOutOfBoundsException _ true)))
    (is (not (:done? @(:state body))))
    (is (= "abcdefgh" (s (drain-stream in))) "nothing was lost")))

(let [{:keys [fail error]} (run-tests 'plumeria.conn-test)]
  (System/exit (if (pos? (+ fail error)) 1 0)))
