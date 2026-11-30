(ns plumeria.router-test
  (:require [clojure.test :refer [deftest is run-tests]]
            [clojure.string :as str]
            [plumeria.router :as r]))

(def app
  (r/router [(r/GET "/" (fn [_] {:status 200 :body "home"}))
             (r/POST "/echo" (fn [req] {:status 200 :body (:body req)}))]))

(deftest dispatches-and-404s
  (is (= "home" (:body (app {:request-method :get :uri "/"}))))
  (is (= "hi"   (:body (app {:request-method :post :uri "/echo" :body "hi"}))))
  (is (= 404    (:status (app {:request-method :get :uri "/nope"}))))     ; no path
  (is (= 405    (:status (app {:request-method :delete :uri "/"}))))      ; method mismatch
  (is (= "home" (:body (app {:request-method :get :uri "/" :query-string "x=1"}))))         ; query stripped -> matches "/"
  (is (= "hi"   (:body (app {:request-method :post :uri "/echo" :query-string "a=b" :body "hi"})))))

(def param-app
  (r/router [(r/GET "/" (fn [req] {:status 200 :body "home" :path-params-seen (:path-params req)}))
             (r/GET "/users/new" (fn [req] {:status 200 :body "new-user-form" :path-params-seen (:path-params req)}))
             (r/GET "/users/:id" (fn [req] {:status 200 :body (str "user-" (:id (:path-params req)))}))
             (r/GET "/users/:id/posts/:post-id"
               (fn [req] {:status 200 :body (str (:id (:path-params req)) "/" (:post-id (:path-params req)))}))]))

(deftest dispatches-path-params
  (is (= "user-42" (:body (param-app {:request-method :get :uri "/users/42"}))))                  ; single param
  (is (= "42/7" (:body (param-app {:request-method :get :uri "/users/42/posts/7"}))))              ; multi param
  (is (= "new-user-form" (:body (param-app {:request-method :get :uri "/users/new"}))))            ; exact wins over param
  (is (= 404 (:status (param-app {:request-method :get :uri "/users"}))))                          ; wrong shape
  (is (= 404 (:status (param-app {:request-method :get :uri "/users/42/extra"}))))                 ; extra segment
  (is (= 404 (:status (param-app {:request-method :get :uri "/users/"}))))                         ; empty segment rejected
  (is (= "user-42" (:body (param-app {:request-method :get :uri "/users/42" :query-string "x=1"}))))               ; query stripped
  (is (= 405 (:status (param-app {:request-method :post :uri "/users/42"}))))                      ; wrong method
  (is (= {} (:path-params-seen (param-app {:request-method :get :uri "/"}))))                      ; exact match (0-seg) -> {}
  (is (= {} (:path-params-seen (param-app {:request-method :get :uri "/users/new"}))))             ; exact match (2-seg) -> {}
  (is (= "user-:id" (:body (param-app {:request-method :get :uri "/users/:id"})))))                ; a param route's own literal pattern text is never registered as an exact-table entry (final-review fix) -- it still gets matched as a param request, receiving its declared param, instead of silently hitting an exact entry with empty :path-params

(def reordered-app
  (r/router [(r/GET "/users/:id" (fn [req] {:status 200 :body (str "param-" (:id (:path-params req)))}))
             (r/GET "/users/new" (fn [_] {:status 200 :body "exact-new"}))]))

(deftest exact-beats-param-regardless-of-declaration-order
  (is (= "exact-new" (:body (reordered-app {:request-method :get :uri "/users/new"}))))
  (is (= "param-7" (:body (reordered-app {:request-method :get :uri "/users/7"})))))

;; ---- HEAD fallback, 405 + Allow, automatic OPTIONS ---------------------------
(def method-app
  (r/router [(r/GET "/" (fn [req] {:status 200 :body (str "get " (name (:request-method req)))}))
             (r/POST "/" (fn [_] {:status 201 :body "posted"}))
             (r/GET "/users/:id" (fn [req] {:status 200 :body (str "user " (:id (:path-params req)) " " (name (:request-method req)))}))
             (r/PUT "/users/:id" (fn [_] {:status 200 :body "put"}))
             (r/PATCH "/users/:id" (fn [_] {:status 200 :body "patched"}))
             (r/DELETE "/items" (fn [_] {:status 204}))
             (r/GET "/h" (fn [_] {:status 200 :body "get h"}))
             (r/HEAD "/h" (fn [_] {:status 200 :body "explicit head"}))
             (r/OPTIONS "/o" (fn [_] {:status 200 :body "explicit options"}))
             (r/GET "/o" (fn [_] {:status 200 :body "get o"}))]))

