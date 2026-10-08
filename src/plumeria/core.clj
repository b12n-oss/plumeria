(ns plumeria.core
  "http-listen: a keep-alive HTTP/1.1 server on Jolt's fiber-parking sockets.
  Each connection runs on its own jolt.fibers fiber: a loop reads a complete
  request (via plumeria.conn), handles it, writes the response, and either
  reads the next request (keep-alive) or closes. An idle window bounds the wait
  for each request (and its body) as a read deadline; size limits bound the
  request itself. Deferred: chunked (request-side); streaming responses are
  shipped via a handler's :stream key (see plumeria.response); routing
  lives in plumeria.router."
  (:require [plumeria.socket :as socket]
            [plumeria.conn :as conn]
            [plumeria.parse :as parse]
            [plumeria.response :as response]
            [jolt.fibers :as fib]))

(def ^:const MAX-HEAD 65536)
(def ^:const MAX-BODY (* 10 1024 1024))
(def ^:const IDLE-MS 15000)
(def ^:const REQUEST-MS 30000)
(def ^:const MAX-REQUESTS 100)

(defn- write-resp!
  "Render `resp` with the given Connection value and write it. Returns true only
  if it rendered normally AND the write succeeded; false if render threw (a
  500/close fallback was sent) OR socket/write! reported a synchronous failure — in
  either case the caller must NOT keep the connection alive. `head?` renders
  the answer to a HEAD request (headers only)."
  ([client resp connection] (write-resp! client resp connection false))
  ([client resp connection head?]
   (let [ok?  (atom true)
         wire (try (response/render resp connection head?)
                   (catch Exception _
                     (reset! ok? false)
                     (response/render {:status 500 :body "error"} "close")))]
     (and (socket/write! client (.getBytes wire "UTF-8")) @ok?))))

(defn- write-stream!
  "Write a streaming response: the header block, then (:stream resp) driven
  via a write! closure that chunk-encodes each call, then the terminator.
  Returns true only if every step succeeded — same true/false contract as
  write-resp!, consumed identically by the keep-alive gate in serve-connection.
  A HEAD request or a bodyless status writes the header block alone and never
  runs the stream fn."
  [client resp connection head?]
  (let [head (try (response/render-head resp connection)
                  (catch Exception _ ::render-failed))]
    (cond
      (= head ::render-failed)
      (do (write-resp! client {:status 500 :body "error"} "close") false)
      (or head? (response/bodyless-status? (or (:status resp) 200)))
      (socket/write! client (.getBytes head "UTF-8"))
      :else
      (if-not (socket/write! client (.getBytes head "UTF-8"))
        false
        (let [ok?    (atom true)
              write! (fn [data]
                       (when-let [framed (response/chunk data)]
                         (when-not (socket/write! client framed)
                           (reset! ok? false)
                           (throw (ex-info "stream write failed" {})))))]
          (try ((:stream resp) write!) (catch Exception _ (reset! ok? false)))
          ;; `and` short-circuits: chunk-end is never attempted once ok? is false.
          (and @ok? (socket/write! client response/chunk-end)))))))

(defn- keep-alive?
  "Whether the connection may persist: HTTP/1.1 defaults keep unless Connection
  has a close token; HTTP/1.0 requires a keep-alive token. Connection is read as
  a token list (parse/connection-tokens), so \"close, TE\" closes. Capped by
  :max-requests."
  [parsed head-str opts served]
  (and (< served (:max-requests opts))
       (let [tokens (parse/connection-tokens head-str)]
         (cond (tokens "close") false
               (tokens "keep-alive") true
               :else (= (:version parsed) "HTTP/1.1")))))

;; ---- per-connection read window -------------------------------------------
;; Two clocks, enforced by conn/from-client's fill: until a request's first
;; bytes arrive the idle window applies (expiry closes silently); from the
;; first byte the request deadline applies to the rest of the head and the body
;; (expiry answers 408). Bytes of a pipelined next request already buffered
;; start the request clock at once.
(defn- arm-window! [window rdr opts]
  (let [now (System/currentTimeMillis)]
    (reset! window {:idle-until (+ now (:idle-ms opts))
                    :request-ms (:request-ms opts)
                    :started-at (when (conn/buffered? rdr) now)})))
