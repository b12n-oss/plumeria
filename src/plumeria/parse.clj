(ns plumeria.parse
  "Pure HTTP/1.1 request parser: request line + headers + Content-Length body.
  parse-head parses the head alone (for framing, which reads Content-Length
  before the body arrives); request parses a full request string. Both answer
  the Ring request keys (:request-method :uri :query-string :protocol :headers,
  plus :body for request); the socket-derived keys are added by plumeria.connection."
  (:require [clojure.string :as str]))

(declare analyze)   ; the one pass over the head (P.3, P.5), below

(defn tchar?
  "RFC-7230 §3.2.6 token char: ALPHA / DIGIT / one of !#$%&'*+-.^_`|~. By code
  point, with no set lookup: it runs for every char of every header name."
  [ch]
  (let [c (int ch)]
    (or (<= 97 c 122)         ; a-z
        (<= 65 c 90)          ; A-Z
        (<= 48 c 57)          ; 0-9
        ;; ! # $ % & ' * + - . ^ _ ` | ~
        (case c (33 35 36 37 38 39 42 43 45 46 94 95 96 124 126) true false))))

(defn- token-range?
  "True when chars [b, e) of `s` are a non-empty run of tchars (RFC 9110
  §5.6.2 token), checked in place."
  [^String s b e]
  (and (< b e)
       (loop [i b]
         (or (= i e)
             ;; a-z first, inline: most name chars are, and the call to
             ;; tchar? cost more than the test (P.5)
             (let [c (int (.charAt s i))]
               (and (or (<= 97 c 122) (tchar? c)) (recur (inc i))))))))

(defn- token-string?
  "True for a non-empty string of tchars."
  [^String s]
  (token-range? s 0 (.length s)))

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

(defn- absolute-prefix
  "7 for a target starting http://, 8 for https:// (either in any case), else
  nil."
  [^String target]
  ;; regionMatches costs ~0.3 us and allocates in jolt (P.5), so only a
  ;; target that starts with h or H is tested for the absolute form
  (when (and (pos? (.length target))
             (let [c (int (.charAt target 0))] (or (= c 104) (= c 72))))
    (cond (.regionMatches target true 0 "http://" 0 7)  7
          (.regionMatches target true 0 "https://" 0 8) 8)))

(defn- origin-form
  "The path and query of an absolute-form target whose scheme prefix is
  `abs-n` chars long: from the first `/` before any `?`, else \"/\" and the
  query, else \"/\"."
  [target abs-n]
  (let [rest-of (subs target abs-n)
        i       (str/index-of rest-of "/")
        q       (str/index-of rest-of "?")]
    (cond (and i (or (nil? q) (< i q))) (subs rest-of i)
          q                              (str "/" (subs rest-of q))
          :else                          "/")))

(defn split-target
  "Split a request TARGET into [uri query-string]. Splits on the first `?`;
  query-string is nil without one and \"\" for a bare `?`. An absolute-form
  target (case-insensitive http:// or https://) is reduced to its path, an empty
  path becoming \"/\" (for origin-form too: \"?x\" gives [\"/\" \"x\"])."
  [target]
  (let [abs-n  (absolute-prefix target)
        target (if abs-n (origin-form target abs-n) target)
        q      (str/index-of target "?")
        path   (if q (subs target 0 q) target)
        path   (if (= "" path) "/" path)]
    [path (when q (subs target (inc q)))]))

(defn server-name
  "The Ring :server-name for a Host header value HOST (nil allowed): \"localhost\"
  when nil or blank, a bracketed IPv6 literal without its port but with its
  brackets, otherwise HOST with any trailing :digits removed."
  [host]
  (let [h (some-> host str/trim)]
    (cond
      (str/blank? h) "localhost"
      (str/starts-with? h "[") (if-let [i (str/index-of h "]")] (subs h 0 (inc i)) h)
      ;; drop a trailing :digits (the old `:[0-9]*$`), by index: the regex
      ;; allocated 1.4 KB per request (P.5)
      :else (let [^String h h
                  i (.lastIndexOf h ":")]
              (if (and (>= i 0)
                       (loop [j (inc i)]
                         (or (= j (.length h))
                             (and (<= 48 (int (.charAt h j)) 57) (recur (inc j))))))
                (subs h 0 i)
                h)))))

(defn parse-head
  "Parse the request head STRING (request line + headers; no body, no trailing
  CRLFCRLF) into the Ring keys {:request-method :uri :query-string :protocol
  :headers {lc-name value}}, or nil on a malformed request line (see
  request-line). :request-method is the lower-cased method as a keyword;
  :uri and :query-string come from split-target. A well-formed but unsupported
  version still parses; frame-body answers it 505. Each header line is split
  on its first colon (the value OWS-trimmed, see analyze), and
  repeated header lines join with \",\" in arrival order. Malformed header lines
  (a non-tchar char in the field-name, an empty name, or no colon) are dropped
  from the map — frame-body is the layer that rejects them with 400."
  [head]
  (:request (analyze head)))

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
  (:connection (analyze head)))

