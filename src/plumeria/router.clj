(ns plumeria.router
  "Routes-as-data dispatch. A route is a [method path handler] triple. Path
  segments starting with `:` are params, captured into :path-params on the
  request map (keyword-keyed); (router routes) builds a handler that
  dispatches, exact matches always winning over param matches. A HEAD
  request with no HEAD route falls back to the GET route. A path with routes
  but none for the method answers 405 with an Allow header, or 204 with Allow
  for OPTIONS; a path with no routes at all answers 404. Wildcard routes
  remain deferred.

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
(defn PATCH  [path handler] ["PATCH" path handler])
(defn HEAD   [path handler] ["HEAD" path handler])
(defn OPTIONS [path handler] ["OPTIONS" path handler])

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

(defn- find-route
  "[handler path-params] for the route answering `method` on the path, or nil:
  the exact table first, then the param routes in declaration order."
  [exact-table param-routes method match-path req-segments]
  (if-let [h (get exact-table [method match-path])]
    [h {}]
    (some (fn [entry]
            (when (= (:method entry) method)
              (when-let [params (match-param-route entry req-segments)]
                [(:handler entry) params])))
          param-routes)))

(defn- path-methods
  "The set of methods that have a route matching the path."
  [exact-table param-routes match-path req-segments]
  (into (into #{} (keep (fn [[[m p] _]] (when (= p match-path) m))) exact-table)
        (keep (fn [entry] (when (match-param-route entry req-segments) (:method entry))))
        param-routes))

(defn- allow-header
  "The Allow value for `methods`: OPTIONS always (the router answers it), HEAD
  whenever GET is there (HEAD falls back to GET), sorted."
  [methods]
  (str/join ", " (sort (cond-> (conj methods "OPTIONS")
                         (methods "GET") (conj "HEAD")))))

(defn router
  "Build a handler fn: exact [method path] match tried first (always wins
  over a param match, regardless of route declaration order); on a miss,
  scan param routes (paths with `:name` segments) for one whose method and
  segment shape match, capturing param values under :path-params (keyword
  keys, raw undecoded strings). The match path is the request path with any
  query string (?…) stripped. Wildcards remain deferred.

  When no route answers the method: a HEAD request retries the lookup as
  GET (the handler still sees :method \"HEAD\"; plumeria.core drops the
  body). Failing that, the methods with a route matching the path decide
  the answer: none is 404; otherwise OPTIONS gets 204 and any other method
  405, both with an Allow header listing those methods plus OPTIONS, and
  HEAD when GET is there. An explicit HEAD or OPTIONS route always wins over
  these automatic answers.

  A route that declares params (has a `:name` segment) is registered ONLY
  as a param route, never also as an exact-table entry for its own literal
  path text — so a route always receives its declared params via
  :path-params, even for the degenerate case of a request whose literal
  path happens to equal the route's own pattern string."
  [routes]
  (let [exact-table  (into {} (map (fn [[m p h]] [[m p] h]) (remove route->param-entry routes)))
        param-routes (vec (keep route->param-entry routes))]
    (fn [req]
      (let [method       (:method req)
            path         (:path req)
            q            (str/index-of path "?")
            match-path   (if q (subs path 0 q) path)
            req-segments (path->segments match-path)
            hit          (or (find-route exact-table param-routes method match-path req-segments)
                             (when (= "HEAD" method)
                               (find-route exact-table param-routes "GET" match-path req-segments)))]
        (if-let [[handler params] hit]
          (handler (assoc req :path-params params))
          (let [methods (path-methods exact-table param-routes match-path req-segments)]
            (cond
              (empty? methods)     {:status 404 :body "not found"}
              (= "OPTIONS" method) {:status 204 :headers {"Allow" (allow-header methods)}}
              :else                {:status 405 :headers {"Allow" (allow-header methods)}
                                    :body "method not allowed"})))))))
