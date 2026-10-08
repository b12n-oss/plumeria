(ns plumeria.json-test
  (:require [clojure.test :refer [deftest is run-tests]]
            [plumeria.json :as json]
            [clojure.string :as str]))

(deftest encodes-scalars-and-collections
  (is (= "null" (json/encode nil)))
  (is (= "true" (json/encode true)))
  (is (= "false" (json/encode false)))
  (is (= "42" (json/encode 42)))
  (is (= "3.5" (json/encode 3.5)))
  (is (= "\"hi\"" (json/encode "hi")))
  (is (= "\"a\\\"b\"" (json/encode "a\"b")))            ; quote escaped
  (is (= "\"x\\ny\"" (json/encode "x\ny")))             ; newline escaped
  (is (= "[1,2,3]" (json/encode [1 2 3])))
  (is (= "{\"a\":1}" (json/encode {:a 1})))
  (is (= "{\"k\":\"v\"}" (json/encode {"k" "v"})))
  (let [s (json/encode {:a 1 :b [true nil]})]
    (is (str/includes? s "\"a\":1"))
    (is (str/includes? s "\"b\":[true,null]")))
  (is (thrown? Exception (json/encode (fn []))))
  (is (= "\"\\u0000\"" (json/encode (str (char 0)))))     ; NUL -> \u0000
  (is (= "\"\\u0008\"" (json/encode (str (char 8)))))     ; backspace -> \u0008
  (is (= "\"\\u001f\"" (json/encode (str (char 31)))))    ; unit-sep -> \u001f
  (is (= "\"a\\nb\"" (json/encode "a\nb"))))                ; newline still uses the named \n

(deftest decodes-scalars-and-collections
  (is (= nil (json/decode "null")))
  (is (= true (json/decode "true")))
  (is (= false (json/decode "false")))
  (is (= true (json/decode "  true  ")))            ; surrounding whitespace tolerated
  (is (thrown? Exception (json/decode "nul")))       ; truncated literal
  (is (thrown? Exception (json/decode "xyz")))       ; unrecognized character
  (is (thrown? Exception (json/decode "")))
  (is (= 42 (json/decode "42")))
  (is (= -7 (json/decode "-7")))
  (is (= 3.5 (json/decode "3.5")))
  (is (= 1.0E10 (json/decode "1e10")))
  (is (= -2.5E-3 (json/decode "-2.5E-3")))
  (is (= 1 (json/decode "01")))                      ; leading zero accepted (documented, not a bug)
  (is (= 0 (json/decode "-0")))
  (is (thrown? Exception (json/decode "1.2.3")))      ; malformed number token
  (is (thrown? Exception (json/decode "-")))         ; bare minus, no digits
  (is (= "hi" (json/decode "\"hi\"")))
  (is (= "a\"b" (json/decode "\"a\\\"b\"")))          ; escaped quote
  (is (= "a\\b" (json/decode "\"a\\\\b\"")))          ; escaped backslash
  (is (= "a/b" (json/decode "\"a\\/b\"")))            ; escaped slash
  (is (= "x\ny" (json/decode "\"x\\ny\"")))           ; escaped newline
  (is (= "x\ty" (json/decode "\"x\\ty\"")))           ; escaped tab
  (is (= "A" (json/decode "\"\\u0041\"")))            ; \u escape, printable
  (is (= "\u0000" (json/decode "\"\\u0000\"")))       ; \u escape, NUL
  (is (thrown? Exception (json/decode "\"abc")))      ; unterminated string
  (is (thrown? Exception (json/decode "\"a\\qb\""))) ; invalid escape char
  (is (thrown? Exception (json/decode "\"\\u00zz\"")))
  (is (= [] (json/decode "[]")))
  (is (= [1 2 3] (json/decode "[1,2,3]")))
  (is (= {} (json/decode "{}")))
  (is (= {"a" 1} (json/decode "{\"a\":1}")))
  (is (= {"a" [1 {"b" true} nil]} (json/decode "{\"a\":[1,{\"b\":true},null]}")))
  (is (= {"a" 1} (json/decode "  {  \"a\"  :  1  }  ")))   ; whitespace tolerated throughout
  (is (= [1 2] (json/decode " [ 1 , 2 ] ")))
  (is (= {"a" 2} (json/decode "{\"a\":1,\"a\":2}")))       ; duplicate key: last wins (documented)
  (is (thrown? Exception (json/decode "[1,2")))             ; unterminated array
  (is (thrown? Exception (json/decode "{\"a\":1")))         ; unterminated object
  (is (thrown? Exception (json/decode "{a:1}")))  ; unquoted key
  (is (= {"a" 1 "b" [true nil "x"]}
         (json/decode (json/encode {:a 1 :b [true nil "x"]}))))
  (is (= [1 "two" {"three" 3.0} [4 5]]
         (json/decode (json/encode [1 "two" {:three 3.0} [4 5]]))))
  (is (thrown? Exception (json/decode "not json")))
  (is (thrown? Exception (json/decode "1 2")))              ; trailing garbage
  (is (thrown? Exception (json/decode "tru")))              ; truncated literal
  (is (= "😀" (json/decode "\"\\ud83d\\ude00\"")))          ; surrogate pair -> joined astral char
  (is (= (json/decode "\"😀\"") (json/decode "\"\\ud83d\\ude00\"")))  ; matches raw unescaped emoji
  (is (= "\"😀\"" (json/encode (json/decode "\"\\ud83d\\ude00\""))))  ; round-trips through encode
  (let [e (try (json/decode "\"\\ud83d\"") (catch Exception e e))]  ; unpaired high surrogate
    (is (some? e))
    (is (= 1 (:pos (ex-data e)))))
  (is (thrown? Exception (json/decode "\"\\ude00\"")))       ; unpaired low surrogate
  (is (thrown? Exception (json/decode "\"\\ud83d\\u0041\"")))  ; high surrogate then non-surrogate \u
  (let [e (try (json/decode "1e999") (catch Exception e e))]  ; number overflows to Infinity
    (is (some? e))
    (is (= 0 (:pos (ex-data e)))))
  (is (thrown? Exception (json/decode "-1e999"))))            ; overflow, negative; closes the deftest

(let [{:keys [fail error]} (run-tests 'plumeria.json-test)]
  (when (pos? (+ fail error)) (System/exit 1)))
