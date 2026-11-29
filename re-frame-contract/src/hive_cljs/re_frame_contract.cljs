(ns hive-cljs.re-frame-contract
  "Opt-in bridge from portable action contracts to ordinary re-frame event-fx.

   Applications own the event handler, schema form, Malli registry and
   observation callback. This adapter validates only the event payload (the
   event vector without its dispatch id), then runs the application's
   event-fx handler unchanged. Observation evidence deliberately contains IDs
   and validation status only: neither payload nor effect values leave this
   boundary. Nothing is registered until `register!` is explicitly called."
  (:require [malli.core :as m]
            [re-frame.core :as rf]
            [malli.registry :as mr]))

;; Copyright (C) 2026 Pedro Gomes Branquinho (BuddhiLW) <pedrogbranquinho@gmail.com>
;;
;; SPDX-License-Identifier: MIT

(defn- evidence
  [{:keys [contract-id action-id event-id]} valid?]
  {:contract/id contract-id
   :action/id action-id
   :event/id event-id
   :valid? valid?})

(defn- validate-event!
  [{:keys [contract-id action-id event-id observe! compiled-schema]} event]
  (let [payload (subvec (vec event) 1)]
    (if (m/validate compiled-schema payload)
      payload
      (do
        ;; Report only the bounded, caller-authorized observation envelope.
        (when observe! (observe! (evidence {:contract-id contract-id
                                             :action-id action-id
                                             :event-id event-id}
                                            false)))
        (throw (ex-info "re-frame event payload does not satisfy its contract"
                        {:contract/id contract-id
                         :action/id action-id
                         :event/id event-id
                         :valid? false}))))))

(defn contract-interceptor
  "Build a re-frame interceptor for one opt-in registration.

   `:schema` is a Malli schema form over the event's payload argument vector;
   `:registry` is the Malli registry supplied by the application. On a valid
   event, the normal event-fx handler is called and its effects are retained;
   after it returns, `:observe!` receives only contract/action/event IDs and
   `:valid? true`. Invalid input reports the same envelope with `:valid? false`
   and throws before the handler runs, so no handler effects are produced.
   The callback is the caller's observation port and is never stored globally."
  [{:keys [contract-id action-id event-id compiled-schema observe!]}]
  (let [registration {:contract-id contract-id
                      :action-id action-id
                      :event-id event-id
                      :compiled-schema compiled-schema
                      :observe! observe!}]
    (rf/->interceptor
     {:id (keyword "hive-cljs.contract" (str (name event-id)))
      :before (fn [context]
                (let [event (get-in context [:coeffects :event])]
                  (validate-event! registration event)
                  context))
      :after (fn [context]
               (when observe!
                 (observe! (evidence registration true)))
               context)})))

(defn register!
  "Explicitly register one normal re-frame event-fx handler behind a Malli
   payload interceptor. `:schema` applies to `(subvec event 1)`. `:registry`
   may be a Malli Registry or schema map. Malli defaults and the caller
   registry are composed once at registration. Optional `:observe!` receives
   only contract/action/event IDs and validity; neither payload nor effect data
   is emitted. Returns the per-event interceptor; never opts in implicitly."
  [{:keys [event-id contract-id action-id schema registry handler observe!]
    :as registration}]
  (when-not (and event-id contract-id action-id schema (ifn? handler))
    (throw (ex-info "register! requires event-id, contract-id, action-id, schema, and handler"
                    {:provided (select-keys registration
                                            [:event-id :contract-id :action-id])})))
  (when (and (some? observe!) (not (ifn? observe!)))
    (throw (ex-info ":observe! must be callable when supplied"
                    {:event/id event-id})))
  (let [registry (mr/composite-registry (m/default-schemas) registry)
        compiled-schema (m/schema schema {:registry registry})
        interceptor (contract-interceptor
                     {:contract-id contract-id
                      :action-id action-id
                      :event-id event-id
                      :compiled-schema compiled-schema
                      :observe! observe!})]
    (rf/reg-event-fx event-id [interceptor] handler)
    interceptor))
