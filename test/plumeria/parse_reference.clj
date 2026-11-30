(ns plumeria.parse-reference
  "P.5: plumeria.parse as of 6b6a258, before analyze became one index scan,
  kept unchanged as the reference parse_equiv_test compares analyze against.

  Pure HTTP/1.1 request parser: request line + headers + Content-Length body.
  parse-head parses the head alone (for framing, which reads Content-Length
  before the body arrives); request parses a full request string. Both answer
  the Ring request keys (:request-method :uri :query-string :protocol :headers,
  plus :body for request); the socket-derived keys are added by plumeria.connection."
  (:require [clojure.string :as str]))

(def ^:private tchar-specials (set "!#$%&'*+-.^_`|~"))

(declare head-parts head-of framing-of connection-of)   ; the one-pass parts (P.3), below

(defn tchar?
  "RFC-7230 §3.2.6 token char: ALPHA / DIGIT / one of !#$%&'*+-.^_`|~."
  [ch]
  (or (<= 48 (int ch) 57)     ; 0-9
      (<= 65 (int ch) 90)     ; A-Z
      (<= 97 (int ch) 122)    ; a-z
      (contains? tchar-specials ch)))

(defn- token-string?
  "True for a non-empty string of tchars (RFC 9110 §5.6.2 token), by index over
  the String rather than a char seq: it runs for every header name of every
  request."
  [^String s]
  (let [n (.length s)]
    (and (pos? n)
         (loop [i 0]
           (or (= i n)
               (and (tchar? (.charAt s i)) (recur (inc i))))))))

(defn- ows-trim
  "Strip OWS, SP and HTAB only (RFC 9110 §5.6.3), from both ends of `s`.
  str/trim also strips VT, FF and other controls, which would let
  `chunked<VT>` or `5<VT>` frame a body a front proxy reads differently."
  [^String s]
  (let [n   (.length s)
        ows (fn [i] (let [c (.charAt s i)] (or (= c \space) (= c \tab))))
        b   (loop [i 0] (if (and (< i n) (ows i)) (recur (inc i)) i))
        e   (loop [j n] (if (and (> j b) (ows (dec j))) (recur (dec j)) j))]
    (if (and (zero? b) (= e n)) s (.substring s b e))))

(defn- parse-header-line
  "Parse one header line into [lowercased-field-name, OWS-trimmed field-value].
  Splits on the FIRST colon (RFC-7230 §3.2: the field-name is the token before
  the first colon; the space after the colon is optional OWS, so `Foo:bar` is
  valid). Returns :invalid when the field-name is empty or contains any non-tchar
  character (§3.2 field-name = 1*tchar — this subsumes whitespace before the
  colon, §3.2.4, since SP/HT are not tchars); such a message MUST be rejected 400.
  Also :invalid when the line has no colon at all, which includes an obs-fold
  continuation line (RFC 9112 §5.2: a server MUST reject obs-fold or replace it;
  this one rejects)."
  [l]
  (let [c (str/index-of l ":")]
    (if (nil? c)
      :invalid
      (let [name (subs l 0 c)]
        (if (token-string? name)
          [(str/lower-case name) (ows-trim (subs l (inc c)))]
          :invalid)))))

(defn- http-version?
  "RFC 9112 §2.3 HTTP-version = HTTP-name \"/\" DIGIT \".\" DIGIT, HTTP-name
  case-sensitive, checked by index."
  [^String v]
  (let [digit? (fn [i] (let [c (int (.charAt v i))] (<= 48 c 57)))]
    (and (= 8 (.length v))
         (.startsWith v "HTTP/")
         (digit? 5) (= \. (.charAt v 6)) (digit? 7))))

