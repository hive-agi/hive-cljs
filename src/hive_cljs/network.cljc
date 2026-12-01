(ns hive-cljs.network
  "The BROWSER's own network traffic, as a witness — the pure half.

   The `[:http …]` step is the HARNESS acting out of band: the JDK client sends
   that request, so nothing about it is evidence that the page did anything.
   This namespace is the other side: a request the PAGE ITSELF issued, recorded
   from the browser's own request/response events, and joined to a declaration
   the scenario made before the action ran.

   Four decisions live here, and all four are pure — the adapter only records
   and re-reads:

   1. IDENTITY is method + origin + path, normalised the same way on both
      sides. A query string, a header and a body are never recorded at all, so
      a token cannot be read back out of a witness.
   2. the CAPTURE WINDOW is bounded twice: by `:window-ms` from the moment the
      witness was armed, and by `:limit` observations. A request the page made
      BEFORE the arm is not a witness for the action that followed it, which
      is what keeps a stale screen from being credited to a fresh click.
   3. ABSENCE is a positive observation (`:absent`) and is reported apart from
      an UNAVAILABLE SENSOR (`:unavailable`) — a driver that cannot watch
      traffic at all. One is about the application, the other about the
      instrument.
   4. a declared expectation is NEVER derived from what was observed. The
      scenario says the method, origin, path and acceptable statuses; the
      capture says what happened; `judge` compares them.

   `evidence-of` renders a witness in hive-test's portable vocabulary, with
   `:evidence/source :browser` — the provenance a check that means `the browser
   sent this` must name, and which a `:harness` observation can never satisfy."
  (:require [clojure.string :as str]
            [hive-cljs.schema :as s]
            [malli.core :as m]))

;; Copyright (C) 2026 Pedro Gomes Branquinho (BuddhiLW) <pedrogbranquinho@gmail.com>
;;
;; SPDX-License-Identifier: MIT

;; =============================================================================
;; Defaults
;; =============================================================================

(def default-window-ms
  "How long a capture stays open when the arm declares no `:window-ms`."
  15000)

(def default-limit
  "How many in-window observations a capture keeps when the arm declares none."
  32)

(def sensor-id
  "Id of the sensor a browser witness needs: the page's own traffic recorder."
  :sensor/browser-xhr)

;; =============================================================================
;; Identity — method, origin, path
;; =============================================================================

