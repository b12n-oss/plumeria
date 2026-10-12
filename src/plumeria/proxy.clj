(ns plumeria.proxy
  "Proxy headers (F.11). With :trusted-proxies set, a request that arrives from
  one of those addresses has :remote-addr, :scheme, :server-name and
  :server-port taken from its Forwarded header (RFC 7239), or failing that its
  X-Forwarded-* headers. Pure: addresses and CIDR ranges are parsed here by
  hand, since only plumeria.socket touches java.net. A failed parse only ever
  means 'not trusted' or 'not an IP', never trust."
  (:require [clojure.string :as str]))

;; ---- addresses and ranges ---------------------------------------------------
(defn- parse-ipv4
  "Four ints for a dotted quad in decimal (no leading zero but `0` itself),
  or nil."
  [s]
  (let [parts (str/split s #"\." -1)]
    (when (= 4 (count parts))
      (let [ns (map (fn [p] (when (re-matches #"0|[1-9][0-9]{0,2}" p)
                              (let [n (parse-long p)] (when (<= n 255) n))))
                    parts)]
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

(defn parse-ip
  "An address string as a vector of byte values: 4 for IPv4 (or an IPv4-mapped
  IPv6 address, ::ffff:a.b.c.d), 16 for IPv6. nil when `s` is not an address."
  [s]
  (when (and (string? s) (not (str/blank? s)))
    (if (str/includes? s ":")
      (when-let [bs (parse-ipv6 s)]
        (if (= (concat (repeat 10 0) [255 255]) (take 12 bs)) (subvec bs 12) bs))
      (parse-ipv4 s))))

(defn parse-range
  "\"addr\" or \"addr/len\" as {:bytes v :len n}, a bare address meaning its
  full length; nil when either part is invalid."
  [s]
  (when (string? s)
    (let [[addr len & more] (str/split s #"/" -1)
          bs (parse-ip addr)]
      (when (and bs (empty? more))
        (let [full (* 8 (count bs))]
          (cond
            (nil? len) {:bytes bs :len full}
            (re-matches #"[0-9]{1,3}" len)
            (let [n (parse-long len)] (when (<= n full) {:bytes bs :len n}))))))))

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
