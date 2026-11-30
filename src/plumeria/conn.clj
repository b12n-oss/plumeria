(ns plumeria.conn
  "Per-connection buffered reader over a fill fn (socket/read! in production). Turns
  the stream of read chunks into 'read one complete request, keep the rest':
  read-head! (until CRLFCRLF), read-body! (N bytes) and read-chunked! (a chunked
  body, decoded) each leave leftover bytes buffered for the next keep-alive
  request. Byte-exact; the head is decoded to a string by the caller, the body
  may be binary."
  (:require [clojure.string :as str]
            [plumeria.parse :as parse]
            [plumeria.socket :as socket]))

(defn now-ms
  "Milliseconds on the monotonic clock (System/nanoTime), for every deadline the
  server keeps. A wall-clock step (NTP, a manual change) neither fires one early
  nor holds it for the length of the step. Only differences mean anything."
  []
  (quot (System/nanoTime) 1000000))

(def ^:const CR 13)
(def ^:const LF 10)

;; One loop, kept whole: it reads every head byte of every request. Moving
;; the CR/LF checks into a helper called only for bytes <= 13 measured
;; 0.913-0.947 us against 0.876-0.889 on ab's head (medians of 5x200k calls,
;; 2026-12-01, load 4.3-4.9), +4-6% on this step.
#_:jolt-metrics/ignore
(defn- head-terminator
  "Index/length/cleanliness of the FIRST blank-line terminator in `ba`, or nil if
  none is present yet, scanning from index `start`. Recognizes CRLFCRLF (clean) and the bare-LF forms CRLF·LF,
  LF·CRLF, LFLF (dirty). Returns [idx term-len clean?]. Stopping at the FIRST blank
  line (not the first CRLFCRLF) prevents a bare-LF blank line from smuggling a
  request hidden after it before a later CRLFCRLF."
  [^bytes ba ^long start]
  ;; P.5: this runs over every head byte of every request. ^bytes makes aget
  ;; the direct read; literal 13/10, because jolt doesn't fold the ^:const CR
  ;; and LF into = (3.9 us against 2.0 us for ab's 115-byte head); and one
  ;; (> b 13) skips every byte that can't start a terminator (1.0 us; 5.2 us
  ;; before all three). A byte over 127 reads negative and takes the full
  ;; check, which is merely slower.
  (let [n (alength ba)]
    (loop [i start]
      (if (> i (- n 2))
        nil
        (let [b (aget ba i)]
          (if (> b 13)
            (recur (inc i))
            (cond
              (and (= b 13) (< (+ i 3) n)
                   (= (aget ba (+ i 1)) 10) (= (aget ba (+ i 2)) 13) (= (aget ba (+ i 3)) 10))
              [i 4 true]                                  ; CRLFCRLF
              (and (= b 13) (< (+ i 2) n)
                   (= (aget ba (+ i 1)) 10) (= (aget ba (+ i 2)) 10))
              [i 3 false]                                 ; CRLF·LF
              (and (= b 10) (< (+ i 2) n)
                   (= (aget ba (+ i 1)) 13) (= (aget ba (+ i 2)) 10))
              [i 3 false]                                 ; LF·CRLF
              (and (= b 10) (= (aget ba (+ i 1)) 10))
              [i 2 false]                                 ; LFLF
              :else (recur (inc i)))))))))

(defn- slice [ba start end]
  (let [out (byte-array (- end start))]
    (System/arraycopy ba start out 0 (- end start))
    out))

(defn reader
  "A reader over `fill` (0-arg fn -> more bytes | :eof), with an accumulating
  buffer and a read offset into it. Reads advance :pos; a fill copies, when it
  moves the unread bytes to the front of a new buffer with the new chunk, so
  many small reads inside one fill cost each byte one copy. A Content-Length
  body larger than the buffer skips fill! and is copied straight into a buffer
  of its own (read-body!)."
  [fill]
  {:fill fill :buf (atom (byte-array 0)) :pos (atom 0)})

(defn- avail
  "How many buffered bytes are not yet read."
  [rdr]
  (- (alength @(:buf rdr)) @(:pos rdr)))

