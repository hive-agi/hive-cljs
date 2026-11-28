(ns hive-cljs.readiness-test
  "The bounded wait for the driven page's runtime before the first runtime op.

   A toolchain registers a page's runtime some time AFTER that page's bundle is
   ready. Binding exactly once, at the first runtime op, binds too early and
   reports an unbound runtime for a page that binds a moment later — which is
   the friction this gate answers.

   Every fixture here is synthetic and names no vendor: two pages, a late bind,
   a page that never binds, and a genuine assertion failure that the wait must
   not be allowed to mask."
  (:require [clojure.test :refer [deftest is testing]]
            [hive-cljs.boundary :as boundary]
            [hive-cljs.fixtures :as fix]
            [hive-cljs.manifest :as manifest]
            [hive-cljs.plan :as plan]
            [hive-cljs.stub.ports :as stub]
            [hive-cljs.verdict :as verdict]))

;; Copyright (C) 2026 Pedro Gomes Branquinho (BuddhiLW) <pedrogbranquinho@gmail.com>
;;
;; SPDX-License-Identifier: MIT

(def ^:private window-ms
  "Small enough that a timeout fixture costs milliseconds, large enough that a
   late bind has room to land."
  60)

(defn- login-plan
  "The fixture's :login plan — the one carrying a runtime assertion — with a
   readiness window when `ms` is given."
  [ms]
  (let [p (:ok (plan/plan-for-id fix/manifest :login))]
    (cond-> p
      ms (assoc :plan/runtime (assoc (:plan/runtime p) :readiness-ms ms)))))

(defn- page-that-binds-late
  "An eval channel whose page registers its runtime only after `after` waits.

   The injected `sleep` IS the clock, so the wait counts itself: each sleep
   advances the world one step, and no test ever waits on wall time to observe
   a sequence."
  [after value]
  (let [ce     (stub/cljs-eval (constantly value)
                              {:accept-any-token? false :runtimes {}})
        sleeps (atom 0)
        sleep  (fn [_]
                 (when (>= (swap! sleeps inc) after)
                   (swap! (:state-ref ce) assoc :accept-any-token? true)))]
    {:cljs-eval ce :sleep sleep :sleeps sleeps}))

(defn- deps
  ([eval-opts] (deps eval-opts nil))
  ([{:keys [cljs-eval sleep]} driver-opts]
   (cond-> {:driver    (or driver-opts (stub/driver))
            :cljs-eval cljs-eval}
     sleep (assoc :sleep sleep))))

;; =============================================================================
;; The friction: a page that binds a moment late
;; =============================================================================

(deftest a-late-bind-within-the-window-is-measured
  (testing "a runtime registering after the first op still binds, and the run is green"
    (let [{:keys [cljs-eval sleep sleeps]} (page-that-binds-late 2 true)
          rep (:ok (boundary/run-plan! (deps {:cljs-eval cljs-eval :sleep sleep})
                                       (login-plan window-ms)))]
      (is (verdict/run-ok? rep) (pr-str rep))
      (testing "it took more than one attempt — the wait is what made it land"
        (is (= 3 (count (stub/binds cljs-eval))))
        (is (pos? @sleeps)))
      (testing "the pin is still released at the end of the run"
        (is (nil? (stub/bound-runtime cljs-eval)))))))

(deftest the-first-assertion-still-decides
  (testing "a bind that lands does not launder a false assertion into a pass"
    (let [{:keys [cljs-eval sleep]} (page-that-binds-late 2 false)
          rep (:ok (boundary/run-plan! (deps {:cljs-eval cljs-eval :sleep sleep})
                                       (login-plan window-ms)))]
      (is (= :fail (:run/state rep)))
      (is (= :fail (:step/state (last (:run/steps rep))))))))

(deftest a-genuine-first-failure-is-never-masked
  (testing "with the gate ON but nothing to wait for, a real failure is still a failure"
    (let [ce  (stub/cljs-eval (constantly false))
          rep (:ok (boundary/run-plan! (deps {:cljs-eval ce :sleep (fn [_] nil)})
                                       (login-plan window-ms)))]
      (is (= :fail (:run/state rep)))
      (testing "the assertion ran on the first bind, so the wait cost nothing"
        (is (= 1 (count (stub/binds ce))))
        (is (= 1 (count (stub/evals ce))))))))

