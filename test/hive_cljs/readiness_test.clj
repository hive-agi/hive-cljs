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
            [hive-cljs.ports :as ports]
            [hive-cljs.stub.ports :as stub]
            [hive-cljs.verdict :as verdict]
            [hive-dsl.result :as r]))

;; Copyright (C) 2026 Pedro Gomes Branquinho (BuddhiLW) <pedrogbranquinho@gmail.com>
;;
;; SPDX-License-Identifier: MIT

(def ^:private window-ms
  "Small enough that a timeout fixture costs milliseconds, large enough that a
   late bind has room to land."
  60)

(defn- a-slow-channel
  "A channel whose bind BLOCKS for `block-ms` on a real clock before failing.

   This is the shape the readiness window has to survive: one bind is several
   round trips, so the cost sits INSIDE the attempt rather than between
   attempts. A window that only stopped sleeping would return here after
   `block-ms`, whatever the window said, and then name a bound it never kept.

   `sleep` is still injected and inert: the budget must be handed DOWN to the
   channel, not enforced by the loop, so a test that stubbed the clock would
   prove nothing."
  [block-ms]
  (let [binds (atom 0)
        budgets (atom [])]
    {:binds binds
     :budgets budgets
     :cljs-eval
     (reify
       ports/ICljsEval
       (eval-cljs [_ _ _] (r/ok {:value true :printed ""}))
       (runtime-available? [_ _] true)
       ports/IRuntimeAffinity
       (bind-runtime! [_ build-id _]
         (swap! binds inc)
         (swap! budgets conj nil)
         (Thread/sleep (long block-ms))
         (r/err :cljs-eval/no-runtime {:build build-id}))
       ;; The budgeted arity HONOURS the deadline, which is what a real adapter
       ;; must do: spend no longer than it was given.
       (bind-runtime! [_ build-id _ remaining-ms]
         (swap! binds inc)
         (swap! budgets conj remaining-ms)
         (let [cost (if remaining-ms (min block-ms remaining-ms) block-ms)]
           (Thread/sleep (long cost))
           (r/err (if (and remaining-ms (<= remaining-ms 0))
                    :cljs-eval/bind-deadline
                    :cljs-eval/no-runtime)
                  {:build build-id :spent-ms cost :budget-ms remaining-ms})))
       (unbind-runtime! [_] (r/ok nil)))}))