(defn- fill!
  "Read one more chunk into the buffer, keeping only the unread bytes. Answers
  true, or the fill's keyword (:eof or :timeout)."
  [{:keys [fill buf pos]}]
  (let [chunk (fill)]
    (if (keyword? chunk)
      chunk
      (let [cur @buf p @pos n (- (alength cur) p) nb (alength chunk)
            out (byte-array (+ n nb))]
        (System/arraycopy cur p out 0 n)
        (System/arraycopy chunk 0 out n nb)
        (reset! buf out)
        (reset! pos 0)
        true))))

(defn- advance!
  "Move the read offset `n` bytes on. A fully read buffer is dropped, and a read
  prefix over 64 KB is cut off, so a connection doesn't hold a copy of the body
  it just read until its next fill."
  [{:keys [buf pos]} n]
  (let [cur @buf p (+ @pos n) len (alength cur)]
    (cond
      (= p len)    (do (reset! buf (byte-array 0)) (reset! pos 0))
      (> p 65536)  (do (reset! buf (slice cur p len)) (reset! pos 0))
      :else        (reset! pos p))))

(defn- take!
  "The next `n` unread bytes as a fresh array; the caller has checked
  (<= n (avail rdr))."
  [{:keys [buf pos] :as rdr} n]
  (let [p @pos out (slice @buf p (+ p n))]
    (advance! rdr n)
    out))

(defn- window-deadline
  "The deadline (now-ms) a window map sets for a fill starting now, or nil for
  none: :read-ms from now in per-read mode, else the request deadline once the
  request has started, else the idle deadline."
  [w]
  (when w
    (cond
      (:read-ms w)    (+ (now-ms) (:read-ms w))
      (:started-at w) (+ (:started-at w) (:request-ms w))
      :else           (:idle-until w))))

(defn from-client
  "A reader that fills from socket/read! on `client`. With a `window` atom it
  enforces the connection's two clocks. The atom holds nil (no bound) or
  {:idle-until ms :request-ms n :started-at ms-or-nil}: until a request's first
  bytes arrive, a fill waits at most until :idle-until; the first bytes stamp
  :started-at, and from then on fills wait at most until :started-at +
  :request-ms, for the rest of the head and the body alike. A window of
  {:read-ms n} (a streamed body, F.12) instead gives each fill n ms from its own
  start. A fill answers :timeout once its deadline has passed, and :eof when the
  peer closed."
  ([client] (reader (fn [] (socket/read! client))))
  ([client window]
   (let [buf (byte-array socket/READ-CHUNK)]           ; one read buffer per connection
   (reader (fn []
             (if-let [d (window-deadline @window)]
               (let [left (- d (now-ms))]
                 (if (pos? left)
                   (let [r (socket/read! client left buf)]
                     (cond
                       (bytes? r)
                       (do (when-not (:started-at @window)
                             (swap! window assoc :started-at (now-ms)))
                           r)
                       (>= (now-ms) d) :timeout
                       :else :eof))
                   :timeout))
               (socket/read! client 0 buf)))))))

(defn buffered?
  "True when bytes of a next request are already buffered (pipelined)."
  [rdr]
  (pos? (avail rdr)))

(defn read-head!
  "Head bytes up to (excl) the first blank-line terminator, remainder left
  buffered. A clean CRLFCRLF terminator returns the head byte-array; a bare-LF
  blank-line terminator (CRLF·LF / LF·CRLF / LFLF) returns :bad-terminator (the
  caller rejects 400 — RFC 9112 §2.2). Also returns :eof (peer closed before any
  terminator) / :timeout (the fill's deadline passed first) / :too-large (the
  head is over max-head, whether or not its terminator has arrived)."
  [rdr max-head]
  (let [{:keys [buf pos]} rdr]
    (loop []
      (let [cur @buf p @pos t (head-terminator cur p)]
        (cond
          ;; H.16: a head that arrived whole is held to max-head as well, before
          ;; its terminator is judged
          (and t (> (- (nth t 0) p) max-head)) :too-large
          (and t (nth t 2))
          (let [idx (nth t 0) head (slice cur p idx)]
            (advance! rdr (+ (- idx p) (nth t 1)))      ; the head and its terminator
            head)
          t :bad-terminator
          (> (avail rdr) max-head) :too-large
          :else
          (let [r (fill! rdr)]
            (if (keyword? r) r (recur))))))))           ; :eof or :timeout

