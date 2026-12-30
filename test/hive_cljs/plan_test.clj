(ns hive-cljs.plan-test
  (:require [clojure.test :refer [deftest is testing]]
            [hive-cljs.boundary :as boundary]
            [hive-cljs.fixtures :as fix]
            [hive-cljs.manifest :as manifest]
            [hive-cljs.plan :as plan]
            [hive-cljs.schema :as s]
            [hive-cljs.stub.ports :as stub]
            [hive-dsl.result :as r]
            [malli.core :as m]))

;; Copyright (C) 2026 Pedro Gomes Branquinho (BuddhiLW) <pedrogbranquinho@gmail.com>
;;
;; SPDX-License-Identifier: MIT

(deftest plans-conform-to-the-schema
  (let [p (:ok (plan/plan-for-id fix/manifest :login))]
    (is (m/validate s/RunPlan p) (pr-str (m/explain s/RunPlan p)))))

(deftest relative-urls-resolve-absolute-ones-pass-through
  (is (= "http://x/a" (plan/absolutize "http://x" "/a")))
  (is (= "http://x/a" (plan/absolutize "http://x/" "/a")))
  (is (= "http://x/a" (plan/absolutize "http://x" "a")))
  (is (= "http://other/z" (plan/absolutize "http://x" "http://other/z"))))

(deftest a-scenario-without-a-build-inherits-the-sole-build
  (testing "one build declared → inherited"
    (is (= :app (plan/default-build fix/manifest)))
    (let [p (:ok (plan/build-plan fix/manifest {:id :adhoc :steps [[:goto "/"]]}))]
      (is (= :app (:plan/build p)))))

  (testing "two builds declared → ambiguous, left unset"
    (let [m (:ok (manifest/parse (assoc-in fix/raw [:hive.cljs/builds :other] {:http-port 9000})
                                 "/tmp/x"))]
      (is (nil? (plan/default-build m)))
      (is (nil? (:plan/build (:ok (plan/build-plan m {:id :adhoc :steps [[:goto "/"]]})))))))

  (testing "an explicit :build always wins"
    (let [m (:ok (manifest/parse (assoc-in fix/raw [:hive.cljs/builds :other] {:http-port 9000})
                                 "/tmp/x"))
          p (:ok (plan/build-plan m {:id :adhoc :build :other :steps [[:goto "/"]]}))]
      (is (= :other (:plan/build p))))))

(deftest a-viewport-on-the-manifest-reaches-the-session-and-a-scenario-overrides-it
  (let [m (:ok (manifest/parse (-> fix/raw
                                   (assoc-in [:hive.cljs/e2e :viewport] {:width 1280 :height 800})
                                   (assoc-in [:hive.cljs/e2e :ignore-https-errors] true))
                               "/tmp/x"))
        session (fn [manifest scenario] (:plan/session (:ok (plan/build-plan manifest scenario))))
        adhoc {:id :adhoc :steps [[:goto "/"]]}
        phone {:id :phone :viewport {:width 390 :height 844} :steps [[:goto "/"]]}]
    (testing "no viewport declared → none in the session, so the driver keeps its default"
      (is (not (contains? (session fix/manifest adhoc) :viewport))))
    (testing "the manifest-wide viewport reaches a scenario that declares none"
      (is (= {:width 1280 :height 800} (:viewport (session m adhoc)))))
    (testing "a scenario's own viewport wins over the manifest's"
      (is (= {:width 390 :height 844} (:viewport (session m phone)))))
    (testing "a scenario's viewport survives manifest parsing, not only a hand-built scenario"
      ;; normalize-scenario used to keep an allow-list of keys, and a knob that
      ;; is not on it is dropped before the plan ever sees it.
      (let [m2 (:ok (manifest/parse (assoc-in fix/raw [:hive.cljs/e2e :scenarios] [phone]) "/tmp/x"))]
        (is (= {:width 390 :height 844} (:viewport (first (manifest/scenarios m2)))))
        (is (= {:width 390 :height 844} (:viewport (:plan/session (:ok (plan/plan-for-id m2 :phone))))))))
    (testing "a plan carrying a viewport still conforms to the schema"
      (let [p (:ok (plan/build-plan m phone))]
        (is (m/validate s/RunPlan p) (pr-str (m/explain s/RunPlan p)))))
    (testing "the manifest's :ignore-https-errors survives parsing into the session"
      ;; parse used to drop it, so the flag a manifest declared never reached
      ;; the driver; the session must carry what the file says.
      (is (true? (:ignore-https-errors (session m adhoc))))
      (is (false? (:ignore-https-errors (session fix/manifest adhoc)))))))

