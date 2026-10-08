(ns plumeria.router-test
  (:require [clojure.test :refer [deftest is run-tests]]
            [plumeria.router :as r]))

(def app
  (r/router [(r/GET "/" (fn [_] {:status 200 :body "home"}))
             (r/POST "/echo" (fn [req] {:status 200 :body (:body req)}))]))

(deftest dispatches-and-404s
  (is (= "home" (:body (app {:method "GET" :path "/"}))))
  (is (= "hi"   (:body (app {:method "POST" :path "/echo" :body "hi"}))))
  (is (= 404    (:status (app {:method "GET" :path "/nope"}))))     ; no path
  (is (= 405    (:status (app {:method "DELETE" :path "/"}))))      ; method mismatch
  (is (= "home" (:body (app {:method "GET" :path "/?x=1"}))))         ; query stripped -> matches "/"
  (is (= "hi"   (:body (app {:method "POST" :path "/echo?a=b" :body "hi"})))))

(def param-app
  (r/router [(r/GET "/" (fn [req] {:status 200 :body "home" :path-params-seen (:path-params req)}))
             (r/GET "/users/new" (fn [req] {:status 200 :body "new-user-form" :path-params-seen (:path-params req)}))
             (r/GET "/users/:id" (fn [req] {:status 200 :body (str "user-" (:id (:path-params req)))}))
             (r/GET "/users/:id/posts/:post-id"
               (fn [req] {:status 200 :body (str (:id (:path-params req)) "/" (:post-id (:path-params req)))}))]))

(deftest dispatches-path-params
  (is (= "user-42" (:body (param-app {:method "GET" :path "/users/42"}))))                  ; single param
  (is (= "42/7" (:body (param-app {:method "GET" :path "/users/42/posts/7"}))))              ; multi param
  (is (= "new-user-form" (:body (param-app {:method "GET" :path "/users/new"}))))            ; exact wins over param
  (is (= 404 (:status (param-app {:method "GET" :path "/users"}))))                          ; wrong shape
  (is (= 404 (:status (param-app {:method "GET" :path "/users/42/extra"}))))                 ; extra segment
  (is (= 404 (:status (param-app {:method "GET" :path "/users/"}))))                         ; empty segment rejected
  (is (= "user-42" (:body (param-app {:method "GET" :path "/users/42?x=1"}))))               ; query stripped
  (is (= 405 (:status (param-app {:method "POST" :path "/users/42"}))))                      ; wrong method
  (is (= {} (:path-params-seen (param-app {:method "GET" :path "/"}))))                      ; exact match (0-seg) -> {}
  (is (= {} (:path-params-seen (param-app {:method "GET" :path "/users/new"}))))             ; exact match (2-seg) -> {}
  (is (= "user-:id" (:body (param-app {:method "GET" :path "/users/:id"})))))                ; a param route's own literal pattern text is never registered as an exact-table entry (final-review fix) -- it still gets matched as a param request, receiving its declared param, instead of silently hitting an exact entry with empty :path-params

(def reordered-app
  (r/router [(r/GET "/users/:id" (fn [req] {:status 200 :body (str "param-" (:id (:path-params req)))}))
             (r/GET "/users/new" (fn [_] {:status 200 :body "exact-new"}))]))

(deftest exact-beats-param-regardless-of-declaration-order
  (is (= "exact-new" (:body (reordered-app {:method "GET" :path "/users/new"}))))
  (is (= "param-7" (:body (reordered-app {:method "GET" :path "/users/7"})))))

;; ---- HEAD fallback, 405 + Allow, automatic OPTIONS ---------------------------
(def method-app
  (r/router [(r/GET "/" (fn [req] {:status 200 :body (str "get " (:method req))}))
             (r/POST "/" (fn [_] {:status 201 :body "posted"}))
             (r/GET "/users/:id" (fn [req] {:status 200 :body (str "user " (:id (:path-params req)) " " (:method req))}))
             (r/PUT "/users/:id" (fn [_] {:status 200 :body "put"}))
             (r/PATCH "/users/:id" (fn [_] {:status 200 :body "patched"}))
             (r/DELETE "/items" (fn [_] {:status 204}))
             (r/GET "/h" (fn [_] {:status 200 :body "get h"}))
             (r/HEAD "/h" (fn [_] {:status 200 :body "explicit head"}))
             (r/OPTIONS "/o" (fn [_] {:status 200 :body "explicit options"}))
             (r/GET "/o" (fn [_] {:status 200 :body "get o"}))]))