(def ^:private url-re
  ;; scheme://authority[path][?query][#fragment] — anchored with re-matches, so
  ;; the trailing arm is REQUIRED to consume a query and fragment: without it
  ;; re-matches refuses every URL that carries one, which silently made every
  ;; such request unmatchable (and unparseable) instead of merely ignoring the
  ;; query. The query and fragment are matched so they can be DISCARDED:
  ;; neither is part of the identity, and a query is where a credential rides.
  #"(?i)^(https?)://([^/?#]+)([^?#]*)(?:[?#].*)?$")

(defn url-parts
  "`{:origin :path}` of an absolute http(s) URL, or nil when it is not one.

   The query string and fragment are dropped here, once, so no later step can
   copy them into a report. A `data:`/`blob:`/`about:` URL has no origin and
   yields nil — it can never match a declared request, and is still counted as
   traffic that was seen."
  [url]
  (when (string? url)
    (when-let [[_ scheme authority path] (re-matches url-re url)]
      (let [p (str/replace (or path "") #"/+$" "")]
        {:origin (str (str/lower-case scheme) "://" (str/lower-case authority))
         :path   (if (str/blank? p) "/" p)}))))

(defn origin-of
  "A declared origin in the spelling `url-parts` produces: lower-cased scheme
   and authority, no trailing slash. nil when it is not an http(s) origin."
  [origin]
  (some-> (url-parts (str origin "/")) :origin))

(defn http-method
  "A method as the keyword `schema/HttpMethod` spells it, from either a keyword
   or the browser's own upper-case string. nil for anything else."
  [x]
  (let [m (cond (keyword? x) (name x) (string? x) x :else nil)]
    (when (and m (contains? #{:get :post :put :patch :delete :head :options}
                            (keyword (str/lower-case m))))
      (keyword (str/lower-case m)))))

(defn normalize-event
  "One recorded browser event in the shape `judge` compares.

   The adapter hands over `{:request/method :request/url :response/status :at}`
   and may carry a validated :response/record. All other fields are dropped."
  [event]
  (let [{:keys [origin path]} (url-parts (:request/url event))
        record (:response/record event)]
    (cond-> {:event/method      (http-method (:request/method event))
             :event/origin      origin
             :event/path        path
             :event/status      (:response/status event)
             :event/at          (:at event)
             :event/correlation (:request/id event)}
      (and record (m/validate s/ResponseRecord record))
      (assoc :event/response-record record))))

;; =============================================================================
;; The declaration — what a scenario arms and later expects
;; =============================================================================

(defn normalize-arm
  "A `s/WitnessArm` (or `s/RequestExpect`) as the map `judge` reads.

   `armed-at` is the session clock reading taken WHEN the arm was recorded, and
   is an ARGUMENT rather than a field of `spec`: a scenario authors which
   request it expects, never when its own run happened. Reading it out of the
   declaration was the defect that made the capture window never open —
   `in-window?` compares against a value no author can write.

   `:witness/want` defaults to `:present`; `:witness/expect-status` is the set
   of statuses the declaration allows, or nil when it declares none. Both come
   from the AUTHORED datum only — nothing observed is folded in here."
  ([spec] (normalize-arm spec nil))
  ([spec armed-at]
   (let [status (:status spec)]
     (cond-> {:witness/check-id      (:check-id spec)
              :witness/method        (http-method (:method spec))
              :witness/origin        (origin-of (:origin spec))
              :witness/path          (:path spec)
              :witness/want          (or (:want spec) :present)
              :witness/window-ms     (or (:window-ms spec) default-window-ms)
              :witness/limit         (or (:limit spec) default-limit)
              :witness/armed-at      armed-at}
       (some? status) (assoc :witness/expect-status
                             (if (set? status) (set status) #{status}))))))

(defn- in-window?
  "Was `event` observed after the arm and inside its window?"
  [armed event]
  (let [at (:event/at event)
        t0 (:witness/armed-at armed)
        ms (:witness/window-ms armed)]
    (and (some? at) (some? t0) (>= at t0) (< at (+ t0 ms)))))

(defn matches?
  "Is `event` the request `armed` declares? Method, origin and path, exactly.

   An event whose URL has no origin (a data: URL, a document write) never
   matches: nothing about it can be joined to a declared route."
  [armed event]
  (boolean
   (and (:event/origin event)
        (some? (:witness/method armed))
        (= (:witness/method armed) (:event/method event))
        (= (:witness/origin armed) (:event/origin event))
        (= (:witness/path armed)   (:event/path event)))))

;; =============================================================================
;; Judging one declaration against one capture
;; =============================================================================

(defn- status-ok?
  "Does the observed status satisfy the declaration? A declaration that names
   no status accepts any response, including none at all — 'the page sent it'
   is a different claim from 'the server liked it', and a scenario says which
   one it means."
  [armed status]
  (let [want (:witness/expect-status armed)]
    (or (nil? want)
        (and (some? status) (contains? want status)))))

(defn- describe-request
  "The matching request as a report carries it.

   `:request/correlation` is the recorder's own GENERATED request id — for the
   Playwright adapter a monotonically increasing `AtomicLong`, so a bounded
   internal sequence number and never an authored value, nor anything read off
   the request itself. Preserving it therefore cannot leak a credential, and it
   is what joins a report line back to the adapter's own record.

   It is kept SEPARATE from `:request/at`: the correlation id answers WHICH
   request, the timestamp answers WHEN it was observed. Folding one into the
   other would answer `when` with `which`, so a caller wanting a clock reading
   would silently get a sequence number. Absent when the adapter supplied none,
   so the shape stays stable for a recorder that keeps no ids."
  [{:event/keys [method origin path status at correlation response-record]}]
  (cond-> {:request/method method :request/origin origin :request/path path
           :request/status status :request/at at}
    (some? correlation) (assoc :request/correlation correlation)
    response-record (assoc :response/record response-record)))

(defn- capture-detail
  "One line about what the recorder actually saw. Takes COUNTS keyed the same
   way `judge` builds its capture map, so no caller can pass a differently
   keyed map and get a silently zeroed total — the defect this shape exists to
   prevent."
  [{:keys [visited matching unrelated dropped]}]
  (str "captured " (or visited 0) " request(s) in the window"
       (when (pos? (or matching 0)) (str ", " matching " matching"))
       (when (pos? (or dropped 0)) (str ", " dropped " beyond :limit"))
       (when (pos? (or unrelated 0)) (str "; " unrelated " unrelated"))))

(defn judge
  "Judge ONE armed declaration against the events a session recorded.

   `armed` is a `normalize-arm` of the declaration; `events` are the adapter's
   raw records, in arrival order. Returns a witness map:

     {:witness/check-id … :witness/source :browser
      :witness/observed :ok | :fail | :absent
      :witness/request  {…}      ; the earliest matching request, when there is one
      :witness/capture  {…}      ; visited / matching / unrelated / dropped
      :witness/detail   \"…\"}    ; the same, in one line

   `:absent` and `:ok` are both POSITIVE observations: the first says the
   browser was watched and sent nothing that matched; the second says it sent
   the declared request. Neither is a statement about the instrument — that is
   `unavailable`."
  [armed events]
  (if (nil? armed)
    {:witness/check-id nil
     :witness/source   :browser
     :witness/observed :unavailable
     :witness/detail   "no witness was armed before this assertion, so the page's own traffic was never recorded"}
    (let [limit   (:witness/limit armed)
          evs     (mapv normalize-event (or events []))
          mine    (filterv #(in-window? armed %) evs)
          kept    (vec (take limit mine))
          dropped (+ (- (count mine) (count kept))
                     (or (:witness/dropped (meta events)) 0))
          matched (filterv #(matches? armed %) kept)
          others  (- (count kept) (count matched))
          hit     (first (sort-by :event/at matched))
          capture {:window-ms  (:witness/window-ms armed)
                   :visited    (count kept)
                   :matching   (count matched)
                   :unrelated  others
                   :dropped    dropped}
          base    {:witness/check-id (:witness/check-id armed)
                   :witness/source   :browser
                   :witness/capture  capture
                   :witness/expect   {:method (:witness/method armed)
                                      :origin (:witness/origin armed)
                                      :path   (:witness/path armed)
                                      :status (:witness/expect-status armed)}}]
      (cond
        ;; The scenario declared that the action sends NOTHING (a client-side
        ;; validation refusal, a disabled button). A request then FAILS the
        ;; declaration — deriving the opposite from traffic would be the whole
        ;; mistake this namespace exists to avoid.
        (and (= :absent (:witness/want armed)) (seq matched))
        (assoc base
               :witness/observed :fail
               :witness/request  (describe-request hit)
               :witness/detail   (str "expected no request, but the page sent "
                                      (name (:event/method hit)) " "
                                      (:event/origin hit) (:event/path hit)
                                      " (" (capture-detail capture) ")"))

        (pos? dropped)
        (assoc base
               :witness/observed :unavailable
               :witness/detail (str "the browser capture lost traffic (" (capture-detail capture) ")"))

        (= :absent (:witness/want armed))
        (assoc base
               :witness/observed :ok
               :witness/detail   (str "no request matching "
                                      (name (or (:witness/method armed) :any)) " "
                                      (:witness/origin armed) (:witness/path armed)
                                      " (" (capture-detail capture) ")"))

        (empty? matched)
        (assoc base
               :witness/observed :absent
               :witness/detail   (str "the page sent no "
                                      (name (or (:witness/method armed) :any)) " "
                                      (:witness/origin armed) (:witness/path armed)
                                      " — " (capture-detail capture)))

        (status-ok? armed (:event/status hit))
        (assoc base
               :witness/observed :ok
               :witness/request  (describe-request hit)
               :witness/detail   (str (name (:event/method hit)) " "
                                      (:event/origin hit) (:event/path hit)
                                      " → " (or (:event/status hit) "no response")
                                      " (" (capture-detail capture) ")"))

        :else
        (assoc base
               :witness/observed :fail
               :witness/request  (describe-request hit)
               :witness/detail   (str (name (:event/method hit)) " "
                                      (:event/origin hit) (:event/path hit)
                                      " → " (or (:event/status hit) "no response")
                                      ", declared "
                                      (pr-str (vec (sort (:witness/expect-status armed))))
                                      " (" (capture-detail capture) ")"))))))

(defn unavailable
  "A witness the instrument could not take: no recorder on the session, or a
   driver that cannot watch the page's traffic at all.

   Deliberately NOT `:absent` — nothing was watched, so nothing was learned
   about the application, and a report that let this read as absence would
   turn a missing instrument into a green assertion."
  [check-id why]
  {:witness/check-id check-id
   :witness/source   :browser
   :witness/observed :unavailable
   :witness/detail   (str why)})

(defn outcome
  "A witness as a step outcome: what the boundary records for the step.

   `:unavailable` becomes `:incomplete` — the assertion was never attempted,
   and a vocabulary or instrument the run does not have says nothing about the
   application. Everything else is a verdict."
  [w]
  (let [state (case (:witness/observed w)
                :ok          :pass
                :fail        :fail
                :absent      :fail
                :unavailable :incomplete
                :incomplete)]
    (cond-> {:state state :detail (:witness/detail w)}
      (:witness/check-id w) (assoc :witness w))))

;; =============================================================================
;; hive-test evidence — :browser apart from :harness
;; =============================================================================

(defn witness-evidence
  "Portable hive-test observation for one browser witness, or nil when the
   witness is about the instrument rather than the application.

   `run-id` is the run the observation belongs to; `check-id` defaults to the
   check the declaration named. The source is always `:browser` — this is the
   provenance a `{:check/sources #{:browser}}` check requires, and the reason
   an out-of-band probe cannot satisfy it."
  ([w run-id] (witness-evidence w run-id (:witness/check-id w)))
  ([w run-id check-id]
   (when (contains? #{:ok :fail :absent} (:witness/observed w))
     (cond-> {:evidence/run      run-id
              :evidence/check-id check-id
              :evidence/source   :browser
              :evidence/observed (:witness/observed w)
              :evidence/detail   {:request (:witness/request w)
                                  :capture (:witness/capture w)}
              :evidence/at       (or (get-in w [:witness/request :request/at])
                                     (:witness/at w))}
       (:witness/request w) (assoc :evidence/request-id
                                   (str (name (get-in w [:witness/request :request/method]))
                                        " " (get-in w [:witness/request :request/path])))))))

(defn sensor-of
  "The sensor row a witness implies: `:absent` when no recorder could watch
   (an instrumentation gap), and nothing at all when the witness was taken —
   a sensor that worked witnesses nothing."
  [w run-id]
  (when (= :unavailable (:witness/observed w))
    {:sensor/id        sensor-id
     :sensor/run       run-id
     :sensor/status    :absent
     :sensor/witnesses (cond-> [] (:witness/check-id w) (conj (:witness/check-id w)))
     :sensor/detail    {:reason (:witness/detail w)}}))

(defn harness-evidence
  "Portable hive-test observation for an `IHttpChannel` outcome — the harness's
   OWN request, tagged `:harness` so it can never stand in for a browser one.

   `outcome` is the step outcome map the boundary produced for an `:http` step
   (`{:state :pass|:fail|:error|:incomplete :detail …}`)."
  ([check-id outcome run-id] (harness-evidence check-id outcome run-id nil))
  ([check-id outcome run-id detail]
   {:evidence/run      run-id
    :evidence/check-id check-id
    :evidence/source   :harness
    :evidence/observed (case (:state outcome)
                         :pass :ok
                         :fail :fail
                         :error :error
                         :absent)
    :evidence/detail   (or detail {:harness/detail (:detail outcome)})}))

(defn accepted-source?
  "True when a check accepting `sources` (a set of `:browser`/`:harness`/…)
   would count `evidence`. The same provenance rule hive-test applies, restated
   here so a scenario author can see it without reading that code — this
   namespace does not depend on hive-test."
  [sources evidence]
  (contains? (or sources #{:browser :api :db :harness :log})
             (:evidence/source evidence)))

;; =============================================================================
;; Contracts
;; =============================================================================

(m/=> url-parts [:=> [:cat :any] [:maybe [:map [:origin :string] [:path :string]]]])
(m/=> origin-of [:=> [:cat :any] [:maybe :string]])
(m/=> http-method [:=> [:cat :any] [:maybe s/HttpMethod]])
(m/=> normalize-event [:=> [:cat :map] :map])
(m/=> normalize-arm [:function
                     [:=> [:cat :map] :map]
                     [:=> [:cat :map [:maybe :int]] :map]])
(m/=> judge [:=> [:cat [:maybe :map] [:sequential :map]] :map])
(m/=> outcome [:=> [:cat :map] :map])
