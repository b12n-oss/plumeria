(ns plumeria.websocket-test
  "F.6: WebSocket upgrade with Ring 1.11 listeners."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing run-tests]]
            [jolt.fibers :as fib]
            [plumeria.core :as http]
            [plumeria.test-client :as client]
            [plumeria.tls :as tls]
            [ring.websocket.protocols :as wp]))
(require '[plumeria.websocket :as ws])

(defn hex [^bytes b] (apply str (map #(format "%02x" (bit-and 0xff %)) b)))
(defn utf8 [s] (.getBytes ^String s "UTF-8"))

(deftest sha1-vectors
  (is (= "da39a3ee5e6b4b0d3255bfef95601890afd80709" (hex (ws/sha1 (byte-array 0)))))
  (is (= "a9993e364706816aba3e25717850c26c9cd0d89d" (hex (ws/sha1 (utf8 "abc")))))
  ;; two blocks
  (is (= "84983e441c3bd26ebaae4aa1f95129e5e54670f1"
         (hex (ws/sha1 (utf8 "abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq")))))
  ;; 55, 56 and 64 bytes straddle the padding boundary
  (is (= "c1c8bbdc22796e28c0e15163d20899b65621d65a" (hex (ws/sha1 (utf8 (apply str (repeat 55 "a")))))))
  (is (= "c2db330f6083854c99d4b5bfb6e8f29f201be699" (hex (ws/sha1 (utf8 (apply str (repeat 56 "a")))))))
  (is (= "0098ba824b5c16427bd7a1122a5a442a25ec644d" (hex (ws/sha1 (utf8 (apply str (repeat 64 "a"))))))))

(deftest accept-token-matches-rfc-6455
  (is (= "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=" (ws/accept-token "dGhlIHNhbXBsZSBub25jZQ=="))))

(deftest key-validation
  (is (ws/valid-key? "dGhlIHNhbXBsZSBub25jZQ=="))
  (is (not (ws/valid-key? nil)))
  (is (not (ws/valid-key? "")))
  (is (not (ws/valid-key? "aGk=")))                          ; 2 bytes
  (is (not (ws/valid-key? "dGhlIHNhbXBsZSBub25jZQ")))        ; no padding
  (is (not (ws/valid-key? "dGhlIHNhbXBsZSBub25jZQ=!"))))

(deftest frame-headers
  (let [h (fn [n] (let [f (ws/encode-frame 2 (byte-array n))] (vec (map #(bit-and 0xff %) (take 10 f)))))]
    (is (= [0x82 125] (subvec (h 125) 0 2)))
    (is (= [0x82 126 0 126] (subvec (h 126) 0 4)))
    (is (= [0x82 126 0xff 0xff] (subvec (h 65535) 0 4)))
    (is (= [0x82 127 0 0 0 0 0 1 0 0] (h 65536)))
    (is (= (+ 10 65536) (alength (ws/encode-frame 2 (byte-array 65536)))))
    (is (= [0x81 2 104 105] (mapv #(bit-and 0xff %) (ws/encode-frame 1 (utf8 "hi")))))))

(deftest utf8-validation
  (is (ws/valid-utf8? (utf8 "héllo €𝄞")))
  (is (ws/valid-utf8? (byte-array 0)))
  (doseq [bad [[0xc0 0xaf]                ; overlong /
               [0xe0 0x80 0xaf]           ; overlong
               [0xed 0xa0 0x80]           ; a surrogate
               [0xf4 0x90 0x80 0x80]      ; past U+10FFFF
               [0xe2 0x82]                ; truncated
               [0x80]                     ; lone continuation
               [0xff]]]
    (is (not (ws/valid-utf8? (byte-array (map unchecked-byte bad)))) (str bad))))

(def good-req
  {:request-method :get :protocol "HTTP/1.1"
   :headers {"upgrade" "websocket" "connection" "keep-alive, Upgrade"
             "sec-websocket-version" "13" "sec-websocket-key" "dGhlIHNhbXBsZSBub25jZQ=="}})

(deftest upgrade-detection
  (is (= :ok (ws/upgrade? good-req)))
  (is (= :ok (ws/upgrade? (assoc-in good-req [:headers "upgrade"] "WebSocket"))))
  (is (= :bad-version (ws/upgrade? (assoc-in good-req [:headers "sec-websocket-version"] "8"))))
  (is (nil? (ws/upgrade? (assoc good-req :request-method :post))))
  (is (nil? (ws/upgrade? (assoc good-req :protocol "HTTP/1.0"))))
  (is (nil? (ws/upgrade? (assoc-in good-req [:headers "connection"] "keep-alive"))))
  (is (nil? (ws/upgrade? (update good-req :headers dissoc "upgrade"))))
  (is (nil? (ws/upgrade? (assoc-in good-req [:headers "sec-websocket-key"] "short"))))
  (is (nil? (ws/upgrade? (assoc-in good-req [:headers "content-length"] "5"))))
  (is (nil? (ws/upgrade? (assoc-in good-req [:headers "transfer-encoding"] "chunked")))))


;; ---- over the wire ------------------------------------------------------------

(defn wait-for [f ms]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop [] (cond (f) true (> (System/currentTimeMillis) end) false :else (do (Thread/sleep 5) (recur))))))

(defn recorder
  "A map listener that records every event in `evs` and echoes messages."
  [evs & [extra]]
  (merge {:on-open    (fn [s] (swap! evs conj [:open]))
          :on-message (fn [s m] (swap! evs conj [:message m]) (wp/-send s m))
          :on-pong    (fn [s d] (swap! evs conj [:pong]))
          :on-error   (fn [s e] (swap! evs conj [:error (.getMessage ^Throwable e)]))
          :on-close   (fn [s c r] (swap! evs conj [:close c r]))}
         extra))

(defn serve [listener & [opts]]
  (http/run-server (fn [req] (if (= "/plain" (:uri req))
                               {:status 200 :body "plain"}
                               (merge {:ring.websocket/listener listener}
                                      (when (= "/proto" (:uri req)) {:ring.websocket/protocol "chat"}))))
                   (merge {:port 0} opts)))

(defn closes [evs] (filter #(= :close (first %)) @evs))
(defn text [^bytes b] (String. b "UTF-8"))

(deftest handshake-and-echo
  (let [evs (atom []) h (serve (recorder evs))]
    (try
      (let [[s in w head] (client/ws-open (:port h) "/")]
        (is (str/starts-with? head "http/1.1 101"))
        (is (= "s3pplmbitxaq9kygzzhzrbk+xoo=" (client/head-value head "sec-websocket-accept")))
        (is (= "websocket" (client/head-value head "upgrade")))
        (w (client/ws-frame 1 (utf8 "hello")))
        (let [f (client/ws-read in)] (is (= [1 "hello" false] [(:op f) (text (:payload f)) (:masked f)])))
        (w (client/ws-frame 2 (byte-array [1 2 3])))
        (let [f (client/ws-read in)] (is (= [2 [1 2 3]] [(:op f) (vec (:payload f))])))
        (w (client/ws-frame 8 (byte-array [3 (unchecked-byte 0xe8)])))   ; 1000
        (is (= 1000 (client/ws-close-code (client/ws-read in))))
        (is (wait-for #(seq (closes evs)) 2000))
        (is (= [[:close 1000 ""]] (closes evs)))
        (is (= [:open] (first @evs)))
        (is (= [:message "hello"] (second @evs)))
        (is (instance? java.nio.ByteBuffer (second (nth @evs 2))))
        (client/close s))
      (finally ((:stop h))))))

(deftest bytes-sent-with-the-handshake-are-kept
  (let [evs (atom []) h (serve (recorder evs))]
    (try
      (let [[s in] (client/open (:port h)) w (client/socket-writer s)
            hs (utf8 (client/ws-request "/")) fr (client/ws-frame 1 (utf8 "early"))
            both (byte-array (+ (alength hs) (alength fr)))]
        (System/arraycopy hs 0 both 0 (alength hs))
        (System/arraycopy fr 0 both (alength hs) (alength fr))
        (w both)
        (is (str/starts-with? (client/read-head in) "http/1.1 101"))
        (is (= "early" (text (:payload (client/ws-read in)))))
        (client/close s))
      (finally ((:stop h))))))

(deftest fragments-reassemble-with-a-ping-between
  (let [evs (atom []) h (serve (recorder evs))]
    (try
      (let [[s in w] (client/ws-open (:port h) "/")]
        (w (client/ws-frame 1 (utf8 "hel") {:fin false}))
        (w (client/ws-frame 9 (utf8 "p")))
        (let [f (client/ws-read in)] (is (= [10 "p"] [(:op f) (text (:payload f))])))
        (w (client/ws-frame 0 (utf8 "lo")))
        (is (= "hello" (text (:payload (client/ws-read in)))))
        (w (client/ws-frame 10 (utf8 "x")))                     ; an unsolicited pong
        (is (wait-for #(some #{[:pong]} @evs) 2000))
        (client/close s))
      (finally ((:stop h))))))

(deftest protocol-violations-close-with-the-rfc-codes
  (doseq [[why frames code opts]
          [["unmasked" [(client/ws-frame 1 (utf8 "x") {:mask false})] 1002 nil]
           ["a continuation with nothing to continue" [(client/ws-frame 0 (utf8 "x"))] 1002 nil]
           ["a new message inside a fragmented one" [(client/ws-frame 1 (utf8 "a") {:fin false})
                                                     (client/ws-frame 1 (utf8 "b"))] 1002 nil]
           ["a fragmented ping" [(client/ws-frame 9 (utf8 "x") {:fin false})] 1002 nil]
           ["an unknown opcode" [(client/ws-frame 3 (utf8 "x"))] 1002 nil]
           ["invalid UTF-8" [(client/ws-frame 1 (byte-array [(unchecked-byte 0xc0) (unchecked-byte 0xaf)]))] 1007 nil]
           ["a frame over :max-frame, refused from its header"
            [(client/ws-frame 2 (byte-array 0) {:len 5000000000})] 1009 {:websocket {:max-frame 1000}}]
           ["a message over :max-message across fragments"
            [(client/ws-frame 2 (byte-array 600) {:fin false}) (client/ws-frame 0 (byte-array 600))]
            1009 {:websocket {:max-message 1000}}]
           ["a bad close code" [(client/ws-frame 8 (byte-array [3 (unchecked-byte 0xed)]))] 1002 nil]]]
    (testing why
      (let [evs (atom []) h (serve (recorder evs) opts)]
        (try
          (let [[s in w] (client/ws-open (:port h) "/")]
            (doseq [f frames] (w f))
            (let [f (client/ws-read in)]
              (is (= 8 (:op f)))
              (is (= code (client/ws-close-code f))))
            (is (wait-for #(seq (closes evs)) 2000))
            (is (= code (second (first (closes evs)))))
            (client/close s))
          (finally ((:stop h))))))))

(deftest server-close-and-a-send-from-another-fiber
  (let [evs (atom []) sock (promise)
        h (serve (recorder evs {:on-open (fn [s] (deliver sock s))}))]
    (try
      (let [[s in w] (client/ws-open (:port h) "/")
            ws @sock]
        (let [done (promise)]
          (fib/spawn (fn [] (try (wp/-send ws "from elsewhere") (deliver done true)
                                 (catch Throwable e (deliver done e)))))
          (is (true? (deref done 5000 :hung))))
        (is (= "from elsewhere" (text (:payload (client/ws-read in)))))
        (is (true? (wp/-open? ws)))
        (wp/-close ws 4000 "bye")
        (let [f (client/ws-read in)]
          (is (= [8 4000] [(:op f) (client/ws-close-code f)]))
          (is (= "bye" (String. ^bytes (:payload f) 2 3 "UTF-8"))))
        (is (false? (wp/-open? ws)))
        (is (thrown? java.io.IOException (wp/-send ws "late")))
        (let [failed (promise)]
          (wp/-send-async ws "late" #(deliver failed :ok) #(deliver failed %))
          (is (instance? java.io.IOException (deref failed 2000 nil))))
        (w (client/ws-frame 8 (byte-array [(unchecked-byte 0x0f) (unchecked-byte 0xa0)])))  ; the client's answer
        (is (wait-for #(seq (closes evs)) 2000))
        (is (= [[:close 4000 "bye"]] (closes evs)))
        (client/close s))
      (finally ((:stop h))))))

(deftest concurrent-senders-never-interleave
  (let [sock (promise)
        h (serve {:on-open (fn [s] (deliver sock s))})]
    (try
      (let [[s in] (client/ws-open (:port h) "/")
            ws @sock
            fs (doall (for [t (range 8)]
                        (let [done (promise)]
                          (fib/spawn (fn [] (try (dotimes [_ 50]
                                                   (wp/-send ws (apply str (repeat 3000 (char (+ 65 t))))))
                                                 (deliver done true)
                                                 (catch Throwable e (deliver done e)))))
                          done)))
            ;; read while they send: 1.2 MB is more than the socket buffers hold
            got (doall (repeatedly 400 #(client/ws-read in)))]
        (is (every? true? (map #(deref % 5000 :hung) fs)))
        (let [got got]
          (is (every? #(= 1 (:op %)) got))
          (is (every? #(let [t (text (:payload %))] (and (= 3000 (count t)) (apply = t))) got))
          (is (= 50 (count (filter #(= \A (first (text (:payload %)))) got)))))
        (client/close s))
      (finally ((:stop h))))))

(deftest an-idle-peer-is-pinged-then-closed
  (let [evs (atom []) h (serve (recorder evs) {:websocket {:ping-ms 150}})]
    (try
      (let [[s in] (client/ws-open (:port h) "/")]
        (let [f (client/ws-read in)] (is (= 9 (:op f))))         ; a ping after 150 ms
        (let [f (client/ws-read in)] (is (= [8 1001] [(:op f) (client/ws-close-code f)])))
        (is (wait-for #(seq (closes evs)) 2000))
        (is (= 1006 (second (first (closes evs)))))
        (client/close s))
      (finally ((:stop h))))))

(deftest a-peer-that-answers-pings-stays-open
  (let [evs (atom []) h (serve (recorder evs) {:websocket {:ping-ms 100}})]
    (try
      (let [[s in w] (client/ws-open (:port h) "/")]
        (dotimes [_ 4]
          (let [f (client/ws-read in)]
            (is (= 9 (:op f)))
            (w (client/ws-frame 10 (:payload f)))))
        (is (empty? (closes evs)))
        (client/close s))
      (finally ((:stop h))))))

(deftest stop-says-going-away
  (let [evs (atom []) h (serve (recorder evs) {:websocket {:close-ms 200}})]
    (let [[s in] (client/ws-open (:port h) "/")
          _ (is (wait-for #(seq @evs) 2000))
          t0 (System/currentTimeMillis)
          stopped (future ((:stop h)))]
      (let [f (client/ws-read in)] (is (= [8 1001] [(:op f) (client/ws-close-code f)])))
      (is (true? (deref stopped 3000 :hung)))
      (is (< (- (System/currentTimeMillis) t0) 2000))
      (is (= 1001 (second (first (closes evs)))))
      (client/close s))))

(deftest a-throwing-listener-gets-on-error-and-1011
  (let [evs (atom []) h (serve (recorder evs {:on-message (fn [s m] (throw (ex-info "boom" {})))}))]
    (try
      (let [[s in w] (client/ws-open (:port h) "/")]
        (w (client/ws-frame 1 (utf8 "x")))
        (is (= 1011 (client/ws-close-code (client/ws-read in))))
        (is (wait-for #(seq (closes evs)) 2000))
        (is (some #{[:error "boom"]} @evs))
        (is (= [[:close 1011 "internal error"]] (closes evs)))
        (client/close s))
      (finally ((:stop h))))))

(deftest on-close-runs-once-even-when-it-throws
  (let [calls (atom 0) reported (atom [])
        h (serve {:on-close (fn [s c r] (swap! calls inc) (throw (ex-info "close boom" {})))}
                 {:on-error (fn [e] (swap! reported conj (:type e)))})]
    (try
      (let [[s in w] (client/ws-open (:port h) "/")]
        (w (client/ws-frame 8 (byte-array [3 (unchecked-byte 0xe8)])))
        (client/ws-read in)
        (is (wait-for #(some #{:websocket-threw} @reported) 2000))
        (Thread/sleep 100)
        (is (= 1 @calls))
        (client/close s))
      (finally ((:stop h))))))

(deftest a-peer-that-vanishes-gets-1006
  (let [evs (atom []) h (serve (recorder evs))]
    (try
      (let [[s] (client/ws-open (:port h) "/")]
        (is (wait-for #(seq @evs) 2000))
        (client/close s)
        (is (wait-for #(seq (closes evs)) 2000))
        (is (= [[:close 1006 ""]] (closes evs))))
      (finally ((:stop h))))))

(deftest not-a-handshake-gets-400-and-a-bad-version-426
  (let [evs (atom []) h (serve (recorder evs))]
    (try
      (let [[s in] (client/open (:port h))]
        (client/send! s "GET / HTTP/1.1\r\nHost: x\r\n\r\n")
        (is (= 400 (:status (client/read-response in))))
        (client/close s))
      (let [[s in] (client/open (:port h))]
        (client/send! s (str/replace (client/ws-request "/") "Version: 13" "Version: 8"))
        (let [r (client/read-response in)]
          (is (= 426 (:status r)))
          (is (= "13" (client/head-value (:head r) "sec-websocket-version"))))
        (client/close s))
      (is (empty? @evs))
      (finally ((:stop h))))))

(deftest a-plain-answer-to-a-handshake-is-a-plain-response
  (let [h (serve {})]
    (try
      (let [[s in] (client/open (:port h))]
        (client/send! s (client/ws-request "/plain"))
        (let [r (client/read-response in)]
          (is (= 200 (:status r)))
          (is (= "plain" (text (:body r)))))
        (client/close s))
      (finally ((:stop h))))))

(deftest the-subprotocol-is-answered
  (let [h (serve {})]
    (try
      (let [[s _ _ head] (client/ws-open (:port h) "/proto" "Sec-WebSocket-Protocol: chat, superchat")]
        (is (= "chat" (client/head-value head "sec-websocket-protocol")))
        (client/close s))
      (finally ((:stop h))))))

(def tls-dir (str (or (System/getenv "JOLT_PWD") (System/getProperty "user.dir")) "/test/resources/tls/"))

(deftest wss-over-tls
  (let [evs (atom []) ssl0 (tls/open-ssl-count)
        h (serve (recorder evs) {:tls {:certs [{:cert (str tls-dir "a-cert.pem") :key (str tls-dir "a-key.pem")}]}})]
    (try
      (let [[c in] (client/tls-open (:port h) "a.test")
            w (fn [^bytes b] ((requiring-resolve 'plumeria.socket/write!) c b))]
        (client/tls-send! c (client/ws-request "/"))
        (is (str/starts-with? (client/read-head in) "http/1.1 101"))
        (w (client/ws-frame 1 (utf8 "secure")))
        (is (= "secure" (text (:payload (client/ws-read in)))))
        (w (client/ws-frame 8 (byte-array [3 (unchecked-byte 0xe8)])))
        (is (= 1000 (client/ws-close-code (client/ws-read in))))
        (client/tls-close c))
      (finally ((:stop h))))
    (is (wait-for #(= ssl0 (tls/open-ssl-count)) 3000))))


;; ---- review fixes (F.6 final review) -------------------------------------------

(deftest a-ping-while-the-servers-close-is-out-is-not-an-error
  (let [evs (atom []) sock (promise)
        h (serve (recorder evs {:on-open (fn [s] (deliver sock s))}))]
    (try
      (let [[s in w] (client/ws-open (:port h) "/")]
        (wp/-close @sock 4000 "bye")
        (is (= 8 (:op (client/ws-read in))))
        (w (client/ws-frame 9 (utf8 "p")))                     ; allowed before the peer's close
        (w (client/ws-frame 8 (byte-array [(unchecked-byte 0x0f) (unchecked-byte 0xa0)])))
        (is (wait-for #(seq (closes evs)) 2000))
        (is (= [[:close 4000 "bye"]] (closes evs)))
        (is (not-any? #(= :error (first %)) @evs))
        (client/close s))
      (finally ((:stop h))))))

(deftest a-frame-split-by-a-pause-is-not-misread
  (let [evs (atom []) h (serve (recorder evs) {:websocket {:ping-ms 300}})]
    (try
      (let [[s in w] (client/ws-open (:port h) "/")
            f (client/ws-frame 1 (utf8 "split"))]
        (w (java.util.Arrays/copyOfRange f 0 2))
        (Thread/sleep 450)                                       ; past :ping-ms, inside 2x
        (w (java.util.Arrays/copyOfRange f 2 (alength f)))
        ;; the server may ping during the pause; skip pings to the echo
        (let [f (first (drop-while #(and % (= 9 (:op %))) (repeatedly #(client/ws-read in))))]
          (is (= [1 "split"] [(:op f) (some-> (:payload f) text)])))
        (is (empty? (closes evs)))
        (client/close s))
      (finally ((:stop h))))))

(deftest a-peer-stalled-mid-frame-is-closed-not-misread
  (let [evs (atom []) h (serve (recorder evs) {:websocket {:ping-ms 150}})]
    (try
      (let [[s in w] (client/ws-open (:port h) "/")
            f (client/ws-frame 1 (utf8 "never finished"))]
        (w (java.util.Arrays/copyOfRange f 0 3))
        (let [ops (map :op (take-while some? (repeatedly 4 #(client/ws-read in))))
              close (first (filter #(= 8 (:op %)) (take-while some? (repeatedly 1 #(client/ws-read in)))))]
          (is (not-any? #{1} ops)))
        (is (wait-for #(seq (closes evs)) 3000))
        (is (= 1006 (second (first (closes evs)))))
        (client/close s))
      (finally ((:stop h))))))

(deftest stop-is-prompt-with-a-stalled-peer
  (let [sock (promise)
        h (serve {:on-open (fn [s] (deliver sock s)
                             (fib/spawn (fn [] (try (dotimes [_ 2000] (wp/-send s (apply str (repeat 8000 \x))))
                                                    (catch Throwable _ nil)))))}
                 {:write-ms 6000})]
    (let [[s] (client/ws-open (:port h) "/")]                  ; never reads
      @sock
      (Thread/sleep 300)                                         ; the sender is parked on a full buffer
      (let [t0 (System/currentTimeMillis)]
        ((:stop h) 500)
        (is (< (- (System/currentTimeMillis) t0) 2500)))
      (client/close s))))

(deftest an-upgrade-during-stop-is-refused
  (let [gate (promise) entered (promise)
        h (serve nil)
        h (do ((:stop h)) (http/run-server (fn [req] (deliver entered true) @gate
                                              {:ring.websocket/listener {}})
                                            {:port 0 :drain-ms 2000}))]
    (let [[s in] (client/open (:port h))]
      (client/send! s (client/ws-request "/"))
      @entered
      (let [stopped (future ((:stop h)))]
        (Thread/sleep 100)
        (deliver gate true)
        (is (= 503 (:status (client/read-response in))))
        (is (true? (deref stopped 3000 :hung))))
      (client/close s))))

(deftest send-async-keeps-order
  (let [sock (promise) h (serve {:on-open (fn [s] (deliver sock s))})]
    (try
      (let [[s in] (client/ws-open (:port h) "/")]
        (dotimes [i 300] (wp/-send-async @sock (str i) (fn []) (fn [_])))
        (is (= (map str (range 300)) (map #(text (:payload %)) (repeatedly 300 #(client/ws-read in)))))
        (client/close s))
      (finally ((:stop h))))))

(deftest a-long-close-reason-is-cut-on-a-character
  (let [b (#'ws/close-payload 1000 (apply str (repeat 70 "é")))]
    (is (<= (alength b) 125))
    (is (ws/valid-utf8? (java.util.Arrays/copyOfRange b 2 (alength b))))))

(deftest a-subprotocol-cannot-inject-headers
  (let [h (http/run-server (fn [_] {:ring.websocket/listener {}
                                    :ring.websocket/protocol "chat\r\nX-Evil: 1"})
                           {:port 0})]
    (try
      (let [[s _ _ head] (client/ws-open (:port h) "/")]
        (is (nil? (client/head-value head "x-evil")))
        (client/close s))
      (finally ((:stop h))))))

(deftest a-throwing-listener-is-reported-too
  (let [reported (atom [])
        h (serve {:on-message (fn [s m] (throw (ex-info "boom" {})))}
                 {:on-error (fn [e] (swap! reported conj (:type e)))})]
    (try
      (let [[s in w] (client/ws-open (:port h) "/")]
        (w (client/ws-frame 1 (utf8 "x")))
        (client/ws-read in)
        (is (wait-for #(some #{:websocket-threw} @reported) 2000))
        (client/close s))
      (finally ((:stop h))))))

(require '[jolt.ffi :as ffi])
(ffi/defcfn ssl-key-update "SSL_key_update" [:pointer :int] :int)

(deftest wss-records-stay-in-order-under-key-updates
  ;; the server writes a KeyUpdate from inside SSL_read while other fibers
  ;; send; its records must reach the wire in the order they were encrypted
  (let [sock (promise)
        h (serve {:on-open (fn [s] (deliver sock s))}
                 {:tls {:certs [{:cert (str tls-dir "a-cert.pem") :key (str tls-dir "a-key.pem")}]}})]
    (try
      (let [[c in] (client/tls-open (:port h) "a.test")
            w (fn [^bytes b] ((requiring-resolve 'plumeria.socket/write!) c b))]
        (client/tls-send! c (client/ws-request "/"))
        (is (str/starts-with? (client/read-head in) "http/1.1 101"))
        (let [ws @sock
              senders (doall (for [t (range 4)]
                               (let [d (promise)]
                                 (fib/spawn (fn [] (try (dotimes [_ 150] (wp/-send ws (apply str (repeat 2000 (char (+ 65 t))))))
                                                        (catch Throwable _ nil))
                                              (deliver d true)))
                                 d)))
              updater (fib/spawn (fn [] (dotimes [_ 150]
                                          (ssl-key-update (:ssl c) 1)   ; 1: update requested
                                          (w (client/ws-frame 10 (byte-array 0)))
                                          (Thread/sleep 1))))
              got (doall (take-while some? (repeatedly 600 #(client/ws-read in))))]
          (run! #(deref % 5000 :hung) senders)
          (is (= 600 (count got)))
          (is (every? #(and (= 1 (:op %)) (= 2000 (alength ^bytes (:payload %)))) got)))
        (client/tls-close c))
      (finally ((:stop h))))))

(let [{:keys [fail error]} (run-tests 'plumeria.websocket-test)]
  (shutdown-agents)
  (System/exit (if (pos? (+ fail error)) 1 0)))
