(ns plumeria.websocket-test
  "F.6: WebSocket upgrade with Ring 1.11 listeners."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing run-tests]]
            [plumeria.websocket :as ws]))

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

(let [{:keys [fail error]} (run-tests 'plumeria.websocket-test)]
  (shutdown-agents)
  (System/exit (if (pos? (+ fail error)) 1 0)))
