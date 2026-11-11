(ns plumeria.conn-equiv-test
  "P.5: head-terminator, rewritten for speed, must find what the 6b6a258
  version found, at every start offset, for arrays of CR, LF, ASCII, control
  and high (negative) bytes."
  (:require [clojure.test :refer [deftest is run-tests]]
            [plumeria.conn :as conn]))

(def ^:private ht @#'conn/head-terminator)

;; the 6b6a258 head-terminator, verbatim apart from its name
(defn- reference-head-terminator
  [ba start]
  (let [n (alength ba) CR 13 LF 10]
    (loop [i start]
      (if (> i (- n 2))
        nil
        (let [b (aget ba i)]
          (cond
            (and (= b CR) (< (+ i 3) n)
                 (= (aget ba (+ i 1)) LF) (= (aget ba (+ i 2)) CR) (= (aget ba (+ i 3)) LF))
            [i 4 true]
            (and (= b CR) (< (+ i 2) n)
                 (= (aget ba (+ i 1)) LF) (= (aget ba (+ i 2)) LF))
            [i 3 false]
            (and (= b LF) (< (+ i 2) n)
                 (= (aget ba (+ i 1)) CR) (= (aget ba (+ i 2)) LF))
            [i 3 false]
            (and (= b LF) (= (aget ba (+ i 1)) LF))
            [i 2 false]
            :else (recur (inc i))))))))

(def ^:private alphabet [13 10 13 10 13 10 65 97 32 58 9 12 11 0 14 127 -1 -61 -128 -87])

(deftest head-terminator-matches-the-reference
  (let [s (atom 99991)
        r (fn [n] (swap! s (fn [x] (mod (+ (* x 1103515245) 12345) 2147483648))) (mod (quot @s 16) n))]
    (dotimes [i 20000]
      (let [len (r 24)
            ba  (byte-array (map (fn [_] (nth alphabet (r (count alphabet)))) (range len)))
            start (if (pos? len) (r (inc len)) 0)
            want (reference-head-terminator ba start)
            got  (ht ba start)]
        (when (not= want got)
          (is (= want got) (pr-str i (vec ba) start)))))))

(let [{:keys [fail error]} (run-tests 'plumeria.conn-equiv-test)]
  (when (pos? (+ fail error)) (System/exit 1)))