(defn- allow [resp] (get-in resp [:headers "Allow"]))

(deftest helpers-build-route-triples
  (is (= :patch (first (r/PATCH "/x" identity))))
  (is (= :head (first (r/HEAD "/x" identity))))
  (is (= :options (first (r/OPTIONS "/x" identity)))))

(deftest head-falls-back-to-get
  (is (= "get head" (:body (method-app {:request-method :head :uri "/"}))))                  ; exact GET
  (is (= "user 7 head" (:body (method-app {:request-method :head :uri "/users/7"}))))        ; param GET
  (is (= "explicit head" (:body (method-app {:request-method :head :uri "/h"}))))            ; explicit HEAD wins
  (is (= 404 (:status (method-app {:request-method :head :uri "/nope"}))))
  (is (= 405 (:status (method-app {:request-method :head :uri "/items"})))))                 ; no GET to fall back to

(deftest method-mismatch-is-405-with-allow
  (let [resp (method-app {:request-method :delete :uri "/"})]
    (is (= 405 (:status resp)))
    (is (= "method not allowed" (:body resp)))
    (is (= "GET, HEAD, OPTIONS, POST" (allow resp))))
  (is (= "GET, HEAD, OPTIONS, PATCH, PUT" (allow (method-app {:request-method :post :uri "/users/9"}))))
  (is (= "DELETE, OPTIONS" (allow (method-app {:request-method :get :uri "/items"}))))       ; no GET, so no HEAD
  (is (= "GET, HEAD, OPTIONS" (allow (method-app {:request-method :put :uri "/h"}))))         ; explicit HEAD not listed twice
  (is (= 405 (:status (method-app {:request-method :delete :uri "/" :query-string "q=1"}))))                 ; query stripped
  (is (= 404 (:status (method-app {:request-method :delete :uri "/nope"})))))                ; no route for the path

(deftest options-answers-automatically
  (let [resp (method-app {:request-method :options :uri "/users/3"})]
    (is (= 204 (:status resp)))
    (is (= "GET, HEAD, OPTIONS, PATCH, PUT" (allow resp))))
  (is (= "explicit options" (:body (method-app {:request-method :options :uri "/o"}))))     ; explicit route wins
  (is (= 404 (:status (method-app {:request-method :options :uri "/nope"}))))
  (is (= 404 (:status (method-app {:request-method :options :uri "*"})))))                   ; asterisk-form not supported

;; ---- *splat catch-all routes ---------------------------------------------------
(defn- echo-params [req] {:status 200 :body (pr-str (:path-params req))})

(def splat-app
  (r/router [(r/GET "/files/*path" echo-params)
             (r/GET "/files/readme" (fn [_] {:status 200 :body "exact readme"}))
             (r/GET "/files/:name/info" (fn [_] {:status 200 :body "param info"}))
             (r/GET "/u/:id/files/*rest" echo-params)
             (r/PUT "/files/*path" (fn [_] {:status 200 :body "put file"}))]))

(defn- body-of [method path] (:body (splat-app {:request-method (keyword (str/lower-case method)) :uri path})))

(deftest splat-captures-the-rest-of-the-path
  (is (= "{:path \"a.txt\"}" (body-of "GET" "/files/a.txt")))                        ; one segment
  (is (= "{:path \"a/b/c.txt\"}" (body-of "GET" "/files/a/b/c.txt")))                ; several, raw
  (is (= "{:path \"a b\"}" (:body (splat-app {:request-method :get :uri "/files/a%20b" :query-string "x=1"}))))     ; query left to :query-string
  (is (= "{:id \"7\", :rest \"x/y\"}" (body-of "GET" "/u/7/files/x/y")))             ; param then splat
  (is (= "put file" (body-of "PUT" "/files/a/b")))
  (is (= "{:path \"a/b\"}" (body-of "HEAD" "/files/a/b"))))                          ; HEAD falls back

(deftest splat-needs-at-least-one-segment
  (is (= 404 (:status (splat-app {:request-method :get :uri "/files"}))))
  (is (= 404 (:status (splat-app {:request-method :get :uri "/files/"}))))
  (is (= 404 (:status (splat-app {:request-method :get :uri "/u//files/x"}))))              ; empty param still rejected
  (is (= 404 (:status (splat-app {:request-method :get :uri "/files//etc/passwd"}))))      ; capture can't start with /
  (is (= "{:path \"a//b\"}" (body-of "GET" "/files/a//b"))))                         ; interior empties stay raw