;; =============================================================================
;; The page that never binds, and the other tab
;; =============================================================================

(deftest a-page-that-never-binds-is-unmeasured-not-a-pass
  (testing "the window expires and the run says unmeasured, never green"
    (let [{:keys [sleep sleeps]} (page-that-binds-late 999 true)
          ce      (stub/cljs-eval (constantly true) {:accept-any-token? false :runtimes {}})
          rep     (:ok (boundary/run-plan! (deps {:cljs-eval ce :sleep sleep})
                                           (login-plan window-ms)))
          last-step (last (:run/steps rep))]
      (is (= :incomplete (:run/state rep)))
      (is (= :incomplete (:step/state last-step)))
      (is (not (verdict/run-ok? rep)))
      (testing "it is reported as unmeasured, and the window is named"
        (is (re-find #"unmeasured" (:step/detail last-step)))
        (is (re-find (re-pattern (str window-ms " ms")) (:step/detail last-step))))
      (testing "the wait really waited rather than giving up on the first attempt"
        (is (> (count (stub/binds ce)) 1))
        (is (pos? @sleeps)))
      (testing "nothing was evaluated in a runtime that was never identified"
        (is (empty? (stub/evals ce)))))))

(deftest a-bind-on-another-page-is-never-accepted
  (testing "a stamp that belongs to no connected page is refused at every attempt"
    (let [;; The inventory holds a runtime, but it carries a DIFFERENT stamp —
          ;; the other tab. Waiting must not turn it into a match.
          ce  (stub/cljs-eval (constantly true)
                              {:accept-any-token? false :runtimes {"other-page" 1}})
          rep (:ok (boundary/run-plan! (deps {:cljs-eval ce :sleep (fn [_] nil)})
                                       (login-plan window-ms)))]
      (is (= :incomplete (:run/state rep)))
      (is (not (verdict/run-ok? rep)))
      (testing "the foreign runtime was never pinned"
        (is (nil? (stub/bound-runtime ce))))
      (testing "no runtime op ran against the other tab's runtime"
        (is (empty? (stub/evals ce)))))))

;; =============================================================================
;; No window asked for: the shipped behaviour, unchanged
;; =============================================================================

(deftest no-window-attempts-exactly-once
  (testing "absent :readiness-ms keeps the single attempt every existing caller relies on"
    (let [ce  (stub/cljs-eval (constantly true) {:accept-any-token? false :runtimes {}})
          rep (:ok (boundary/run-plan! (deps {:cljs-eval ce :sleep (fn [_] (throw (ex-info "slept" {})))})
                                       (login-plan nil)))]
      (is (= 1 (count (stub/binds ce))))
      (is (= :incomplete (:run/state rep)))
      (testing "the diagnosis is the plain one, with no window claimed"
        (is (re-find #"runtime not bound" (:step/detail (last (:run/steps rep)))))))))

(deftest a-zero-window-is-no-window
  (testing "zero is 'do not wait', not 'wait forever'"
    (let [ce  (stub/cljs-eval (constantly true) {:accept-any-token? false :runtimes {}})
          rep (:ok (boundary/run-plan! (deps {:cljs-eval ce :sleep (fn [_] nil)})
                                       (login-plan 0)))]
      (is (= 1 (count (stub/binds ce))))
      (is (= :incomplete (:run/state rep))))))

;; =============================================================================
;; The window reaches the plan from the manifest
;; =============================================================================

(deftest the-manifest-carries-the-window-into-the-plan
  (let [raw (assoc-in fix/raw [:hive.cljs/e2e :runtime-readiness-ms] 250)
        m   (:ok (manifest/parse raw "/tmp/hive-cljs-fixture"))
        p   (:ok (plan/plan-for-id m :login))]
    (testing "the plan's runtime options carry it, so the boundary can honour it"
      (is (= 250 (get-in p [:plan/runtime :readiness-ms]))))
    (testing "a manifest that declares none leaves the key out entirely"
      (is (not (contains? (:plan/runtime (:ok (plan/plan-for-id fix/manifest :login)))
                          :readiness-ms))))))