(defn- disarm-window! [window] (reset! window nil))
(defn- request-started? [window] (boolean (:started-at @window)))

(def ^:private reject-text
  {400 "bad request" 408 "request timeout" 501 "not implemented"
   505 "http version not supported"})

;; ---- the connection loop --------------------------------------------------
(defn- serve-connection [client handler opts]
  (fib/spawn
   (fn []
     (let [window (atom nil)
           rdr    (conn/from-client client window)]
       (try
         (loop [served 0]
           (arm-window! window rdr opts)
           (let [head (conn/read-head! rdr (:max-head opts))]
             (cond
               (= head :eof) nil                           ; peer closed
               (= head :timeout)                           ; a window ran out
               (when (request-started? window)             ; idle: close silently
                 (write-resp! client {:status 408 :body (reject-text 408)} "close"))
               (= head :bad-terminator)
               (write-resp! client {:status 400 :body "bad request"} "close")
               (= head :too-large)
               (write-resp! client {:status 431 :body "request header fields too large"} "close")
               :else
               (let [head-str (String. head "UTF-8")
                     parsed   (parse/parse-head head-str)]
                 (if (nil? parsed)
                   (write-resp! client {:status 400 :body "bad request"} "close")
                   (let [framing (parse/frame-body head-str)]
                     (if-let [s (:reject framing)]
                       (write-resp! client
                                    {:status s :body (reject-text s "bad request")}
                                    "close")
                       (let [clen (:length framing)
                             ;; the body shares the request deadline: no re-arm
                             body (if (pos? clen)
                                    (conn/read-body! rdr clen (:max-body opts))
                                    (byte-array 0))]
                         (disarm-window! window)          ; the request is in; the handler isn't timed
                         (cond
                           (= body :eof) nil
                           (= body :timeout)
                           (write-resp! client {:status 408 :body (reject-text 408)} "close")
                           (= body :too-large)
                           (write-resp! client {:status 413 :body "payload too large"} "close")
                           :else
                           (let [req     (assoc parsed :body (String. body "UTF-8"))
                                 resp    (try (handler req) (catch Exception _ {:status 500 :body "error"}))
                                 keep    (keep-alive? parsed head-str opts (inc served))
                                 conn-v  (if keep "keep-alive" "close")
                                 head?   (= "HEAD" (:method parsed))
                                 sent-ok (if (:stream resp)
                                           (write-stream! client resp conn-v head?)
                                           (write-resp! client resp conn-v head?))]
                             (when (and keep sent-ok) (recur (inc served)))))))))))))
         (finally
           ;; close on EVERY exit path, including an unanticipated throw from the
           ;; handler loop, so no path leaks the connection's socket.
           (socket/close! client)))))))

(defn http-listen
  "Listen on `port` and serve each connection with (handler req) on its own
  fiber, keep-alive by HTTP/1.1 rules. `opts` may set :max-head :max-body
  :idle-ms (wait for a request's first byte; expiry closes silently)
  :request-ms (from a request's first byte to its last; expiry answers 408)
  :max-requests. Returns at once with a 0-arg stop fn: it closes the
  listening socket, which ends the accept loop; connections already accepted
  finish on their own fibers."
  ([port handler] (http-listen port handler {}))
  ([port handler opts]
   (let [opts (merge {:max-head MAX-HEAD :max-body MAX-BODY :idle-ms IDLE-MS
                      :request-ms REQUEST-MS :max-requests MAX-REQUESTS} opts)
         ss   (socket/listen! "0.0.0.0" port)]
     (fib/spawn
      (fn []
        (loop []
          (when-let [client (socket/accept! ss)]
            (serve-connection client handler opts)
            (recur)))))
     (fn stop! [] (socket/close! ss)))))