;; A Content-Length is the client's claim, so a body buffer is sized by the
;; bytes that have actually arrived, not by the header: it starts at 64 KB and
;; doubles as chunks come in, never past n. An idle client that sent only a
;; header holds 64 KB, not :max-body, and the copying stays linear (each byte
;; is moved at most twice on average) rather than fill!'s copy of every unread
;; byte on every chunk.
(def ^:private body-initial-capacity 65536)

(defn- grown-capacity
  "The capacity a body buffer of `cap` bytes grows to so that `need` bytes fit:
  at least double, never past `n`."
  [cap need n]
  (min n (max need (* 2 cap))))

(defn- with-room
  "The body buffer `out`, holding `off` bytes, or a bigger copy of it once
  `need` bytes won't fit (see grown-capacity)."
  ^bytes [^bytes out off need n]
  (if (> need (alength out))
    (let [bigger (byte-array (grown-capacity (alength out) need n))]
      (System/arraycopy out 0 bigger 0 off)
      bigger)
    out))

(defn- keep-overrun!
  "When `chunk` runs past the body's last `want` bytes, keep it as the
  reader's buffer, read up to the body's end: the overrun is the next
  request's."
  [{:keys [buf pos]} ^bytes chunk want]
  (when (< want (alength chunk))
    (reset! buf chunk)
    (reset! pos want)))

(defn- fill-body!
  "Fill `out`, holding `off` of the body's `n` bytes, from the reader's fill
  until it holds all n. Answers the body, or the fill's :eof or :timeout."
  [{:keys [fill] :as rdr} out off n]
  (loop [out out off off]
    (let [chunk (when (< off n) (fill))]
      (cond
        (= off n)        out                       ; capacity reached n exactly
        (keyword? chunk) chunk                     ; :eof or :timeout
        :else
        (let [want (min (alength ^bytes chunk) (- n off))
              out  (with-room out off (+ off want) n)]
          (System/arraycopy chunk 0 out off want)
          (keep-overrun! rdr chunk want)
          (recur out (+ off want)))))))

(defn read-body!
  "Next `n` body bytes, remainder left buffered. Returns the body byte-array, or
  :eof (peer closed with < n bytes) / :timeout (the fill's deadline passed
  first) / :too-large (n > max-body). A body larger than the buffer is filled
  in place as chunks arrive, in a buffer that grows with the bytes received."
  [{:keys [buf pos] :as rdr} n max-body]
  (cond
    (> n max-body)      :too-large
    (>= (avail rdr) n)  (take! rdr n)
    :else
    (let [have (avail rdr)
          out  (byte-array (min n (max have body-initial-capacity)))]
      (System/arraycopy @buf @pos out 0 have)
      (advance! rdr have)                          ; drops the fully read buffer
      (fill-body! rdr out have n))))

;; ---- chunked request bodies (F.1) -----------------------------------------
;; The limits ring-chez-adapter uses. A body may spend more wire bytes on
;; framing than on payload only up to a point, and the chunk count is capped so
;; one body can't cost an unbounded number of allocations.
(def ^:private chunk-line-limit 4096)
(def ^:private chunk-overhead-limit 65536)
(def ^:private trailer-limit 8192)

(defn- chunk-count-limit [max-body] (max 16384 (quot max-body 64)))

;; A trailer arrives after framing and routing were decided, so it may not carry
;; a field that would have changed them.
(def ^:private forbidden-trailer-fields
  #{"transfer-encoding" "content-length" "host" "connection" "trailer" "upgrade"
    "expect"})

(defn- line-end
  "Length of the unread line before its CRLF, nil when no CRLF is buffered yet,
  or :bad for a bare CR or LF on the way."
  [{:keys [buf pos]}]
  (let [ba @buf p @pos n (alength ba)]
    (loop [i p]
      (if (>= i n)
        nil
        (let [c (aget ba i)]
          (cond
            (= c LF) :bad
            (= c CR) (cond (>= (inc i) n) nil
                           (= LF (aget ba (inc i))) (- i p)
                           :else :bad)
            :else (recur (inc i))))))))

