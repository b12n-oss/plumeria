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

(defn- q [v] (if (str/blank? (str v)) "-" (str/replace (str v) "\"" "\\\"")))

(defn common-log-line
  "The entry in NCSA combined log format:
  host - - [time] \"METHOD uri?query PROTOCOL\" status bytes \"referer\" \"user-agent\""
  [{:keys [remote-addr request-method uri query-string protocol status bytes referer user-agent time-ms]}]
  (str (or remote-addr "-") " - - [" (clf-time (or time-ms (System/currentTimeMillis))) "] \""
       (if request-method
         (q (str (str/upper-case (name request-method)) " " uri (when query-string (str "?" query-string))
                 " " protocol))
         "-")
       "\" " status " " (or bytes 0) " \"" (q referer) "\" \"" (q user-agent) "\""))

(defn print-log
  "An :access-log fn: one common-log-line per response on *out*."
  [entry]
  (println (common-log-line entry)))
