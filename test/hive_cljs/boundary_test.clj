(ns hive-cljs.boundary-test
  "The integration the subsystem exists for: a plan carrying BOTH browser and
   runtime steps executes across two ports and produces one report.

   Both ports are stubs — the test names no vendor."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [hive-cljs.boundary :as boundary]
            [hive-cljs.run-id]
            [hive-cljs.dialect.source :as source]
            [hive-cljs.fixtures :as fix]
            [hive-cljs.plan :as plan]
            [hive-cljs.ports :as ports]
            [hive-cljs.stub.ports :as stub]
            [hive-cljs.verdict :as verdict]
            [hive-dsl.result :as r]
            [malli.core :as m]
            [hive-cljs.schema :as s]))

;; Copyright (C) 2026 Pedro Gomes Branquinho (BuddhiLW) <pedrogbranquinho@gmail.com>
;;
;; SPDX-License-Identifier: MIT

(defn- deps
  ([] (deps stub/always-pass (constantly true)))
  ([outcome-fn value-fn]
   {:driver    (stub/driver outcome-fn)
    :cljs-eval (stub/cljs-eval value-fn)
    :build-tool (stub/build-tool)}))

(deftest runs-both-channels-in-one-scenario
  (let [d   (deps)
        res (boundary/run-scenario! d fix/manifest :login)]
    (is (r/ok? res))
    (is (verdict/run-ok? (:ok res)))
    (testing "browser ops reached the driver, runtime ops did not"
      (let [kinds (mapv :op/kind (stub/performed-ops (:driver d)))]
        (is (= [:goto :fill :click :expect-text] kinds))
        (is (not (contains? (set kinds) :expect-sub)))))
    (testing "the runtime assertion reached ICljsEval as a subscription deref"
      (let [[[build form]] (stub/evals (:cljs-eval d))]
        (is (= :app build))
        (is (= "(some? (deref (re-frame.core/subscribe [:current-user])))" form))))
    (testing "the session was opened and closed exactly once"
      (is (= 1 (stub/sessions-opened (:driver d))))
      (is (= 1 (stub/sessions-closed (:driver d)))))))

(deftest urls-are-absolutized-against-base-url
  (let [d (deps)]
    (boundary/run-scenario! d fix/manifest :login)
    (is (= "http://localhost:8280/login"
           (-> (stub/performed-ops (:driver d)) first :op/args first)))))

(deftest failure-halts-and-marks-the-rest-skipped
  (let [d   (deps (stub/fail-on :click) (constantly true))
        res (boundary/run-scenario! d fix/manifest :login)
        rep (:ok res)]
    (is (= :fail (:run/state rep)))
    (is (= [:pass :pass :fail :skipped :skipped]
           (mapv :step/state (:run/steps rep))))
    (testing "the session is still closed after a failure"
      (is (= 1 (stub/sessions-closed (:driver d)))))))

(deftest runtime-predicate-decides-pass-or-fail
  (testing "a truthy subscription value passes"
    (let [d (deps stub/always-pass (constantly true))]
      (is (verdict/run-ok? (:ok (boundary/run-scenario! d fix/manifest :login))))))
  (testing "a false subscription value fails the run"
    (let [d   (deps stub/always-pass (constantly false))
          rep (:ok (boundary/run-scenario! d fix/manifest :login))]
      (is (= :fail (:run/state rep)))
      (is (= :expect-sub (:step/kind (last (:run/steps rep))))))))

(deftest missing-runtime-port-is-incomplete-never-green
  (let [d   {:driver (stub/driver) :cljs-eval nil}
        rep (:ok (boundary/run-scenario! d fix/manifest :login))]
    (testing "the run still produces a report rather than exploding"
      (is (some? rep))
      (is (= [:goto :fill :click :expect-text :expect-sub]
             (mapv :step/kind (:run/steps rep)))))
    (testing "the unrunnable assertion is :incomplete, and it decides the run"
      (is (= :incomplete (:step/state (last (:run/steps rep)))))
      (is (= :incomplete (:run/state rep)))
      (is (not (verdict/run-ok? rep))))
    (testing "browser steps still report their own truth"
      (is (= [:pass :pass :pass :pass]
             (mapv :step/state (butlast (:run/steps rep))))))))

(deftest runtime-channel-is-pinned-to-the-driven-page
  (let [d   (deps)
        rep (:ok (boundary/run-scenario! d fix/manifest :login))]
    (testing "the session is stamped once, and the runtime binds to that stamp"
      (let [[token] (stub/marks (:driver d))]
        (is (some? token))
        (is (= [[:app token]] (stub/binds (:cljs-eval d))))))
    (is (verdict/run-ok? rep))
    (testing "the pin is released when the run ends"
      (is (nil? (stub/bound-runtime (:cljs-eval d)))))))

