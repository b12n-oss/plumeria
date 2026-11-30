(ns plumeria.acme-flow-test
  "F.19 Task 8: one ACME order against the fake CA."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests]]
            [plumeria.acme.flow :as flow]
            [plumeria.acme.proto :as proto]
            [plumeria.acme.store :as store]
            [plumeria.fake-acme :as fake]
            [plumeria.tls :as tls]
            [jolt.crypto.certificates :as certs]
            [jolt.fibers :as fib])
  (:import (java.io File)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(def domains ["a.example" "b.example"])

(defn- tmp-dir []
  (str (Files/createTempDirectory "plumeria-flow" (make-array FileAttribute 0))))

(defn- on-pool [f]
  (let [p (fib/pool {:name :acme-flow-test :size 1})]
    (try (fib/join (fib/spawn f {:pool p}))
         (finally (fib/shutdown! p)))))

(defn- mtimes [dir]
  (into {} (map (fn [^File f] [(.getName f) (.lastModified f)]) (.listFiles (File. ^String dir)))))

(defn- run
  "Starts a fake CA with `script`, runs issue! for `domains` in a fresh (or
  given) dir. Answers {:result chain-map-or-nil :error ex-or-nil :ca ca :challenges atom :dir dir :before mtimes}."
  ([script] (run script {}))
  ([script {:keys [dir attempts http-timeout-ms sleep now-wall prepare] :or {attempts 1}}]
   (let [challenges (atom {})
         ca (fake/start! {:script script
                          :validate (fn [token keyauth] (= keyauth (get @challenges token)))})
         dir (or dir (tmp-dir))
         _ (when prepare (prepare dir (:directory ca)))
         cfg {:domains domains :directory (:directory ca) :dir dir :email "ops@example.com"
              :ca-file (:ca-file ca)}]
     (try
       (let [before (mtimes dir)
             t0 (System/currentTimeMillis)
             one (fn []
                   (let [acct (store/account dir (:directory ca))]
                     (try {:result (on-pool #(flow/issue! (cond-> {:cfg cfg :account acct :challenges challenges
                                                                    :sleep (or sleep (fn [_] nil))
                                                                    :now-wall (or now-wall (fn [] (System/currentTimeMillis)))}
                                                             http-timeout-ms (assoc :http-timeout-ms http-timeout-ms))))}
                          (catch Exception e {:error e}))))
             rs (vec (repeatedly attempts one))]
         (merge (last rs) {:elapsed-ms (- (System/currentTimeMillis) t0) :ca ca :challenges challenges :dir dir :before before :all rs}))
       (finally ((:stop ca)))))))

(defn- no-key? [e]
  (and (not (str/includes? (pr-str (ex-data e)) "PRIVATE KEY"))
       (not (str/includes? (str (ex-message e)) "PRIVATE KEY"))))

