(ns hive-cljs.actions
  "Extract portable action graph fragments from ClojureScript source."
  (:require [clojure.string :as str]
            [hive-cljs.action-controls :as controls]
            [hive-cljs.action-source :as source]
            [hive-dsl.result :as r]))

;; Copyright (C) 2026 Pedro Gomes Branquinho (BuddhiLW) <pedrogbranquinho@gmail.com>
;;
;; SPDX-License-Identifier: MIT

(defn- argument-path [expression]
  (cond
    (and (string? expression) (str/starts-with? expression "/")) expression

    ;; Re-frame callers assemble relative paths before the project's base URL
    ;; adapter applies the configured origin.
    (and (seq? expression) (#{'str 'cljs.core/str 'clojure.core/str} (first expression))
         (string? (second expression)) (str/starts-with? (second expression) "/"))
    (mapv #(if (string? %) % :param) (rest expression))))

(defn- http-path [uri]
  (argument-path
   (if (and (seq? uri) (symbol? (first uri)) (= "api-url" (name (first uri)))
            (= 2 (count uri)))
     (second uri)
     uri)))

(defn- result-expressions [form]
  (if-not (seq? form)
    [form]
    (let [[op & args] form
          core-form? (and (symbol? op) (contains? #{nil "cljs.core" "clojure.core"} (namespace op)))]
      (case (when core-form? (name op))
        ("fn" "fn*" "do" "let" "let*" "loop" "loop*" "when" "when-let" "when-some")
        (result-expressions (last args))
        ("if" "if-not" "if-let" "if-some")
        (mapcat result-expressions (rest args))
        "cond"
        (mapcat result-expressions (take-nth 2 (rest args)))
        "case"
        (mapcat (fn [[test value :as pair]]
                  (result-expressions (if (= 1 (count pair)) test value)))
                (partition-all 2 (rest args)))
        [::unresolved]))))

(def ^:private effect-keys [:dispatch :dispatch-n :http-xhrio])
(def ^:private http-methods #{:get :post :put :patch :delete :head :options})

(defn- effects [expression]
  (cond
    (nil? expression) []
    (map? expression)
    (concat (select-keys expression effect-keys)
            (when (contains? expression :fx)
              (if (vector? (:fx expression))
                (keep (fn [entry]
                        (cond
                          (nil? entry) nil
                          (not (and (vector? entry) (= 2 (count entry)))) [::unresolved :fx]
                          (some #{(first entry)} effect-keys) entry))
                      (:fx expression))
                [[::unresolved :fx]])))
    :else [[::unresolved :handler]]))

(defn- event-id [dispatch]
  (when (vector? dispatch)
    (let [id (first dispatch)]
      (when (keyword? id) id))))

(defn- collect-effect [event [effect payload]]
  (case effect
    :dispatch
    (if-let [id (event-id payload)]
      (update event :dispatch conj id)
      (update event :unresolved conj effect))

    :dispatch-n
    (if (vector? payload)
      (reduce #(collect-effect %1 [:dispatch %2]) event (remove nil? payload))
      (update event :unresolved conj effect))

    :http-xhrio
    (let [method (:method payload)
          path (http-path (:uri payload))
          event (if (and (http-methods method) path)
                  (update event :http conj {:method method :path path})
                  (update event :unresolved conj effect))]
      (reduce (fn [result callback]
                (if-let [dispatch (get payload callback)]
                  (collect-effect result [:dispatch dispatch])
                  result))
              event [:on-success :on-failure]))

    ::unresolved
    (update event :unresolved conj payload)))

(defn- event-rows [{:keys [forms source] :as bindings}]
  (let [relative (:file source)]
    (for [[op id :as form] (filter seq? forms)
          :let [registration (source/qualified-symbol bindings op)]
          :when (#{'re-frame.core/reg-event-fx 're-frame.core/reg-event-db} registration)
          :let [initial {:src {:file relative :line (:line (meta form))}
                         :http [] :dispatch [] :unresolved []}
                event (if (= 're-frame.core/reg-event-fx registration)
                        (reduce collect-effect initial
                                (mapcat effects (result-expressions (last form))))
                        initial)]]
       [(when (keyword? id) id)
        (reduce (fn [m k] (update m k #(vec (distinct %))))
                event [:dispatch :http :unresolved])])))

(defn- event-graph [snapshots]
  (let [found (mapcat event-rows snapshots)
        named (filter first found)
        duplicate-ids (into (sorted-set)
                            (keep (fn [[id rows]] (when (next rows) id)))
                            (group-by first named))]
    (if (seq duplicate-ids)
      (r/err :cljs/duplicate-action-event {:events (vec duplicate-ids)})
      (r/ok {:events (into (sorted-map) named)
             :sources (mapv :source snapshots)
             :unresolved-registrations
             (into [] (keep (fn [[id event]] (when-not id (:src event)))) found)}))))

(defn events-in-files
  "Read selected project-relative .cljs files as data and report re-frame edges."
  [root paths]
  (r/bind (source/read-project root paths) event-graph))

(defn- qualified-selector [value]
  (when (and (string? value) (not (str/blank? value)) (not-any? #(Character/isWhitespace ^char %) value))
    (let [s (symbol value)]
      (when (and (qualified-symbol? s) (not (str/blank? (name s)))) s))))

(defn- route-key [value]
  (when (and (string? value) (not (str/blank? value)) (not-any? #(Character/isWhitespace ^char %) value))
    (let [s (if (str/starts-with? value ":") (subs value 1) value)]
      (when-not (str/blank? s) (keyword s)))))

(defn graph-in-files
  "Extract mounted UI controls and events from the same immutable source reads."
  [root paths {:keys [action_routes action_pages action_route_ids]}]
  (let [routes (qualified-selector action_routes)
        pages (qualified-selector action_pages)
        selection (when (sequential? action_route_ids) (mapv route-key action_route_ids))]
    (cond
      (not routes) (r/err :params/missing {:param :action_routes})
      (not pages) (r/err :params/missing {:param :action_pages})
      (and (some? action_route_ids) (not (and (seq selection) (every? some? selection))))
      (r/err :cljs/action-controls-invalid {:param :action_route_ids})
      :else
      (r/bind (source/read-project root paths)
              (fn [snapshots]
                (r/bind (event-graph snapshots)
                        (fn [events]
                          (r/bind (controls/extract snapshots routes pages selection)
                                  #(r/ok (merge events %))))))))))