(defn- allow [resp] (get-in resp [:headers "Allow"]))

(deftest helpers-build-route-triples
  (is (= "PATCH"   (first (r/PATCH "/x" identity))))
  (is (= "HEAD"    (first (r/HEAD "/x" identity))))
  (is (= "OPTIONS" (first (r/OPTIONS "/x" identity)))))

(deftest head-falls-back-to-get
  (is (= "get HEAD" (:body (method-app {:method "HEAD" :path "/"}))))                  ; exact GET
  (is (= "user 7 HEAD" (:body (method-app {:method "HEAD" :path "/users/7"}))))        ; param GET
  (is (= "explicit head" (:body (method-app {:method "HEAD" :path "/h"}))))            ; explicit HEAD wins
  (is (= 404 (:status (method-app {:method "HEAD" :path "/nope"}))))
  (is (= 405 (:status (method-app {:method "HEAD" :path "/items"})))))                 ; no GET to fall back to

(deftest method-mismatch-is-405-with-allow
  (let [resp (method-app {:method "DELETE" :path "/"})]
    (is (= 405 (:status resp)))
    (is (= "method not allowed" (:body resp)))
    (is (= "GET, HEAD, OPTIONS, POST" (allow resp))))
  (is (= "GET, HEAD, OPTIONS, PATCH, PUT" (allow (method-app {:method "POST" :path "/users/9"}))))
  (is (= "DELETE, OPTIONS" (allow (method-app {:method "GET" :path "/items"}))))       ; no GET, so no HEAD
  (is (= "GET, HEAD, OPTIONS" (allow (method-app {:method "PUT" :path "/h"}))))         ; explicit HEAD not listed twice
  (is (= 405 (:status (method-app {:method "DELETE" :path "/?q=1"}))))                 ; query stripped
  (is (= 404 (:status (method-app {:method "DELETE" :path "/nope"})))))                ; no route for the path

(deftest options-answers-automatically
  (let [resp (method-app {:method "OPTIONS" :path "/users/3"})]
    (is (= 204 (:status resp)))
    (is (= "GET, HEAD, OPTIONS, PATCH, PUT" (allow resp))))
  (is (= "explicit options" (:body (method-app {:method "OPTIONS" :path "/o"}))))     ; explicit route wins
  (is (= 404 (:status (method-app {:method "OPTIONS" :path "/nope"}))))
  (is (= 404 (:status (method-app {:method "OPTIONS" :path "*"})))))                   ; asterisk-form not supported

;; ---- F.4b *splat catch-all routes ----------------------------------------------
(defn- echo-params [req] {:status 200 :body (pr-str (:path-params req))})

(def splat-app
  (r/router [(r/GET "/files/*path" echo-params)
             (r/GET "/files/readme" (fn [_] {:status 200 :body "exact readme"}))
             (r/GET "/files/:name/info" (fn [_] {:status 200 :body "param info"}))
             (r/GET "/u/:id/files/*rest" echo-params)
             (r/PUT "/files/*path" (fn [_] {:status 200 :body "put file"}))]))

(defn- body-of [method path] (:body (splat-app {:method method :path path})))

(deftest splat-captures-the-rest-of-the-path
  (is (= "{:path \"a.txt\"}" (body-of "GET" "/files/a.txt")))                        ; one segment
  (is (= "{:path \"a/b/c.txt\"}" (body-of "GET" "/files/a/b/c.txt")))                ; several, raw
  (is (= "{:path \"a%20b\"}" (body-of "GET" "/files/a%20b?x=1")))                    ; undecoded, query stripped
  (is (= "{:id \"7\", :rest \"x/y\"}" (body-of "GET" "/u/7/files/x/y")))             ; param then splat
  (is (= "put file" (body-of "PUT" "/files/a/b")))
  (is (= "{:path \"a/b\"}" (body-of "HEAD" "/files/a/b"))))                          ; HEAD falls back

