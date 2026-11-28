(ns hive-cljs.ports
  "Ports of the hive-cljs subsystem — the abstraction the pure layers and the
   boundary depend on. No namespace here names a vendor.

   Adapters live under `hive-cljs.shadow.*` (IBuildTool, ICljsEval) and
   `hive-cljs.browser.*` (IBrowserDriver). Tests inject stubs through the same
   protocols.")

;; Copyright (C) 2026 Pedro Gomes Branquinho (BuddhiLW) <pedrogbranquinho@gmail.com>
;;
;; SPDX-License-Identifier: MIT

;; =============================================================================
;; IBuildTool — the compiler/build supervisor
;; =============================================================================

(defprotocol IBuildTool
  "Read and drive a ClojureScript build toolchain."

  (builds [this]
    "Return a Result of [BuildId ...] the toolchain currently knows about.")

  (build-status [this build-id]
    "Return a Result of `schema/BuildStatus` for build-id.
     A build never seen yields state :unknown, not an error.")

  (compile-once! [this build-id]
    "Trigger one compile cycle and return a Result of the resulting BuildStatus.")

  (subscribe! [this k f]
    "Register `f` under key `k` to receive `schema/BuildEvent` maps.
     Returns a Result of k. Re-registering the same k replaces the fn.")

  (unsubscribe! [this k]
    "Remove the subscriber registered under k. Returns a Result of k.
     Idempotent — unknown k is not an error."))

;; =============================================================================
;; IBrowserDriver — the DOM channel
;; =============================================================================

(defprotocol IBrowserDriver
  "Drive a real browser with port-neutral ops."

  (open-session! [this opts]
    "Open a browser session.
     opts: {:browser engine-kw :headless bool :base-url str :timeout-ms int}
     Returns a Result of an opaque session value.")

  (perform! [this session op]
    "Execute one `schema/Op` whose :op/channel is :browser.
     Returns a Result of {:state :pass|:fail :detail str :artifacts [path ...]}.")

  (close-session! [this session]
    "Release the session. Returns a Result of nil. Idempotent."))

(defprotocol IPageMarker
  "Optional: stamp the driven page so another channel can recognise it."

  (mark-session! [this session token]
    "Stamp every document this session loads with `token`, readable from page
     JS as `window.__hiveCljsToken`. Must survive navigation.
     Returns a Result of token."))

(defprotocol IPageEval
  "Optional: evaluate source text in the page a session is driving.

   The DOM channel is already stack agnostic — a page is a page whatever
   compiled it — so a driver that can evaluate is a runtime channel for every
   stack at once, reached through `browser.page-eval`."

  (eval-in-page [this session source]
    "Evaluate `source` in `session`'s page and return a Result of
     {:value <data> :printed str}. Host collections arrive as Clojure data, so a
     JavaScript array reads back as a vector."))

(defprotocol IPageBootstrap
  "Optional: run source in every document a session loads, before page scripts.

   Must survive navigation and must land BEFORE the application starts — a
   contract the app is expected to call into at startup is useless if it is
   installed after startup."

  (bootstrap! [this session source]
    "Install `source` for every document `session` loads. Returns a Result."))

(defprotocol IBrowserNetwork
  "Optional: watch the traffic the PAGE ITSELF sends and receives.

   The third kind of evidence, and the one neither other channel can give.
   `IHttpChannel` makes the HARNESS's request (provenance `:harness`); this
   records the app's own fetch/XHR as the browser emitted it, which is what
   `the click actually dispatched the call` means.

   A recorder returns method, origin, path, status and a timestamp. Opt-in
   response projections add a validated UUID and version timestamp as
   :response/record. Raw headers and payloads stay outside the report."
  (arm-witness! [this session spec]
    "Start recording from now, for the declaration `spec`
     (`schema/WitnessArm`). Returns a Result of an opaque watch token. Arming
     is MANDATORY before the action a scenario means to witness: a request
     recorded before the arm is not evidence for it.")

  (witness-events [this session token]
    "The raw events recorded under `token`, in arrival order, as
     `[{:request/method :request/url :response/status :at} ...]`. Vector metadata
     may carry :witness/dropped, the recorder's count of omitted requests.
     Reading is idempotent — a scenario may witness the same arm more than once.")

  (disarm-witness! [this session token]
    "Stop recording under `token` and drop what it buffered. Idempotent."))

;; =============================================================================
;; ICljsEval — the runtime channel
;; =============================================================================

(defprotocol ICljsEval
  "Evaluate ClojureScript inside the running application runtime."

  (eval-cljs [this build-id form]
    "Evaluate `form` in build-id's runtime. `form` is a form or source text;
     the adapter prints a form ONCE, under pinned printer vars
     (`hive-cljs.dialect.source/pr-source`), at its own edge.
     Returns a Result of {:value <edn> :printed str}.")

  (runtime-available? [this build-id]
    "Return true when a runtime is connected for build-id."))

(defprotocol IRuntimeAffinity
  "Optional: pin evaluation to one specific connected runtime."

  (bind-runtime!
    [this build-id token]
    [this build-id token remaining-ms]
    "Pin subsequent `eval-cljs` calls to the runtime whose page carries `token`
     (as stamped by `IPageMarker/mark-session!`).
     Returns a Result of the bound runtime's id, or an err when no connected
     runtime carries the token.

     `remaining-ms` bounds the WHOLE bind rather than each round trip inside it
     (nil = the channel's own ceiling). It is a deadline, not a hint: an adapter
     must stop probing and report an err once it is spent. A caller that sets a
     readiness window depends on that, because one bind is several round trips,
     and a window that bounded only the retries would let a single in-flight
     attempt overrun it by that attempt's whole cost.")

  (unbind-runtime! [this]
    "Drop any pin, returning to the toolchain's own runtime choice.
     Returns a Result of nil. Idempotent."))

(defprotocol IRuntimeInventory
  "Optional: report which runtimes the channel can see, and which one it uses."

  (connected-runtimes [this build-id]
    "Return a Result of [{:client-id … :user-agent … :host …} …] — every runtime
     currently attached to build-id, in the toolchain's own order.")

  (pinned-runtime [this]
    "Return the runtime id `IRuntimeAffinity/bind-runtime!` pinned, or nil when
     evaluation still goes to the toolchain's own choice."))

(defprotocol IRuntimeDialect
  "Optional: render a runtime op as source text this channel's runtime evaluates.

   Segregated from `ICljsEval` because being able to EVALUATE is not the same as
   knowing a step VOCABULARY. The shipped ClojureScript channel speaks re-frame;
   a browser-backed one speaks JavaScript; a third party may speak neither and
   still serve a bare eval of the author's own source text.

   Both methods return nil for an op kind the dialect has no rendering for — the
   step is then reported `:incomplete`, never silently passed."

  (assertion-source [this op]
    "Source text whose value `op` asserts on.")

  (probe-source [this op]
    "Source text yielding `[predicate-result observed-value]` for a polled op.
     The observed value is what lets a timeout say `never happened` apart from
     `not yet`."))

(defprotocol IRuntimeIntrospection
  "Optional: read and rewrite the application's own handler registry.

   Kept apart from `IRuntimeDialect` because rendering an assertion and
   rewriting a live registry are different powers: a channel may well do the
   first for any application and the second for none."

  (invariant-source [this schema frame]
    "Form validating the whole application state against `schema`,
     yielding nil when it conforms.")

  (registry-source [this kinds]
    "Form reading the app's registered handler ids for `kinds` in ONE
     round trip: `{kind [id …] …}`.")

  (neutralize-source [this kind id]
    "Form re-registering handler `id` of `kind` as a no-op."))

(defprotocol ISessionBound
  "Optional: a runtime channel that evaluates INSIDE the browser session the
   scenario drives.

   Such a channel has no runtime to CHOOSE and therefore nothing to pin — it is
   in-band by construction, which is why `IPageMarker`/`IRuntimeAffinity` do not
   apply to it. Those exist only because an out-of-band REPL can be answered by
   a runtime nobody is driving."

  (with-session [this session]
    "Return a channel bound to `session`. The receiver is left unchanged, so one
     channel value serves every run.")

  (bootstrap-source [this]
    "Source this channel needs run in every document BEFORE the page's own
     scripts, or nil when it needs none.

     The channel owns its contract, so the boundary can install it without
     knowing what it says — and an application wires itself to that contract
     with a guarded one-liner rather than a dependency."))

;; =============================================================================
;; IHttpChannel — the harness's own out-of-band channel
;; =============================================================================

(defprotocol IHttpChannel
  "Make one HTTP request FROM THE HARNESS, not from the page.

   The third channel beside the browser and the runtime. It exists so a
   scenario can play an out-of-band actor — pay an invoice, mine a block, move
   a clock — without navigating the driven page to another origin, which would
   discard the runtime pinned to it.

   The adapter is a dumb wire: request building, the host allowlist and the
   judging of a response are pure (`hive-cljs.http`) and happen before and
   after it. It never sees a request the plan did not admit."

  (request! [this req]
    "Send `req`, a `schema/HttpWire` (method, absolute url, string headers, an
     already-encoded string body, timeout-ms), and return a Result of
     `{:status int :headers {name value} :body string}`. Any HTTP status is
     an ok — judging it is the scenario's business; only a request that got
     no response at all is an err."))

;; =============================================================================
;; IToolchain — how one frontend stack's channels are opened and released
;; =============================================================================

(defprotocol IToolchain
  "Open and release the channels of ONE frontend toolchain.

   The composition root resolves a manifest's declared toolchain to an
   implementation and asks it for the ports, so mounting a stack this library
   has never heard of is a registration rather than an edit to the wiring.

   Teardown lives here rather than on the ports themselves because adding a
   method to a shipped port protocol would break every third-party
   implementation of it."

  (open-build-tool [this manifest]
    "Return a Result of a connected `IBuildTool` for `manifest`.")

  (open-runtime [this manifest]
    "Return a Result of an `ICljsEval` for `manifest`.")

  (close-build-tool! [this build-tool]
    "Release a build tool this toolchain opened. Idempotent; never throws.")

  (close-runtime! [this runtime]
    "Release a runtime channel this toolchain opened. Idempotent; never throws."))

;; =============================================================================
;; IFileStamps / IClock — what an artifact observer samples
;; =============================================================================

(defprotocol IFileStamps
  "Read filesystem facts. The seam an artifact observer samples through, so
   the decision over them is testable against a filesystem that is a map."

  (file-stamps [this root paths opts]
    "Return `{path {:modified :size :hash?}}` for every regular file at or under
     each of `paths` (relative to `root`), keyed by its root-relative path. A
     path that does not exist contributes nothing. `opts` may carry
     `:hash? true` to add a content `:hash`. Never throws."))

(defprotocol IClock
  "Read the time."
  (now-ms [this] "Current time in epoch millis."))

;; =============================================================================
;; IFitSource — where fit measurements come from
;; =============================================================================

(defprotocol IFitSource
  "Produce `schema/FitMeasurement`s for the subjects of one document.

   The seam that lets `hive-cljs.fit` judge without knowing what a subject is.
   A consumer ships at least one implementation, and usually two: one that
   reads a laid-out page through a browser channel, and one that estimates from
   the document value with no browser at all. They answer the same protocol and
   are judged by the same code, so the two rungs cannot drift into two
   definitions of what fitting means."

  (fit-rung [this]
    "The `schema/FitRung` this source is ENTITLED to claim.

     Not a label the caller chooses: a source that ran a box model says
     :estimated however confident it is, and the gate's willingness to fail a
     build follows from this answer.")

  (fit-measurements [this]
    "Return [schema/FitMeasurement ...] for every subject this source sees.

     A subject the source cannot model must appear with :fit/modelled? false
     rather than be omitted. An omitted subject is indistinguishable from one
     that fits, which is how a gate goes quietly blind."))

(defprotocol IFitUniverse
  "The set of kinds a document model admits, derived INDEPENDENTLY of any fit
   source.

   Separate from `IFitSource` on purpose, and this is the whole point of the
   protocol existing at all. A coverage gate whose universe comes from the
   thing being checked asserts `X is a subset of X` and passes for every X. So
   the universe has to be answerable by the document model itself -- a content
   registry, a multimethod's dispatch table, a schema -- and a consumer that
   cannot answer it independently should not claim coverage."

  (fit-universe [this]
    "Every kind the document model admits, as a set of keywords."))

;; =============================================================================
;; Predicates
;; =============================================================================

(defn build-tool? [x] (satisfies? IBuildTool x))
(defn browser-driver? [x] (satisfies? IBrowserDriver x))
(defn cljs-eval? [x] (satisfies? ICljsEval x))
(defn page-marker? [x] (satisfies? IPageMarker x))
(defn runtime-affinity? [x] (satisfies? IRuntimeAffinity x))
(defn runtime-inventory? [x] (satisfies? IRuntimeInventory x))

(defn runtime-dialect? [x] (satisfies? IRuntimeDialect x))
(defn runtime-introspection? [x] (satisfies? IRuntimeIntrospection x))

(defn page-eval? [x] (satisfies? IPageEval x))
(defn session-bound? [x] (satisfies? ISessionBound x))

(defn page-bootstrap? [x] (satisfies? IPageBootstrap x))

(defn browser-network?
  "True when this driver can record the page's own traffic."
  [x] (satisfies? IBrowserNetwork x))

(defn http-channel? [x] (satisfies? IHttpChannel x))

(defn toolchain? [x] (satisfies? IToolchain x))
(defn file-stamps? [x] (satisfies? IFileStamps x))
(defn clock? [x] (satisfies? IClock x))

(defn fit-source? [x] (satisfies? IFitSource x))
(defn fit-universe? [x] (satisfies? IFitUniverse x))