(deftest a-platform-variant-reaches-the-browser-context
  (let [m (:ok (manifest/parse
                (assoc-in fix/raw [:hive.cljs/e2e :matrix]
                          {:ios {:browser :webkit
                                 :viewport {:width 390 :height 844}
                                 :user-agent "ios-test"
                                 :is-mobile true
                                 :has-touch true
                                 :device-scale-factor 2.0}})
                "/tmp/x"))
        p (:ok (plan/plan-for-id m :login/ios))
        session (:plan/session p)]
    (is (= :webkit (:browser session)))
    (is (= {:width 390 :height 844} (:viewport session)))
    (is (= "ios-test" (:user-agent session)))
    (is (true? (:is-mobile session)))
    (is (true? (:has-touch session)))
    (is (= 2.0 (:device-scale-factor session)))
    (is (m/validate s/RunPlan p) (pr-str (m/explain s/RunPlan p)))))

(deftest media-features-reach-the-session
  (let [parse (fn [e2e] (manifest/parse (update fix/raw :hive.cljs/e2e merge e2e) "/tmp/x"))
        sc    {:id :calm :steps [[:goto "/"]]
               :reduced-motion :reduce :color-scheme :dark}
        media #(select-keys (:plan/session (:ok %)) [:reduced-motion :color-scheme])]
    (testing "declared on a scenario"
      (is (= {:reduced-motion :reduce :color-scheme :dark}
             (media (plan/plan-for-id (:ok (parse {:scenarios [sc]})) :calm)))))
    (testing "declared on a platform of the matrix"
      (is (= {:reduced-motion :reduce}
             (media (plan/plan-for-id (:ok (parse {:matrix {:calm {:reduced-motion :reduce}}}))
                                      :login/calm)))))
    (testing "absent when nothing declares them"
      (is (= {} (media (plan/plan-for-id fix/manifest :login)))))
    (testing "a value no browser knows is refused"
      (is (= :manifest/invalid
             (:error (parse {:scenarios [(assoc sc :color-scheme :sepia)]})))))))

(deftest an-iframe-scopes-a-run-and-a-scenario-overrides-the-manifests
  ;; A composition host renders the app under test in a child document, so the
  ;; selector every step carries has to address THAT document. The knob travels
  ;; the same road :viewport does, and the same trap is here: an allow-list in
  ;; normalize-scenario drops a knob before the plan can see it.
  (let [m (:ok (manifest/parse (assoc-in fix/raw [:hive.cljs/e2e :iframe] "#player")
                               "/tmp/x"))
        session (fn [manifest scenario] (:plan/session (:ok (plan/build-plan manifest scenario))))
        adhoc {:id :adhoc :steps [[:goto "/"]]}
        nested {:id :nested :iframe "hyperframes-player iframe" :steps [[:goto "/"]]}]
    (testing "none declared, so the session carries none and steps address the page"
      (is (not (contains? (session fix/manifest adhoc) :iframe))))
    (testing "the manifest-wide iframe reaches a scenario that declares none"
      (is (= "#player" (:iframe (session m adhoc)))))
    (testing "a scenario's own iframe wins over the manifest's"
      (is (= "hyperframes-player iframe" (:iframe (session m nested)))))
    (testing "and it survives manifest parsing, not only a hand-built scenario"
      (let [m2 (:ok (manifest/parse (assoc-in fix/raw [:hive.cljs/e2e :scenarios] [nested]) "/tmp/x"))]
        (is (= "hyperframes-player iframe" (:iframe (first (manifest/scenarios m2)))))
        (is (= "hyperframes-player iframe"
               (:iframe (:plan/session (:ok (plan/plan-for-id m2 :nested))))))))
    (testing "a scenario carrying one still conforms to the schema"
      (let [p (:ok (plan/build-plan m nested))]
        (is (m/validate s/RunPlan p) (pr-str (m/explain s/RunPlan p))))
      (is (m/validate s/Scenario nested) (pr-str (m/explain s/Scenario nested))))))

(deftest a-scenario-resolves-urls-against-the-port-of-the-build-it-names
  (let [m (:ok (manifest/parse (-> fix/raw
                                   (assoc-in [:hive.cljs/builds :scene] {:http-port 8087})
                                   (assoc-in [:hive.cljs/e2e :scenarios]
                                             [{:id :on-app :build :app :steps [[:goto "/index.html"]]}
                                              {:id :on-scene :build :scene :steps [[:goto "/index.html"]]}
                                              {:id :no-build :steps [[:goto "/index.html"]]}]))
                               "/tmp/x"))
        goto-url (fn [id] (first (:op/args (first (:plan/ops (:ok (plan/plan-for-id m id)))))))]
    (testing "a second build on a second port is reachable, not just the first"
      (is (= "http://localhost:8280/index.html" (goto-url :on-app)))
      (is (= "http://localhost:8087/index.html" (goto-url :on-scene))))

    (testing "a scenario naming no build keeps the manifest-wide base-url"
      (is (= (get-in m [:manifest/e2e :base-url])
             (:plan/base-url (:ok (plan/plan-for-id m :no-build))))))

    (testing "the session opts carry the base-url the ops were resolved against"
      (is (= "http://localhost:8087"
             (get-in (:ok (plan/plan-for-id m :on-scene)) [:plan/session :base-url]))))))

(deftest the-named-builds-port-wins-and-falls-back-when-there-is-none
  (let [m (:ok (manifest/parse (-> fix/raw
                                   (assoc-in [:hive.cljs/builds :scene] {:http-port 8087})
                                   (assoc-in [:hive.cljs/builds :static] {:entry "/index.html"})
                                   (assoc-in [:hive.cljs/e2e :base-url] "http://127.0.0.1:9999")
                                   (assoc-in [:hive.cljs/e2e :scenarios]
                                             [{:id :on-scene :build :scene :steps [[:goto "/a"]]}
                                              {:id :on-static :build :static :steps [[:goto "/a"]]}]))
                               "/tmp/x"))]
    (testing "a declared :http-port outranks the manifest-wide :base-url"
      (is (= "http://localhost:8087" (:plan/base-url (:ok (plan/plan-for-id m :on-scene))))))

    (testing "a build with no :http-port falls back to the explicit :base-url"
      (is (= "http://127.0.0.1:9999" (:plan/base-url (:ok (plan/plan-for-id m :on-static))))))))

(deftest a-runtime-step-without-a-resolvable-build-is-a-typed-step-error
  (let [m    (:ok (manifest/parse (-> fix/raw
                                      (assoc-in [:hive.cljs/builds :other] {:http-port 9000})
                                      (assoc-in [:hive.cljs/e2e :scenarios]
                                                [{:id :adhoc
                                                  :steps [[:expect-sub [:q] "some?"]]}]))
                                  "/tmp/x"))
        rep  (:ok (boundary/run-scenario! {:driver (stub/driver)
                                           :cljs-eval (stub/cljs-eval)}
                                          m :adhoc))]
    (is (= :error (:run/state rep)))
    (is (re-find #"needs a build" (:step/detail (first (:run/steps rep)))))))

(deftest channels-report-what-a-plan-needs
  (let [login (:ok (plan/plan-for-id fix/manifest :login))
        dash  (:ok (plan/plan-for-id fix/manifest :dashboard))]
    (is (= #{:browser :runtime} (plan/channels-used login)))
    (is (plan/needs-runtime? login))
    (is (= #{:browser} (plan/channels-used dash)))
    (is (not (plan/needs-runtime? dash)))))

(deftest a-malformed-step-fails-the-plan-not-the-run
  (let [m (:ok (manifest/parse (assoc-in fix/raw [:hive.cljs/e2e :scenarios]
                                         [{:id :bad :steps [[:goto "/"] [:fill "#a"]]}])
                               "/tmp/x"))]
    (is (= :step/malformed (:error (plan/plan-for-id m :bad))))))

(deftest tag-selection-builds-one-plan-per-scenario
  (let [res (plan/plans-for-tags fix/manifest #{:smoke})]
    (is (r/ok? res))
    (is (= [:login] (mapv :plan/scenario (:ok res)))))
  (is (= :scenario/none-matched (:error (plan/plans-for-tags fix/manifest #{:nope})))))

(deftest launch-args-reach-the-session-and-a-scenario-replaces-them
  (let [fake    ["--use-fake-device-for-media-stream" "--use-fake-ui-for-media-stream"]
        m       (:ok (manifest/parse
                      (-> fix/raw
                          (assoc-in [:hive.cljs/e2e :launch-args] fake)
                          (assoc-in [:hive.cljs/e2e :scenarios]
                                    [{:id :herda :steps [[:goto "/"]]}
                                     {:id :nega :launch-args ["--deny-permission-prompts"]
                                      :steps [[:goto "/"]]}
                                     {:id :limpa :launch-args [] :steps [[:goto "/"]]}]))
                      "/tmp/x"))
        session (fn [id] (:plan/session (:ok (plan/plan-for-id m id))))]
    (is (m/validate s/Manifest m) (pr-str (m/explain s/Manifest m)))
    (testing "a scenario declaring none inherits the manifest's"
      (is (= fake (:launch-args (session :herda)))))
    (testing "a scenario's own switches replace the manifest's"
      (is (= ["--deny-permission-prompts"] (:launch-args (session :nega)))))
    (testing "an empty vector launches with no switches at all"
      (is (not (contains? (session :limpa) :launch-args))))
    (testing "a manifest without the knob puts none in the session"
      (is (not (contains? (:plan/session (:ok (plan/build-plan fix/manifest {:id :x :steps [[:goto "/"]]})))
                          :launch-args))))
    (is (m/validate s/RunPlan (:ok (plan/plan-for-id m :nega))))))

;; =============================================================================
;; :iframe as selector DATA
;; =============================================================================

(deftest an-iframe-authored-as-data-reaches-the-session-compiled
  ;; The plan is the one place :iframe is compiled, so the adapter only ever
  ;; holds a string — the same contract every DOM step's selector has.
  (let [session (fn [id] (:plan/session (:ok (plan/plan-for-id fix/manifest-data id))))]
    (testing "the manifest-wide datum compiles for a scenario that declares none"
      (is (= "hyperframes-player iframe#stage" (:iframe (session :login)))))
    (testing "a scenario's own datum wins, and compiles too"
      (is (= "[data-testid=\"preview\"]" (:iframe (session :dashboard)))))
    (testing "the parsed manifest keeps what was AUTHORED"
      (is (= [:hyperframes-player [:iframe#stage]]
             (get-in fix/manifest-data [:manifest/e2e :iframe])))
      (is (= {:data-testid "preview"}
             (:iframe (manifest/scenario fix/manifest-data :dashboard)))))
    (testing "and the plan still conforms"
      (let [p (:ok (plan/plan-for-id fix/manifest-data :dashboard))]
        (is (m/validate s/RunPlan p) (pr-str (m/explain s/RunPlan p)))))))

(deftest selector-data-and-strings-plan-the-same-ops
  (doseq [id [:login :dashboard]]
    (is (= (mapv :op/args (:plan/ops (:ok (plan/plan-for-id fix/manifest id))))
           (mapv :op/args (:plan/ops (:ok (plan/plan-for-id fix/manifest-data id)))))
        (str id " compiles to the same selector strings either way"))))

(deftest a-malformed-iframe-fails-the-plan-not-the-run
  (testing "a hand-built scenario is refused when its plan is built"
    (let [res (plan/build-plan fix/manifest {:id :x :iframe [:li :a :b] :steps [[:goto "/"]]})]
      (is (r/err? res))
      (is (= :selector/malformed (:error res)))
      (is (= :iframe (:key res)))
      (is (= [:li :a :b] (:selector res)))))
  (testing "a manifest carrying one does not even parse"
    (is (r/err? (manifest/parse (assoc-in fix/raw [:hive.cljs/e2e :iframe] [:li :a :b])
                                "/tmp/x")))
    (is (r/err? (manifest/parse (assoc-in fix/raw [:hive.cljs/e2e :iframe] "")
                                "/tmp/x")))))