(deftest splat-needs-at-least-one-segment
  (is (= 404 (:status (splat-app {:method "GET" :path "/files"}))))
  (is (= 404 (:status (splat-app {:method "GET" :path "/files/"}))))
  (is (= 404 (:status (splat-app {:method "GET" :path "/u//files/x"}))))              ; empty param still rejected
  (is (= 404 (:status (splat-app {:method "GET" :path "/files//etc/passwd"}))))      ; capture can't start with /
  (is (= "{:path \"a//b\"}" (body-of "GET" "/files/a//b"))))                         ; interior empties stay raw

(deftest exact-and-param-beat-splat
  (is (= "exact readme" (body-of "GET" "/files/readme")))
  (is (= "param info" (body-of "GET" "/files/x/info")))
  (let [reordered (r/router [(r/GET "/files/*path" echo-params)
                             (r/GET "/files/:name" (fn [_] {:status 200 :body "param"}))])]
    (is (= "param" (:body (reordered {:method "GET" :path "/files/one"}))))
    (is (= "{:path \"one/two\"}" (:body (reordered {:method "GET" :path "/files/one/two"}))))))

(deftest splat-routes-count-for-405-and-options
  (let [resp (splat-app {:method "DELETE" :path "/files/a/b"})]
    (is (= 405 (:status resp)))
    (is (= "GET, HEAD, OPTIONS, PUT" (allow resp))))
  (is (= 204 (:status (splat-app {:method "OPTIONS" :path "/files/z"})))))

(deftest bad-splat-patterns-fail-at-build-time
  (is (thrown? Exception (r/router [(r/GET "/files/*path/more" echo-params)])))       ; not last
  (is (thrown? Exception (r/router [(r/GET "/files/*" echo-params)]))))               ; no name

(deftest star-without-a-name-is-a-literal
  (let [app (r/router [(r/GET "/static/*.js" (fn [_] {:status 200 :body "literal"}))])]
    (is (= "literal" (:body (app {:method "GET" :path "/static/*.js"}))))
    (is (= 404 (:status (app {:method "GET" :path "/static/app.js"}))))))

(deftest head-fallback-respects-tiers
  ;; An explicit HEAD route only wins over the GET fallback in the same tier;
  ;; a better-matching GET route in a higher tier answers HEAD, as it would GET.
  (let [app (r/router [(r/GET "/files/readme" (fn [_] {:status 200 :body "exact get"}))
                       (r/HEAD "/files/*p" (fn [_] {:status 200 :body "head splat"}))
                       (r/GET "/u/new" (fn [_] {:status 200 :body "exact get u"}))
                       (r/HEAD "/u/:id" (fn [_] {:status 200 :body "head param"}))
                       (r/GET "/v/:id" (fn [_] {:status 200 :body "get param"}))
                       (r/HEAD "/v/:x" (fn [_] {:status 200 :body "head param v"}))])]
    (is (= "exact get"    (:body (app {:method "HEAD" :path "/files/readme"}))))
    (is (= "head splat"   (:body (app {:method "HEAD" :path "/files/other"}))))
    (is (= "exact get u"  (:body (app {:method "HEAD" :path "/u/new"}))))
    (is (= "head param"   (:body (app {:method "HEAD" :path "/u/7"}))))
    (is (= "head param v" (:body (app {:method "HEAD" :path "/v/7"}))))))              ; same tier: HEAD first

(deftest methods-from-different-tiers-combine
  (let [app (r/router [(r/GET "/a/new" (fn [_] {:status 200 :body "exact get"}))
                       (r/POST "/a/:x" (fn [_] {:status 200 :body "param post"}))
                       (r/HEAD "/a/:x" (fn [_] {:status 200 :body "param head"}))])]
    (is (= "param post" (:body (app {:method "POST" :path "/a/new"}))))
    (let [resp (app {:method "DELETE" :path "/a/new"})]
      (is (= 405 (:status resp)))
      (is (= "GET, HEAD, OPTIONS, POST" (allow resp))))                                 ; HEAD listed once
    (is (= "HEAD, OPTIONS, POST" (allow (app {:method "PUT" :path "/a/z"}))))))

(let [{:keys [fail error]} (run-tests 'plumeria.router-test)]
  (when (pos? (+ fail error)) (System/exit 1)))