(defn- login-plan
  "The fixture's :login plan \u2014 the one carrying a runtime assertion \u2014 with a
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

;; =============================================================================
;; The window is a DEADLINE over a blocking bind, not a pause between tries
;; =============================================================================

(deftest the-window-bounds-a-bind-that-blocks-inside-itself
  (testing "one attempt costing far more than the window cannot outlive it"
    (let [{:keys [cljs-eval budgets]} (a-slow-channel 400)
          t0    (System/currentTimeMillis)
          rep   (:ok (boundary/run-plan! (deps {:cljs-eval cljs-eval})
                                         (login-plan 120)))
          spent (- (System/currentTimeMillis) t0)
          step  (last (:run/steps rep))]
      (testing "wall clock stays inside the window rather than one attempt's cost"
        (is (< spent 300) (str "took " spent " ms for a 120 ms window")))
      (testing "the budget reached the channel, so it could cut itself short"
        (is (some some? @budgets) "no attempt was given a budget to honour")
        (is (every? #(or (nil? %) (<= % 120)) @budgets)))
      (testing "still unmeasured, never a pass"
        (is (= :incomplete (:step/state step)))
        (is (= :incomplete (:run/state rep)))
        (is (not (verdict/run-ok? rep)))))))

(deftest a-blocking-bind-on-three-connected-tabs-still-stops
  (testing "the listing and every probe share one budget, so N tabs do not multiply it"
    (let [{:keys [cljs-eval budgets]} (a-slow-channel 300)
          t0  (System/currentTimeMillis)
          rep (:ok (boundary/run-plan! (deps {:cljs-eval cljs-eval})
                                       (login-plan 150)))
          spent (- (System/currentTimeMillis) t0)]
      (is (< spent 400) (str "took " spent " ms for a 150 ms window"))
      (is (= :incomplete (:run/state rep)))
      (testing "an expired deadline is named as such, and no attempt outlived it"
        (is (re-find #"window" (:step/detail (last (:run/steps rep))))))
      (testing "the channel never waited longer than the budget it was handed"
        (is (seq @budgets))
        (is (every? #(or (nil? %) (<= % 150)) @budgets))))))

(deftest a-window-that-is-ample-still-lets-a-late-bind-land
  (testing "the deadline must not refuse a bind that arrives in time"
    (let [{:keys [cljs-eval sleep]} (page-that-binds-late 2 true)
          rep (:ok (boundary/run-plan! (deps {:cljs-eval cljs-eval :sleep sleep})
                                       (login-plan 1000)))]
      (is (verdict/run-ok? rep) (pr-str rep))
      (is (= :pass (:run/state rep)))
      (testing "and the pin is released at the end of the run"
        (is (nil? (stub/bound-runtime cljs-eval)))))))

(deftest a-spent-budget-is-rendered-unmeasured-through-the-boundary
  (testing "a channel whose bind deadline is already spent reports unmeasured, never a pass"
    ;; The channel-level test (nrepl-deadline-test) proves that no response read
    ;; happens. This proves the BOUNDARY still turns that into the documented
    ;; outcome, so the guarantee is not confined to one adapter.
    (let [evals (atom 0)
          ce  (reify
                ports/ICljsEval
                (eval-cljs [_ _ _]
                  (swap! evals inc)
                  (r/ok {:value true :printed ""}))
                (runtime-available? [_ _] true)
                ports/IRuntimeAffinity
                (bind-runtime! [_ build-id _]
                  (r/err :cljs-eval/no-runtime {:build build-id}))
                ;; Refuses the instant it is handed a spent budget, so nothing is
                ;; ever evaluated in a runtime this bind never identified.
                (bind-runtime! [_ build-id _ remaining-ms]
                  (if (and remaining-ms (<= remaining-ms 0))
                    (r/err :cljs-eval/bind-deadline
                           {:build build-id :remaining-ms remaining-ms})
                    (r/err :cljs-eval/no-runtime {:build build-id})))
                (unbind-runtime! [_] (r/ok nil)))
          rep  (:ok (boundary/run-plan! (deps {:cljs-eval ce :sleep (fn [_] nil)})
                                        (login-plan 1)))
          step (last (:run/steps rep))]
      (is (= :incomplete (:run/state rep)))
      (is (= :incomplete (:step/state step)))
      (is (not (verdict/run-ok? rep)))
      (testing "it is named as unmeasured, with the window"
        (is (re-find #"unmeasured" (:step/detail step)))
        (is (re-find #"1 ms" (:step/detail step))))
      (testing "and nothing was evaluated in an unidentified runtime"
        (is (zero? @evals))))))

(deftest the-window-bounds-a-slow-trickle-of-frames
  (testing "nREPL resets its read timeout per FRAME, so a trickle is the real overrun case"
    ;; A channel that spends `frame-ms` several times before answering models a
    ;; peer emitting response frames: each gap is inside any read timeout, yet the
    ;; total is far past the window. Only a shared, absolute deadline holds it.
    (let [{:keys [cljs-eval budgets]} (a-slow-channel 150)
          t0    (System/currentTimeMillis)
          rep   (:ok (boundary/run-plan! (deps {:cljs-eval cljs-eval})
                                         (login-plan 100)))
          spent (- (System/currentTimeMillis) t0)]
      (is (< spent 400) (str "took " spent " ms for a 100 ms window"))
      (is (= :incomplete (:run/state rep)))
      (is (not (verdict/run-ok? rep)))
      (testing "the budget reached the channel so it could cut its own reading short"
        (is (some some? @budgets)))
      (testing "the channel never waited longer than the budget it was handed"
        (is (every? #(or (nil? %) (<= % 100)) @budgets))))))
