(ns plumeria.response-equiv-test
  "P.5: the renderer's fast paths must answer exactly what the 6e3bf09
  renderer (plumeria.response-reference) answered: render-bytes, render-head,
  dropped-headers, body-kind and close-body!, over generated responses with
  unsafe names and values, case-only duplicates, framing names, sequential
  values, numbers and keywords."
  (:require [clojure.test :refer [deftest is run-tests]]
            [plumeria.response :as response]
            [plumeria.response-reference :as ref]))

(defn- rng [seed]
  (let [s (atom seed)]
    (fn [n]
      (swap! s (fn [x] (mod (+ (* x 1103515245) 12345) 2147483648)))
      (mod (quot @s 16) n))))

(defn- pick [r v] (nth v (r (count v))))

(def ^:private names
  ["Content-Type" "content-type" "CONTENT-TYPE" :content-type :X-A "X-A" "x-a"
   "Content-Length" "content-length" "Transfer-Encoding" "Connection" :connection
   "Set-Cookie" "Cache-Control" "Bad Name" "" "X:Y" "Xé" "a!#$%&'*+-.^_`|~z" "ETag"])

(def ^:private values
  ["text/plain" "" " " "a\r\nX-Injected: 1" "a\nb" "a\rb" "a\u0000b" "a\tb" "a\u007fb"
   "été" "13" "chunked" "close" "keep-alive" 42 0 -1 3.5 :kw nil
   ["a=1" "b=2"] ["ok" "bad\r\n"] [] ["x"] '("l1" "l2")])

(def ^:private statuses [200 201 204 304 101 404 500 299 nil 199 100])

(def ^:private bodies
  [nil "" "Hello, World!" "héllo ☃" 42 {:a 1} :kw])

(defn- gen-headers [r]
  (let [k (r 5)]
    (case (r 6)
      0 nil
      1 {}
      (into {} (repeatedly k (fn [] [(pick r names) (pick r values)]))))))

(defn- gen-resp [r]
  (let [b (pick r bodies)
        b (if (zero? (r 8)) (.getBytes (str "bytes" (r 100)) "UTF-8") b)]
    (cond-> {:headers (gen-headers r) :body b}
      (pos? (r 6)) (assoc :status (pick r statuses)))))

(defn- answer [f] (try (let [x (f)] (if (bytes? x) (vec x) x)) (catch Throwable t [::threw (class t)])))

(deftest renderer-matches-the-reference
  (let [r (rng 20261111)]
    (dotimes [i 20000]
      (let [resp (gen-resp r)
            conn (pick r ["keep-alive" "close"])
            head? (zero? (r 3))
            framing (pick r [:chunked :close 0 13])]
        (doseq [[label f g] [["render-bytes" #(ref/render-bytes resp conn head?) #(response/render-bytes resp conn head?)]
                             ["render-head" #(ref/render-head resp conn framing) #(response/render-head resp conn framing)]
                             ["dropped-headers" #(ref/dropped-headers (:headers resp)) #(response/dropped-headers (:headers resp))]
                             ["body-kind" #(ref/body-kind (:body resp)) #(response/body-kind (:body resp))]
                             ["close-body!" #(ref/close-body! (:body resp)) #(response/close-body! (:body resp))]]]
          (let [want (answer f) got (answer g)]
            (when (not= want got)
              (is (= want got) (str label " " i " " (pr-str resp conn head? framing))))))))))

(deftest a-bare-string-response-matches
  (doseq [s ["" "x" "héllo"] conn ["keep-alive" "close"] head? [false true]]
    (is (= (vec (ref/render-bytes s conn head?)) (vec (response/render-bytes s conn head?))))))

(deftest stream-and-file-bodies-keep-their-kind
  (is (= :stream (response/body-kind (java.io.ByteArrayInputStream. (byte-array 1)))))
  (is (= :stream (response/body-kind ["a" "b"])))
  (is (= :file (response/body-kind (java.io.File. "/tmp"))))
  (is (= :file (response/body-kind (response/file-range (java.io.File. "/tmp") 0 1)))))

(let [{:keys [fail error]} (run-tests 'plumeria.response-equiv-test)]
  (when (pos? (+ fail error)) (System/exit 1)))