(deftest an-unidentifiable-page-is-incomplete-not-a-silent-pass
  (let [d   {:driver     (stub/driver)
             :cljs-eval  (stub/cljs-eval (constantly true)
                                         {:accept-any-token? false :runtimes {}})
             :build-tool (stub/build-tool)}
        rep (:ok (boundary/run-scenario! d fix/manifest :login))]
    (testing "the assertion never ran against an arbitrary runtime"
      (is (= :incomplete (:step/state (last (:run/steps rep)))))
      (is (= :incomplete (:run/state rep)))
      (is (not (verdict/run-ok? rep))))
    (testing "no runtime eval was attempted once binding failed"
      (is (empty? (stub/evals (:cljs-eval d)))))
    (testing "binding is attempted once per run, not once per runtime step"
      (is (= 1 (count (stub/binds (:cljs-eval d))))))))

(deftest ports-without-affinity-still-run
  (testing "a driver that cannot stamp falls back to the unpinned channel"
    (let [d   {:driver (stub/driver-without-marking) :cljs-eval (stub/cljs-eval)
               :build-tool (stub/build-tool)}
          rep (:ok (boundary/run-scenario! d fix/manifest :login))]
      (is (verdict/run-ok? rep))
      (is (empty? (stub/binds (:cljs-eval d))))))
  (testing "an eval channel that cannot pin falls back too"
    (let [d   {:driver (stub/driver) :cljs-eval (stub/cljs-eval-without-affinity)
               :build-tool (stub/build-tool)}
          rep (:ok (boundary/run-scenario! d fix/manifest :login))]
      (is (verdict/run-ok? rep))
      (is (empty? (stub/marks (:driver d)))))))

(deftest missing-driver-is-a-typed-error
  (let [res (boundary/run-scenario! {:cljs-eval (stub/cljs-eval)} fix/manifest :login)]
    (is (= :run/no-driver (:error res)))))

(deftest unknown-scenario-is-a-typed-error
  (let [res (boundary/run-scenario! (deps) fix/manifest :nope)]
    (is (= :scenario/not-found (:error res)))
    (is (= [:login :dashboard] (:known res)))))

