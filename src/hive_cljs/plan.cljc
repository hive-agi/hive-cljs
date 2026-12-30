(ns hive-cljs.plan
  "PIPELINE layer — compose a manifest and a scenario into a `schema/RunPlan`.

   Pure orchestration: no port is touched here, the plan is data the boundary
   executes."
  (:require [clojure.string :as str]
            [hive-cljs.manifest :as manifest]
            [hive-cljs.schema :as s]
            [hive-cljs.selector :as selector]
            [hive-cljs.step :as step]
            [hive-dsl.result :as r]
            [malli.core :as m]
            [hive-cljs.http :as http]))

;; Copyright (C) 2026 Pedro Gomes Branquinho (BuddhiLW) <pedrogbranquinho@gmail.com>
;;
;; SPDX-License-Identifier: MIT

(defn absolutize
  "Resolve a step's relative URL against the run's base-url."
  [base-url url]
  (cond
    (str/starts-with? url "http") url
    (str/starts-with? url "/")    (str (str/replace base-url #"/$" "") url)
    :else                         (str (str/replace base-url #"/$" "") "/" url)))

(defn resolve-urls
  "Rewrite :goto ops so their first arg is an absolute URL."
  [base-url ops]
  (mapv (fn [op]
          (if (= :goto (:op/kind op))
            (update-in op [:op/args 0] #(absolutize base-url %))
            op))
        ops))

(defn compile-iframe
  "Result of `session` with its `:iframe` compiled to the selector string the
   browser reads. The manifest may author it as a string or as selector DATA
   (`hive-cljs.selector`); this is the ONE place it is compiled, so the
   adapter only ever sees a string. A malformed one is the plan's
   `:selector/malformed` error, tagged `:at :iframe`."
  [session]
  (if-let [sel (:iframe session)]
    (let [res (selector/compile-selector sel)]
      (if (r/ok? res)
        (r/ok (assoc session :iframe (:ok res)))
        (assoc res :key :iframe)))
    (r/ok session)))

(defn session-opts
  "Browser session options for a run."
  [manifest]
  (let [e2e (:manifest/e2e manifest)]
    (cond-> {:browser    (:browser e2e)
             :headless   (:headless e2e)
             :base-url   (:base-url e2e)
             :timeout-ms (:timeout-ms e2e)
             :ignore-https-errors (boolean (:ignore-https-errors e2e))
             :artifacts-dir (:artifacts-dir e2e)}
      (:viewport e2e) (assoc :viewport (:viewport e2e))
      (:iframe e2e)   (assoc :iframe (:iframe e2e))
      (:window-class e2e) (assoc :window-class (:window-class e2e)))))

(defn launch-args
  "A scenario's switches replace the manifest's, including an empty vector."
  [manifest-args scenario]
  (if (contains? scenario :launch-args)
    (:launch-args scenario)
    manifest-args))

(defn runtime-opts
  "Runtime-channel options for a run — what the boundary needs that the browser
   session does not: how long to poll a condition-wait, how long to let the
   driven page's runtime register before the first runtime op, and which app-db
   invariant to assert between steps."
  [manifest frame]
  (let [e2e (:manifest/e2e manifest)]
    (cond-> {:timeout-ms (:timeout-ms e2e)
             :poll-ms    (:poll-ms e2e)}
      frame                       (assoc :frame frame)
      (:app-db-schema e2e)        (assoc :app-db-schema (:app-db-schema e2e))
      (:app-db-check e2e)         (assoc :app-db-check (:app-db-check e2e))
      (:runtime-readiness-ms e2e) (assoc :readiness-ms (:runtime-readiness-ms e2e)))))

(defn default-build
  "Build a scenario runs against when it names none: the project's sole build,
   or nil when the choice is ambiguous."
  [manifest]
  (let [ids (manifest/build-ids manifest)]
    (when (= 1 (count ids)) (first ids))))

(defn scenario-base-url
  "Base URL this scenario's relative URLs resolve against.

   A scenario that names a `:build` resolves against THAT build's `:http-port`,
   so one manifest can drive several builds served on different ports. A
   scenario that names none, or names a build with no port, falls back to the
   manifest-wide `:base-url`."
  [manifest scenario]
  (or (manifest/build-base-url (:manifest/builds manifest) (:build scenario))
      (get-in manifest [:manifest/e2e :base-url])))

(defn build-plan
  "Manifest + scenario → Result of `schema/RunPlan`.

   A scenario without :build inherits the project's sole build id. Relative
   URLs resolve against the named build's `:http-port` when it declares one,
   else against the manifest-wide :base-url. A frame id (scenario :frame, else
   e2e :frame) is stamped onto runtime ops so re-frame2 frame-scoped apps get
   frame-pinned subscribe/dispatch/db reads. A scenario's platform/context
   options, viewport, and iframe each override the manifest-wide values for
   that run's session.

   Every `:http` op is checked against the manifest's `:http-allow` HERE, so a
   request to a host the manifest does not list is the plan's
   `:http/host-not-allowed` error and never reaches the harness's channel."
  ([manifest scenario] (build-plan step/default-rules manifest scenario))
  ([rules manifest scenario]
   (let [base-url (scenario-base-url manifest scenario)
         compiled (step/compile-steps rules (:steps scenario))
         allowed  (when (r/ok? compiled)
                    (http/check-ops (get-in manifest [:manifest/e2e :http-allow] [])
                                    (:ok compiled) step/assertion-op?))
         build    (or (:build scenario) (default-build manifest))
         frame    (or (:frame scenario) (get-in manifest [:manifest/e2e :frame]))
         args     (launch-args (get-in manifest [:manifest/e2e :launch-args]) scenario)
         session  (compile-iframe
                   (cond-> (assoc (session-opts manifest) :base-url base-url)
                    (:browser scenario) (assoc :browser (:browser scenario))
                    (:viewport scenario) (assoc :viewport (:viewport scenario))
                    (:user-agent scenario) (assoc :user-agent (:user-agent scenario))
                    (contains? scenario :is-mobile) (assoc :is-mobile (:is-mobile scenario))
                    (contains? scenario :has-touch) (assoc :has-touch (:has-touch scenario))
                    (:device-scale-factor scenario)
                    (assoc :device-scale-factor (:device-scale-factor scenario))
                    (:reduced-motion scenario) (assoc :reduced-motion (:reduced-motion scenario))
                    (:color-scheme scenario) (assoc :color-scheme (:color-scheme scenario))
                    (:iframe scenario) (assoc :iframe (:iframe scenario))
                    (seq args) (assoc :launch-args args)))]
     (cond
       (r/err? compiled) compiled
       (r/err? allowed)  (assoc allowed :scenario (:id scenario))
       (r/err? session)  session
       :else
       (r/ok (cond-> {:plan/scenario (:id scenario)
                      :plan/base-url base-url
                      :plan/session  (:ok session)
                      :plan/runtime  (runtime-opts manifest frame)
                      :plan/ops      (cond->> (resolve-urls base-url (:ok compiled))
                                       frame (mapv #(if (= :runtime (:op/channel %))
                                                      (assoc % :op/frame frame)
                                                      %)))}
               build (assoc :plan/build build)))))))

(defn plan-for-id
  "Manifest + scenario id → Result of a RunPlan."
  [manifest id]
  (if-let [sc (manifest/scenario manifest id)]
    (build-plan manifest sc)
    (r/err :scenario/not-found
           {:id id :known (mapv :id (manifest/scenarios manifest))})))

(defn plans-for-tags
  "Manifest + tag set → Result of [RunPlan ...] for every matching scenario."
  [manifest tags]
  (let [scs (manifest/scenarios-by-tag manifest tags)]
    (if (empty? scs)
      (r/err :scenario/none-matched {:tags (vec tags)})
      (reduce (fn [acc sc]
                (let [res (build-plan manifest sc)]
                  (if (r/ok? res)
                    (r/ok (conj (:ok acc) (:ok res)))
                    (reduced (assoc res :scenario (:id sc))))))
              (r/ok [])
              scs))))

(defn channels-used
  "Set of channels a plan's ops require."
  [plan]
  (set (map :op/channel (:plan/ops plan))))

(defn needs-runtime?
  "True when the plan contains a step routed to ICljsEval."
  [plan]
  (contains? (channels-used plan) :runtime))

;; =============================================================================
;; Contracts
;; =============================================================================

(m/=> absolutize [:=> [:cat s/NonBlankString s/NonBlankString] s/NonBlankString])
(m/=> session-opts [:=> [:cat s/Manifest] [:map-of :keyword :any]])
(m/=> compile-iframe [:=> [:cat [:map-of :keyword :any]] :any])
(m/=> scenario-base-url [:=> [:cat s/Manifest s/Scenario] s/NonBlankString])
(m/=> channels-used [:=> [:cat s/RunPlan] [:set s/OpChannel]])
(m/=> needs-runtime? [:=> [:cat s/RunPlan] :boolean])
