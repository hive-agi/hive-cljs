(ns hive-cljs.network-witness-test
  "The browser witness: the page's OWN traffic, joined to a declaration made
   before the action ran.

   Every case here is a FAKE — a scripted recorder, never a real browser — so
   the verdicts are the pure judge's, exactly as `hive-cljs.http` judges a
   response it did not send. The five cases are the ones the acceptance card
   names, and each exists because a weaker design passes it for the wrong
   reason:

   1. an unrelated XHR before the matching request  — correlation, not arrival
   2. no request at all                             — absence is positive
   3. the server refuses                            — request ≠ acceptance
   4. the UI is stale after correct HTTP            — the arm window
   5. a harness probe offered as browser evidence   — provenance is identity"
  (:require [clojure.test :refer [deftest is testing]]
            [hive-cljs.boundary :as boundary]
            [hive-cljs.manifest :as manifest]
            [hive-cljs.network :as net]
            [hive-cljs.plan :as plan]
            [hive-cljs.ports :as ports]
            [hive-cljs.schema :as s]
            [hive-cljs.step :as step]
            [hive-cljs.stub.ports :as stub]
            [hive-dsl.result :as r]
            [malli.core :as m]))

;; Copyright (C) 2026 Pedro Gomes Branquinho (BuddhiLW) <pedrogbranquinho@gmail.com>
;;
;; SPDX-License-Identifier: MIT

(def ^:private origin "http://localhost:8280")

(defn- arm
  ([spec] (arm spec 1000))
  ([spec at] (net/normalize-arm spec at)))

(defn- ev
  "One recorded observation, as the adapter emits it."
  ([method url status at] (ev method url status at nil))
  ([method url status at id]
   {:request/method method :request/url url :response/status status
    :at at :request/id (or id (rand-int 100000))}))

;; =============================================================================
;; 1. a request the page did NOT make does not satisfy the declaration
;; =============================================================================

(deftest an-unrelated-xhr-before-the-match-is-not-the-match
  (let [w (net/judge (arm {:check-id :flowers/usage-post :method :post
                           :origin origin :path "/api/usage" :status 201})
                     [(ev "GET" (str origin "/api/unrelated?a=1") 200 1100)
                      (ev "POST" (str origin "/api/usage") 201 1200)])]
    (is (= :ok (:witness/observed w)))
    (is (= :post (get-in w [:witness/request :request/method])))
    (is (= "/api/usage" (get-in w [:witness/request :request/path])) "the MATCHING one, not the first")
    (testing "the unrelated request is reported as seen, not silently dropped"
      (is (= 2 (get-in w [:witness/capture :visited])))
      (is (= 1 (get-in w [:witness/capture :matching])))
      (is (= 1 (get-in w [:witness/capture :unrelated]))))))

(deftest a-same-path-wrong-method-is-not-the-match
  (let [w (net/judge (arm {:check-id :c :method :post :origin origin :path "/api/usage"})
                     [(ev "GET" (str origin "/api/usage") 200 1100)])]
    (is (= :absent (:witness/observed w)) "method is part of the identity")))

(deftest a-wrong-origin-is-not-the-match
  (let [w (net/judge (arm {:check-id :c :method :post :origin origin :path "/api/usage"})
                     [(ev "POST" "http://localhost:9999/api/usage" 200 1100)])]
    (is (= :absent (:witness/observed w)) "origin is part of the identity")))

;; =============================================================================
;; 2. no observed request — absence, told apart from an absent instrument
;; =============================================================================