(deftest tagged-runs-select-by-tag
  (let [reps (:ok (boundary/run-tagged! (deps) fix/manifest #{:smoke}))]
    (is (= [:login] (mapv :run/scenario reps))))
  (let [reps (:ok (boundary/run-tagged! (deps) fix/manifest #{:slow}))]
    (is (= [:dashboard] (mapv :run/scenario reps)))))

(deftest browser-only-plan-needs-no-runtime
  (let [p (:ok (plan/plan-for-id fix/manifest :dashboard))]
    (is (not (plan/needs-runtime? p)))
    (is (verdict/run-ok? (:ok (boundary/run-plan! (deps) p))))))

(deftest a-run-carries-one-run-id
  (testing "a caller-supplied :run/id is the id reported"
    (let [rep (:ok (boundary/run-scenario! (deps) fix/manifest :login {:run/id "card-42/run-1"}))]
      (is (= "card-42/run-1" (:run/id rep)))))
  (testing "the supplied id wins over an injected generator"
    (let [rep (:ok (boundary/run-scenario! (deps) fix/manifest :login
                                           {:run/id "mine" :run/id-fn (constantly "gen")}))]
      (is (= "mine" (:run/id rep)))))
  (testing "the injected generator is asserted as a value, called once per run"
    (let [calls (atom 0)
          rep   (:ok (boundary/run-scenario! (deps) fix/manifest :login
                                             {:run/id-fn #(str "run-" (swap! calls inc))}))]
      (is (= "run-1" (:run/id rep)))
      (is (= 1 @calls))))
  (testing "two runs of one scenario get different ids by default"
    (let [a (:ok (boundary/run-scenario! (deps) fix/manifest :login))
          b (:ok (boundary/run-scenario! (deps) fix/manifest :login))]
      (is (string? (:run/id a)))
      (is (seq (:run/id a)))
      (is (not= (:run/id a) (:run/id b)))
      (is (m/validate s/RunReport a))))
  (testing "run-scenarios! mints one id per scenario, ignoring a single :run/id"
    (let [reps (:ok (boundary/run-scenarios! (deps) fix/manifest [:login :dashboard]
                                             {:run/id "one"}))]
      (is (= 2 (count (distinct (map :run/id reps)))))
      (is (not-any? #{"one"} (map :run/id reps)))))
  (testing "a failed run still carries its id"
    (let [rep (:ok (boundary/run-scenario! (deps (stub/fail-on :click) (constantly true))
                                           fix/manifest :login {:run/id "f"}))]
      (is (= :fail (:run/state rep)))
      (is (= "f" (:run/id rep))))))

(deftest run-id-is-resolved-before-the-session-opens
  (testing "a throwing :run/id-fn opens no session"
    (let [d (deps)]
      (is (thrown? clojure.lang.ExceptionInfo
                   (boundary/run-scenario! d fix/manifest :login
                                           {:run/id-fn #(throw (ex-info "boom" {}))})))
      (is (= 0 (stub/sessions-opened (:driver d))))
      (is (= 0 (stub/sessions-closed (:driver d))))))
  (testing "a refused :run/id opens no session"
    (let [d   (deps)
          res (boundary/run-scenario! d fix/manifest :login {:run/id "  "})]
      (is (r/err? res))
      (is (= 0 (stub/sessions-opened (:driver d)))))))

(deftest an-unusable-generated-id-falls-back-to-the-default
  (doseq [bad [nil "" "   " :kw 42 {:a 1}]]
    (let [rep (:ok (boundary/run-scenario! (deps) fix/manifest :login
                                           {:run/id-fn (constantly bad)}))]
      (is (string? (:run/id rep)) (pr-str bad))
      (is (not (str/blank? (:run/id rep))) (pr-str bad))
      (is (m/validate s/RunReport rep) (pr-str bad)))))

(deftest a-caller-run-id-is-coerced-or-refused
  (testing "keyword, symbol, UUID and number are coerced to their string form"
    (let [u (random-uuid)]
      (doseq [[in out] [[:a/b "a/b"] [:plain "plain"] ['sym "sym"] ['ns/sym "ns/sym"]
                        [u (str u)] [42 "42"]]]
        (let [rep (:ok (boundary/run-scenario! (deps) fix/manifest :login {:run/id in}))]
          (is (= out (:run/id rep)) (pr-str in))
          (is (m/validate s/RunReport rep))))))
  (testing "a blank string or any other type is refused, never replaced"
    (doseq [bad ["" "  " {:a 1} [1] true #{}]]
      (let [d   (deps)
            res (boundary/run-scenario! d fix/manifest :login {:run/id bad})]
        (is (r/err? res) (pr-str bad))
        (is (= :run/invalid-run-id (:error res)) (pr-str bad))
        (is (= bad (:value res)) (pr-str bad))
        (is (= 0 (stub/sessions-opened (:driver d))) (pr-str bad))))))

(deftest every-report-run-scenarios-emits-has-an-id
  (let [reps (:ok (boundary/run-scenarios! (deps) fix/manifest [:login :nope :dashboard :nope2]
                                           {:run/id-fn (let [n (atom 0)] #(str "r" (swap! n inc)))}))]
    (is (= 4 (count reps)))
    (is (every? #(and (string? (:run/id %)) (seq (:run/id %))) reps))
    (is (= 4 (count (distinct (map :run/id reps)))))
    (testing "the error branch mints its own id by default"
      (let [reps (:ok (boundary/run-scenarios! (deps) fix/manifest [:nope :nope2]))]
        (is (every? #(seq (:run/id %)) reps))
        (is (not= (:run/id (first reps)) (:run/id (second reps))))))))

(deftest default-run-ids-are-distinct
  (is (= 2000 (count (distinct (repeatedly 2000 hive-cljs.run-id/generate))))))

(defn- sha256-of [^bytes bs]
  (apply str (map #(format "%02x" (bit-and % 0xff))
                  (.digest (java.security.MessageDigest/getInstance "SHA-256") bs))))

(deftest artifact-records-hash-what-exists-and-mark-what-does-not
  (let [dir  (.toFile (java.nio.file.Files/createTempDirectory
                       "runid-art" (make-array java.nio.file.attribute.FileAttribute 0)))
        shot (java.io.File. dir "shot.png")
        gone (java.io.File. dir "trace.zip")]
    (spit shot "hello")
    (testing "kind comes from the extension"
      (is (= [:image :video :video :trace :har :json :log :file :file]
             (mapv boundary/artifact-kind
                   ["a.png" "a.webm" "a.MP4" "a.zip" "a.har" "a.json" "a.log" "a.txt" "noext"]))))
    (testing "an existing file carries sha256 and bytes"
      (is (= {:path (str shot) :kind :image
              :sha256 (sha256-of (.getBytes "hello" "UTF-8")) :bytes 5}
             (boundary/artifact-record (str shot)))))
    (testing "a missing path is listed, flagged, and has no sha"
      (is (= {:path (str gone) :kind :trace :missing? true}
             (boundary/artifact-record (str gone)))))
    (testing "records keep order and never drop a path"
      (is (= [(str shot) (str gone)]
             (mapv :path (boundary/artifact-records [(str shot) (str gone) (str shot)])))))
    (testing "a run report carries both the path strings and the records"
      (let [d   (deps (fn [_ _] {:state :pass :artifacts [(str shot) (str gone)]})
                      (constantly true))
            rep (:ok (boundary/run-scenario! d fix/manifest :dashboard))]
        (testing "the legacy path list keeps its shape (one entry per step artifact)"
          (is (every? #{(str shot) (str gone)} (:run/artifacts rep)))
          (is (seq (:run/artifacts rep))))
        (testing "records are one per distinct path"
          (is (= [(str shot) (str gone)] (mapv :path (:run/artifact-records rep)))))
        (is (= [:image :trace] (mapv :kind (:run/artifact-records rep))))
        (is (true? (:missing? (second (:run/artifact-records rep)))))
        (is (m/validate s/RunReport rep) (pr-str (m/explain s/RunReport rep)))))
    (testing "no artifacts, no records key"
      (is (not (contains? (:ok (boundary/run-scenario! (deps) fix/manifest :login))
                          :run/artifact-records))))))

(deftest artifact-bytes-are-the-bytes-digested-and-unhashed-records-say-why
  (let [dir  (.toFile (java.nio.file.Files/createTempDirectory
                       "runid-art2" (make-array java.nio.file.attribute.FileAttribute 0)))
        big  (java.io.File. dir "big.log")
        sub  (java.io.File. dir "sub.png")
        gone (java.io.File. dir "gone.zip")
        data (byte-array (+ 8192 8192 123) (byte 7))]
    (with-open [o (java.io.FileOutputStream. big)] (.write o data))
    (.mkdir sub)
    (testing ":bytes equals the digested count, across several buffer reads"
      (let [rec (boundary/artifact-record (str big))]
        (is (= (alength data) (:bytes rec)))
        (is (= (sha256-of data) (:sha256 rec)))))
    (testing "a directory is :not-a-file"
      (is (= {:path (str sub) :kind :image :missing? true :reason :not-a-file}
             (boundary/artifact-record (str sub)))))
    (testing "an absent path is missing; no :reason means absent; no hash"
      (let [rec (boundary/artifact-record (str gone))]
        (is (true? (:missing? rec)))
        (is (not (contains? rec :sha256)))
        (is (contains? #{nil :absent} (:reason rec)))))
    (testing "a file that cannot be read is :unreadable"
      (let [f (java.io.File. dir "locked.json")]
        (spit f "x")
        (.setReadable f false false)
        (when-not (.canRead f)
          (is (= :unreadable (:reason (boundary/artifact-record (str f))))))))
    (testing "records with and without :reason validate"
      (doseq [rec [(boundary/artifact-record (str big))
                   (boundary/artifact-record (str sub))
                   {:path "a.png" :kind :image :missing? true}]]
        (is (m/validate s/ArtifactRecord rec) (pr-str rec))))))

;; =============================================================================
;; Forms cross into source only inside the channel adapter
;; =============================================================================

(deftest a-probe-carries-a-FORM-to-the-channel-which-prints-it
  (let [ce   (stub/cljs-eval (fn [_ form] (when (re-find #"kind->id->handler" form)
                                            {:sub [:a/b]})))
        d    {:driver (stub/driver) :cljs-eval ce}
        plan {:plan/scenario :s :plan/build :app :plan/base-url "http://localhost:8280"
              :plan/ops [{:op/kind :goto :op/channel :browser :op/args ["http://localhost:8280/"]
                          :op/source [:goto "/"]}]}
        form (ports/registry-source ce [:sub])
        res  (boundary/probe-runtime! d plan form)]
    (testing "the introspection port hands out a form, not text"
      (is (map? form))
      (is (= '(vec (keys (get (deref re-frame.registrar/kind->id->handler) :sub)))
             (get form :sub))))
    (is (r/ok? res) (pr-str res))
    (is (= {:sub [:a/b]} (:ok res)))
    (testing "the channel received pinned source, the same under any printer vars"
      (let [[[_ sent]] (stub/evals ce)]
        (is (= "{:sub (vec (keys (get (deref re-frame.registrar/kind->id->handler) :sub)))}" sent))
        (binding [*print-length* 1 *print-level* 1 *print-readably* false]
          (is (= sent (source/pr-source form))))))))

(deftest derived-faults-stay-forms-until-the-channel
  (let [ce  (stub/cljs-eval (fn [_ form] (when (re-find #"kind->id->handler" form)
                                           {:sub [:a/b] :event [:a/go]})))
        d   {:driver (stub/driver) :cljs-eval ce}
        res (boundary/derive-faults!
             d {:plan/scenario :s :plan/build :app :plan/base-url "http://localhost:8280"
                :plan/ops []}
             [:sub :event])]
    (is (r/ok? res) (pr-str res))
    (is (every? (comp seq? :fault/form) (:ok res)))
    (is (= (ports/neutralize-source ce :event :a/go) (:fault/form (last (:ok res)))))))
