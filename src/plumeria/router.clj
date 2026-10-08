(ns plumeria.router
  "Routes-as-data dispatch. A route is a [method path handler] triple. Path
  segments starting with `:` are params, captured into :path-params on the
  request map (keyword-keyed); (router routes) builds a handler that
  dispatches, exact matches always winning over param matches, 404 on a
  miss. Wildcard routes remain deferred.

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
  a normalized version of the same match."
  (:require [clojure.string :as str]))

(defn GET    [path handler] ["GET" path handler])
(defn POST   [path handler] ["POST" path handler])
(defn PUT    [path handler] ["PUT" path handler])
(defn DELETE [path handler] ["DELETE" path handler])

(defn- param-seg? [seg] (str/starts-with? seg ":"))

(defn- path->segments [path]
  (str/split path #"/"))

(defn- route->param-entry [[method path handler]]
  (when (some param-seg? (path->segments path))
    {:method method :segments (path->segments path) :handler handler}))

(defn- match-param-route
  "nil if entry's segment shape doesn't match req-segments; else the
  captured {:param-name value} map (possibly empty, for an all-literal
  entry — though route->param-entry only creates entries with >=1 param)."
  [entry req-segments]
  (when (= (count (:segments entry)) (count req-segments))
    (reduce (fn [params [route-seg req-seg]]
              (cond
                (and (param-seg? route-seg) (seq req-seg))
                (assoc params (keyword (subs route-seg 1)) req-seg)
                (= route-seg req-seg) params
                :else (reduced nil)))
            {} (map vector (:segments entry) req-segments))))

(defn router
  "Build a handler fn: exact [method path] match tried first (always wins
  over a param match, regardless of route declaration order); on a miss,
  scan param routes (paths with `:name` segments) for one whose method and
  segment shape match, capturing param values under :path-params (keyword
  keys, raw undecoded strings). The match path is the request path with any
  query string (?…) stripped. 404 on a miss. Wildcards remain deferred.

  A route that declares params (has a `:name` segment) is registered ONLY
  as a param route, never also as an exact-table entry for its own literal
  path text — so a route always receives its declared params via
  :path-params, even for the degenerate case of a request whose literal
  path happens to equal the route's own pattern string."
  [routes]
  (let [exact-table  (into {} (map (fn [[m p h]] [[m p] h]) (remove route->param-entry routes)))
        param-routes (vec (keep route->param-entry routes))]
    (fn [req]
      (let [path       (:path req)
            q          (str/index-of path "?")
            match-path (if q (subs path 0 q) path)]
        (if-let [h (get exact-table [(:method req) match-path])]
          (h (assoc req :path-params {}))
          (let [req-segments (path->segments match-path)]
            (if-let [{:keys [handler] :as hit}
                     (some (fn [entry]
                             (when (= (:method entry) (:method req))
                               (when-let [params (match-param-route entry req-segments)]
                                 (assoc entry :params params))))
                           param-routes)]
              (handler (assoc req :path-params (:params hit)))
              {:status 404 :body "not found"})))))))