(defn- new-orders [ca]
  (count (filter #(and (= :post (:method %)) (= "/new-order" (:uri %))) @(:requests ca))))

(deftest issues-a-certificate
  (let [{:keys [result challenges ca error]} (run nil)]
    (is (nil? error) (str error (ex-data error)))
    (is (str/includes? (:key-pem result) "PRIVATE KEY"))
    (is (empty? @challenges))
    (let [d (tmp-dir)
          cf (str d "/c.pem") kf (str d "/k.pem")]
      (spit cf (:chain-pem result)) (spit kf (:key-pem result))
      (let [p (tls/load-pair {:cert cf :key kf})]
        (is (every? #(tls/cert-matches? (:ctx p) %) domains))
        (tls/free-ctx! (:ctx p)))
      (let [chain (:chain-pem result)
            leaf (certs/str->certificate chain)]
        (is (certs/verify-signature leaf (certs/certificate fake/ca-file)))))
    (is (= 1 (count @(:accounts ca))))))

(deftest existing-account-is-reused
  (let [{:keys [ca all]} (run nil {:attempts 2})]
    (is (every? :result all) (pr-str (map #(some-> % :error ex-data) all)))
    (is (= 1 (count @(:accounts ca))))
    (is (= 2 (count (filter #(and (= :post (:method %)) (= "/account" (:uri %))) @(:requests ca)))) "newAccount is posted every run; the CA answers 200 for the known account")))

(deftest stale-account-url-is-corrected
  (let [bogus "https://localhost:1/acct/gone"
        {:keys [result error dir ca]}
        (run nil {:prepare (fn [d directory]
                             (store/save-account-url! (store/account d directory) bogus))})
        saved (:url (store/account dir (:directory ca)))]
    (is (nil? error) (str (ex-data error)))
    (is (some? result))
    (is (not= bogus saved))
    (is (str/includes? saved "/acct/"))))

(defn- fake-clock
  "{:sleep f :now-wall f :sleeps atom}: now only moves when a sleep happens."
  []
  (let [now (atom 1000000) sleeps (atom [])]
    {:sleeps sleeps
     :sleep (fn [ms] (swap! sleeps conj ms) (swap! now + ms))
     :now-wall (fn [] @now)}))

(deftest pending-authorization-is-polled-then-valid
  (let [{:keys [sleeps] :as clk} (fake-clock)
        {:keys [result error challenges]} (run {:pending-polls 3} clk)]
    (is (nil? error) (str (ex-data error)))
    (is (some? result))
    (is (= (vec (repeat 6 2000)) @sleeps) "3 pending polls for each of the 2 authorizations")
    (is (empty? @challenges))))

(deftest retry-after-zero-still-pauses
  (let [{:keys [sleeps] :as clk} (fake-clock)
        {:keys [error]} (run {:pending-polls 2 :retry-after "0"} clk)]
    (is (nil? error) (str (ex-data error)))
    (is (= (vec (repeat 4 1000)) @sleeps) "a Retry-After of 0 is floored at 1000 ms")))

(deftest endless-pending-hits-the-poll-budget
  (let [{:keys [sleeps] :as clk} (fake-clock)
        {:keys [error challenges]} (run :pending-forever clk)
        d (ex-data error)]
    (is (= :authorization (:acme/step d)))
    (is (= :error (:acme/kind d)))
    (is (str/includes? (str (get-in d [:acme/problem "detail"])) "timed out"))
    (is (= 120000 (reduce + @sleeps)))
    (is (= 60 (count @sleeps)))
    (is (empty? @challenges))
    (is (no-key? error))))

(defn- chk-dirs []
  (count (filter #(str/starts-with? % "plumeria-acme-chk")
                 (.list (File. (System/getProperty "java.io.tmpdir"))))))

(deftest wrong-key-chain-is-rejected
  (let [n0 (chk-dirs)
        {:keys [error]} (run :wrong-key-chain)
        d (ex-data error)]
    (is (= :certificate (:acme/step d)))
    (is (= :error (:acme/kind d)))
    (is (no-key? error))
    (is (= n0 (chk-dirs)))))

(deftest bad-nonce-is-retried
  (let [{:keys [result ca error]} (run :bad-nonce-once)]
    (is (nil? error) (str (ex-data error)))
    (is (some? result))
    (is (= 2 (new-orders ca)))))

(deftest rate-limit-carries-retry-after
  (let [{:keys [error]} (run :rate-limited)]
    (is (= :rate-limited (:acme/kind (ex-data error))))
    (is (= 3600000 (:acme/retry-after-ms (ex-data error))))
    (is (= :order (:acme/step (ex-data error))))
    (is (no-key? error))))

(deftest invalid-authorization
  (let [{:keys [error challenges]} (run :invalid-authorization)
        d (ex-data error)]
    (is (= :invalid (:acme/kind d)))
    (is (= :authorization (:acme/step d)))
    (is (str/includes? (str (get-in d [:acme/problem "detail"])) "fake CA"))
    (is (empty? @challenges))
    (is (no-key? error))))

(deftest stalled-finalize-times-out
  (let [{:keys [error challenges elapsed-ms]} (run :stall-finalize)
        dt elapsed-ms]
    (is (= :finalize (:acme/step (ex-data error))))
    (is (= :error (:acme/kind (ex-data error))))
    (is (< 29000 dt 35000) (str "elapsed " dt))
    (is (empty? @challenges))
    (is (no-key? error))))

(deftest garbled-chain-keeps-old-pair
  (let [dir (tmp-dir)
        _ (spit (str dir "/fullchain.pem") "old chain")
        _ (spit (str dir "/cert.key") "old key")
        before (mtimes dir)
        {:keys [error]} (run :garbled-chain {:dir dir})
        after (mtimes dir)]
    (is (= :certificate (:acme/step (ex-data error))))
    (is (= :error (:acme/kind (ex-data error))))
    (is (= before (select-keys after (keys before))))
    (is (= "old chain" (slurp (str dir "/fullchain.pem"))))
    (is (no-key? error))))

(deftest server-error-is-an-error
  (let [{:keys [error]} (run :server-error)
        d (ex-data error)]
    (is (= :error (:acme/kind d)))
    (is (= :order (:acme/step d)))
    (is (no-key? error))))

(let [{:keys [fail error]} (run-tests 'plumeria.acme-flow-test)]
  (shutdown-agents)
  (System/exit (if (pos? (+ fail error)) 1 0)))
