(ns plumeria.conn
  "Per-connection buffered reader over a fill fn (socket/read! in production). Turns
  the stream of read chunks into 'read one complete request, keep the rest':
  read-head! (until CRLFCRLF) and read-body! (N bytes) each leave leftover bytes
  buffered for the next keep-alive request. Byte-exact; the head is decoded to a
  string by the caller, the body may be binary."
  (:require [plumeria.socket :as socket]))

(defn now-ms
  "Milliseconds on the monotonic clock (System/nanoTime), for every deadline the
  server keeps. A wall-clock step (NTP, a manual change) neither fires one early
  nor holds it for the length of the step. Only differences mean anything."
  []
  (quot (System/nanoTime) 1000000))

(def ^:const CR 13)
(def ^:const LF 10)

(defn- head-terminator
  "Index/length/cleanliness of the FIRST blank-line terminator in `ba`, or nil if
  none is present yet, scanning from index `start`. Recognizes CRLFCRLF (clean) and the bare-LF forms CRLF·LF,
  LF·CRLF, LFLF (dirty). Returns [idx term-len clean?]. Stopping at the FIRST blank
  line (not the first CRLFCRLF) prevents a bare-LF blank line from smuggling a
  request hidden after it before a later CRLFCRLF."
  [ba start]
  (let [n (alength ba)]
    (loop [i start]
      (if (> i (- n 2))
        nil
        (let [b (aget ba i)]
          (cond
            (and (= b CR) (< (+ i 3) n)
                 (= (aget ba (+ i 1)) LF) (= (aget ba (+ i 2)) CR) (= (aget ba (+ i 3)) LF))
            [i 4 true]                                  ; CRLFCRLF
            (and (= b CR) (< (+ i 2) n)
                 (= (aget ba (+ i 1)) LF) (= (aget ba (+ i 2)) LF))
            [i 3 false]                                 ; CRLF·LF
            (and (= b LF) (< (+ i 2) n)
                 (= (aget ba (+ i 1)) CR) (= (aget ba (+ i 2)) LF))
            [i 3 false]                                 ; LF·CRLF
            (and (= b LF) (= (aget ba (+ i 1)) LF))
            [i 2 false]                                 ; LFLF
            :else (recur (inc i))))))))

(defn- slice [ba start end]
  (let [out (byte-array (- end start))]
    (System/arraycopy ba start out 0 (- end start))
    out))

(defn reader
  "A reader over `fill` (0-arg fn -> more bytes | :eof), with an accumulating
  buffer and a read offset into it. Reads advance :pos; only a fill copies, when
  it moves the unread bytes to the front of a new buffer with the new chunk, so
  many small reads inside one fill cost each byte one copy."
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

(defn- take!
  "The next `n` unread bytes as a fresh array; the caller has checked
  (<= n (avail rdr))."
  [{:keys [buf pos]} n]
  (let [p @pos out (slice @buf p (+ p n))]
    (reset! pos (+ p n))
    out))

(defn- window-deadline
  "The epoch-ms deadline a window map sets, or nil for none: the request
  deadline once the request has started, else the idle deadline."
  [w]
  (when w
    (if-let [started (:started-at w)]
      (+ started (:request-ms w))
      (:idle-until w))))

(defn from-client
  "A reader that fills from socket/read! on `client`. With a `window` atom it
  enforces the connection's two clocks. The atom holds nil (no bound) or
  {:idle-until ms :request-ms n :started-at ms-or-nil}: until a request's first
  bytes arrive, a fill waits at most until :idle-until; the first bytes stamp
  :started-at, and from then on fills wait at most until :started-at +
  :request-ms, for the rest of the head and the body alike. A fill answers
  :timeout once its deadline has passed, and :eof when the peer closed."
  ([client] (reader (fn [] (socket/read! client))))
  ([client window]
   (reader (fn []
             (if-let [d (window-deadline @window)]
               (let [left (- d (now-ms))]
                 (if (pos? left)
                   (let [r (socket/read! client left)]
                     (cond
                       (bytes? r)
                       (do (when-not (:started-at @window)
                             (swap! window assoc :started-at (now-ms)))
                           r)
                       (>= (now-ms) d) :timeout
                       :else :eof))
                   :timeout))
               (socket/read! client))))))

(defn buffered?
  "True when bytes of a next request are already buffered (pipelined)."
  [rdr]
  (pos? (avail rdr)))

(defn read-head!
  "Head bytes up to (excl) the first blank-line terminator, remainder left
  buffered. A clean CRLFCRLF terminator returns the head byte-array; a bare-LF
  blank-line terminator (CRLF·LF / LF·CRLF / LFLF) returns :bad-terminator (the
  caller rejects 400 — RFC 9112 §2.2). Also returns :eof (peer closed before any
  terminator) / :timeout (the fill's deadline passed first) / :too-large (buffer
  exceeded max-head first)."
  [rdr max-head]
  (let [{:keys [buf pos]} rdr]
    (loop []
      (let [cur @buf p @pos t (head-terminator cur p)]
        (cond
          (and t (nth t 2))
          (let [idx (nth t 0) head (take! rdr (- idx p))]
            (reset! pos (+ idx (nth t 1)))
            head)
          t :bad-terminator
          (> (avail rdr) max-head) :too-large
          :else
          (let [r (fill! rdr)]
            (if (keyword? r) r (recur))))))))           ; :eof or :timeout

(defn read-body!
  "Next `n` body bytes, remainder left buffered. Returns the body byte-array, or
  :eof (peer closed with < n bytes) / :timeout (the fill's deadline passed
  first) / :too-large (n > max-body)."
  [rdr n max-body]
  (if (> n max-body)
    :too-large
    (loop []
      (if (>= (avail rdr) n)
        (take! rdr n)
        (let [r (fill! rdr)]
          (if (keyword? r) r (recur)))))))            ; :eof or :timeout
