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
  (is (= 404    (:status (app {:method "DELETE" :path "/"}))))      ; method mismatch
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
  (is (= 404 (:status (param-app {:method "POST" :path "/users/42"}))))                      ; wrong method
  (is (= {} (:path-params-seen (param-app {:method "GET" :path "/"}))))                      ; exact match (0-seg) -> {}
  (is (= {} (:path-params-seen (param-app {:method "GET" :path "/users/new"}))))             ; exact match (2-seg) -> {}
  (is (= "user-:id" (:body (param-app {:method "GET" :path "/users/:id"})))))                ; a param route's own literal pattern text is never registered as an exact-table entry (final-review fix) -- it still gets matched as a param request, receiving its declared param, instead of silently hitting an exact entry with empty :path-params

(def reordered-app
  (r/router [(r/GET "/users/:id" (fn [req] {:status 200 :body (str "param-" (:id (:path-params req)))}))
             (r/GET "/users/new" (fn [_] {:status 200 :body "exact-new"}))]))

(deftest exact-beats-param-regardless-of-declaration-order
  (is (= "exact-new" (:body (reordered-app {:method "GET" :path "/users/new"}))))
  (is (= "param-7" (:body (reordered-app {:method "GET" :path "/users/7"})))))

(let [{:keys [fail error]} (run-tests 'plumeria.router-test)]
  (when (pos? (+ fail error)) (System/exit 1)))