(def ^:private supported-versions #{"HTTP/1.0" "HTTP/1.1"})

(defn- request-line
  "Split a request line into [method target version], or nil unless it is
  exactly three non-empty tokens separated by single spaces (RFC 9112 §3), with
  a token (1*tchar) method and a well-formed HTTP-version."
  [line]
  (let [sp1 (str/index-of line " ")
        sp2 (when sp1 (str/index-of line " " (inc sp1)))]
    (when (and sp1 sp2 (nil? (str/index-of line " " (inc sp2))))
      (let [method (subs line 0 sp1)
            target (subs line (inc sp1) sp2)
            version (subs line (inc sp2))]
        (when (and (token-string? method)
                   (seq target)
                   (http-version? version))
          [method target version])))))

(defn split-target
  "Split a request TARGET into [uri query-string]. Splits on the first `?`;
  query-string is nil without one and \"\" for a bare `?`. An absolute-form
  target (case-insensitive http:// or https://) is reduced to its path, an empty
  path becoming \"/\" (for origin-form too: \"?x\" gives [\"/\" \"x\"])."
  [target]
  (let [^String target target
        abs-n  (cond (.regionMatches target true 0 "http://" 0 7)  7
                     (.regionMatches target true 0 "https://" 0 8) 8)
        target (if abs-n
                 (let [rest-of (subs target abs-n)
                       i       (str/index-of rest-of "/")
                       q       (str/index-of rest-of "?")]
                   (cond (and i (or (nil? q) (< i q))) (subs rest-of i)
                         q                              (str "/" (subs rest-of q))
                         :else                          "/"))
                 target)
        q      (str/index-of target "?")]
    (let [path (if q (subs target 0 q) target)
          path (if (= "" path) "/" path)]
      [path (when q (subs target (inc q)))])))

(defn server-name
  "The Ring :server-name for a Host header value HOST (nil allowed): \"localhost\"
  when nil or blank, a bracketed IPv6 literal without its port but with its
  brackets, otherwise HOST with any trailing :digits removed."
  [host]
  (let [h (some-> host str/trim)]
    (cond
      (str/blank? h) "localhost"
      (str/starts-with? h "[") (if-let [i (str/index-of h "]")] (subs h 0 (inc i)) h)
      :else (str/replace h (re-pattern ":[0-9]*$") ""))))

(defn parse-head
  "Parse the request head STRING (request line + headers; no body, no trailing
  CRLFCRLF) into the Ring keys {:request-method :uri :query-string :protocol
  :headers {lc-name value}}, or nil on a malformed request line (see
  request-line). :request-method is the lower-cased method as a keyword;
  :uri and :query-string come from split-target. A well-formed but unsupported
  version still parses; frame-body answers it 505. Each header line is parsed
  via parse-header-line (split on the first colon; value OWS-trimmed), and
  repeated header lines join with \",\" in arrival order. Malformed header lines
  (a non-tchar char in the field-name, an empty name, or no colon) are dropped
  from the map — frame-body is the layer that rejects them with 400."
  [head]
  (let [[rl hs] (head-parts head)] (head-of rl hs)))

(defn expects-continue?
  "True when parse-head's map `req` asks for an interim 100 before its body:
  an HTTP/1.1 request whose Expect holds 100-continue, matched without regard
  to case (RFC 9110 §10.1.1). The expectation means nothing in HTTP/1.0, so a
  1.0 request answers false."
  [req]
  (boolean
   (and (= "HTTP/1.1" (:protocol req))
        (when-let [v (get-in req [:headers "expect"])]
          (some #(= "100-continue" (str/lower-case (str/trim %)))
                (str/split v #","))))))

(defn connection-tokens
  "The options of every Connection header line in the request head STRING, as a
  set of lower-cased tokens. Connection is a comma-separated list (RFC 9110
  §7.6.1) and repeated lines combine (§5.3), so \"close, TE\" holds \"close\".
  Empty list elements are skipped."
  [head]
  (connection-of (mapv parse-header-line (rest (str/split head #"\r\n")))))

(defn- bare-eol?
  "True if head string `s` contains a bare CR (a CR not immediately followed by
  LF) or a bare LF (an LF not part of a CRLF pair) — a line-terminator smuggling
  vector (RFC 9112 §2.2). One O(n) pass: CRLF pairs are skipped, so any CR without
  a following LF, or any LF reached directly, is bare."
  [^String s]
  (let [n (.length s)]
    (loop [i 0]
      (if (>= i n)
        false
        (let [ch (int (.charAt s i))]
          (cond
            (= ch 13) (if (and (< (inc i) n) (= 10 (int (.charAt s (inc i)))))
                        (recur (+ i 2))
                        true)
            (= ch 10) true
            :else (recur (inc i))))))))

(defn- frame-chunked
  "frame-body's answer for a head with Transfer-Encoding (RFC 9112 §6). Every TE
  line's codings are joined into one list, in order: TE with any Content-Length,
  or on HTTP/1.0, is 400; an empty list or element, or one that isn't a token,
  is 400; a last coding other
  than chunked is 400 (§6.3), as is chunked twice (§6.1); another coding before
  the final chunked is 501 (none is supported); exactly chunked is
  {:chunked true}."
  [version named cl?]
  (let [codings (->> named
                     (keep (fn [[k v]] (when (= k "transfer-encoding") v)))
                     (str/join ",")
                     (#(str/split % #"," -1))
                     (map (comp str/lower-case ows-trim)))]
    (cond
      cl?                                          {:reject 400}
      (= "HTTP/1.0" version)                       {:reject 400}
      (some (fn [c] (not (token-string? c))) codings)
      {:reject 400}                                ; empty, or not a token
      (not= "chunked" (last codings))              {:reject 400}
      (< 1 (count (filter #{"chunked"} codings)))  {:reject 400}
      (< 1 (count codings))                        {:reject 501}
      :else                                        {:chunked true})))

(defn frame-body
  "RFC-7230 §3.3.3 body framing for a request head STRING (as parse-head receives
  it). Returns {:length n} (read n body bytes), {:chunked true} (decode a chunked
  body) or {:reject status}. Rules, in
  order: any bare CR/LF anywhere in the head (RFC 9112 §2.2, line-terminator
  smuggling) -> {:reject 400}; any header line with a malformed field-name (a
  non-tchar char or an empty name, §3.2) or no colon at all (incl. obs-fold)
  -> {:reject 400}; a well-formed but unsupported HTTP version (anything but
  HTTP/1.0 and HTTP/1.1) -> {:reject 505}; any well-formed
  Transfer-Encoding header -> frame-chunked's table ({:chunked true}, or a 400 or
  501 reject); two or
  more Content-Length headers -> {:reject 400} (duplicate — a smuggling vector); a
  single Content-Length that isn't a non-negative integer -> {:reject 400}; no
  Content-Length -> {:length 0}. Scans the RAW head lines (not the deduped headers
  map) so it can see duplicates."
  [head]
  (let [[rl hs] (head-parts head)] (framing-of head rl hs)))


;; ---- one pass over the head (P.3) -----------------------------------------
;; parse-head, frame-body and connection-tokens used to split the head and parse
;; every header line again each; core called all three per request. They are
;; views of analyze now, which splits once and parses each header line once.

(defn- head-parts
  "[request-line parsed-header-lines] for a head: one split, one
  parse-header-line per line. connection-tokens skips this, since it never
  needed the request line (a head without one answers #{} there)."
  [head]
  (let [lines (str/split head #"\r\n")]
    [(request-line (first lines)) (mapv parse-header-line (rest lines))]))

(defn- head-of
  "parse-head's answer from the request line `rl` (or nil) and the parsed
  header lines `hs` (parse-header-line's answers, in order)."
  [rl hs]
  (when rl
    (let [[uri qs] (split-target (nth rl 1))]
      {:request-method (keyword (str/lower-case (nth rl 0)))
       :uri uri
       :query-string qs
       :protocol (nth rl 2)
       :headers (persistent!
                 (reduce (fn [m r]
                           (if (vector? r)
                             (let [k (first r) old (get m k)]
                               (assoc! m k (if old (str old "," (second r)) (second r))))
                             m))
                         (transient {})
                         hs))})))

(defn- all-digits? [^String v]
  (let [n (.length v)]
    (and (pos? n)
         (loop [i 0]
           (or (= i n)
               (and (<= 48 (int (.charAt v i)) 57) (recur (inc i))))))))

(defn- framing-of
  "frame-body's answer for `head` from its request line and parsed header lines."
  [head rl hs]
  (cond
    (bare-eol? head)                                   {:reject 400}
    (some (fn [r] (= r :invalid)) hs)                  {:reject 400}
    (and rl (not (supported-versions (nth rl 2))))     {:reject 505}
    :else
    (let [named (filterv vector? hs)
          te?   (some (fn [[k _]] (= k "transfer-encoding")) named)
          cls   (into [] (keep (fn [[k v]] (when (= k "content-length") v))) named)]
      (cond
        te?                (frame-chunked (nth rl 2 nil) named (seq cls))
        (>= (count cls) 2) {:reject 400}
        (empty? cls)       {:length 0}
        :else
        (let [v (first cls)]                       ; parse-header-line already OWS-trimmed
          (if (all-digits? v)
            (if-let [n (parse-long v)] {:length n} {:reject 400})   ; all-digits but overflows long -> 400
            {:reject 400}))))))

(defn- connection-of
  "connection-tokens' answer from the parsed header lines."
  [hs]
  (into #{}
        (comp (keep (fn [r] (when (and (vector? r) (= "connection" (first r))) (second r))))
              (mapcat (fn [v] (str/split v #",")))
              (map str/trim)
              (remove str/blank?)
              (map str/lower-case))
        hs))

(defn analyze
  "One pass over a request head STRING: {:request (parse-head's answer)
  :framing (frame-body's answer) :connection (connection-tokens' set)}. The
  head is split into lines once and each header line parsed once; the three
  public fns are views of this."
  [head]
  (let [[rl hs] (head-parts head)]
    {:request    (head-of rl hs)
     :framing    (framing-of head rl hs)
     :connection (connection-of hs)}))

(defn request
  "Parse a full HTTP request STRING into the parse-head keys plus :body, a
  java.io.ByteArrayInputStream over the UTF-8 bytes after the blank line, or
  nil on a malformed request line."
  [text]
  (let [idx  (str/index-of text "\r\n\r\n")
        head (if idx (subs text 0 idx) text)
        body (if idx (subs text (+ idx 4)) "")]
    (when-let [parsed (parse-head head)]
      (assoc parsed :body (java.io.ByteArrayInputStream. (.getBytes ^String body "UTF-8"))))))
