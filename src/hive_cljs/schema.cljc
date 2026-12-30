(ns hive-cljs.schema
  "Malli value objects for the hive-cljs subsystem.

   Single source: these schemas drive `m/=>` contracts on the pure layers AND
   the property/mutation facets synthesized by `hive-schemas.test`.

   Two families:
   - `Raw*`        — permissive, boundary-facing (project EDN, MCP string coercion)
   - everything else — `:closed true` internal plan/report shapes"
  (:require [hive-cljs.selector :as selector]))

;; Copyright (C) 2026 Pedro Gomes Branquinho (BuddhiLW) <pedrogbranquinho@gmail.com>
;;
;; SPDX-License-Identifier: MIT

;; =============================================================================
;; Primitives
;; =============================================================================

(def BuildId
  "Identifier of a shadow-cljs build target."
  :keyword)

(def ScenarioId
  "Identifier of an e2e scenario."
  :keyword)

(def Port
  [:int {:min 1 :max 65535}])

(def NonBlankString
  [:string {:min 1}])

(def Millis
  [:int {:min 0}])

;; =============================================================================
;; Connectivity
;; =============================================================================

(def ShadowConfig
  "Where the shadow-cljs server and its cljs nREPL live."
  [:map {:closed true}
   [:host NonBlankString]
   [:port Port]
   [:nrepl-port {:optional true} Port]])

(def ToolchainId
  "Which frontend toolchain opens this project's build and runtime channels.

   Open by construction: the set of toolchains is a registry, so any keyword is
   well-formed here and an unregistered one fails at open time with the known
   ids listed — rather than a closed enum this library would have to edit to
   admit a stack it has never heard of."
  :keyword)

(def BrowserEngine
  [:enum :chromium :firefox :webkit])

(def AppDbCheck
  "How often the app-db invariant is asserted during a run."
  [:enum :every-step :mutations :final])

;; =============================================================================
;; Build status
;; =============================================================================

(def BuildState
  "Lifecycle state of a shadow-cljs build, normalized from the relay's spelling."
  [:enum :unknown :pending :compiling :completed :failed])

(def CompiledFile
  [:map {:closed true}
   [:file/path NonBlankString]
   [:file/elapsed-ms {:optional true} Millis]])

(def BuildStatus
  "Normalized verdict of one build cycle."
  [:map {:closed true}
   [:build/id BuildId]
   [:build/state BuildState]
   [:build/resources {:optional true} [:int {:min 0}]]
   [:build/compiled {:optional true} [:int {:min 0}]]
   [:build/duration-ms {:optional true} Millis]
   [:build/warnings [:vector :any]]
   [:build/errors [:vector :any]]
   [:build/files [:vector CompiledFile]]
   [:build/at {:optional true} NonBlankString]])

;; =============================================================================
;; Scenario steps — authored form and compiled form
;; =============================================================================