(defn- next-line!
  "Buffer the next CRLF-terminated line and answer its length (CRLF excluded),
  leaving it unread. Answers :over once the line is longer than `limit`, :bad
  for a bare CR or LF, or the fill's :eof/:timeout."
  [rdr limit]
  (loop []
    (let [le (line-end rdr)]
      (cond
        (= le :bad) :bad
        le (if (> le limit) :over le)
        (> (avail rdr) (inc limit)) :over            ; can't end within limit
        :else (let [r (fill! rdr)] (if (keyword? r) r (recur)))))))

(defn- chunk-size
  "The hex size on the `len`-byte line at the read offset, stopping at a ';'
  (extensions are not checked). :bad without a digit or on any other byte,
  :too-large as soon as the size passes `room`, so it never overflows."
  [{:keys [buf pos]} len room]
  (let [ba @buf p @pos end (+ p len)]
    (loop [i p v 0 any? false]
      (if (or (= i end) (= 59 (aget ba i)))         ; ';'
        (if any? v :bad)
        (let [c (aget ba i)
              d (cond (<= 48 c 57) (- c 48)
                      (<= 97 c 102) (- c 87)
                      (<= 65 c 70) (- c 55))]
          (cond
            (nil? d) :bad
            (> (+ (* v 16) d) room) :too-large
            :else (recur (inc i) (+ (* v 16) d) true)))))))

(defn- skip! [rdr n] (advance! rdr n))

(defn- valid-trailer? [{:keys [buf pos]} len]
  (let [line (String. ^bytes @buf (int @pos) (int len) "UTF-8")
        i    (str/index-of line ":")]
    (boolean
     (and i (pos? i)
          (every? parse/tchar? (subs line 0 i))
          (not (forbidden-trailer-fields (str/lower-case (subs line 0 i))))))))

(defn- read-trailers!
  "Consume the trailer section after the last chunk, through its empty line.
  Answers the wire bytes it used, :bad, :trailers-too-large, or the fill's
  keyword. Valid trailers are dropped."
  [rdr]
  (loop [used 0]
    (let [len (next-line! rdr (- trailer-limit used 2))]
      (cond
        (= len :over) :trailers-too-large
        (keyword? len) len
        (zero? len) (do (skip! rdr 2) (+ used 2))
        (valid-trailer? rdr len) (do (skip! rdr (+ len 2)) (recur (+ used len 2)))
        :else :bad))))

(defn join-pieces
  "One byte array of TOTAL bytes holding the byte arrays PIECES end to end.
  TOTAL must be the sum of their lengths."
  ^bytes [pieces total]
  (let [out (byte-array total)]
    (reduce (fn [off ^bytes piece]
              (System/arraycopy piece 0 out off (alength piece))
              (+ off (alength piece)))
            0 pieces)
    out))

(defn- chunked-init
  "The decoder's state before a chunked body's first size line."
  []
  {:phase :size :left 0 :decoded 0 :chunks 0 :wire 0})

(defn- chunk-data
  "The :data phase: up to `max-n` buffered bytes of the current chunk as
  [st' data], filling when nothing is buffered. Answers `st` to try again
  after a fill, or the fill's keyword."
  [rdr {:keys [left] :as st} max-n]
  (if (zero? (avail rdr))
    (let [r (fill! rdr)] (if (keyword? r) r st))
    (let [n (min left (avail rdr) max-n)
          left' (- left n)]
      [(assoc st :left left' :phase (if (zero? left') :crlf :data)) (take! rdr n)])))

(defn- chunk-crlf
  "The :crlf phase: consume the CRLF after a chunk's data and answer the state
  for the next size line, `st` to try again after a fill, :bad, or the fill's
  keyword."
  [rdr st]
  (if (< (avail rdr) 2)
    (let [r (fill! rdr)] (if (keyword? r) r st))
    (let [ba @(:buf rdr) p @(:pos rdr)]
      (if (and (= CR (aget ba p)) (= LF (aget ba (inc p))))
        (do (skip! rdr 2) (assoc st :phase :size))
        :bad))))

