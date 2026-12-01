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

(def ^:private effect-keys [:dispatch :dispatch-n :http-xhrio])
(def ^:private http-methods #{:get :post :put :patch :delete :head :options})

(defn- core-name [op]
  (when (and (symbol? op) (contains? #{nil "cljs.core" "clojure.core"} (namespace op)))
    (name op)))

(defn- source-definitions [snapshots]
  (group-by :id
            (for [{:keys [forms] :as snapshot} snapshots
                  [op id :as definition] (filter seq? forms)
                  :when (and (#{"def" "defn" "defn-"} (core-name op)) (simple-symbol? id))]
              {:id (symbol (str (:namespace snapshot)) (name id))
               :definition definition :snapshot snapshot})))

(defn- core-call? [{:keys [locals snapshot definitions]} op name]
  (and (= name (core-name op))
       (or (namespace op)
           (and (not (contains? locals op))
                (not (contains? (:referred snapshot) op))
                (not (contains? definitions (source/qualified-symbol snapshot op)))))))

(defn- bound-pattern [{:keys [locals] :as ctx} binding init]
  (let [symbols (filter symbol? (tree-seq coll? seq binding))
        fields (when (and (map? binding) (every? simple-symbol? (keys binding))
                          (every? keyword? (vals binding)))
                 (into {} (map (fn [[local field]]
                                 [local {:init init :field field :locals locals}]))
                       binding))]
    (assoc ctx :locals (merge locals (zipmap symbols (repeat nil)) fields))))

(defn- literal-truth [form]
  (cond
    (or (nil? form) (false? form)) false
    (or (true? form) (keyword? form) (string? form) (number? form) (char? form)) true
    :else ::unresolved))

(defn- conditional-branches [op [test then else]]
  (let [[truthy falsey] (if (= "if-not" op) [else then] [then else])]
    (case (literal-truth test)
      true [truthy]
      false [falsey]
      [then else])))

(defn- literal-returns [ctx form]
  (if (or (map? form) (nil? form))
    [form]
    (let [[op & args] (when (seq? form) form)]
      (cond
        (core-call? ctx op "let")
        (literal-returns (reduce (fn [c [binding value]] (bound-pattern c binding value))
                                 ctx (partition 2 (first args)))
                         (last args))

        (or (core-call? ctx op "if") (core-call? ctx op "if-not"))
        (mapcat #(literal-returns ctx %) (conditional-branches (core-name op) args))

        :else [::unresolved]))))

(defn- guarded-method
  "Find a single literal method on the request selected by the same guard."
  [{:keys [locals snapshot definitions] :as ctx} guard method]
  (when (and (symbol? guard) (seq? method) (= (list :method guard) method))
    (let [{:keys [init field] origin :locals} (get locals guard)
          [producer & arguments] (when (seq? init) init)
          matches (when-not (contains? origin producer)
                    (get definitions (source/qualified-symbol snapshot producer)))
          {:keys [definition snapshot]} (first matches)
          [params & body] (drop-while #(or (string? %) (map? %)) (drop 2 definition))]
      (when (and field (= 1 (count matches))
                 (#{"defn" "defn-"} (core-name (first definition)))
                 (vector? params) (not-any? #{'&} params)
                 (= (count params) (count arguments)))
        (let [returns (literal-returns (bound-pattern (assoc ctx :snapshot snapshot :locals {}) params nil)
                                       (last body))]
          (when (every? #(or (nil? %) (map? %)) returns)
            (let [requests (filter identity (map field returns))
                  methods (into #{} (map :method) requests)]
              (when (and (every? map? requests) (= 1 (count methods)))
                (http-methods (first methods))))))))))

(defn- guarded-assoc [ctx [base guard step & extra]]
  (let [[assoc-op & pairs] (when (seq? step) step)]
    (if (and (map? base) (empty? extra) (core-call? ctx assoc-op "assoc")
             (seq pairs) (even? (count pairs)) (every? keyword? (take-nth 2 pairs)))
      (let [changed (reduce (fn [result [key value]]
                              (if-let [method (and (= :http-xhrio key) (map? value)
                                                   (guarded-method ctx guard (:method value)))]
                                (assoc result key (assoc value :method method))
                                (assoc result key value)))
                            base (partition 2 pairs))]
        (case (literal-truth guard)
          false [base]
          true [changed]
          [base changed]))
      [::unresolved])))

(defn- result-expressions [form ctx]
  (if-not (seq? form)
    [form]
    (let [[op & args] form
          op-name (core-name op)
          name (when (and op-name (core-call? ctx op op-name)) op-name)
          nested #(result-expressions % ctx)
          [binding] (when (vector? (first args)) (first args))]
      (case name
        ("fn" "fn*")
        (result-expressions (last args)
                            (bound-pattern ctx (if (symbol? (first args)) (second args) (first args)) nil))

        ("let" "let*")
        (result-expressions (last args)
                            (reduce (fn [c [binding value]] (bound-pattern c binding value))
                                    ctx (partition 2 (first args))))

        ("loop" "loop*")
        (let [bindings (mapv first (partition 2 (first args)))]
          (result-expressions (last args) (bound-pattern ctx bindings nil)))

        ("if" "if-not") (mapcat nested (conditional-branches name args))
        ("if-let" "if-some") (concat (result-expressions (second args) (bound-pattern ctx binding nil))
                                    (nested (nth args 2 nil)))
        ("when-let" "when-some") (result-expressions (last args) (bound-pattern ctx binding nil))
        "when" (when-not (false? (literal-truth (first args))) (nested (last args)))
        "do" (nested (last args))
        "cond" (mapcat nested (take-nth 2 (rest args)))
        "case" (mapcat (fn [[test value :as pair]] (nested (if (= 1 (count pair)) test value)))
                       (partition-all 2 (rest args)))
        "cond->" (guarded-assoc ctx args)
        [::unresolved]))))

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

(defn- unresolved-http
  "What an :http-xhrio effect still tells when its method or path could not be
   pinned: only the known part, and :reason naming the unknown one. The method
   or path is never guessed."
  [method path]
  (cond-> {:reason (cond method :path, path :method, :else :method-and-path)}
    method (assoc :method method)
    path (assoc :path path)))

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
    (let [method (http-methods (:method payload))
          path (http-path (:uri payload))
          event (if (and method path)
                  (update event :http conj {:method method :path path})
                  (-> event
                      (update :unresolved conj effect)
                      (update :unresolved-http (fnil conj []) (unresolved-http method path))))]
      (reduce (fn [result callback]
                (if-let [dispatch (get payload callback)]
                  (collect-effect result [:dispatch dispatch])
                  result))
              event [:on-success :on-failure]))

    ::unresolved
    (update event :unresolved conj payload)))

(defn- event-rows [definitions {:keys [forms source] :as bindings}]
  (let [relative (:file source)
        ctx {:snapshot bindings :definitions definitions :locals {}}]
    (for [[op id :as form] (filter seq? forms)
          :let [registration (source/qualified-symbol bindings op)]
          :when (#{'re-frame.core/reg-event-fx 're-frame.core/reg-event-db} registration)
          :let [initial {:src {:file relative :line (:line (meta form))}
                         :http [] :dispatch [] :unresolved []}
                event (if (= 're-frame.core/reg-event-fx registration)
                        (reduce collect-effect initial
                                (mapcat effects (result-expressions (last form) ctx)))
                        initial)]]
       [(when (keyword? id) id)
        (reduce (fn [m k] (update m k #(vec (distinct %))))
                event (cond-> [:dispatch :http :unresolved]
                        (contains? event :unresolved-http) (conj :unresolved-http)))])))

(defn- event-graph [snapshots]
  (let [definitions (source-definitions snapshots)
        found (mapcat #(event-rows definitions %) snapshots)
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
  "Read selected project-relative sources as data and report re-frame edges."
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
