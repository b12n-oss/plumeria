(ns plumeria.acme.http
  "A small private HTTPS client for the ACME calls (F.19). It is not a public
  HTTP client: https only, Connection: close, one request per connection.
  Callers run it only on the :plumeria-acme pool, because it resolves DNS."
  (:require [clojure.string :as str]
            [plumeria.conn :as conn]
            [plumeria.socket :as socket]
            [plumeria.tls :as tls]
            [jolt.fibers :as fib])
  (:import (java.io ByteArrayOutputStream)
           (java.net InetSocketAddress Socket SocketTimeoutException)))

(require 'jolt.socket)

(def ^:private max-body (* 1024 1024))
(def ^:private max-head 16384)
(def ^:private default-timeout-ms 30000)
(def ^:private write-ms 10000)

(defn- fail [reason msg data]
  (throw (ex-info (str "plumeria: ACME request failed: " msg)
                  (merge {:acme/step :http :reason reason} data))))

(defn- ctl? [^String s]
  (boolean (some #(let [c (int %)] (or (<= c 0x20) (= c 0x7f))) s)))

(def ^:private methods-allowed #{:get :head :post})

(defn- parse-url [url]
  (let [m (when (string? url) (re-matches #"https://([^/?#:\[\]@]+)(?::(\d{1,5}))?([/?][^#]*)?(?:#.*)?" url))]
    (when-not m (fail :url "only https URLs are accepted" {:url url}))
    (let [[_ host port target] m
          port (if port (Long/parseLong port) 443)]
      (when-not (<= 1 port 65535) (fail :url "bad port" {:url url}))
      (when (ctl? (str host target)) (fail :url "URL has a space or control character" {}))
      {:host host :port port
       :target (cond (nil? target) "/"
                     (str/starts-with? target "?") (str "/" target)
                     :else target)})))

(def ^:private token-re #"[!#$%&'*+.^_`|~0-9A-Za-z-]+")

;; the client writes these itself, so a caller's copy would duplicate them
(def ^:private client-owned #{"host" "content-length" "connection" "transfer-encoding"})

(defn- check-headers! [headers]
  (doseq [[k v] headers]
    (when-not (re-matches token-re (str k))
      (fail :url "bad header name" {}))
    (when (contains? client-owned (str/lower-case (str k)))
      (fail :url "header is set by the client" {:header (str k)}))
    ;; every C0 control except HTAB, and DEL
    (when (re-find #"[\u0000-\u0008\u000a-\u001f\u007f]" (str v))
      (fail :url "header value has a control character" {}))))

(defn- render-request [{:keys [method headers body]} {:keys [host port target]}]
  (check-headers! headers)
  (let [m (str/upper-case (name method))
        host-h (if (= port 443) host (str host ":" port))
        hs (concat [["Host" host-h] ["User-Agent" "plumeria-acme"] ["Connection" "close"]]
                   (when body [["Content-Length" (str (alength ^bytes body))]])
                   (map (fn [[k v]] [(str k) (str v)]) headers))
        head (str m " " target " HTTP/1.1\r\n"
                  (apply str (map (fn [[k v]] (str k ": " v "\r\n")) hs))
                  "\r\n")
        hb (.getBytes ^String head "UTF-8")]
    (if body
      (let [out (byte-array (+ (alength hb) (alength ^bytes body)))]
        (System/arraycopy hb 0 out 0 (alength hb))
        (System/arraycopy ^bytes body 0 out (alength hb) (alength ^bytes body))
        out)
      hb)))

(defn- watchdog!
  "A fiber that closes `c` once `limit` (conn/now-ms) passes, unless `done`
  is set first; sets `killed` when it closes."
  [c limit done killed]
  (fib/spawn (fn []
               (loop []
                 (cond
                   @done nil
                   (>= (conn/now-ms) limit) (do (reset! killed true) (socket/close! c))
                   :else (do (Thread/sleep 50) (recur)))))))

(defn- write-with-deadline!
  "socket/write! with a deadline: a watchdog fiber closes the connection if
  the write is still going after write-ms, which fails the write. Answers
  true, false (the write failed) or :timeout (the watchdog ended it)."
  [c ^bytes bs]
  (let [done (atom false)
        killed (atom false)]
    (watchdog! c (+ (conn/now-ms) write-ms) done killed)
    (try (let [ok (socket/write! c bs)]
           (if (and (not ok) @killed) :timeout ok))
         (finally (reset! done true)))))

(defn- parse-head [^bytes head-bytes]
  (let [lines (str/split (String. head-bytes "ISO-8859-1") #"\r\n")
        m (re-matches #"HTTP/1\.[01] (\d{3})(?: .*)?" (first lines))
        header-re (re-pattern (str "(" (.pattern ^java.util.regex.Pattern token-re) "):(.*)"))]
    (when-not m (fail :bad-response "bad status line" {}))
    {:status (Long/parseLong (second m))
     :headers (reduce (fn [acc line]
                        (let [hm (re-matches header-re line)]
                          ;; a name that is not a token (obs-fold included) is refused
                          (when-not hm (fail :bad-response "bad header line" {}))
                          (let [k (str/lower-case (second hm))
                                v (str/trim (nth hm 2))]
                            (cond
                              (= k "link") (update acc k (fnil conj []) v)
                              (contains? acc k) acc
                              :else (assoc acc k v)))))
                      {} (rest lines))}))

(defn- body-failure [r]
  (case r
    :eof (fail :closed "connection closed mid-body" {})
    :timeout (fail :timeout "read timed out" {})
    (fail :bad-response (str "bad body: " (name r)) {})))

(defn- read-to-eof! [rdr]
  (let [out (ByteArrayOutputStream.)]
    (loop []
      (let [r (conn/read-body! rdr 1 max-body)]
        (cond
          (bytes? r) (do (.write out ^bytes r 0 1)
                         (when (> (.size out) max-body) (fail :bad-response "body too large" {}))
                         (recur))
          (= r :eof) (.toByteArray out)
          :else (body-failure r))))))

(def ^:private empty-body (byte-array 0))

(defn- bytes-or-fail [r]
  (if (bytes? r) r (body-failure r)))

(defn- no-body? [method status]
  (or (= method :head) (= status 204) (= status 304) (<= 100 status 199)))

(defn- content-length-body! [rdr cl]
  (let [n (try (if (re-matches #"\d+" cl) (Long/parseLong cl) -1) (catch Exception _ -1))]
    (when (neg? n) (fail :bad-response "bad content-length" {}))
    (if (zero? n)
      empty-body
      (bytes-or-fail (conn/read-body! rdr n max-body)))))

(defn- read-body! [rdr method {:keys [status headers]}]
  (let [te (some-> (get headers "transfer-encoding") str/lower-case)
        cl (get headers "content-length")]
    (cond
      (no-body? method status) empty-body
      (and te (str/includes? te "chunked")) (bytes-or-fail (conn/read-chunked! rdr max-body))
      cl (content-length-body! rdr cl)
      :else (read-to-eof! rdr))))

(defn- connect!
  "A connected Socket to the target within `t` ms, or a :connect/:timeout failure."
  [{:keys [host port]} t]
  (let [s (Socket.)]
    (try (.connect s (InetSocketAddress. ^String host (int port)) (int t))
         s
         (catch Exception e
           (try (.close s) (catch Exception _ nil))
           (fail (if (instance? SocketTimeoutException e) :timeout :connect)
                 "cannot connect" {:host host :port port :cause (.getMessage e)})))))

(defn- tls-client!
  "The verified TLS client over `sock`; closes `sock` and fails :tls otherwise."
  [sock {:keys [host]} ca-file]
  (try (tls/verified-client sock {:host host :ca-file ca-file})
       (catch Exception e
         (socket/close! sock)
         (fail :tls "TLS handshake or verification failed"
               {:host host :cause (ex-message e)}))))

(defn- validate-request
  "The request with a keyword :method and its parsed ::target; fails :url
  before anything is sent."
  [{:keys [method timeout-ms] :as req0}]
  (let [method (if (keyword? method) method (some-> method name keyword))]
    (when-not (methods-allowed method) (fail :url "method must be :get, :head or :post" {}))
    (let [target (parse-url (:url req0))]
      (check-headers! (:headers req0))
      (when-not (or (nil? timeout-ms) (and (integer? timeout-ms) (pos? timeout-ms)))
        (fail :url ":timeout-ms must be a positive integer" {}))
      (assoc req0 :method method ::target target))))

(defn- send-request! [c req target]
  (let [w (write-with-deadline! c (render-request req target))]
    (when-not (true? w)
      (if (= w :timeout)
        (fail :timeout "write timed out" {})
        (fail :closed "write failed" {})))))

(defn- read-response! [c method t]
  (let [now (conn/now-ms)
        ;; :started-at is preset, so the deadline is fixed at now + t
        rdr (conn/from-client c (atom {:idle-until (+ now t) :request-ms t :started-at now}))
        head (conn/read-head! rdr max-head)]
    (when-not (bytes? head)
      (case head
        :eof (fail :closed "connection closed before a response" {})
        :timeout (fail :timeout "read timed out" {})
        (fail :bad-response "bad response head" {})))
    (let [resp (parse-head head)]
      (assoc resp :body (read-body! rdr method resp)))))

(defn request
  "One HTTPS request: {:method :get|:head|:post :url \"https://h[:p]/path?q\"
  :headers {..} :body bytes-or-nil :ca-file path-or-nil}. Answers {:status n
  :headers {lower-name value} :body bytes}; a repeated header keeps its first
  value, except link, which is a vector of every value. :method is only
  :get, :head or :post, and a URL with a space or control character, a header
  name that is not a token, a header value with a control character other than
  HTAB, a Host, Content-Length, Connection or Transfer-Encoding header (the
  client owns framing) or a :timeout-ms that is not a positive integer is
  refused before anything is sent (reason :url). :timeout-ms (default 30000)
  bounds the TCP connect (reason :timeout when it runs out) and is also one
  total deadline for the whole response, counted from the end of the write.
  DNS resolution is not bounded by it. A write that outlives its own 10 s
  deadline is reported :timeout. Throws ex-info
  \"plumeria: ACME request failed ...\" with {:acme/step :http :reason
  :url|:connect|:tls|:timeout|:closed|:bad-response}. The connection is closed
  and released on every path. Call it only on the :plumeria-acme pool."
  [req0]
  (let [req (validate-request req0)
        target (::target req)
        t (or (:timeout-ms req) default-timeout-ms)
        c (tls-client! (connect! target t) target (:ca-file req))]
    (try
      (send-request! c req target)
      (read-response! c (:method req) t)
      (finally
        (socket/close! c)
        (socket/release! c)))))