(defn- last-chunk
  "After the zero-size line of `len` bytes: consume it and the trailers, and
  answer [st' nil] with st' :done, or a failure keyword."
  [rdr {:keys [wire] :as st} len wire-limit]
  (skip! rdr (+ len 2))
  (let [t (read-trailers! rdr)]
    (cond
      (keyword? t) t
      (> (+ wire len 2 t) wire-limit) :too-large
      :else [(assoc st :phase :done :wire (+ wire len 2 t)) nil])))

(defn- chunk-header
  "The :size phase: read a size line and answer the state for its data, the
  last chunk's [st' nil], or a failure keyword (a fill's too)."
  [rdr {:keys [decoded chunks wire] :as st} max-body]
  (let [wire-limit (+ max-body chunk-overhead-limit)
        len        (when-not (> wire wire-limit) (next-line! rdr chunk-line-limit))
        size       (when (integer? len) (chunk-size rdr len (- max-body decoded)))]
    (cond
      (nil? len)                                :too-large
      (= len :over)                             :bad
      (keyword? len)                            len
      (keyword? size)                           size
      (zero? size)                              (last-chunk rdr st len wire-limit)
      (>= chunks (chunk-count-limit max-body))  :too-large
      :else
      (do (skip! rdr (+ len 2))
          (assoc st :phase :data :left size
                 :decoded (+ decoded size) :chunks (inc chunks)
                 :wire (+ wire len 2 size 2))))))

(defn- chunked-next!
  "One step of decoding a chunked body. Answers [st' data], where data is up to
  `max-n` bytes of the current chunk (only what's buffered, filling when nothing
  is), or nil once st' is :done (the last chunk, its trailers and their empty
  line consumed). The CRLF after a chunk's data is consumed on the call after
  the data runs out. A failure answers :eof, :timeout, :bad, :too-large or
  :trailers-too-large. The limits are read-chunked!'s. Each phase answers a
  state map to go on with, or the step's answer."
  [rdr st max-body max-n]
  (loop [st st]
    (let [r (case (:phase st)
              :done [st nil]
              :data (chunk-data rdr st max-n)
              :crlf (chunk-crlf rdr st)
              :size (chunk-header rdr st max-body))]
      (if (map? r) (recur r) r))))

