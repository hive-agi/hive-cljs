(ns hive-cljs.shadow.nrepl
  "ICljsEval adapter — evaluate ClojureScript in a running shadow-cljs build via
   its nREPL, using shadow's `repl` / `cljs-eval` entry points."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [hive-cljs.ports :as ports]
            [hive-dsl.result :as r]
            [nrepl.core :as nrepl]
            [hive-cljs.dialect.re-frame :as re-frame]
            [hive-cljs.dialect.source :as src]
            [nrepl.transport :as transport])
  (:import [java.io PushbackReader StringReader]
           [nrepl.transport Transport]))

;; Copyright (C) 2026 Pedro Gomes Branquinho (BuddhiLW) <pedrogbranquinho@gmail.com>
;;
;; SPDX-License-Identifier: MIT

(def ^:private default-timeout-ms 30000)

(defn- read-edn
  "Read one EDN form from a printed nREPL value, or keep the string."
  [s]
  (try
    (with-open [rdr (PushbackReader. (StringReader. s))]
      (edn/read {:eof ::eof} rdr))
    (catch Exception _ s)))

(defn cljs-eval-form
  "Source text wrapping a user form so it is evaluated in build-id's cljs
   runtime from a CLJ nREPL session. A non-nil runtime-id pins the eval to that
   runtime. `form` may be a form or source text; either way the cljs side
   receives it as a STRING, which is what shadow's cljs-eval takes."
  ([build-id form] (cljs-eval-form build-id form nil))
  ([build-id form runtime-id]
   (src/pr-source
    (list 'shadow.cljs.devtools.api/cljs-eval
          (keyword (name build-id))
          (src/form->string form)
          (if runtime-id {:runtime-id runtime-id} {})))))

