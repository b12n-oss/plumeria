(ns plumeria.proxy
  "Proxy headers (F.11). With :trusted-proxies set, a request that arrives from
  one of those addresses has :remote-addr, :scheme, :server-name and
  :server-port taken from its Forwarded header (RFC 7239), or failing that its
  X-Forwarded-* headers. Pure: addresses and CIDR ranges are parsed here by
  hand, since only plumeria.socket touches java.net. A failed parse only ever
  means 'not trusted' or 'not an IP', never trust."
  (:require [clojure.string :as str]
            [plumeria.parse :as parse]))

;; ---- addresses and ranges ---------------------------------------------------
(defn- octet
  "A decimal IPv4 part (no leading zero but `0` itself) as an int up to 255, or nil."
  [p]
  (when (re-matches #"0|[1-9][0-9]{0,2}" p)
    (let [n (parse-long p)] (when (<= n 255) n))))

(defn- parse-ipv4
  "Four ints for a dotted quad in decimal (no leading zero but `0` itself),
  or nil."
  [s]
  (let [parts (str/split s #"\." -1)]
    (when (= 4 (count parts))
      (let [ns (map octet parts)]
        (when (every? some? ns) (vec ns))))))

(defn- hex-group [g]
  (when (re-matches #"[0-9a-f]{1,4}" g)
    (let [n (Long/parseLong g 16)] [(quot n 256) (mod n 256)])))

(defn- groups->bytes
  "The bytes of a run of IPv6 groups, the last of which may be a dotted IPv4
  tail; nil when any group is malformed."
  [groups]
  (let [tail (last groups)
        v4   (when (and tail (str/includes? tail ".")) (parse-ipv4 tail))
        hex  (if v4 (butlast groups) groups)]
    (when (or v4 (not (and tail (str/includes? tail "."))))
      (let [bs (map hex-group hex)]
        (when (every? some? bs)
          (vec (concat (apply concat bs) v4)))))))

(defn- split-groups [s]
  (if (= "" s) [] (str/split s #":" -1)))

(defn- parse-ipv6
  "Sixteen ints for an IPv6 address (one `::` at most, an optional dotted IPv4
  tail, case-insensitive, a %zone suffix dropped), or nil."
  [s]
  (let [s     (str/lower-case (first (str/split s #"%" 2)))
        halves (str/split s #"::" -1)]
    (case (count halves)
      1 (let [bs (groups->bytes (split-groups s))]
          (when (= 16 (count bs)) bs))
      2 (let [l (groups->bytes (split-groups (first halves)))
              r (groups->bytes (split-groups (second halves)))]
          (when (and l r (<= (+ (count l) (count r)) 14))
            (vec (concat l (repeat (- 16 (count l) (count r)) 0) r))))
      nil)))

(defn- unmap-v4
  "`bs` (16 ints), or its last 4 when it is an IPv4-mapped address (::ffff:a.b.c.d)."
  [bs]
  (if (= (concat (repeat 10 0) [255 255]) (take 12 bs)) (subvec bs 12) bs))

(defn parse-ip
  "An address string as a vector of byte values: 4 for IPv4 (or an IPv4-mapped
  IPv6 address, ::ffff:a.b.c.d), 16 for IPv6. nil when `s` is not an address."
  [s]
  (when (and (string? s) (not (str/blank? s)))
    (if (str/includes? s ":")
      (some-> (parse-ipv6 s) unmap-v4)
      (parse-ipv4 s))))

(defn- prefix-range
  "{:bytes bs :len n} for the prefix length string `len` (nil: the full
  address) on the address `bs`, or nil when `len` is not a number up to the
  address's bit length."
  [bs len]
  (let [full (* 8 (count bs))]
    (cond
      (nil? len) {:bytes bs :len full}
      (re-matches #"[0-9]{1,3}" len)
      (let [n (parse-long len)] (when (<= n full) {:bytes bs :len n})))))

(defn parse-range
  "\"addr\" or \"addr/len\" as {:bytes v :len n}, a bare address meaning its
  full length; nil when either part is invalid."
  [s]
  (when (string? s)
    (let [[addr len & more] (str/split s #"/" -1)
          bs (parse-ip addr)]
      (when (and bs (empty? more))
        (prefix-range bs len)))))

(defn trusted-ranges
  "The :trusted-proxies entries parsed into ranges, or nil for none. Throws
  IllegalArgumentException naming the first entry that doesn't parse."
  [entries]
  (when (seq entries)
    (mapv (fn [e]
            (or (parse-range e)
                (throw (IllegalArgumentException.
                        (str ":trusted-proxies entry is not an address or CIDR range: "
                             (pr-str e))))))
          entries)))

(defn- in-range? [bs {rb :bytes len :len}]
  (and (= (count bs) (count rb))
       (let [whole (quot len 8) bits (mod len 8)]
         (and (= (subvec bs 0 whole) (subvec rb 0 whole))
              (or (zero? bits)
                  (let [mask (bit-and 0xff (bit-shift-left 0xff (- 8 bits)))]
                    (= (bit-and mask (nth bs whole)) (bit-and mask (nth rb whole)))))))))

(defn trusted?
  "Whether the address string `addr` falls inside one of `ranges` of its own
  family. False for nil ranges and for anything that isn't an address."
  [ranges addr]
  (boolean
   (when-let [bs (and ranges (parse-ip addr))]
     (some #(in-range? bs %) ranges))))

;; ---- reading the headers ----------------------------------------------------
(defn- split-unquoted
  "Split `s` on `sep` outside double-quoted strings (a backslash escapes the
  next character inside one). nil for an unterminated quote."
  [s sep]
  (loop [i 0 start 0 quoted? false parts []]
    ;; >=, not =: a backslash closing the string skips past its end
    (if (>= i (count s))
      (when-not quoted? (conj parts (subs s start)))
      (let [c (.charAt ^String s i)]
        (cond
          (and quoted? (= c \\)) (recur (+ i 2) start quoted? parts)
          (= c \") (recur (inc i) start (not quoted?) parts)
          (and (not quoted?) (= c sep)) (recur (inc i) (inc i) quoted? (conj parts (subs s start i)))
          :else (recur (inc i) start quoted? parts))))))

(defn- pair-value
  "A Forwarded value: a token as is, a quoted string unquoted and unescaped;
  nil for a stray quote."
  [v]
  (if (str/starts-with? v "\"")
    (when (and (>= (count v) 2) (str/ends-with? v "\""))
      (str/replace (subs v 1 (dec (count v))) #"\\(.)" "$1"))
    (when-not (str/includes? v "\"") v)))

(defn- parse-element [el]
  (reduce (fn [m pair]
            (let [pair (str/trim pair)]
              (if (= "" pair)
                m
                (let [i (str/index-of pair "=")
                      k (when (and i (pos? i)) (keyword (str/lower-case (str/trim (subs pair 0 i)))))
                      v (when k (pair-value (str/trim (subs pair (inc i)))))]
                  (cond
                    (nil? v) (reduced nil)
                    (#{:for :proto :host} k) (assoc m k v)
                    :else m)))))
          {}
          (or (split-unquoted el \;) [])))

(defn parse-forwarded
  "A Forwarded header value (RFC 7239) as a vector of element maps with keys
  among :for :proto :host, in order; nil when it is blank or malformed (a pair
  without `=`, an unterminated or stray quote)."
  [s]
  (when-not (str/blank? s)
    (when-let [els (split-unquoted s \,)]
      (let [maps (map parse-element (remove str/blank? els))]
        (when (and (seq maps) (every? some? maps)) (vec maps))))))

(defn- items
  "The non-blank, OWS-trimmed items of a comma list header, or []."
  [v]
  (if v (vec (remove str/blank? (map str/trim (str/split v #",")))) []))

(defn- node-addr
  "The IP address a for= node or X-Forwarded-For item names, without brackets
  or port, or nil for anything that isn't one (unknown, _name, junk)."
  [node]
  (let [n (str/trim node)
        a (cond
            (str/starts-with? n "[") (second (re-matches #"\[([^\]]+)\](?::[0-9]+)?" n))
            (parse-ip n) n
            :else (second (re-matches #"([0-9.]+):[0-9]+" n)))]
    (when (and a (parse-ip a)) a)))

(defn- client-addr
  "Walk the chain (the for= nodes, then the socket peer) from the right past
  trusted hops: the first untrusted one is the client. A non-IP hop stops the
  walk at the hop to its right; with every hop trusted, the leftmost wins."
  [ranges nodes peer]
  (let [chain (conj (vec nodes) peer)]
    (loop [i (dec (count chain)) prev peer]
      (let [a (node-addr (nth chain i))]
        (cond
          (nil? a) prev
          (not (trusted? ranges a)) a
          (zero? i) a
          :else (recur (dec i) a))))))

(defn- valid-port [s]
  (when (and s (re-matches #"[0-9]{1,5}" s))
    (let [n (parse-long s)] (when (<= 1 n 65535) n))))

(defn- forwarded-parts
  "[nodes proto host port] from the Forwarded header when it parses, else from
  the X-Forwarded-* headers: the for= nodes, then the value the nearest proxy
  (the rightmost) wrote for each of the others."
  [h]
  (if-let [fwd (parse-forwarded (get h "forwarded"))]
    [(keep :for fwd) (:proto (peek fwd)) (:host (peek fwd)) nil]
    [(items (get h "x-forwarded-for")) (peek (items (get h "x-forwarded-proto")))
     (peek (items (get h "x-forwarded-host"))) (peek (items (get h "x-forwarded-port")))]))

(defn- forwarded-port
  "The :server-port for a forwarded request: the request's own when neither
  `host` nor `proto` was forwarded, else the host's port, else `port`, else the
  scheme's default (a host without a port means that)."
  [req proto host port]
  (let [host-port (some->> host (re-find #":([0-9]+)$") second valid-port)]
    (cond
      (not (or host proto)) (:server-port req)
      host-port host-port
      (valid-port port) (valid-port port)
      :else (if (= "https" (or proto (name (:scheme req)))) 443 80))))

(defn forwarded-request
  "`req` with :remote-addr, :scheme, :server-name and :server-port taken from
  its Forwarded header, or failing that its X-Forwarded-* headers, when its
  :remote-addr (the socket peer) falls in `ranges`. Unchanged otherwise, and
  when `ranges` is nil. The client address is the rightmost hop that isn't a
  trusted proxy; proto, host and port come from the value the nearest proxy
  wrote (the rightmost)."
  [req {:keys [ranges]}]
  (let [peer (:remote-addr req)]
    (if-not (trusted? ranges peer)
      req
      (let [[nodes proto host port] (forwarded-parts (:headers req))
            proto (#{"http" "https"} (some-> proto str/lower-case))
            host  (when-not (str/blank? host) host)]
        (cond-> (assoc req
                       :remote-addr (client-addr ranges nodes peer)
                       :server-port (forwarded-port req proto host port))
          proto (assoc :scheme (keyword proto))
          host  (assoc :server-name (parse/server-name host)))))))