(defn read-chunked!
  "Decode a chunked request body (RFC 9112 §7.1), leaving any bytes after it
  buffered. Answers the decoded byte-array, or :eof (peer closed), :timeout
  (the fill's deadline passed), :bad (malformed framing, a bare CR or LF, a size
  line over 4096 bytes, a forbidden or malformed trailer), :too-large (decoded
  past `max-body`, more than (max 16384 (quot max-body 64)) chunks, or more than
  max-body + 65536 wire bytes) or :trailers-too-large (over 8192 bytes)."
  [rdr max-body]
  (loop [pieces [] st (chunked-init)]
    (let [r (chunked-next! rdr st max-body Integer/MAX_VALUE)]
      (if (keyword? r)
        r
        (let [[st' data] r]
          (if data
            (recur (conj pieces data) st')
            (join-pieces pieces (:decoded st'))))))))

;; ---- streamed request bodies (F.12) ----------------------------------------
;; The handler reads the body from the socket as it goes. One pull fn yields
;; the next decoded bytes for both framings and records the end or the first
;; failure in the state atom; the stream and drain! both go through it, so
;; they agree on where the next request starts.

(defn- chunked-pull
  "pull-fn's step for a chunked body, decoding with chunked-next! from the
  state in the atom `cst`."
  [rdr cst max-body]
  (fn [max-n]
    (let [r (chunked-next! rdr @cst max-body max-n)]
      (if (keyword? r)
        r
        (let [[st data] r] (reset! cst st) (or data :end))))))

(defn- length-pull
  "pull-fn's step for a Content-Length body, the bytes still to come in the
  atom `cst` as :left."
  [rdr cst]
  (fn [max-n]
    (let [left (:left @cst)]
      (cond
        (zero? left) :end
        (zero? (avail rdr)) (let [r (fill! rdr)] (if (keyword? r) r (recur max-n)))
        :else (let [n (min left (avail rdr) max-n)]
                (swap! cst update :left - n)
                (take! rdr n))))))

(defn- pull-fn
  "A fn of max-n answering up to max-n decoded body bytes (only what's
  buffered, filling when nothing is), :end once the body is read through, or a
  failure keyword, which it records as the state's :failure."
  [rdr framing max-body state]
  (let [step (if (:chunked framing)
               (chunked-pull rdr (atom (chunked-init)) max-body)
               (length-pull rdr (atom {:left (:length framing)})))]
    (fn [max-n]
      (let [r (step max-n)]
        (cond
          (= r :end)    (do (swap! state assoc :done? true) :end)
          (keyword? r)  (do (swap! state update :failure #(or % r)) r)
          :else         r)))))

(defn- io-failure [cause]
  (java.io.IOException. (str "request body: " (name cause))))

;; Kept as one function: its read-into runs on every read of a streamed body.
;; With the checks, the pull and the read in helpers, draining a 64 KB
;; Content-Length body in 1 KB reads measured median 113.2 us against 105.5
;; for this form (+7.3%), alternating, 6 rounds of 5x3000 drains each,
;; 2026-12-01, load 3.1-3.7.
#_:jolt-metrics/ignore
(defn body-stream
  "A request body read from `rdr` as the reader goes, for `framing` {:length n}
  (n > 0) or {:chunked true}. Answers {:stream InputStream :state atom}; the
  atom holds :done? (read through to its end), :failure (the first failed
  read's cause: :eof :timeout :bad :too-large :trailers-too-large), :started?,
  :closed? and :finished?. The first read of any arity runs `on-first-read`
  once. A read hands out only buffered bytes (filling when none are), -1 at the
  end; a failed read, and every read after one, after close or after finish!,
  throws IOException. close never touches the socket. `max-body` caps a chunked
  body (a Content-Length is checked by the caller)."
  [rdr framing {:keys [max-body on-first-read]}]
  (let [state (atom {:done? false :failure nil :started? false :closed? false :finished? false})
        pull  (pull-fn rdr framing max-body state)
        read-into
        (fn [^bytes bs off len]
          (let [{:keys [failure closed? finished? started? done?]} @state]
            (cond
              ;; checked before any I/O, as InputStream does, so a bad call
              ;; never consumes body bytes it can't hand back
              (or (neg? off) (neg? len) (> len (- (alength bs) off)))
              (throw (IndexOutOfBoundsException.
                      (str "off " off ", len " len ", array " (alength bs))))
              failure   (throw (io-failure failure))
              closed?   (throw (io-failure :closed))
              finished? (throw (io-failure :finished))
              :else
              (do (when-not started?
                    (swap! state assoc :started? true)
                    (when on-first-read (on-first-read)))
                  (cond
                    (zero? len) 0
                    done? -1
                    :else
                    (let [r (pull len)]
                      (cond
                        (= r :end) -1
                        (keyword? r) (throw (io-failure r))
                        :else (do (System/arraycopy r 0 bs off (alength ^bytes r))
                                  (alength ^bytes r)))))))))
        stream (proxy [java.io.InputStream] []
                 (read
                   ([] (let [b (byte-array 1) n (read-into b 0 1)]
                         (if (neg? n) -1 (bit-and (aget b 0) 0xff))))
                   ([bs] (read-into bs 0 (alength ^bytes bs)))
                   ([bs off len] (read-into bs off len)))
                 (close [] (swap! state assoc :closed? true)))]
    {:stream stream :state state ::pull pull}))

(defn finish!
  "Mark a body-stream finished: the handler has returned, so every later read
  of its stream throws."
  [body]
  (swap! (:state body) assoc :finished? true))

(defn drain!
  "Read and discard what's left of a body-stream, at most `limit` decoded bytes.
  True when that reaches the body's end, false when the limit comes first or a
  read fails (recorded as :failure). Works after finish!."
  [{:keys [state] :as body} {:keys [limit] :or {limit 65536}}]
  (let [pull (::pull body)]
    (loop [dropped 0]
      (let [{:keys [done? failure]} @state]
        (cond
          done? true
          failure false
          (> dropped limit) false
          ;; one byte past the limit, so a body of exactly `limit` reaches :end
          :else (let [r (pull (- (inc limit) dropped))]
                  (cond
                    (= r :end) true
                    (keyword? r) false
                    :else (recur (+ dropped (alength ^bytes r))))))))))