(defn repl-runtimes-form
  "Source text listing the runtimes connected to build-id."
  [build-id]
  (src/pr-source
   (list 'mapv
         (list 'fn ['r] (list 'select-keys 'r [:client-id :user-agent :host]))
         (list 'shadow.cljs.devtools.api/repl-runtimes (keyword (name build-id))))))

(def token-read-form
  "Form reading the page stamp `IPageMarker/mark-session!` writes."
  '(.-__hiveCljsToken js/window))

(defn- collect
  "Fold nREPL response messages into {:value :printed :errors :status}."
  [msgs]
  (reduce (fn [acc m]
            (cond-> acc
              (:value m)   (update :values conj (:value m))
              (:out m)     (update :printed str (:out m))
              (:err m)     (update :printed str (:err m))
              (:ex m)      (assoc :ex (:ex m))
              (:status m)  (update :status into (map keyword) (:status m))))
          {:values [] :printed "" :status #{}}
          msgs))

(defn- eval-in-session
  [client form-str timeout-ms]
  (let [msgs (nrepl/message client {:op "eval" :code form-str :timeout timeout-ms})]
    (collect (doall msgs))))

(defn- eval-clj
  "Evaluate a CLJ form on the shadow server session.
   Returns a Result of {:value <edn> :printed str}.

   `deadline` (epoch ms, nil = none) is checked AFTER the reply is fully
   collected. It cannot shorten the read: nREPL bounds a read by the GAP between
   frames, not by absolute elapsed time, so a peer that keeps emitting frames
   inside the gap keeps the read alive however long the total runs. What the
   deadline CAN do is refuse to act on a reply that only landed too late, which is
   what keeps a late positive from pinning a runtime the window already reported
   unmeasured."
  ([conn form-str timeout-ms] (eval-clj conn form-str timeout-ms nil))
  ([conn form-str timeout-ms deadline]
   (if-let [{:keys [client]} conn]
     (try
       (let [{:keys [values printed ex status]} (eval-in-session client form-str timeout-ms)
             expired? (and deadline (>= (System/currentTimeMillis) deadline))]
         (cond
           ;; A reply that only ever landed AFTER the deadline is not a reply this
           ;; call may act on: the commitment it carries was made too late, and an
           ;; adapter that took it would report a window it had already missed.
           expired?                      (r/err :cljs-eval/bind-deadline
                                               {:printed printed :expired? true})
           ex                            (r/err :cljs-eval/threw {:ex ex :printed printed})
           (contains? status :eval-error) (r/err :cljs-eval/eval-error {:printed printed})
           (empty? values)               (r/err :cljs-eval/no-value {:printed printed})
           :else                         (r/ok {:value (read-edn (last values))
                                               :printed printed})))
       (catch Exception e
         (some-> (:broken conn) (reset! true))
         (r/err :cljs-eval/transport-failed {:cause (.getMessage e)})))
     (r/err :cljs-eval/not-connected {}))))

(defn- run-cljs
  "Evaluate `form` (a form or source text) in build-id's runtime, optionally
   pinned to runtime-id. Returns a Result of {:value <edn> :printed str}."
  ([conn build-id form runtime-id timeout-ms]
   (run-cljs conn build-id form runtime-id timeout-ms nil))
  ([conn build-id form runtime-id timeout-ms deadline]
   (let [res (eval-clj conn (cljs-eval-form build-id form runtime-id) timeout-ms deadline)]
     (if (r/err? res)
       res
       (let [{:keys [value printed]} (:ok res)
             results (when (map? value) (:results value))
             v       (if (seq results) (read-edn (last results)) value)]
         (if (and (map? value) (seq (:err value)))
           (r/err :cljs-eval/runtime-error {:build build-id :detail (:err value)})
           (r/ok {:value v :printed printed})))))))

(defn- remaining-or
  "`remaining-ms` when it is still in hand, else `ceiling-ms`.

   A spent budget is a deadline reached, not a licence to run unbounded: the
   caller wanted nothing more to happen, so the next round trip gets a nominal 1
   ms rather than the channel's whole ceiling."
  [remaining-ms ceiling-ms]
  (if (nil? remaining-ms)
    ceiling-ms
    (max 1 (min remaining-ms ceiling-ms))))

(defn- within
  "`conn` whose every response read draws on ONE shared `deadline` (epoch ms).

   nREPL bounds a read by the GAP between frames, not by absolute elapsed time,
   and it does so at the CLIENT, not on the message. So neither a message
   `:timeout` nor a client built with a shorter gap can hold a window: a peer
   that keeps emitting frames keeps the read alive. `Transport/recv` has a
   `[this timeout]` arity, which IS the seam: wrapping the transport lets every
   recv spend what is LEFT of one shared budget, so a trickle of frames cannot
   outlive the window however small each gap is.

   A spent budget reads NOTHING and returns nil, which ends the response seq.
   That is not the same question as a timeout: a timeout bounds how long a read
   WAITS, and `QueueTransport` answers a `poll` immediately when a frame is
   already queued, so a nominal 1 ms still returns the data and the reply loop
   goes on reading. Returning nil is what actually ends it.

   The client's own gap timeout is set high because it is never used: the
   wrapper replaces it with the remaining budget on every call. No future and no
   global mutation are involved; the wrapper lives as long as this conn value.

   A nil deadline means no window was asked for, and then this is a NO-OP, so
   the shipped path keeps the session and client `connect!` opened.

   When the session CLONE fails, the cause is classified from what was OBSERVED
   to throw, not from a post-hoc clock comparison. A transport that threw on
   `send`/`recv` failed for its own reason and stays a genuine transport error
   even when handling crossed the deadline; only a clone that threw with NO
   transport fault beneath it (the read simply answered nil and `client-session`
   never saw `:new-session`) is an expired window. The clock is consulted only
   as the tiebreaker for that no-fault case."
  [conn deadline]
  (cond
    (nil? deadline) conn

    ;; Already spent: hand back a client that sends nothing and reads nothing.
    ;; Building one through `client-session` would CLONE the session, and a
    ;; clone is a round trip no reply will ever answer, so it would throw out
    ;; of every caller rather than report an expired window.
    (<= deadline (System/currentTimeMillis))
    (assoc conn :client (fn ([] nil) ([_msg] nil)))

    :else
    (if-let [tr (:transport conn)]
      (let [transport-fault (atom nil)
            read (fn []
                   (let [ms (- deadline (System/currentTimeMillis))]
                     (when (pos? ms)
                       (try
                         (transport/recv tr ms)
                         (catch Exception e
                           (reset! transport-fault e)
                           (throw e))))))
            wrapped (reify Transport
                      (recv [_] (read))
                      (recv [_ _] (read))
                      (send [_ msg]
                        (try
                          (transport/send tr msg)
                          (catch Exception e
                            (reset! transport-fault e)
                            (throw e)))))
            ;; A client that does nothing, for a window that closed while the
            ;; session was being opened.
            spent-client (fn ([] nil) ([_msg] nil))]
        (assoc conn :client
               (try
                 (nrepl/client-session (nrepl/client wrapped 35000))
                 ;; The budget can expire BETWEEN the check above and the clone
                 ;; this opens, which is a round trip. Its read then answers nil
                 ;; and `client-session` throws, because no :new-session arrived.
                 ;; A window that ran out while it was being opened is an expired
                 ;; window: report it, never let it escape as a run-killing throw.
                 ;; The caller's own deadline check names it :bind-deadline.
                 ;;
                 ;; A clone that failed while the transport under it THREW is a
                 ;; GENUINE transport error -- a broken socket, a refused
                 ;; connection -- and must propagate so the caller can diagnose
                 ;; it instead of silently writing it off as spent. The observed
                 ;; fault decides that, not the clock: a send that failed is a
                 ;; send that failed even if handling it crossed the deadline.
                 (catch Exception e
                   (if (some? @transport-fault)
                     ;; The transport under the clone THREW: a broken socket, a
                     ;; refused connection. Genuine, whatever the clock says.
                     (throw @transport-fault)
                     ;; Nothing threw. The clone simply never received
                     ;; :new-session -- either the budget denied its read, or a
                     ;; silent peer answered nothing. Both leave nothing to act
                     ;; on, so hand back the dead client instead of letting an
                     ;; nREPL IllegalStateException escape a Result-returning
                     ;; port. No clock is consulted: the clone failing with no
                     ;; observed fault is not evidence about WHO failed.
                     spent-client)))))
      conn)))

(defn- find-runtime
  "Client-id of the connected runtime whose page carries `token`.
   Returns a Result of that id. Probes each runtime at most once.

   `remaining-ms` is a deadline over the WHOLE discovery, not per round trip: the
   listing and every probe draw down the same budget, and the response reads
   inside them draw on it too (`within`), so neither a silent peer nor one that
   trickles frames can carry the bind past the readiness window. Nil keeps the
   shipped behaviour exactly, each round trip taking the channel's own
   `timeout-ms`.

   The deadline is also checked on the REPLY: that catches a read that completed
   exactly as the window closed, so a late positive can never pin.

   `within` is evaluated in ARGUMENT position of `eval-clj`, which is OUTSIDE
   that call's own try. A session clone that fails there would therefore escape
   every caller, and `bind-runtime!` -- which promises a Result -- would throw
   instead. This try is the narrow seam that keeps that promise: a genuine
   transport failure becomes the same `:cljs-eval/transport-failed` Result the
   eval path already returns, with the ORIGINAL cause preserved, so the public
   port never throws and never leaves a pin behind."
  ([conn build-id token timeout-ms]
   (find-runtime conn build-id token timeout-ms nil))
  ([conn build-id token timeout-ms remaining-ms]
   (let [deadline (when remaining-ms (+ (System/currentTimeMillis) remaining-ms))
         left     (fn [] (when deadline (- deadline (System/currentTimeMillis))))
         spent?   (fn [] (when deadline (<= (left) 0)))]
     (try
       (let [;; A budget already spent starts NO round trip: `within` would open a
             ;; session, and opening one is a round trip its own deadline forbids.
             res (if (spent?)
                   (r/err :cljs-eval/bind-deadline
                          {:build build-id :expired? true
                           :remaining-ms remaining-ms})
                   (eval-clj (within conn deadline)
                             (repl-runtimes-form build-id)
                             (remaining-or remaining-ms timeout-ms)
                             deadline))]
         (if (r/err? res)
           res
           (let [runtimes (get-in res [:ok :value])
                 carries? (fn [{:keys [client-id]}]
                            (when-not (spent?)
                              (let [probe (run-cljs (within conn deadline) build-id
                                                    token-read-form client-id
                                                    (remaining-or (left) timeout-ms)
                                                    deadline)]
                                (and (r/ok? probe) (= token (get-in probe [:ok :value]))))))]
             (if-not (seq runtimes)
               (r/err :cljs-eval/no-runtime
                      {:build build-id
                       :hint "no browser is connected to this build \u2014 load the app first"})
               (if-let [hit (when-not (spent?) (first (filter carries? runtimes)))]
                 (r/ok (:client-id hit))
                 (r/err (if (spent?) :cljs-eval/bind-deadline :cljs-eval/runtime-not-identified)
                        {:build build-id
                         :connected (mapv #(select-keys % [:client-id :user-agent]) runtimes)
                         :hint (if (spent?)
                                 (str "the " remaining-ms " ms readiness deadline expired before any "
                                      "connected runtime carried the session stamp")
                                 "no connected runtime carries the session stamp")}))))))
       ;; A clone failed with a genuine transport fault beneath it (`within`
       ;; re-throws exactly the observed one). Report it as the typed Result the
       ;; contract promises, rather than letting it escape the public port; its
       ;; message is therefore the ORIGINAL cause, not a rebranded deadline.
       (catch Exception e
         (some-> (:broken conn) (reset! true))
         (r/err :cljs-eval/transport-failed
                {:build build-id :cause (.getMessage e)}))))))

(defn- open-conn
  "Result of a connection to `address` {:host :nrepl-port}:
   {:transport :client :address :broken}. `:broken` is an atom that turns true
   when a round trip on the connection throws. `handshake-ms` bounds the wait
   for the session, not the evals that follow."
  [{:keys [host nrepl-port] :as address} opts handshake-ms]
  (try
    (let [transport (nrepl/connect :host (or host "localhost") :port nrepl-port)]
      (try
        (let [session (nrepl/new-session (nrepl/client transport handshake-ms))]
          (r/ok {:transport transport
                 :client    (nrepl/client-session
                             (nrepl/client transport (:timeout-ms opts default-timeout-ms))
                             :session session)
                 :address   address
                 :broken    (atom false)}))
        (catch Exception e
          (.close ^java.io.Closeable transport)
          (throw e))))
    (catch Exception e
      (r/err :cljs-eval/connect-failed {:port nrepl-port :cause (.getMessage e)}))))

(defn- close-transport!
  [{:keys [transport]}]
  (when transport
    (try (.close ^java.io.Closeable transport) (catch Exception _best-effort-close nil))))

(defn- live-conn!
  "Result of the connection in `conn-atom`, opened anew when a round trip on it
   threw. An nREPL client cannot be used after that: it keeps the response seq
   whose read failed, and each later read answers the same failure. The runtime
   pin is kept. A closed channel (nil) stays closed. `remaining-ms`, when given,
   bounds the new session's handshake."
  ([conn-atom opts] (live-conn! conn-atom opts nil))
  ([conn-atom opts remaining-ms]
   (locking conn-atom
     (let [{:keys [address broken] :as conn} @conn-atom]
       (if-not (and address broken @broken)
         (r/ok conn)
         (do (close-transport! conn)
             (r/bind (open-conn address opts
                                (remaining-or remaining-ms
                                              (:timeout-ms opts default-timeout-ms)))
                     (fn [fresh] (r/ok (swap! conn-atom merge fresh))))))))))

(defrecord ShadowNrepl [conn-atom opts]
  ports/ICljsEval
  ;; `form` may be a form or source text: it is printed here, at the edge,
  ;; and nowhere upstream.
  (eval-cljs [_ build-id form]
    (r/bind (live-conn! conn-atom opts)
            (fn [{:keys [runtime-id] :as conn}]
              (run-cljs conn build-id form runtime-id
                        (:timeout-ms opts default-timeout-ms)))))

  (runtime-available? [this build-id]
    (let [res (ports/eval-cljs this build-id 1)]
      (and (r/ok? res) (= 1 (get-in res [:ok :value])))))

  ports/IRuntimeAffinity
  (bind-runtime! [this build-id token]
    (ports/bind-runtime! this build-id token nil))

  ;; A budget-bounded bind: the SAME page-identity check, with discovery held to
  ;; a deadline. `find-runtime` is synchronous, so the pin is only ever written
  ;; by an attempt that RETURNED. An expired budget yields an err and no
  ;; :runtime-id, so a deadline can never leave a half-made pin behind.
  (bind-runtime! [_ build-id token remaining-ms]
    (let [started (System/currentTimeMillis)
          left    (fn [] (some-> remaining-ms
                                 (- (- (System/currentTimeMillis) started))))
          res (r/bind (live-conn! conn-atom opts remaining-ms)
                      (fn [conn]
                        (find-runtime conn build-id token
                                      (:timeout-ms opts default-timeout-ms)
                                      (left))))]
      (when (r/ok? res)
        (swap! conn-atom assoc :runtime-id (:ok res)))
      res))

  (unbind-runtime! [_]
    (swap! conn-atom dissoc :runtime-id)
    (r/ok nil))

  ports/IRuntimeInventory
  (connected-runtimes [_ build-id]
    (r/bind (r/bind (live-conn! conn-atom opts)
                    #(eval-clj % (repl-runtimes-form build-id)
                               (:timeout-ms opts default-timeout-ms)))
            (fn [{:keys [value]}] (r/ok (vec value)))))

  (pinned-runtime [_] (:runtime-id @conn-atom))

  ;; The dialect this channel's runtime speaks. A ClojureScript runtime reached
  ;; over shadow's nREPL is a re-frame application, so the vocabulary and the
  ;; introspection both resolve there.
  ports/IRuntimeDialect
  (assertion-source [_ op] (re-frame/assertion-source op))
  (probe-source [_ op] (re-frame/probe-source op))

  ports/IRuntimeIntrospection
  (invariant-source [_ schema frame]
    (re-frame/app-db-invariant-form schema (re-frame/db-root-form frame)))
  (registry-source [_ kinds] (re-frame/registry-map-form kinds))
  (neutralize-source [_ kind id] (re-frame/neutralize-form kind id)))

(defn connect!
  "Open an nREPL connection for cljs evaluation.
   conn: {:host str :nrepl-port int}. Returns a Result of a ShadowNrepl."
  ([conn] (connect! conn {}))
  ([{:keys [nrepl-port] :as address} opts]
   (if-not nrepl-port
     (r/err :cljs-eval/no-nrepl-port
            {:hint "set :nrepl-port under :hive.cljs/shadow in hive-cljs.edn"})
     (r/bind (open-conn address opts (:timeout-ms opts default-timeout-ms))
             (fn [conn] (r/ok (->ShadowNrepl (atom conn) opts)))))))

(defn disconnect!
  [^ShadowNrepl c]
  (let [conn-atom (:conn-atom c)]
    (locking conn-atom
      (close-transport! @conn-atom)
      (reset! conn-atom nil)))
  (r/ok nil))

(defn blank-port?
  [conn]
  (or (nil? (:nrepl-port conn))
      (and (string? (:nrepl-port conn)) (str/blank? (:nrepl-port conn)))))
