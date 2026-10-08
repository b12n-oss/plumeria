(ns plumeria.json
  "Minimal JSON encode/decode. encode supports nil, booleans, numbers, strings,
  keywords (encoded as their name), maps (string or keyword keys), and
  sequentials; unknown types throw. decode parses a complete JSON string back
  into Clojure data (objects -> maps with STRING keys, arrays -> vectors).
  Minimal, not RFC 8259-exhaustive: \\uXXXX surrogate pairs ARE joined into
  the correct astral codepoint (an unpaired surrogate throws), leading zeros
  in numbers are accepted, non-finite numbers (overflow to Infinity/NaN)
  throw rather than silently producing an unencodable value, and duplicate
  object keys resolve last-wins with no explicit detection. Malformed input
  always throws ex-info (never a sentinel)."
  (:require [clojure.string :as str]))

(defn- esc
  "A JSON string literal: wrap in quotes; escape \", \\, and all control chars
  (< 0x20) — the named ones as \\n/\\r/\\t, the rest as \\u00XX."
  [s]
  (let [hex "0123456789abcdef"]
    (str \"
         (apply str (map (fn [c]
                           (cond (= c \") "\\\""
                                 (= c \\) "\\\\"
                                 (= c \newline) "\\n"
                                 (= c \return) "\\r"
                                 (= c \tab) "\\t"
                                 (< (int c) 32)
                                 (str "\\u00" (nth hex (quot (int c) 16)) (nth hex (rem (int c) 16)))
                                 :else (str c)))
                         (seq s)))
         \")))

(defn encode [v]
  (cond
    (nil? v)        "null"
    (true? v)       "true"
    (false? v)      "false"
    (string? v)     (esc v)
    (keyword? v)    (esc (name v))
    (number? v)     (str v)
    (map? v)        (str "{" (str/join ","
                                       (map (fn [[k val]]
                                              (str (esc (if (keyword? k) (name k) (str k))) ":" (encode val)))
                                            v)) "}")
    (sequential? v) (str "[" (str/join "," (map encode v)) "]")
    :else (throw (ex-info "json/encode: unsupported type" {:value v}))))

;; ---- decode ----

(defn- char-at
  "s[i], or throws \"unexpected end of input\" if i is past the end of s."
  [s i]
  (if (< i (count s))
    (nth s i)
    (throw (ex-info "json/decode: unexpected end of input" {:input s :pos i}))))

(defn- ws? [c] (or (= c \space) (= c \tab) (= c \newline) (= c \return)))

(defn- skip-ws
  "Index of the first non-whitespace char in s at or after i (or (count s))."
  [s i]
  (let [n (count s)]
    (loop [i i]
      (if (and (< i n) (ws? (nth s i)))
        (recur (inc i))
        i))))

(declare parse-value)

(defn- digit? [c] (<= (int \0) (int c) (int \9)))

(defn- num-char? [c] (or (digit? c) (contains? #{\- \+ \. \e \E} c)))

(defn- non-finite?
  "True for a double that overflowed to Infinity/-Infinity or is NaN — such a
  value can't round-trip through encode (which would emit the bare,
  non-JSON token Infinity/NaN), so decode rejects it rather than silently
  producing an unencodable result."
  [v]
  (and (double? v) (or (infinite? v) (NaN? v))))

(defn- parse-number
  "Scan a maximal run of number-ish chars from s[i], then hand it to
  parse-long (no '.'/'e'/'E' present) or parse-double (otherwise). Relies on
  their own leniency/strictness rather than hand-validating JSON's full
  number grammar — matches this decoder's minimal-scope philosophy."
  [s i]
  (let [n (count s)]
    (loop [j i]
      (if (and (< j n) (num-char? (nth s j)))
        (recur (inc j))
        (let [tok    (subs s i j)
              float? (or (str/includes? tok ".") (str/includes? tok "e") (str/includes? tok "E"))
              v      (if float? (parse-double tok) (parse-long tok))]
          (cond
            (nil? v)
            (throw (ex-info "json/decode: invalid number" {:input s :pos i :token tok}))
            (non-finite? v)
            (throw (ex-info "json/decode: number out of range" {:input s :pos i :token tok}))
            :else
            [v j]))))))

(defn- parse-literal
  "Match the literal text `lit` at s[i..], returning [v (+ i (count lit))]."
  [s i lit v]
  (let [n (count lit)]
    (if (and (<= (+ i n) (count s)) (= lit (subs s i (+ i n))))
      [v (+ i n)]
      (throw (ex-info "json/decode: expected literal" {:input s :pos i :expected lit})))))

(defn- hex-val [c]
  (cond
    (digit? c) (- (int c) (int \0))
    (<= (int \a) (int c) (int \f)) (+ 10 (- (int c) (int \a)))
    (<= (int \A) (int c) (int \F)) (+ 10 (- (int c) (int \A)))
    :else (throw (ex-info "json/decode: invalid \\u escape" {:char c}))))

(defn- parse-hex4
  "Parse the 4 hex digits of a \\uXXXX escape starting at s[i] (the
  backslash). Returns the int value, or throws with {:input s :pos i} — the
  single place that gives hex-val's narrow [c]->int errors real position
  context, for both the first and (when joining a surrogate pair) second
  \\u escape in a string."
  [s i]
  (let [n (count s)]
    (if (> (+ i 6) n)
      (throw (ex-info "json/decode: truncated \\u escape" {:input s :pos i}))
      (let [hex (subs s (+ i 2) (+ i 6))]
        (try
          (reduce (fn [acc c] (+ (* acc 16) (hex-val c))) 0 hex)
          (catch Exception _
            (throw (ex-info "json/decode: invalid \\u escape" {:input s :pos i}))))))))

(defn- surrogate-hi? [code] (<= 0xD800 code 0xDBFF))
(defn- surrogate-lo? [code] (<= 0xDC00 code 0xDFFF))

(defn- astral-codepoint->str
  "UTF-8 encode a codepoint in 0x10000..0x10FFFF (the result of joining a
  valid surrogate pair) as a 1-codepoint Jolt string. Needed because (char
  cp) is modeled on java.lang.Character and rejects any cp > 0xFFFF even for
  a validly-combined pair — going through raw UTF-8 bytes and the String
  constructor bypasses that constructor-time range check. Verified against
  the runtime: the resulting string is `=` to the equivalent source-literal
  character, has count 1, and concatenates correctly via (apply str ...)
  mixed with plain chars."
  [cp]
  (let [b0 (bit-or 0xF0 (bit-shift-right cp 18))
        b1 (bit-or 0x80 (bit-and (bit-shift-right cp 12) 0x3F))
        b2 (bit-or 0x80 (bit-and (bit-shift-right cp 6) 0x3F))
        b3 (bit-or 0x80 (bit-and cp 0x3F))]
    (String. (byte-array (map unchecked-byte [b0 b1 b2 b3])) "UTF-8")))

(defn- parse-string
  "s[i] is the opening quote. Scans to the matching close quote, resolving
  escapes as it goes. Builds the result by conj-ing chars (or, for a joined
  surrogate pair, a 1-codepoint string) into a vector and (apply str ...) at
  the end, mirroring encode's own char-collection style."
  [s i]
  (let [n (count s)]
    (loop [i (inc i) chars []]
      (let [c (char-at s i)]
        (cond
          (= c \") [(apply str chars) (inc i)]
          (= c \\)
          (let [e (char-at s (inc i))]
            (case e
              \" (recur (+ i 2) (conj chars \"))
              \\ (recur (+ i 2) (conj chars \\))
              \/ (recur (+ i 2) (conj chars \/))
              \b (recur (+ i 2) (conj chars \backspace))
              \f (recur (+ i 2) (conj chars \formfeed))
              \n (recur (+ i 2) (conj chars \newline))
              \r (recur (+ i 2) (conj chars \return))
              \t (recur (+ i 2) (conj chars \tab))
              \u (let [code (parse-hex4 s i)]
                   (cond
                     (surrogate-lo? code)
                     (throw (ex-info "json/decode: unpaired low surrogate in \\u escape" {:input s :pos i}))

                     (surrogate-hi? code)
                     (if (and (<= (+ i 12) n) (= \\ (nth s (+ i 6))) (= \u (nth s (+ i 7))))
                       (let [code2 (parse-hex4 s (+ i 6))]
                         (if (surrogate-lo? code2)
                           (recur (+ i 12)
                                  (conj chars (astral-codepoint->str
                                               (+ 0x10000 (* (- code 0xD800) 0x400) (- code2 0xDC00)))))
                           (throw (ex-info "json/decode: unpaired high surrogate in \\u escape" {:input s :pos i}))))
                       (throw (ex-info "json/decode: unpaired high surrogate in \\u escape" {:input s :pos i})))

                     :else
                     (recur (+ i 6) (conj chars (char code)))))
              (throw (ex-info "json/decode: invalid escape" {:input s :pos i :char e}))))
          :else (recur (inc i) (conj chars c)))))))

(defn- parse-array [s i]
  ;; s[i] = '['
  (let [i (skip-ws s (inc i))]
    (if (= \] (char-at s i))
      [[] (inc i)]
      (loop [i i items []]
        (let [[v j] (parse-value s i)
              items (conj items v)
              j     (skip-ws s j)
              c     (char-at s j)]
          (cond
            (= c \,) (recur (skip-ws s (inc j)) items)
            (= c \]) [items (inc j)]
            :else (throw (ex-info "json/decode: expected , or ] in array" {:input s :pos j}))))))))

(defn- parse-object [s i]
  ;; s[i] = '{'
  (let [i (skip-ws s (inc i))]
    (if (= \} (char-at s i))
      [{} (inc i)]
      (loop [i i m {}]
        (let [i      (skip-ws s i)
              _      (when-not (= \" (char-at s i))
                       (throw (ex-info "json/decode: expected string key" {:input s :pos i})))
              [k j]  (parse-string s i)
              j      (skip-ws s j)
              _      (when-not (= \: (char-at s j))
                       (throw (ex-info "json/decode: expected : after key" {:input s :pos j})))
              [v j2] (parse-value s (inc j))
              m      (assoc m k v)
              j2     (skip-ws s j2)
              c2     (char-at s j2)]
          (cond
            (= c2 \,) (recur (skip-ws s (inc j2)) m)
            (= c2 \}) [m (inc j2)]
            :else (throw (ex-info "json/decode: expected , or } in object" {:input s :pos j2}))))))))

(defn- parse-value [s i]
  (let [i (skip-ws s i)
        c (char-at s i)]
    (cond
      (= c \{) (parse-object s i)
      (= c \[) (parse-array s i)
      (= c \t) (parse-literal s i "true" true)
      (= c \f) (parse-literal s i "false" false)
      (= c \n) (parse-literal s i "null" nil)
      (= c \") (parse-string s i)
      (or (digit? c) (= c \-)) (parse-number s i)
      :else (throw (ex-info "json/decode: unexpected character" {:input s :pos i :char c})))))

(defn decode
  "Parse a complete JSON string s into the corresponding Clojure value:
  null->nil, true/false->booleans, numbers->long or double, JSON
  strings->strings, arrays->vectors, objects->maps with STRING keys. Minimal,
  not fully RFC 8259-compliant: does not reject leading zeros in numbers, and
  does not detect/reject duplicate object keys (last wins) — see the ns
  docstring for the full list. A \\uXXXX surrogate pair IS joined into the
  correct astral codepoint; an unpaired surrogate throws, as does a number
  that overflows to Infinity/NaN. Throws ex-info (message prefixed
  \"json/decode: \") with
  {:input s :pos i} on any malformed input, including empty input and
  trailing garbage after the top-level value."
  [s]
  (let [[v i] (parse-value s 0)
        i     (skip-ws s i)]
    (if (= i (count s))
      v
      (throw (ex-info "json/decode: trailing garbage after value" {:input s :pos i})))))
