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
           (java.net Socket)))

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

(defn- check-headers! [headers]
  (doseq [[k v] headers]
    (when-not (re-matches #"[!#$%&'*+.^_`|~0-9A-Za-z-]+" (str k))
      (fail :url "bad header name" {}))
    (when (re-find #"[\r\n\u0000]" (str v))
      (fail :url "header value has CR, LF or NUL" {}))))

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

(defn- write-with-deadline!
  "socket/write! with a deadline: a watchdog fiber closes the connection if
  the write is still going after write-ms, which fails the write."
  [c ^bytes bs]
  (let [done (atom false)
        limit (+ (conn/now-ms) write-ms)]
    (fib/spawn (fn []
                 (loop []
                   (when-not @done
                     (if (>= (conn/now-ms) limit)
                       (socket/close! c)
                       (do (Thread/sleep 50) (recur)))))))
    (try (socket/write! c bs)
         (finally (reset! done true)))))

(defn- parse-head [^bytes head-bytes]
  (let [lines (str/split (String. head-bytes "ISO-8859-1") #"\r\n")
        m (re-matches #"HTTP/1\.[01] (\d{3})(?: .*)?" (first lines))]
    (when-not m (fail :bad-response "bad status line" {}))
    {:status (Long/parseLong (second m))
     :headers (reduce (fn [acc line]
                        (let [i (str/index-of line ":")]
                          (when-not (and i (pos? i)) (fail :bad-response "bad header line" {}))
                          (let [k (str/lower-case (subs line 0 i))
                                v (str/trim (subs line (inc i)))]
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

(defn- read-body! [rdr method {:keys [status headers]}]
  (let [te (some-> (get headers "transfer-encoding") str/lower-case)
        cl (get headers "content-length")]
    (cond
      (or (= method :head) (= status 204) (= status 304) (<= 100 status 199)) empty-body
      (and te (str/includes? te "chunked"))
      (let [r (conn/read-chunked! rdr max-body)] (if (bytes? r) r (body-failure r)))
      cl
      (let [n (try (Long/parseLong cl) (catch Exception _ -1))]
        (when (neg? n) (fail :bad-response "bad content-length" {}))
        (if (zero? n) empty-body
            (let [r (conn/read-body! rdr n max-body)] (if (bytes? r) r (body-failure r)))))
      :else (read-to-eof! rdr))))

(defn request
  "One HTTPS request: {:method :get|:head|:post :url \"https://h[:p]/path?q\"
  :headers {..} :body bytes-or-nil :ca-file path-or-nil}. Answers {:status n
  :headers {lower-name value} :body bytes}; a repeated header keeps its first
  value, except link, which is a vector of every value. :method is only
  :get, :head or :post, and a URL with a space or control character, a header
  name that is not a token or a header value with CR, LF or NUL is refused
  before anything is sent (reason :url). :timeout-ms (default 30000) is one
  total deadline for the whole response, counted from the end of the write.
  Throws ex-info
  \"plumeria: ACME request failed ...\" with {:acme/step :http :reason
  :url|:connect|:tls|:timeout|:closed|:bad-response}. The connection is closed
  and released on every path. Call it only on the :plumeria-acme pool."
  [{:keys [method url ca-file timeout-ms] :as req0}]
  (let [method (if (keyword? method) method (some-> method name keyword))
        _ (when-not (methods-allowed method) (fail :url "method must be :get, :head or :post" {}))
        req (assoc req0 :method method)
        target (parse-url url)
        _ (check-headers! (:headers req))
        sock (try (Socket. ^String (:host target) (int (:port target)))
                  (catch Exception e
                    (fail :connect "cannot connect" {:host (:host target) :port (:port target)
                                                     :cause (.getMessage e)})))]
    (let [c (try (tls/verified-client sock {:host (:host target) :ca-file ca-file})
                 (catch Throwable e
                   (socket/close! sock)
                   (fail :tls "TLS handshake or verification failed"
                         {:host (:host target) :cause (ex-message e)})))]
      (try
        (when-not (write-with-deadline! c (render-request req target))
          (fail :closed "write failed" {}))
        (let [t (or timeout-ms default-timeout-ms)
              now (conn/now-ms)
              ;; :started-at is preset, so the deadline is fixed at now + t
              rdr (conn/from-client c (atom {:idle-until (+ now t) :request-ms t :started-at now}))
              head (conn/read-head! rdr max-head)]
          (when-not (bytes? head)
            (case head
              :eof (fail :closed "connection closed before a response" {})
              :timeout (fail :timeout "read timed out" {})
              (fail :bad-response "bad response head" {})))
          (let [resp (parse-head head)]
            (assoc resp :body (read-body! rdr method resp))))
        (finally
          (socket/close! c)
          (socket/release! c))))))