(defn- bare-eol?
  "True if head string `s` contains a bare CR (a CR not immediately followed by
  LF) or a bare LF (an LF not part of a CRLF pair) — a line-terminator smuggling
  vector (RFC 9112 §2.2). One O(n) pass: CRLF pairs are skipped, so any CR without
  a following LF, or any LF reached directly, is bare."
  [^String s]
  ;; jumps between CRs and LFs with indexOf instead of reading every char
  ;; (P.5): a CR must be followed by an LF, and the first LF from a position
  ;; must be the one right after the first CR
  (loop [i 0]
    (let [cr (.indexOf s (int 13) (int i))
          lf (.indexOf s (int 10) (int i))]
      (cond
        (neg? cr) (not (neg? lf))                   ; an LF with no CR before it
        (not (= lf (inc cr))) true                  ; bare CR, or an LF before the CR
        :else (recur (+ cr 2))))))

(defn- frame-chunked
  "frame-body's answer for a head with Transfer-Encoding (RFC 9112 §6). Every TE
  line's codings are joined into one list, in order: TE with any Content-Length,
  or on HTTP/1.0, is 400; an empty list or element, or one that isn't a token,
  is 400; a last coding other
  than chunked is 400 (§6.3), as is chunked twice (§6.1); another coding before
  the final chunked is 501 (none is supported); exactly chunked is
  {:chunked true}."
  [version te-values cl?]
  (let [codings (->> te-values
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
  (:framing (analyze head)))


;; ---- one pass over the head (P.3, P.5) ------------------------------------
;; parse-head, frame-body and connection-tokens are views of analyze, which
;; walks the head once by index. P.5: it used to split the head with a regex,
;; parse each line into a vector, and then filter those vectors three times
;; (9.1 KB allocated per ab request); test/plumeria/parse_equiv_test.clj
;; compares it against that parser, kept as plumeria.parse-reference.

(defn- all-digits? [^String v]
  (let [n (.length v)]
    (and (pos? n)
         (loop [i 0]
           (or (= i n)
               (and (<= 48 (int (.charAt v i)) 57) (recur (inc i))))))))

(defn- lines-end
  "The end of `head` once trailing empty lines are dropped, as str/split's
  CRLF split dropped them: every CRLF pair at the end goes."
  [^String head]
  (loop [e (.length head)]
    (if (and (>= e 2)
             (= \return (.charAt head (- e 2)))
             (= \newline (.charAt head (dec e))))
      (recur (- e 2))
      e)))

(defn- line-end
  "The end of the line starting at `b`: the next CRLF before `end`, else `end`."
  [^String head b end]
  (let [i (str/index-of head "\r\n" b)]
    (if (and i (< i end)) i end)))

(defn- ows? [c] (or (= c \space) (= c \tab)))

(defn- add-tokens
  "Add the Connection value `v`'s comma-separated options to the transient set
  `acc` (nil for none yet): each trimmed, blank ones skipped, lower-cased."
  [acc ^String v]
  (let [n (.length v)]
    (loop [acc acc b 0]
      (if (> b n)
        acc
        (let [c (or (str/index-of v "," b) n)
              t (str/trim (subs v b c))]
          (recur (if (str/blank? t) acc (conj! (or acc (transient #{})) (str/lower-case t)))
                 (inc c)))))))

(defn- method-keyword [^String m]
  (case m "GET" :get "POST" :post "HEAD" :head "PUT" :put (keyword (str/lower-case m))))

(defn- request-of
  "parse-head's answer from the request line `rl` (or nil) and the headers map."
  [rl headers]
  (when rl
    (let [[uri qs] (split-target (nth rl 1))]
      {:request-method (method-keyword (nth rl 0))
       :uri uri
       :query-string qs
       :protocol (nth rl 2)
       :headers headers})))

;; A header line splits on its FIRST colon (RFC 9110 §5.1: the field-name is
;; the token before it, the OWS after it optional, so `Foo:bar` is valid); the
;; name is lower-cased and the value OWS-trimmed (SP and HTAB only, as
;; ows-trim). A line is malformed, and frame-body answers 400, when its name is
;; empty or holds a non-tchar (which covers whitespace before the colon,
;; RFC 9112 §5.1), or when it has no colon at all, which includes an obs-fold
;; continuation (RFC 9112 §5.2: rejected here). Malformed lines are left out of
;; :headers and :connection.

;; One loop with the value's OWS trimmed inline, kept whole: it runs for every
;; header line of every request. Moving the trim into a header-value helper
;; (one call per line) cost analyze +0.1 us on ab's head: medians 3.26-3.28 us
;; against 3.11-3.25 before the split, and 3.17-3.24 with the trim inline
;; (5x200k calls per run, 2026-12-01, load 3.4-5.8).
#_:jolt-metrics/ignore
(defn- header-map
  "The header lines of `head` from `b` to `end`: [headers invalid?], headers
  the map of lower-cased name to value (repeated lines joined with \",\" in
  arrival order), invalid? true when any line was malformed."
  [^String head b end]
  (loop [b b headers (transient {}) invalid? false]
    (if (< b end)
      (let [e (line-end head b end)
            c (str/index-of head ":" b)]
        (if (and c (< c e) (token-range? head b c))
          (let [k   (str/lower-case (subs head b c))
                vb  (loop [i (inc c)] (if (and (< i e) (ows? (.charAt head i))) (recur (inc i)) i))
                ve  (loop [j e] (if (and (> j vb) (ows? (.charAt head (dec j)))) (recur (dec j)) j))
                v   (subs head vb ve)
                old (get headers k)]
            (recur (+ e 2) (assoc! headers k (if old (str old "," v) v)) invalid?))
          (recur (+ e 2) headers true)))
      [(persistent! headers) invalid?])))

;; The framing reads the joined values: two Content-Length lines join into a
;; value with a comma, which isn't all digits, so they are 400 as a single
;; malformed one is; Transfer-Encoding and Connection lines are comma lists, so
;; their joined value holds the same elements in the same order.
(defn- framing-of
  "frame-body's answer, from the head, its request line `rl` (or nil), its
  headers map and whether any header line was malformed."
  [head rl headers invalid?]
  (let [cl (get headers "content-length")
        te (get headers "transfer-encoding")]
    (cond
      (bare-eol? head)                               {:reject 400}
      invalid?                                       {:reject 400}
      (and rl (not (supported-versions (nth rl 2)))) {:reject 505}
      te                                             (frame-chunked (nth rl 2 nil) [te] (some? cl))
      (nil? cl)                                      {:length 0}
      ;; already OWS-trimmed; all digits but overflowing long -> 400
      (all-digits? cl)                               (if-let [n (parse-long cl)] {:length n} {:reject 400})
      :else                                          {:reject 400})))

(defn- connection-set
  "connection-tokens' answer from the headers map."
  [headers]
  (let [v (get headers "connection")
        acc (when v (add-tokens nil v))]
    (if acc (persistent! acc) #{})))

(defn analyze
  "One pass over a request head STRING: {:request (parse-head's answer)
  :framing (frame-body's answer) :connection (connection-tokens' set)}. Lines
  are found by index and each header line is checked and trimmed in place;
  the framing and the Connection tokens are read from the headers map. The
  three public fns are views of this."
  [^String head]
  (let [end                (lines-end head)
        rl-end             (line-end head 0 end)
        rl                 (request-line (subs head 0 rl-end))
        [headers invalid?] (header-map head (+ rl-end 2) end)]
    {:request    (request-of rl headers)
     :framing    (framing-of head rl headers invalid?)
     :connection (connection-set headers)}))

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
