(ns plumeria.parse-equiv-test
  "P.5: analyze rewritten as one index scan must answer exactly what the
  6b6a258 parser (plumeria.parse-reference) answered, for any head. The heads
  are generated from fragments chosen around the parser's rules: case, OWS and
  other whitespace, bare CR/LF, empty and colon-less lines, repeated
  Content-Length / Transfer-Encoding / Connection lines, trailing CRLFs."
  (:require [clojure.test :refer [deftest is run-tests]]
            [plumeria.parse :as parse]
            [plumeria.parse-reference :as ref]))

(def ^:private request-lines
  ["GET / HTTP/1.1" "GET /plaintext HTTP/1.0" "POST /a?b=1 HTTP/1.1" "PUT /x? HTTP/1.1"
   "get /p HTTP/1.1" "GET http://h/p?q HTTP/1.1" "GET HTTPS://h HTTP/1.1"
   "OPTIONS * HTTP/1.1" "GET  / HTTP/1.1" "GET / HTTP/2.0" "GET / HTTP/1.1 " "GET /"
   "G@T / HTTP/1.1" "" "GET / http/1.1" "GET /é HTTP/1.1" "DELETE /a%20b HTTP/1.0"])

(def ^:private names
  ["Host" "host" "Content-Length" "content-length" "CONTENT-LENGTH" "Transfer-Encoding"
   "transfer-encoding" "Connection" "connection" "CONNECTION" "Expect" "X-A" "x-a"
   "User-Agent" "Accept" "Bad Name" "" "Xé" "X\tY" "a!#$%&'*+-.^_`|~z"])

(def ^:private seps [":" ": " ":  " ":\t" " :" ":\u000b" "::"])

(def ^:private values
  ["" "x" "5" " 5 " "05" "-1" "1 2" "99999999999999999999" "chunked" "Chunked"
   "gzip, chunked" "chunked, chunked" "chunked," ",chunked" "gzip" "Keep-Alive" "close"
   "close, TE" " ,TE, " "Keep-Alive, Foo" "a\u000bb" "\u000bchunked" "5\u000b"
   "a\nb" "a\rb" "a \u0085" "a  " "\t" "100-continue" "127.0.0.1:8081" "[::1]:80"
   "a,b,,c" "ApacheBench/2.3" "*/*" "été"])

(def ^:private odd-lines ["obs fold" " continued" "\tx" ":v" "" "noColon"])

(def ^:private joins ["\r\n" "\r\n" "\r\n" "\r\n" "\r\n" "\r\n" "\n" "\r" "\r\n\r\n"])

(def ^:private tails ["" "" "" "\r\n" "\r\n\r\n" "\r" "\n"])

(defn- rng
  "A seeded LCG, so a failing head is reproducible from its index."
  [seed]
  (let [s (atom seed)]
    (fn [n]
      (swap! s (fn [x] (mod (+ (* x 6364136223846793005) 1442695040888963407) 9223372036854775807)))
      (mod (quot @s 65536) n))))

(defn- pick [r v] (nth v (r (count v))))

(defn- gen-head [r]
  (let [k (r 7)
        lines (for [_ (range k)]
                (if (zero? (r 8))
                  (pick r odd-lines)
                  (str (pick r names) (pick r seps) (pick r values))))]
    (str (pick r request-lines)
         (apply str (map (fn [l] (str (pick r joins) l)) lines))
         (pick r tails))))

(defn- answer [f h] (try (f h) (catch Throwable _ ::threw)))

(deftest analyze-matches-the-reference-parser
  (let [r (rng 20261111)
        n 20000
        checked (atom 0)]
    (dotimes [i n]
      (let [h (gen-head r)
            want (answer ref/analyze h)]
        (when-not (= ::threw want)
          (swap! checked inc)
          (let [got (answer parse/analyze h)]
            (when (not= want got)
              (is (= want got) (pr-str i h)))))))
    ;; the reference throws only for a head of nothing but CRLFs (no first line)
    (is (< (* 0.9 n) @checked) (str @checked " of " n " compared"))))

(deftest views-match-the-reference-parser
  (let [r (rng 7)]
    (dotimes [i 5000]
      (let [h (gen-head r)]
        (doseq [[f g] [[ref/parse-head parse/parse-head]
                       [ref/frame-body parse/frame-body]
                       [ref/connection-tokens parse/connection-tokens]]]
          (let [want (answer f h)]
            (when-not (= ::threw want)
              (let [got (answer g h)]
                (when (not= want got) (is (= want got) (pr-str i h)))))))))))

(def ^:private host-parts
  ["example.com" "127.0.0.1" "[::1]" "[::1" "::1" "a" "" " " "\t" ":" "::" ":80"
   "8080" ":8080" ":x" "x:" "]" "[" "\u00e9" "\n" "\u000b" "a:b" "0" "9" ":9" "443" ":65535"])

(deftest server-name-matches-the-reference
  (let [r (rng 42)]
    (is (= (ref/server-name nil) (parse/server-name nil)))
    (dotimes [i 20000]
      (let [h (apply str (repeatedly (inc (r 4)) #(pick r host-parts)))
            want (answer ref/server-name h)
            got (answer parse/server-name h)]
        (when (not= want got) (is (= want got) (pr-str i h)))))))

(deftest head-of-only-crlfs-has-no-request
  ;; the reference threw here (str/split left no first line); a missing
  ;; request line is a nil :request, which the connection answers 400
  (is (nil? (:request (parse/analyze "\r\n"))))
  (is (nil? (:request (parse/analyze "\r\n\r\n")))))

(let [{:keys [fail error]} (run-tests 'plumeria.parse-equiv-test)]
  (when (pos? (+ fail error)) (System/exit 1)))