(deftest exact-and-param-beat-splat
  (is (= "exact readme" (body-of "GET" "/files/readme")))
  (is (= "param info" (body-of "GET" "/files/x/info")))
  (let [reordered (r/router [(r/GET "/files/*path" echo-params)
                             (r/GET "/files/:name" (fn [_] {:status 200 :body "param"}))])]
    (is (= "param" (:body (reordered {:request-method :get :uri "/files/one"}))))
    (is (= "{:path \"one/two\"}" (:body (reordered {:request-method :get :uri "/files/one/two"}))))))

(deftest splat-routes-count-for-405-and-options
  (let [resp (splat-app {:request-method :delete :uri "/files/a/b"})]
    (is (= 405 (:status resp)))
    (is (= "GET, HEAD, OPTIONS, PUT" (allow resp))))
  (is (= 204 (:status (splat-app {:request-method :options :uri "/files/z"})))))

(deftest path-params-are-decoded
  (let [app (r/router [(r/GET "/u/:id" echo-params)
                       (r/GET "/files/*path" echo-params)
                       (r/GET "/n/:name" echo-params)])
        req-for (fn [uri] (app {:request-method :get :uri uri}))]
    (is (= "{:id \"a b\"}"           (:body (req-for "/u/a%20b"))))
    (is (= "{:id \"é\"}"             (:body (req-for "/u/%C3%A9"))))
    (is (= "{:id \"a+b\"}"           (:body (req-for "/u/a+b"))))            ; + is not a space in a path
    (is (= "{:path \"dir/a b.txt\"}" (:body (req-for "/files/dir/a%20b.txt"))))
    (is (= "{:path \"a/b\"}"         (:body (req-for "/files/a%2Fb"))))      ; Review Focus 3
    (is (= "{:name \"a/b\"}"         (:body (req-for "/n/a%2Fb"))))          ; one segment, decoded after matching
    (is (= 400 (:status (req-for "/u/%zz"))))
    (is (= 400 (:status (req-for "/u/%4"))))
    (is (= 400 (:status (req-for "/u/%C3"))))))                             ; truncated UTF-8

(deftest bad-splat-patterns-fail-at-build-time
  (is (thrown? Exception (r/router [(r/GET "/files/*path/more" echo-params)])))       ; not last
  (is (thrown? Exception (r/router [(r/GET "/files/*" echo-params)]))))               ; no name

(deftest star-without-a-name-is-a-literal
  (let [app (r/router [(r/GET "/static/*.js" (fn [_] {:status 200 :body "literal"}))])]
    (is (= "literal" (:body (app {:request-method :get :uri "/static/*.js"}))))
    (is (= 404 (:status (app {:request-method :get :uri "/static/app.js"}))))))

(deftest head-fallback-respects-tiers
  ;; An explicit HEAD route only wins over the GET fallback in the same tier;
  ;; a better-matching GET route in a higher tier answers HEAD, as it would GET.
  (let [app (r/router [(r/GET "/files/readme" (fn [_] {:status 200 :body "exact get"}))
                       (r/HEAD "/files/*p" (fn [_] {:status 200 :body "head splat"}))
                       (r/GET "/u/new" (fn [_] {:status 200 :body "exact get u"}))
                       (r/HEAD "/u/:id" (fn [_] {:status 200 :body "head param"}))
                       (r/GET "/v/:id" (fn [_] {:status 200 :body "get param"}))
                       (r/HEAD "/v/:x" (fn [_] {:status 200 :body "head param v"}))])]
    (is (= "exact get"    (:body (app {:request-method :head :uri "/files/readme"}))))
    (is (= "head splat"   (:body (app {:request-method :head :uri "/files/other"}))))
    (is (= "exact get u"  (:body (app {:request-method :head :uri "/u/new"}))))
    (is (= "head param"   (:body (app {:request-method :head :uri "/u/7"}))))
    (is (= "head param v" (:body (app {:request-method :head :uri "/v/7"}))))))              ; same tier: HEAD first

(deftest methods-from-different-tiers-combine
  (let [app (r/router [(r/GET "/a/new" (fn [_] {:status 200 :body "exact get"}))
                       (r/POST "/a/:x" (fn [_] {:status 200 :body "param post"}))
                       (r/HEAD "/a/:x" (fn [_] {:status 200 :body "param head"}))])]
    (is (= "param post" (:body (app {:request-method :post :uri "/a/new"}))))
    (let [resp (app {:request-method :delete :uri "/a/new"})]
      (is (= 405 (:status resp)))
      (is (= "GET, HEAD, OPTIONS, POST" (allow resp))))                                 ; HEAD listed once
    (is (= "HEAD, OPTIONS, POST" (allow (app {:request-method :put :uri "/a/z"}))))))

(let [{:keys [fail error]} (run-tests 'plumeria.router-test)]
  (when (pos? (+ fail error)) (System/exit 1)))
