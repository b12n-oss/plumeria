(ns plumeria.router
  "Routes-as-data dispatch over Ring request keys. A route is a
  [method path handler] triple, the method a lower-case keyword (`:get`) as
  in :request-method. Path
  segments starting with `:` are params, captured into :path-params on the
  request map (keyword-keyed, percent-decoded as UTF-8). A final `*name` segment is a catch-all: it
  captures the rest of the path (one or more segments, joined by `/`) under
  :name. (router routes) builds a handler that dispatches, exact matches
  always winning over param matches and param matches over catch-alls. A :head
  request with no :head route falls back to the :get route. A path with routes
  but none for the method answers 405 with an Allow header, or 204 with Allow
  for OPTIONS; a path with no routes at all answers 404.

  Matching reads :request-method and :uri only; the query string lives in
  :query-string and is never part of the match.

  Trailing-slash note: exact matches are literal string comparison (`/foo/`
  and `/foo` are different keys), but param matching splits on `/` via
  clojure.string/split, which drops trailing empty segments — so `/users/42/`
  and `/users/42` both match a `/users/:id` route. This asymmetry (param
  routes tolerate a trailing slash, exact routes don't) is a known quirk of
  the underlying split, not a deliberate normalization; don't rely on it.
  Sharpest consequence: it can flip which HANDLER answers a request. Given
  both an exact `/users/new` route and a param `/users/:id` route, a request
  to `/users/new` hits the exact handler, but `/users/new/` (trailing slash)
  MISSES the exact table and falls through to the param handler instead,
  with `:path-params {:id \"new\"}` — a different handler entirely, not just
  a normalized version of the same match. A catch-all inherits the quirk:
  `/files/a/` captures \"a\", and `/files/` doesn't match `/files/*path`,
  so a shorter catch-all such as `/*all` answers `/files/` with
  {:all \"files\"}."
  (:require [clojure.string :as str]))

(defn GET    [path handler] [:get path handler])
(defn POST   [path handler] [:post path handler])
(defn PUT    [path handler] [:put path handler])
(defn DELETE [path handler] [:delete path handler])
(defn PATCH  [path handler] [:patch path handler])
(defn HEAD   [path handler] [:head path handler])
(defn OPTIONS [path handler] [:options path handler])

(defn- hex-val
  "The value 0-15 of a hex digit char, else nil."
  [c]
  (let [d (Character/digit (char c) 16)]
    (when (<= 0 d) d)))

(defn- url-decode
  "Percent-decode s as UTF-8: %XX (either case) is one byte, every other
  char's UTF-8 bytes pass through (`+` stays `+`). nil for a `%` not followed
  by two hex digits, or for bytes that aren't valid UTF-8."
  [s]
  (let [out (java.io.ByteArrayOutputStream.)
        n   (count s)]
    (loop [i 0]
      (if (< i n)
        (let [j (or (str/index-of s "%" i) n)]
          (.write out (.getBytes (subs s i j) "UTF-8"))
          (if (< j n)
            (let [hi (when (< (+ j 2) n) (hex-val (nth s (+ j 1))))
                  lo (when hi (hex-val (nth s (+ j 2))))]
              (when lo
                (.write out (int (+ (* 16 hi) lo)))
                (recur (+ j 3))))
            (recur j)))
        (let [bs  (.toByteArray out)
              res (String. bs "UTF-8")]
          (when (java.util.Arrays/equals (.getBytes res "UTF-8") bs)
            res))))))

(defn- decode-params
  "params with every value percent-decoded, or nil when any value is bad."
  [params]
  (reduce-kv (fn [m k v]
               (if-let [d (url-decode v)] (assoc m k d) (reduced nil)))
             {} params))

(defn- param-seg? [seg] (str/starts-with? seg ":"))
(defn- splat-seg?
  "A catch-all segment: `*` then a name starting with a letter. Anything else
  that starts with `*` other than a bare `*` (say `*.js`) stays a literal."
  [seg]
  (boolean (re-matches #"\*[A-Za-z].*" seg)))

(defn- path->segments [path]
  (vec (str/split path #"/")))

(defn- check-splat!
  "Throw unless every `*` segment of the route is named and last."
  [path segments]
  (doseq [[i seg] (map-indexed vector segments)]
    (when (or (= "*" seg) (and (splat-seg? seg) (not= i (dec (count segments)))))
      (throw (ex-info (str "bad route " path ": a catch-all must be a named *segment, and the last one")
                      {:path path})))))

(defn- route->param-entry
  "nil for an all-literal route (it goes in the exact table); else
  {:method :segments :splat :handler}, where :splat is the catch-all's
  keyword (its segment removed from :segments) or nil."
  [[method path handler]]
  (let [segs (path->segments path)]
    (check-splat! path segs)
    (when (some (some-fn param-seg? splat-seg?) segs)
      (let [splat (when (splat-seg? (peek segs)) (keyword (subs (peek segs) 1)))]
        {:method method :segments (if splat (pop segs) segs) :splat splat :handler handler}))))

(defn- match-segments
  "The captured {:param-name value} map when route-segs and req-segs (same
  length) match segment by segment, else nil. A param needs a non-empty
  segment."
  [route-segs req-segs]
  (reduce (fn [params [route-seg req-seg]]
            (cond
              (and (param-seg? route-seg) (seq req-seg))
              (assoc params (keyword (subs route-seg 1)) req-seg)
              (= route-seg req-seg) params
              :else (reduced nil)))
          {} (map vector route-segs req-segs)))

(defn- match-param-route
  "nil if entry's segment shape doesn't match req-segments; else the
  captured params. A catch-all entry matches when its leading segments do
  and the rest starts with a non-empty segment, captured raw (joined by
  `/`) under its :splat key. Interior empty segments stay (`a//b`), but a
  leading one would make the capture start with `/`, so it doesn't match."
  [entry req-segments]
  (let [segs (:segments entry) n (count segs)]
    (if-let [splat (:splat entry)]
      (let [rest-segs (drop n req-segments)]
        (when (seq (first rest-segs))
          (when-let [params (match-segments segs (take n req-segments))]
            (assoc params splat (str/join "/" rest-segs)))))
      (when (= n (count req-segments))
        (match-segments segs req-segments)))))

(defn- find-route
  "[handler path-params] for the route answering one of `methods` on the path,
  or nil. Tiers in order: the exact table, the param routes, the catch-alls;
  within a tier `methods` are tried in order (HEAD before its GET fallback),
  then routes in declaration order. So a better-matching GET route beats an
  explicit HEAD route in a lower tier, as it would for a GET."
  [exact-table tiers methods match-path req-segments]
  (or (some (fn [m] (when-let [h (get exact-table [m match-path])] [h {}])) methods)
      (some (fn [tier]
              (some (fn [m]
                      (some (fn [entry]
                              (when (= (:method entry) m)
                                (when-let [params (match-param-route entry req-segments)]
                                  [(:handler entry) params])))
                            tier))
                    methods))
            tiers)))

(defn- path-methods
  "The set of methods that have a route matching the path."
  [exact-table tiers match-path req-segments]
  (into (into #{} (keep (fn [[[m p] _]] (when (= p match-path) m))) exact-table)
        (keep (fn [entry] (when (match-param-route entry req-segments) (:method entry))))
        (apply concat tiers)))

(defn- allow-header
  "The Allow value for `methods` (keywords): OPTIONS always (the router
  answers it), HEAD whenever :get is there (HEAD falls back to GET), as
  upper-case names, sorted."
  [methods]
  (str/join ", " (sort (map (comp str/upper-case name)
                            (cond-> (conj methods :options)
                              (methods :get) (conj :head))))))

(defn router
  "Build a handler fn: exact [method path] match tried first (always wins
  over a param match, regardless of route declaration order); on a miss,
  scan param routes (paths with `:name` segments) for one whose method and
  segment shape match, capturing param values under :path-params (keyword
  keys, percent-decoded UTF-8 strings; a bad escape answers 400 and the
  handler is not called, and matching runs on the raw segments so `%2F` never
  changes the route shape); catch-all (`*name`) routes are tried after
  every other param route. Routes match :request-method and :uri
  (the query string is :query-string, not part of the match). :uri is matched
  raw, with no normalization, so `/users/%6Eew` does not hit an exact
  `/users/new` route and falls to a `/users/:id` route as {:id \"new\"}. A catch-all that isn't the last segment, or
  has no name, throws ex-info here, when the router is built.

  A HEAD request with no HEAD route falls back to the GET route, tier by
  tier: an explicit HEAD route wins over a GET route in the same tier, and a
  GET route in a higher tier wins over a HEAD route in a lower one (the
  handler still sees :request-method :head; plumeria.write drops the body). When no
  route answers, the methods with a route matching the path decide
  the answer: none is 404; otherwise OPTIONS gets 204 and any other method
  405, both with an Allow header listing those methods plus OPTIONS, and
  HEAD when GET is there. An explicit HEAD or OPTIONS route always wins over
  these automatic answers.

  A route that declares params (has a `:name` segment) is registered ONLY
  as a param route, never also as an exact-table entry for its own literal
  path text — so a route always receives its declared params via
  :path-params, even for the degenerate case of a request whose literal
  path happens to equal the route's own pattern string.

  The handler it builds takes Ring's 1 or 3 arguments (F.13b): with
  (req respond raise) it calls the route's handler with 3 too, and a 400,
  404, 405 or OPTIONS answer goes to respond."
  [routes]
  (let [exact-table  (into {} (map (fn [[m p h]] [[m p] h]) (remove route->param-entry routes)))
        entries      (keep route->param-entry routes)
        tiers        [(vec (remove :splat entries)) (vec (filter :splat entries))]]
    ;; one dispatch for both arities: `call` runs the route's handler, a miss
    ;; answers directly (F.13b: the 3-arity hands it to respond)
    (letfn [(dispatch [req call answer]
              (let [method       (:request-method req)
                    match-path   (:uri req)
                    req-segments (path->segments match-path)
                    hit          (find-route exact-table tiers
                                             (if (= :head method) [:head :get] [method])
                                             match-path req-segments)]
                (if-let [[handler params] hit]
                  (if-let [decoded (decode-params params)]
                    (call handler (assoc req :path-params decoded))
                    (answer {:status 400 :body "bad request"}))
                  (let [methods (path-methods exact-table tiers match-path req-segments)]
                    (answer
                     (cond
                       (empty? methods)     {:status 404 :body "not found"}
                       (= :options method) {:status 204 :headers {"Allow" (allow-header methods)}}
                       :else                {:status 405 :headers {"Allow" (allow-header methods)}
                                             :body "method not allowed"}))))))]
      (fn
        ([req] (dispatch req (fn [h r] (h r)) identity))
        ([req respond raise]
         (dispatch req (fn [h r] (h r respond raise)) respond))))))