(deftest nothing-sent-is-a-positive-absence
  (let [w (net/judge (arm {:check-id :c :method :post :origin origin :path "/api/usage"})
                     [(ev "GET" (str origin "/api/unrelated") 200 1100)])]
    (is (= :absent (:witness/observed w)))
    (is (= :fail (:state (net/outcome w))) "an unmet expectation fails the step")
    (is (re-find #"sent no post" (:witness/detail w)))))

(deftest an-empty-capture-is-absence-not-a-missing-sensor
  (let [w (net/judge (arm {:check-id :c :method :post :origin origin :path "/api/usage"}) [])]
    (is (= :absent (:witness/observed w)))
    (is (nil? (net/sensor-of w (keyword "run" "1")))
        "a recorder that ran and saw nothing is not a broken instrument")))

(deftest an-unarmed-expectation-is-unavailable-and-incomplete
  (let [w (net/judge nil [])]
    (is (= :unavailable (:witness/observed w)))
    (is (= :incomplete (:state (net/outcome w))) "never a pass, never a fail")
    (testing "and it is reported as an INSTRUMENT gap"
      (let [sensor (net/sensor-of w (keyword "run" "1"))]
        (is (= :absent (:sensor/status sensor)))
        (is (= :sensor/browser-xhr (:sensor/id sensor)))))))

;; =============================================================================
;; 3. the server refuses — the page sent it, the server did not like it
;; =============================================================================

(deftest a-server-refusal-fails-a-declared-status
  (let [w (net/judge (arm {:check-id :c :method :post :origin origin
                           :path "/api/usage" :status 201})
                     [(ev "POST" (str origin "/api/usage") 503 1100)])]
    (is (= :fail (:witness/observed w)))
    (is (= 503 (get-in w [:witness/request :request/status])) "the status is reported")
    (is (re-find #"503" (:witness/detail w)))
    (is (re-find #"declared \[201\]" (:witness/detail w)))))

(deftest a-request-with-no-response-is-not-a-zero-status
  (let [w (net/judge (arm {:check-id :c :method :post :origin origin
                           :path "/api/usage" :status 200})
                     [(ev "POST" (str origin "/api/usage") nil 1100)])]
    (is (= :fail (:witness/observed w)) "sent, unanswered, and a status was declared")))

(deftest a-declaration-without-a-status-accepts-any-response
  (let [w (net/judge (arm {:check-id :c :method :post :origin origin :path "/api/usage"})
                     [(ev "POST" (str origin "/api/usage") 500 1100)])]
    (is (= :ok (:witness/observed w))
        "`the page sent it` is a separate claim from `the server liked it`")))

;; =============================================================================
;; 4. stale UI — a correct request from BEFORE the arm is not this action's
;; =============================================================================

(deftest a-request-before-the-arm-is-not-a-witness
  (testing "the safe screen's request, from before the click, is outside the window"
    (let [w (net/judge (arm {:check-id :c :method :post :origin origin
                             :path "/api/usage" :status 200} 2000)
                       [(ev "POST" (str origin "/api/usage") 200 1500)])]
      (is (= :absent (:witness/observed w)))
      (is (= 0 (get-in w [:witness/capture :visited])))
      (is (= :fail (:state (net/outcome w)))))))

(deftest a-request-after-the-window-is-not-a-witness
  (let [w (net/judge (arm {:check-id :c :method :post :origin origin
                           :path "/api/usage" :status 200
                           :window-ms 100} 1000)
                     [(ev "POST" (str origin "/api/usage") 200 5000)])]
    (is (= :absent (:witness/observed w)) "a capture is bounded in time")))

(deftest a-capture-is-bounded-in-count
  (let [w (net/judge (arm {:check-id :c :method :post :origin origin
                           :path "/api/none" :limit 2} 1000)
                     [(ev "GET" (str origin "/a") 200 1100)
                      (ev "GET" (str origin "/b") 200 1200)
                      (ev "POST" (str origin "/api/none") 200 1300)])]
    (is (= 2 (get-in w [:witness/capture :visited])))
    (is (= 1 (get-in w [:witness/capture :dropped])))
    (is (= :absent (:witness/observed w)) "the match past the limit was dropped, and said so")))

(deftest a-stale-correct-http-does-not-green-a-missing-click
  (testing "the check the card names: the request happened, but BEFORE the action"
    (let [before (net/judge (arm {:check-id :c :method :post :origin origin
                                  :path "/api/usage" :status 200} 3000)
                            [(ev "POST" (str origin "/api/usage") 200 2000)])
          after  (net/judge (arm {:check-id :c :method :post :origin origin
                                  :path "/api/usage" :status 200} 3000)
                            [(ev "POST" (str origin "/api/usage") 200 3500)])]
      (is (= :absent (:witness/observed before)))
      (is (= :ok (:witness/observed after)))
      (is (not= (:witness/observed before) (:witness/observed after))
          "the same traffic, a different verdict, decided only by the arm"))))

;; =============================================================================
;; 5. provenance — a harness probe is never a browser witness
;; =============================================================================

(deftest a-harness-observation-cannot-satisfy-a-browser-check
  (let [browser-check #{:browser}
        harness (net/harness-evidence :c {:state :pass :detail "post x -> 200"}
                                      (keyword "run" "1"))
        witness (net/judge (arm {:check-id :c :method :post :origin origin
                                 :path "/x" :status 200})
                           [(ev "POST" (str origin "/x") 200 1100)])]
    (is (= :harness (:evidence/source harness)))
    (is (false? (net/accepted-source? browser-check harness))
        "an out-of-band probe can never stand in for the page's own request")
    (is (true? (net/accepted-source? browser-check
                                      (net/witness-evidence witness (keyword "run" "1")))))
    (is (= :browser (:evidence/source (net/witness-evidence witness (keyword "run" "1")))))))

;; =============================================================================
;; Secrets are never captured
;; =============================================================================

(deftest a-query-string-never-reaches-a-witness
  (let [w (net/judge (arm {:check-id :c :method :post :origin origin
                           :path "/api/usage" :status 201})
                     [(ev "POST" (str origin "/api/usage?token=sk_live_SECRET") 201 1100)])]
    (is (= :ok (:witness/observed w)) "the query is not part of the identity")
    (is (not (clojure.string/includes? (pr-str w) "SECRET"))
        "and it is not copied into the report either")
    (is (not (clojure.string/includes? (pr-str (net/witness-evidence w (keyword "run" "1")))
                                       "SECRET")))))

;; =============================================================================
;; The step vocabulary — compiled, not hand-built
;; =============================================================================

(deftest the-witness-steps-compile-as-data
  (let [a (:ok (step/compile-step [:arm-witness {:check-id :c :method :post
                                                 :origin origin :path "/api/usage"}]))
        e (:ok (step/compile-step [:expect-request {:check-id :c :method :post
                                                    :origin origin :path "/api/usage"
                                                    :status #{200 201}}]))]
    (is (m/validate s/Op a))
    (is (m/validate s/Op e))
    (is (= :witness (:op/channel a) (:op/channel e)))
    (testing ":expect-request asserts and only observes; :arm-witness is an action"
      (is (step/assertion-op? e))
      (is (step/read-only-op? e))
      (is (not (step/read-only-op? a))))))

(deftest malformed-witness-steps-fail-the-plan
  (is (= :step/malformed (:error (step/compile-step [:arm-witness {:check-id :c :origin "localhost:8280"}])))
      "an origin carries its scheme")
  (is (= :step/malformed (:error (step/compile-step [:expect-request {:origin origin}])))
      "a check id is required")
  (is (= :step/malformed (:error (step/compile-step [:expect-request {:check-id :c :origin origin
                                                                      :want :absent :status 200}])))
      "absence cannot declare a status")
  (is (= :step/malformed (:error (step/compile-step [:arm-witness {:check-id :c :origin origin
                                                                   :path "/x?y"}])))
      "a path is not a query string"))

;; =============================================================================
;; The boundary — through a scripted recorder, the whole plan
;; =============================================================================

(defn- witness-driver
  "A driver that records the page's traffic and answers `events` for every arm."
  [events]
  (-> (stub/driver stub/always-pass)
      (stub/with-witness events)))

(def ^:private raw
  {:hive.cljs/shadow {:port 9630}
   :hive.cljs/builds {:app {:http-port 8280}}
   :hive.cljs/e2e
   {:http-allow ["localhost:8280"]
    :scenarios
    [{:id :usage :build :app
      :steps [[:goto "/"]
              [:arm-witness {:check-id :flowers/usage-post :method :post
                             :origin origin :path "/api/usage"}]
              [:click :#save]
              [:expect-request {:check-id :flowers/usage-post :method :post
                                :origin origin :path "/api/usage" :status 201}]
              [:expect-text :#status "Saved"]]}]}})

(defn- run-scenario [driver]
  (let [m (:ok (manifest/parse raw "/tmp/hive-cljs-witness"))]
    (boundary/run-scenario! {:driver driver
                             :cljs-eval (stub/cljs-eval (constantly true))}
                            m :usage)))

(deftest the-plan-arms-before-the-action-and-judges-after-it
  (let [d (witness-driver [(ev "GET" (str origin "/api/boot") 200 1)
                           (ev "POST" (str origin "/api/usage") 201 2)])
        rep (:ok (run-scenario d))
        steps (:run/steps rep)]
    (is (= :pass (:run/state rep)) (pr-str rep))
    (is (= [:goto :arm-witness :click :expect-request :expect-text]
           (mapv :step/kind steps)))
    (testing "the arm was taken BEFORE the click"
      (is (= :pass (:step/state (nth steps 1)))))
    (testing "and the expectation judged the recorded traffic"
      (is (= :pass (:step/state (nth steps 3))))
      (is (re-find #"→ 201" (:step/detail (nth steps 3)))))))

(deftest a-refused-request-fails-the-scenario-and-halts-it
  (let [d (witness-driver [(ev "POST" (str origin "/api/usage") 422 2)])
        rep (:ok (run-scenario d))
        steps (:run/steps rep)]
    (is (= :fail (:run/state rep)))
    (is (= :fail (:step/state (nth steps 3))))
    (is (= :skipped (:step/state (nth steps 4))) "later steps do not run")))

(deftest a-driver-that-cannot-watch-is-incomplete-not-absent
  (let [d (stub/driver stub/always-pass)
        rep (:ok (run-scenario d))
        result (nth (:run/steps rep) 3)
        witness (:step/witness result)]
    (is (= :incomplete (:run/state rep))
        "an instrument that was never there proves nothing, and fails nothing")
    (is (= :incomplete (:step/state result)))
    (is (= :unavailable (:witness/observed witness)))
    (is (= :browser (:witness/source witness)))
    (is (= :flowers/usage-post (:witness/check-id witness)))
    (is (nil? (:witness/request witness))
        "an unavailable instrument supplies no request-shaped observation")))

;; =============================================================================
;; A Planos-style generated scenario — the shape the generator emits
;; =============================================================================

(deftest a-planos-generated-input-compiles-and-runs
  (testing "app declarations + served route inventory -> the same EDN the generator emits"
    (let [declared {:case/id :funeraria/record-usage
                    :case/control :#save
                    :case/operation :flowers/record-usage
                    :case/route {:method :post :path "/api/usage"}
                    :case/check {:check/id :flowers/usage-post
                                 :check/want :present
                                 :check/step 3}
                    :case/effect-display {:selector :#status :text "Saved"}}
          env {:base-url origin}
          steps (let [{:keys [case/control case/route case/check case/effect-display]} declared
                      {:keys [method path]} route]
                  [[:goto "/"]
                   [:arm-witness {:check-id (:check/id check)
                                  :method method
                                  :origin (:base-url env)
                                  :path path}]
                   [:click control]
                   [:expect-request {:check-id (:check/id check)
                                     :method method
                                     :origin (:base-url env)
                                     :path path
                                     :status 201}]
                   [:expect-text (:selector effect-display) (:text effect-display)]])
          generated {:id :funeraria-record-usage :build :app :steps steps}
          m (:ok (manifest/parse (assoc-in raw [:hive.cljs/e2e :scenarios] [generated])
                                 "/tmp/hive-cljs-witness"))
          planned (:ok (plan/plan-for-id m :funeraria-record-usage))]
      (is (m/validate s/RunPlan planned) "the generated scenario is a valid plan")
      (is (= [:goto :arm-witness :click :expect-request :expect-text]
             (mapv :op/kind (:plan/ops planned))))
      (testing "the declaration ids survive into the compiled ops"
        (is (= :flowers/usage-post
               (get-in planned [:plan/ops 1 :op/args 0 :check-id])))
        (is (= :flowers/usage-post
               (get-in planned [:plan/ops 3 :op/args 0 :check-id]))))
      (testing "run-plan report preserves the normalized browser witness"
        (let [d (witness-driver [(ev "POST" (str origin "/api/usage") 201 1100 42)])
              rep (:ok (boundary/run-plan! {:driver d
                                            :cljs-eval (stub/cljs-eval (constantly true))}
                                           planned))
              witness (:step/witness (nth (:run/steps rep) 3))
              request (:witness/request witness)]
          (is (= :pass (:run/state rep)) (pr-str rep))
          (is (= :flowers/usage-post (:witness/check-id witness)))
          (is (= :browser (:witness/source witness)))
          (is (= :ok (:witness/observed witness)))
          (is (= {:request/method :post
                  :request/origin origin
                  :request/path "/api/usage"
                  :request/status 201
                  :request/correlation 42}
                 (dissoc request :request/at)))
          (is (and (integer? (:request/at request))
                   (pos? (:request/at request)))
              "request time is the positive numeric observation timestamp")
          (is (not-any? #(contains? request %) [:request/headers :request/body :request/query])))))))

;; =============================================================================
;; hive-test evidence shape
;; =============================================================================

(deftest a-witness-renders-as-portable-evidence
  (let [w (net/judge (arm {:check-id :flowers/usage-post :method :post
                           :origin origin :path "/api/usage" :status 201})
                     [(ev "POST" (str origin "/api/usage") 201 1100 42)])
        e (net/witness-evidence w (keyword "run" "20261128-1"))]
    (is (= :browser (:evidence/source e)))
    (is (= :ok (:evidence/observed e)))
    (is (= :flowers/usage-post (:evidence/check-id e)))
    (testing "the correlation id reaches the report, as the correlation id"
      (is (= 42 (get-in e [:evidence/detail :request :request/correlation])))
      (is (not (contains? (get-in e [:evidence/detail :request]) :request/id))
          "the adapter's own key is renamed on the way out, not copied"))
    (testing "and the observation time is the timestamp, not the id"
      (is (= 1100 (get-in e [:evidence/detail :request :request/at])))
      (is (= 1100 (:evidence/at e))))))
