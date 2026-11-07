(ns plumeria.log
  "Formatting for plumeria's :access-log entries (F.18). An entry is a map:
  :request-method :uri :query-string :protocol (nil when the request line
  didn't parse), :status, :bytes (written for the response, head included),
  :duration-ms, :remote-addr, :user-agent, :referer, :time-ms (the wall
  clock when it was logged), and :websocket? for a 101."
  (:require [clojure.string :as str]))

(def ^:private months ["Jan" "Feb" "Mar" "Apr" "May" "Jun" "Jul" "Aug" "Sep" "Oct" "Nov" "Dec"])

(defn- clf-time
  "[dd/Mon/yyyy:HH:mm:ss +0000] for epoch ms, in UTC (civil-from-days, so no
  java.util.Calendar or Locale is needed)."
  [ms]
  (let [secs (quot ms 1000)
        days (quot secs 86400) sod (mod secs 86400)
        z (+ days 719468) era (quot (if (>= z 0) z (- z 146096)) 146097)
        doe (- z (* era 146097))
        yoe (quot (- doe (quot doe 1460) (- (quot doe 36524)) (quot doe 146096)) 365)
        y (+ yoe (* era 400))
        doy (- doe (- (+ (* 365 yoe) (quot yoe 4)) (quot yoe 100)))
        mp (quot (+ (* 5 doy) 2) 153)
        d (inc (- doy (quot (+ (* 153 mp) 2) 5)))
        m (if (< mp 10) (+ mp 3) (- mp 9))
        y (if (<= m 2) (inc y) y)]
    (format "%02d/%s/%d:%02d:%02d:%02d +0000" d (months (dec m)) y
            (quot sod 3600) (quot (mod sod 3600) 60) (mod sod 60))))

(defn- esc
  "Apache's escaping for a logged value: \\ and \" escaped, every control
  byte (below 0x20, and 0x7f) written as \\xhh, so a client can neither end a
  quoted field early nor put terminal escapes in the log."
  [v]
  (let [sb (StringBuilder.)]
    (doseq [c (str v)]
      (let [i (int c)]
        (cond
          (= c \\) (.append sb "\\\\")
          (= c \") (.append sb "\\\"")
          (or (< i 32) (= i 127)) (.append sb (format "\\x%02x" i))
          :else (.append sb c))))
    (str sb)))

(defn- q [v] (if (str/blank? (str v)) "-" (esc v)))

(defn common-log-line
  "The entry in NCSA combined log format:
  host - - [time] \"METHOD uri?query PROTOCOL\" status bytes \"referer\" \"user-agent\""
  [{:keys [remote-addr request-method uri query-string protocol status bytes referer user-agent time-ms]}]
  (str (if remote-addr (esc remote-addr) "-") " - - [" (clf-time (or time-ms (System/currentTimeMillis))) "] \""
       (if request-method
         (q (str (str/upper-case (name request-method)) " " uri (when query-string (str "?" query-string))
                 " " protocol))
         "-")
       "\" " status " " (or bytes 0) " \"" (q referer) "\" \"" (q user-agent) "\""))

(def ^:private writer
  "One agent writes every line, whole and in order, off the connection's
  fiber: a println from several fibers interleaves (Jolt writes the newline
  separately), and a stalled stdout must not hold up a connection."
  (agent nil))

(defn print-log
  "An :access-log fn: one common-log-line per response on *out* (the *out*
  of the caller), written by a single agent so lines never interleave and
  the connection never waits on the write."
  [entry]
  (let [^java.io.Writer out *out*
        line (str (common-log-line entry) "\n")]
    (send-off writer (fn [_] (try (.write out line) (.flush out) (catch Throwable _ nil)) nil))
    nil))

(defn await-log
  "Wait until every line print-log has queued is written (tests, shutdown)."
  []
  (await writer))