(def Step
  "Authored step: a vector whose head is the step kind keyword.

   Arity and argument types are validated per-kind by the step rule-chain,
   not here — this schema is the boundary shape only."
  [:and
   [:vector {:min 1} :any]
   [:fn {:error/message "step must start with a keyword"}
    #(keyword? (first %))]])

(def ErrorsOpts
  "Options of the `:expect-no-errors` step, authored as data — never as JS text.
   `:sources` narrows which recorded errors count; `:ignore` excuses errors
   whose text contains any of the substrings."
  [:map {:closed true}
   [:sources {:optional true} [:set [:enum :console :pageerror]]]
   [:ignore {:optional true} [:vector :string]]])

(def LocatorState
  "A state a locator predicate's `:state` asks for."
  [:enum :visible :hidden :attached :detached :enabled :disabled :checked :unchecked :editable])

(def LocatorPredicateData
  "A predicate over a selector's matches, authored as EDN data — the
   argument of `[:wait-for sel pred]` and `[:expect sel pred]`. Every key
   present must hold:

   - `:state`  one of `LocatorState`, judged on the first match
   - `:value`  the first match's input value: exact text, `:non-empty` or `:empty`
   - `:count`  exactly this many matches
   - `:text`   the first match's text CONTAINS this substring
   - `:absent` true: nothing matches; false: something does"
  [:and
   [:map {:closed true}
    [:state {:optional true} LocatorState]
    [:value {:optional true} [:or :string [:enum :non-empty :empty]]]
    [:count {:optional true} [:int {:min 0}]]
    [:text {:optional true} :string]
    [:absent {:optional true} :boolean]]
   [:fn {:error/message "a locator predicate must ask something"} seq]])

(def LocatorPredicate
  "`LocatorPredicateData`, plus a regex `:text` for scenarios authored in
   Clojure (`defscenarios`), where a regex has a spelling."
  [:and
   [:map {:closed true}
    [:state {:optional true} LocatorState]
    [:value {:optional true} [:or :string [:enum :non-empty :empty]]]
    [:count {:optional true} [:int {:min 0}]]
    [:text {:optional true} [:or :string [:fn #?(:clj #(instance? java.util.regex.Pattern %)
                                                 :cljs regexp?)]]]
    [:absent {:optional true} :boolean]]
   [:fn {:error/message "a locator predicate must ask something"} seq]])

(def HttpMethod
  [:enum :get :post :put :patch :delete :head :options])

(def HttpRequest
  "The argument of an `[:http {...}]` step: a request the HARNESS makes, as
   data. `:url` is absolute and its `host:port` must be on the manifest's
   `:http-allow` (checked when the plan is built). A string `:body` is sent as
   written; any other body is encoded as JSON. `:as :json` decodes the
   response body to EDN for `:expect-http`; the default `:text` keeps it a
   string."
  [:map {:closed true}
   [:method {:optional true} HttpMethod]
   [:url NonBlankString]
   [:headers {:optional true} [:map-of [:or :keyword :string] [:or :string :int]]]
   [:body {:optional true} :any]
   [:as {:optional true} [:enum :json :text]]
   [:timeout-ms {:optional true} [:int {:min 1}]]])

(def HttpExpect
  "The argument of `[:expect-http {...}]`, judged against the LAST `:http`
   response of the run. Every key present must hold:

   - `:status`        an int, or a set of acceptable ints
   - `:body-includes` data the decoded body must INCLUDE: maps by key subset,
                      vectors element by element, scalars by value
   - `:body-contains` a substring of the raw body text
   - `:headers`       header name → exact value"
  [:and
   [:map {:closed true}
    [:status {:optional true} [:or [:int {:min 100 :max 599}] [:set [:int {:min 100 :max 599}]]]]
    [:body-includes {:optional true} :any]
    [:body-contains {:optional true} :string]
    [:headers {:optional true} [:map-of [:or :keyword :string] [:or :string :int]]]]
   [:fn {:error/message "an :expect-http must expect something"} seq]])

(def HttpWire
  "A request as an `IHttpChannel` adapter receives it: method, absolute URL,
   lower-cased string headers, an already-encoded string body."
  [:map {:closed true}
   [:method HttpMethod]
   [:url NonBlankString]
   [:headers [:map-of :string :string]]
   [:body {:optional true} :string]
   [:timeout-ms [:int {:min 1}]]])

(def HttpAuthority
  "One `host:port` an `:http` step may address, e.g. \"localhost:12345\".
   The port is always written, so an allowance never widens silently to a
   scheme's default."
  [:re #"^[A-Za-z0-9.\-]+:[0-9]{1,5}$"])

(def WitnessOrigin
  "An absolute http(s) ORIGIN a browser request is expected to address, e.g.
   `http://localhost:8280`. A scheme and authority and nothing else: a path
   belongs in `:path`, and a query string is never part of an identity."
  [:re #"^[hH][tT][tT][pP][sS]?://[^/?#]+$"])

(def WitnessPath
  "The path of a browser request, without a query string or fragment.
   `/` is the document root; a trailing slash is normalised away."
  [:re #"^(/[^?#]*)?$"])

(def WitnessCheckId
  "The stable identifier a witness is filed under — the same vocabulary the
   plan and the diagnosis use, so a verdict joins back to its expectation."
  :keyword)

(def ResponseRecordProjection
  "Names the JSON fields used for a UUID and its version timestamp."
  [:map {:closed true}
   [:id-field [:string {:min 1 :max 80}]]
   [:version-field [:string {:min 1 :max 80}]]])

(def ResponseRecord
  "The portable projection of a resource identity from a browser response."
  [:map {:closed true}
   [:record/id [:re #"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$"]]
   [:record/version [:re #"^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\.[0-9]{1,9})?Z$"]]])

(def WitnessArm
  "OPT-IN browser witness: watch the page's own traffic from this step onward.

   `:check-id` names the check it will answer; `:method`, `:origin` and `:path`
   say which request. `:window-ms` bounds how long the recorder stays armed and
   `:limit` how many observations it keeps, so a long run cannot accumulate
   traffic indefinitely. `:want :absent` declares that the action must send
   NOTHING — a client-side refusal is a claim like any other. On the exact
   declared route, :response-record can observe a UUID and UTC timestamp from
   the named JSON fields of a successful response."
  [:map {:closed true}
   [:check-id WitnessCheckId]
   [:response-record {:optional true} ResponseRecordProjection]
   [:method {:optional true} HttpMethod]
   [:origin WitnessOrigin]
   [:path {:optional true} WitnessPath]
   [:want {:optional true} [:enum :present :absent]]
   [:window-ms {:optional true} [:int {:min 1 :max 600000}]]
   [:limit {:optional true} [:int {:min 1 :max 512}]]])

(def RequestExpect
  "Assert on the traffic recorded since the matching `:arm-witness`.

   The request matcher uses the same keys as `WitnessArm`. Projection is
   configured while arming. `:status` is the int or set of ints the response may carry, or
   absent to accept any response (or none: `the page sent it` and `the server
   liked it` are different claims, and a scenario says which it makes). Every
   key here is AUTHORED; nothing is derived from what was observed."
  [:and
   [:map {:closed true}
    [:check-id WitnessCheckId]
    [:method {:optional true} HttpMethod]
    [:origin WitnessOrigin]
    [:path {:optional true} WitnessPath]
    [:want {:optional true} [:enum :present :absent]]
    [:window-ms {:optional true} [:int {:min 1 :max 600000}]]
    [:limit {:optional true} [:int {:min 1 :max 512}]]
    [:status {:optional true}
     [:or [:int {:min 100 :max 599}] [:set [:int {:min 100 :max 599}]]]]]
   [:fn {:error/message ":want :absent declares the page sends nothing, so :status cannot be expected"}
    (fn [m] (not (and (= :absent (:want m)) (contains? m :status))))]])

(def WitnessObserved
  "What a witness amounts to. `:absent` is a POSITIVE observation — the
   recorder watched and the page sent nothing that matched. `:unavailable` is
   the INSTRUMENT being missing: nothing was watched, so it says nothing about
   the application and must never read as absence."
  [:enum :ok :fail :absent :unavailable])

(def Selector
  "What a selector-taking step accepts: a CSS/Playwright string (passed
   through), or selector DATA — a `:tag#id.class` keyword, an attribute map,
   or a hiccup vector — that `hive-cljs.selector` compiles. The `:fn` arm is
   the compiler itself, so the schema and the step compiler cannot disagree."
  [:and
   [:or NonBlankString :keyword [:map-of :keyword :any] [:vector {:min 1} :any]]
   [:fn {:error/message "selector does not compile (see hive-cljs.selector)"}
    selector/valid?]])

(def OpChannel
  "Which port executes a compiled op: the browser (`IBrowserDriver`), the
   application runtime (`ICljsEval`), or the HARNESS itself over HTTP
   (`IHttpChannel`) — an out-of-band actor the scenario plays without leaving
   the page."
  [:enum :browser :runtime :http :witness])

(def Op
  "Compiled step: the port-neutral instruction an adapter interprets.

   The `?` flags are the step's SEMANTICS, stamped by the rule that defines
   its kind, so the boundary reads the op instead of a membership set it would
   otherwise have to keep in step with the vocabulary:

   - `:op/assert?`    the value the runtime channel returns IS the verdict — a
                      falsy answer fails the step
   - `:op/poll?`      a condition polled until it holds, not asserted once
   - `:op/read-only?` the step only observes, so an app-db invariant need not
                      be re-asserted after it

   Optional: an op carrying none (a hand-built one, a third-party rule written
   before the flags existed) falls back to `hive-cljs.step`'s kind sets."
  [:map {:closed true}
   [:op/kind :keyword]
   [:op/channel OpChannel]
   [:op/args [:vector :any]]
   [:op/frame {:optional true} :keyword]
   [:op/expect {:optional true} [:map-of :keyword :any]]
   [:op/assert? {:optional true} :boolean]
   [:op/poll? {:optional true} :boolean]
   [:op/read-only? {:optional true} :boolean]
   [:op/source Step]])

(def Viewport
  "Browser viewport in CSS pixels. On the manifest it applies to every
   scenario; on one scenario it overrides the manifest's, so a phone-sized run
   and a desktop one can share a manifest."
  [:map {:closed true}
   [:width [:int {:min 1}]]
   [:height [:int {:min 1}]]])

(def LaunchArgs
  "Command-line switches the browser process is launched with. A scenario's
   vector replaces the manifest's, including an empty vector."
  [:vector NonBlankString])

(def DeviceScaleFactor
  [:and [:or :int :double]
   [:fn {:error/message "device scale factor must be positive"} pos?]])

(def ReducedMotion
  "What `prefers-reduced-motion` answers in the page."
  [:enum :reduce :no-preference])

(def ColorScheme
  "What `prefers-color-scheme` answers in the page."
  [:enum :light :dark :no-preference])

(def PlatformSpec
  "One browser/context variant in an e2e matrix."
  [:map {:closed true}
   [:browser {:optional true} BrowserEngine]
   [:viewport {:optional true} Viewport]
   [:user-agent {:optional true} NonBlankString]
   [:is-mobile {:optional true} :boolean]
   [:has-touch {:optional true} :boolean]
   [:device-scale-factor {:optional true} DeviceScaleFactor]
   [:reduced-motion {:optional true} ReducedMotion]
   [:color-scheme {:optional true} ColorScheme]
   [:tags {:optional true} [:set :keyword]]
   [:doc {:optional true} :string]])

(def Scenario
  [:map {:closed true}
   [:id ScenarioId]
   [:build {:optional true} BuildId]
   [:platform {:optional true} :keyword]
   [:browser {:optional true} BrowserEngine]
   [:frame {:optional true} :keyword]
   [:viewport {:optional true} Viewport]
   [:user-agent {:optional true} NonBlankString]
   [:is-mobile {:optional true} :boolean]
   [:has-touch {:optional true} :boolean]
   [:device-scale-factor {:optional true} DeviceScaleFactor]
   [:reduced-motion {:optional true} ReducedMotion]
   [:color-scheme {:optional true} ColorScheme]
   ;; A selector — string or selector data — like every DOM step's.
   [:iframe {:optional true} Selector]
   [:launch-args {:optional true} LaunchArgs]
   [:tags {:optional true} [:set :keyword]]
   [:doc {:optional true} :string]
   [:steps [:vector {:min 1} Step]]])

;; =============================================================================
;; Mutation — injected behavioural faults
;; =============================================================================

(def any-form
  "Any authored form that is not text: a list, symbol, vector, map, number…
   Kept apart from strings so a blank string cannot pass as a form."
  [:fn {:error/message "should be a form"}
   (fn [x] (and (some? x) (not (string? x))))])

(def Fault
  "One behavioural fault: a form the runtime evaluates to break the live app.
   A string is accepted as the escape hatch for reader macros EDN cannot carry,
   and is source text in the runtime channel's OWN language — JavaScript on a
   `:browser` page.

   `:fault/op-kind` is absent until the fault is bound to a runtime channel:
   it is the op kind that channel renders the fault through, chosen by
   `mutation/bind-fault`, never authored."
  [:map {:closed true}
   [:fault/id :keyword]
   [:fault/form [:or NonBlankString any-form]]
   [:fault/target {:optional true} :symbol]
   [:fault/doc {:optional true} :string]
   [:fault/op-kind {:optional true} [:enum :eval-cljs :eval-js]]])

(def FaultVerdict
  "Whether the suite noticed one fault. Killed is the GOOD outcome."
  [:map {:closed true}
   [:fault/id :keyword]
   [:fault/killed? :boolean]
   [:fault/status {:optional true} [:enum :killed :survived :unapplied]]
   [:fault/by {:optional true} [:vector ScenarioId]]
   [:fault/detail {:optional true} :string]])

(def MutationReport
  [:map {:closed true}
   [:mutation/scenarios [:vector ScenarioId]]
   [:mutation/verdicts [:vector FaultVerdict]]
   [:mutation/killed [:vector :keyword]]
   [:mutation/survived [:vector :keyword]]
   [:mutation/unapplied {:optional true} [:vector :keyword]]
   [:mutation/score [:double {:min 0.0 :max 1.0}]]])

;; =============================================================================
;; Manifest — normalized
;; =============================================================================

(def ArtifactSpec
  "Where a build nobody here ran leaves its output, so its compiles can be
   observed: `:outputs` are files or directories (relative to the project root)
   whose change witnesses a compile; a `:ready-marker` is one file the tool
   touches when it has finished, and when declared it alone is watched."
  [:map {:closed true}
   [:outputs {:optional true} [:vector NonBlankString]]
   [:ready-marker {:optional true} NonBlankString]
   [:quiet-ms {:optional true} Millis]
   [:poll-ms {:optional true} [:int {:min 1}]]
   [:hash? {:optional true} :boolean]])

(def BuildSpec
  [:map {:closed true}
   [:shadow/id BuildId]
   [:http-port {:optional true} Port]
   [:entry {:optional true} NonBlankString]
   ;; argv for a toolchain whose build is a command rather than a server
   [:command {:optional true} [:vector NonBlankString]]
   ;; output observed for compiles an external watcher runs
   [:artifacts {:optional true} ArtifactSpec]])

(def E2eConfig
  [:map {:closed true}
   [:base-url NonBlankString]
   [:browser BrowserEngine]
   [:headless :boolean]
   ;; X11 WM_CLASS of a HEADED browser window (default "hive-cljs-headed"), so
   ;; a window manager can send test browsers to their own workspace.
   [:window-class {:optional true} NonBlankString]
   ;; Accept a TLS certificate the browser cannot verify. For a dev gateway
   ;; behind a self-signed certificate (Envoy in docker compose); never for a
   ;; public origin.
   [:ignore-https-errors {:optional true} :boolean]
   [:viewport {:optional true} Viewport]
   [:launch-args {:optional true} LaunchArgs]
   [:matrix {:optional true} [:map-of :keyword PlatformSpec]]
   ;; Selector for an iframe that runtime JavaScript is evaluated INSIDE. A
   ;; composition host (a slide player, a preview pane, an embedded editor)
   ;; renders the application under test in a child document, so `document`
   ;; in the top page is the host's, not the app's. Named :iframe rather than
   ;; :frame because :frame is already the re-frame2 frame id. A Selector:
   ;; a string, or selector data compiled by `hive-cljs.selector` when the
   ;; plan is built.
   [:iframe {:optional true} Selector]
   [:timeout-ms Millis]
   [:poll-ms Millis]
   ;; How long the driven page's runtime may take to register before the first
   ;; runtime op gives up. A toolchain registers a page's runtime AFTER that
   ;; page's bundle is ready, so a run that binds at its first runtime op binds
   ;; too early and reports an unbound runtime for a page that binds a moment
   ;; later. Absent or zero means attempt once, never wait — the shipped
   ;; behaviour, kept as the default.
   [:runtime-readiness-ms {:optional true} Millis]
   [:frame {:optional true} :keyword]
   [:app-db-schema {:optional true} :symbol]
   [:app-db-check {:optional true} AppDbCheck]
   ;; The `host:port` authorities an `[:http {...}]` step may address. The
   ;; harness's HTTP channel is an escape hatch, so it is closed by default:
   ;; with no allowlist no :http step plans at all, and a URL off the list is
   ;; a plan-time :http/host-not-allowed error, never a runtime surprise.
   [:http-allow {:optional true} [:vector HttpAuthority]]
   [:faults [:vector Fault]]
   [:artifacts-dir NonBlankString]
   [:scenarios [:vector Scenario]]])

(def WatchAction
  "A declarative reaction to a build event."
  [:tuple :keyword [:map-of :keyword :any]])

(def WatchPolicy
  [:map {:closed true}
   [:on-build-success [:vector WatchAction]]
   [:on-build-failure [:vector WatchAction]]
   [:debounce-ms Millis]
   [:builds {:optional true} [:set BuildId]]])

(def RawManifest
  "Project-authored `hive-cljs.edn` before normalization."
  [:map
   [:hive.cljs/toolchain {:optional true} :keyword]
   [:hive.cljs/shadow {:optional true} [:map-of :keyword :any]]
   [:hive.cljs/builds {:optional true} [:map-of :keyword :any]]
   [:hive.cljs/e2e {:optional true} [:map-of :keyword :any]]
   [:hive.cljs/watch {:optional true} [:map-of :keyword :any]]
   [:hive.cljs/coverage {:optional true} [:map-of :keyword :any]]])

;; =============================================================================
;; Staleness
;; =============================================================================

(def SourceStamp
  "Filesystem facts about one file that contributed config."
  [:map {:closed true}
   [:source/path NonBlankString]
   [:source/exists? :boolean]
   [:source/modified Millis]
   [:source/size [:int {:min 0}]]])

(def ManifestFreshness
  [:enum :fresh :stale])

(def ServerMatch
  "Whether the connected toolchain is serving the builds the manifest declares."
  [:enum :ok :mismatch :unknown])

(def BundleFreshness
  "Whether a build's emitted output is newer than the sources it was built from."
  [:enum :fresh :stale :unknown])

(def BundleStamp
  "One build's compiled-output-vs-source comparison."
  [:map {:closed true}
   [:bundle/build BuildId]
   [:bundle/state BundleFreshness]
   [:bundle/output-dir {:optional true} NonBlankString]
   [:bundle/compiled Millis]
   [:bundle/newest-source Millis]])

(def StalenessReport
  [:map {:closed true}
   [:staleness/manifest ManifestFreshness]
   [:staleness/sources [:vector SourceStamp]]
   [:staleness/server ServerMatch]
   [:staleness/declared-builds [:vector BuildId]]
   [:staleness/reported-builds [:vector BuildId]]
   [:staleness/bundles [:vector BundleStamp]]])

;; =============================================================================
;; Run plan and report
;; =============================================================================

(def RunPlan
  "Pure, executable description of one scenario run."
  [:map {:closed true}
   [:plan/scenario ScenarioId]
   [:plan/build {:optional true} BuildId]
   [:plan/base-url NonBlankString]
   [:plan/session [:map-of :keyword :any]]
   [:plan/runtime [:map-of :keyword :any]]
   [:plan/ops [:vector {:min 1} Op]]])

(def StepState
  [:enum :pass :fail :error :skipped :incomplete])

(def StepResult
  [:map {:closed true}
   [:step/index [:int {:min 0}]]
   [:step/kind :keyword]
   [:step/state StepState]
   [:step/detail {:optional true} :string]
   [:step/elapsed-ms {:optional true} Millis]
   [:step/witness {:optional true}
    [:map {:closed true}
     [:witness/check-id {:optional true} [:maybe WitnessCheckId]]
     [:witness/source {:optional true} [:enum :browser]]
     [:witness/observed {:optional true} WitnessObserved]
     [:witness/request {:optional true}
      [:map {:closed true}
       [:request/method {:optional true} HttpMethod]
       [:request/origin {:optional true} WitnessOrigin]
       [:request/path {:optional true} WitnessPath]
       [:request/status {:optional true} [:maybe [:int {:min 100 :max 599}]]]
       [:request/at {:optional true} Millis]
       [:request/correlation {:optional true} [:int {:min 0}]]
       [:response/record {:optional true} ResponseRecord]]]
     [:witness/capture {:optional true}
      [:map {:closed true}
       [:window-ms {:optional true} [:int {:min 1 :max 600000}]]
       [:visited {:optional true} [:int {:min 0}]]
       [:matching {:optional true} [:int {:min 0}]]
       [:unrelated {:optional true} [:int {:min 0}]]
       [:dropped {:optional true} [:int {:min 0}]]]]
     [:witness/expect {:optional true}
      [:map {:closed true}
       [:method {:optional true} [:maybe HttpMethod]]
       [:origin {:optional true} WitnessOrigin]
       [:path {:optional true} [:maybe WitnessPath]]
       [:status {:optional true} [:maybe [:set [:int {:min 100 :max 599}]]]]]]
     [:witness/detail {:optional true} :string]]]])

(def RunState
  [:enum :pass :fail :error :incomplete])

(def ArtifactKind
  "What an artifact file is, by its extension."
  [:enum :image :video :trace :har :json :log :file])

(def ArtifactRecord
  "One artifact a run produced. A file that was hashed carries its `:sha256`
   (hex) and `:bytes`, the count of bytes the hash covers. A record that was not
   hashed carries `:missing? true` and neither; its optional `:reason` says why:
   `:absent` (no such path), `:not-a-file` (a directory, FIFO, symlink loop...)
   or `:unreadable` (could not be read). A record without `:reason` still
   validates."
  [:map {:closed true}
   [:path NonBlankString]
   [:kind ArtifactKind]
   [:sha256 {:optional true} [:re #"^[0-9a-f]{64}$"]]
   [:bytes {:optional true} [:int {:min 0}]]
   [:missing? {:optional true} :boolean]
   [:reason {:optional true} [:enum :absent :not-a-file :unreadable]]])

(def RunReport
  "`:run/artifacts` (bare path strings) keeps its shape; `:run/id` and
   `:run/artifact-records` are additive and optional, so a report without them
   still conforms."
  [:map {:closed true}
   [:run/scenario ScenarioId]
   [:run/state RunState]
   [:run/steps [:vector StepResult]]
   [:run/elapsed-ms {:optional true} Millis]
   [:run/artifacts {:optional true} [:vector NonBlankString]]
   [:run/id {:optional true} NonBlankString]
   [:run/artifact-records {:optional true} [:vector ArtifactRecord]]])

;; =============================================================================
;; Watch decisions
;; =============================================================================

(def BuildEvent
  [:map {:closed true}
   [:event/build BuildId]
   [:event/status BuildStatus]
   [:event/at Millis]])

(def Decision
  "What the watcher decided to do about a build event."
  [:map {:closed true}
   [:decision/kind [:enum :run-e2e :report :ignore]]
   [:decision/build {:optional true} BuildId]
   [:decision/scenarios {:optional true} [:vector ScenarioId]]
   [:decision/reason NonBlankString]])

;; =============================================================================
;; Coverage
;; =============================================================================

(def Count
  "A non-negative instrumentation count. Bounded far above any real codebase so
   that totals over generated data stay inside a long."
  [:int {:min 0 :max 100000000}])

(def CoverageMetric
  "Covered/total for one instrumentation dimension, plus the derived percentage."
  [:map {:closed true}
   [:metric/covered Count]
   [:metric/total Count]
   [:metric/pct [:double {:min 0.0 :max 100.0}]]])

(def CoverageRow
  "One ClojureScript namespace's coverage, source-mapped back from the bundle."
  [:map {:closed true}
   [:coverage/ns NonBlankString]
   [:coverage/file NonBlankString]
   [:coverage/lines CoverageMetric]
   [:coverage/branches CoverageMetric]
   [:coverage/functions CoverageMetric]])

(def SummedMetric
  "A metric aggregated over many namespaces. Its counts are deliberately
   unbounded above: a sum of per-namespace `Count`s legitimately exceeds the
   per-namespace ceiling."
  [:map {:closed true}
   [:metric/covered [:int {:min 0}]]
   [:metric/total [:int {:min 0}]]
   [:metric/pct [:double {:min 0.0 :max 100.0}]]])

(def CoverageTotals
  [:map {:closed true}
   [:coverage/namespaces [:int {:min 0}]]
   [:coverage/lines SummedMetric]
   [:coverage/branches SummedMetric]
   [:coverage/functions SummedMetric]])

(def CoverageDelta
  "Change in COVERED COUNTS against a baseline; `:delta/new?` marks a namespace
   the baseline never saw."
  [:map {:closed true}
   [:delta/ns NonBlankString]
   [:delta/lines :int]
   [:delta/branches :int]
   [:delta/functions :int]
   [:delta/new? :boolean]])

(def CoverageDimension
  [:enum :lines :branches :functions])

(def Percentage
  [:double {:min 0.0 :max 100.0}])

(def CoverageThresholds
  "Minimum acceptable percentage per dimension. An absent dimension is ungated."
  [:map {:closed true}
   [:lines {:optional true} Percentage]
   [:branches {:optional true} Percentage]
   [:functions {:optional true} Percentage]])

(def CoverageState
  [:enum :pass :below-threshold :unavailable])

(def ThresholdBreach
  [:map {:closed true}
   [:breach/dimension CoverageDimension]
   [:breach/required Percentage]
   [:breach/actual Percentage]])

(def CoverageVerdict
  [:map {:closed true}
   [:coverage/state CoverageState]
   [:coverage/breaches [:vector ThresholdBreach]]])

(def CompiledLayout
  "How the toolchain names emitted modules on disk. `:flat-dotted` is what
   shadow-cljs writes (payment_flow.views.editar.js); `:nested` is the directory
   spelling other toolchains use."
  [:enum :flat-dotted :nested])

(def CoverageConfig
  "Normalized `:hive.cljs/coverage` section."
  [:map {:closed true}
   [:coverage/build BuildId]
   [:coverage/bundle NonBlankString]
   [:coverage/profile :keyword]
   [:coverage/compile [:vector NonBlankString]]
   [:coverage/source-prefixes [:vector {:min 1} NonBlankString]]
   [:coverage/exclude [:vector NonBlankString]]
   [:coverage/report-dir NonBlankString]
   [:coverage/baseline {:optional true} NonBlankString]
   [:coverage/thresholds CoverageThresholds]
   [:coverage/runner [:vector {:min 1} NonBlankString]]])

(def CoveragePlan
  "Pure, executable description of one coverage run.

   `:plan/compile-argv` is empty when the project opts out of compiling first
   (an already-built bundle, or a toolchain driven some other way)."
  [:map {:closed true}
   [:plan/compile-argv [:vector NonBlankString]]
   [:plan/argv [:vector {:min 1} NonBlankString]]
   [:plan/cwd NonBlankString]
   [:plan/summary-path NonBlankString]])

(def CoverageReport
  [:map {:closed true}
   [:coverage/build BuildId]
   [:coverage/rows [:vector CoverageRow]]
   [:coverage/totals CoverageTotals]
   [:coverage/deltas {:optional true} [:vector CoverageDelta]]
   [:coverage/verdict CoverageVerdict]
   [:coverage/report-dir NonBlankString]])

;; =============================================================================
;; Contrast: WCAG colour legibility
;; =============================================================================

(def Rgba
  "An sRGB colour. Channels are bytes; alpha is 0.0-1.0, where 1.0 is opaque."
  [:map {:closed true}
   [:r [:int {:min 0 :max 255}]]
   [:g [:int {:min 0 :max 255}]]
   [:b [:int {:min 0 :max 255}]]
   [:a [:double {:min 0.0 :max 1.0}]]])

(def ContrastLevel
  "WCAG conformance level a sample is judged at."
  [:enum :aa :aaa])

(def ContrastRole
  "What a sample IS, which is what sets the bar it has to clear. `:non-text` is
   WCAG 1.4.11: the boundary of anything a person operates."
  [:enum :text :large-text :non-text])

(def ContrastState
  "Whether a sample cleared its bar. `:unknown` is not a pass: a colour that
   could not be resolved was never measured."
  [:enum :pass :fail :unknown])

(def ContrastSample
  "Authored: two colours, plus enough about the thing to know its bar.

   Deliberately open, and permissive on colour. A value the page could not
   resolve is a FINDING, not a config error, so it has to survive validation
   long enough to be reported."
  [:map
   [:id {:optional true} [:maybe :keyword]]
   [:foreground [:maybe :string]]
   [:background [:maybe :string]]
   [:role {:optional true} ContrastRole]
   [:font-size-px {:optional true} [:maybe number?]]
   [:bold? {:optional true} [:maybe :boolean]]])

(def ContrastFinding
  "One sample judged."
  [:map {:closed true}
   [:contrast/id [:maybe :keyword]]
   [:contrast/role ContrastRole]
   [:contrast/level ContrastLevel]
   [:contrast/required [:maybe :double]]
   [:contrast/measured {:optional true} :double]
   [:contrast/foreground [:maybe :string]]
   [:contrast/background [:maybe :string]]
   [:contrast/state ContrastState]])

(def ContrastReport
  "Every sample judged, with the failures and the worst measurement to hand.

   `:incomplete` is its own outcome rather than a pass: a run that could not
   resolve some colours proved less than one that resolved them all."
  [:map {:closed true}
   [:contrast/level ContrastLevel]
   [:contrast/findings [:vector ContrastFinding]]
   [:contrast/failures [:vector ContrastFinding]]
   [:contrast/unknown [:vector ContrastFinding]]
   [:contrast/worst [:maybe :double]]
   [:contrast/state [:enum :pass :fail :incomplete]]])

;; =============================================================================
;; Fit — does a laid-out thing stay inside the box it was given
;; =============================================================================

(def Box
  "The area something was given to lay out in, in CSS pixels."
  [:map {:closed true}
   [:w [:double {:min 0.0}]]
   [:h [:double {:min 0.0}]]])

(def Extent
  "The area something actually takes, in CSS pixels."
  [:map {:closed true}
   [:w [:double {:min 0.0}]]
   [:h [:double {:min 0.0}]]])

(def FitPolicy
  "What the author declared should happen when a subject does not fit.

   Closed by construction. A policy the checker does not recognise cannot be
   honoured, so admitting one would let a document waive a gate with a word
   that nothing reads."
  [:enum :allow :shrink])

(def FitRung
  "The evidence layer a measurement was taken at.

   :measured   read off a laid-out page by a layout engine
   :estimated  computed from the document value by a box model

   Carried on every measurement and every verdict, because the two do not
   license the same claim: an estimate may WARN a build, only a measurement
   may FAIL one."
  [:enum :measured :estimated])

(def FitState
  "What a subject's measurement amounts to.

   :ok            fits, and claimed nothing
   :overflows     overflows in a way nothing declared, or shrinking cannot repair
   :waived        overflows, and the subject declared :allow
   :shrunk        overflows, declared :shrink, and fits at :fit/scale
   :too-small     declared :shrink, but fitting would go under the readable floor
   :stale-waiver  declares a policy for an overflow it no longer has
   :unknown       the source could not model this subject at all"
  [:enum :ok :overflows :waived :shrunk :too-small :stale-waiver :unknown])

(def FitSeverity
  "What a gate should do about one verdict, at the rung it was taken at."
  [:enum :pass :warn :fail])

(def FitFindingKind
  "How a subject fails to fit. Open: a document model may overflow in ways this
   library has not heard of, and an unknown kind must still be reportable."
  :keyword)

(def FitClip
  "A descendant whose own box cuts its content off."
  [:map {:closed true}
   [:fit/tag [:maybe NonBlankString]]
   [:fit/class [:maybe :string]]
   [:fit/over-w [:double {:min 0.0}]]
   [:fit/over-h [:double {:min 0.0}]]])

(def FitFinding
  "One way a subject fails to fit."
  [:map
   [:fit/kind FitFindingKind]
   [:fit/by {:optional true} [:double {:min 0.0}]]
   [:fit/clip {:optional true} FitClip]])

(def FitMeasurement
  "One subject as a source reports it.

   `:fit/margin` is the source's own uncertainty about `:fit/extent`, in
   pixels. A measured source states 0; an estimator states what its box model
   could be wrong by, and the gate refuses to fail a build on a finding that
   falls inside that band.

   `:fit/kinds` is what this subject drew on from the document model, which is
   what a coverage check compares against an independently derived universe.
   `:fit/modelled?` false says the source could not model the subject at all."
  [:map {:closed true}
   [:fit/id NonBlankString]
   [:fit/rung FitRung]
   [:fit/box Box]
   [:fit/extent {:optional true} Extent]
   [:fit/policy {:optional true} [:maybe FitPolicy]]
   [:fit/clipped {:optional true} [:vector FitClip]]
   [:fit/margin {:optional true} [:double {:min 0.0}]]
   [:fit/kinds {:optional true} [:set :keyword]]
   [:fit/modelled? {:optional true} :boolean]])

(def FitVerdict
  "One measurement judged."
  [:map {:closed true}
   [:fit/id NonBlankString]
   [:fit/rung FitRung]
   [:fit/state FitState]
   [:fit/severity FitSeverity]
   [:fit/findings [:vector FitFinding]]
   [:fit/margin [:double {:min 0.0}]]
   [:fit/scale {:optional true} [:double {:min 0.0}]]])

(def FitReport
  "Every subject judged, with the failures and the warnings to hand.

   `:fit/state` is the worst severity any verdict carries. A report over no
   measurements at all is `:unavailable` and never a pass: a gate that judged
   nothing proved nothing."
  [:map {:closed true}
   [:fit/rung FitRung]
   [:fit/verdicts [:vector FitVerdict]]
   [:fit/failures [:vector FitVerdict]]
   [:fit/warnings [:vector FitVerdict]]
   [:fit/tally [:map-of FitState [:int {:min 0}]]]
   [:fit/state [:enum :pass :warn :fail :unavailable]]])

(def FitCoverage
  "What the document model admits, against what the source actually reached.

   `:fit/universe` MUST be derived from a source independent of the thing being
   checked. Deriving it from the estimator's own arms makes the assertion
   `X is a subset of X`, which holds for every X including the ones missing the
   members that matter."
  [:map {:closed true}
   [:fit/universe [:set :keyword]]
   [:fit/reached [:set :keyword]]
   [:fit/missing [:vector :keyword]]
   [:fit/exempt [:map-of :keyword :string]]
   [:fit/stale-exemptions [:vector :keyword]]
   [:fit/state [:enum :pass :fail :unavailable]]])

;; =============================================================================
;; Manifest — normalized
;; =============================================================================

(def Manifest
  "Normalized project config — every default resolved.

   Defined after the section schemas it composes, so the coverage section can be
   a typed entry rather than an opaque map."
  [:map {:closed true}
   [:manifest/root NonBlankString]
   [:manifest/sources {:optional true} [:vector NonBlankString]]
   [:manifest/toolchain ToolchainId]
   [:manifest/shadow ShadowConfig]
   [:manifest/builds [:map-of BuildId BuildSpec]]
   [:manifest/e2e E2eConfig]
   [:manifest/watch WatchPolicy]
   [:manifest/coverage {:optional true} CoverageConfig]])
