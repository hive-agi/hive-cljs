(ns hive-cljs.action-controls
  "Project mounted Bidi pages and rendered re-frame controls as source evidence."
  (:require [clojure.string :as str]
            [hive-cljs.action-source :as source]
            [hive-dsl.result :as r]))

;; Copyright (C) 2026 Pedro Gomes Branquinho (BuddhiLW) <pedrogbranquinho@gmail.com>
;;
;; SPDX-License-Identifier: MIT

(defn- core-op [op]
  (when (and (symbol? op)
             (contains? #{nil "cljs.core" "clojure.core"} (namespace op)))
    (name op)))

(defn- location [{:keys [snapshot definition]} form]
  {:file (get-in snapshot [:source :file])
   :line (or (:line (meta form)) (:line (meta definition)))
   :qn (source/qualified-symbol snapshot (second definition))})

(defn- definitions [snapshots]
  (reduce (fn [defs [qn entry]]
            (when (contains? defs qn)
              (throw (ex-info "Action source contains a duplicate definition" {:definition qn})))
            (assoc defs qn entry))
          {}
          (for [{:keys [forms] :as snapshot} snapshots
                [op id :as form] (filter seq? forms)
                :when (and (#{"def" "defn" "defn-"} (core-op op)) (symbol? id))]
            [(source/qualified-symbol snapshot id)
             {:snapshot snapshot :definition form}])))

(defn- declaration [defs qn predicate]
  (let [{:keys [definition] :as entry} (get defs qn)
        value (last definition)]
    (when-not (and (= "def" (core-op (first definition))) (predicate value))
      (throw (ex-info "Expected a literal action declaration" {:definition qn})))
    [entry value]))

(defn- mounted-ids [routes]
  (cond
    (keyword? routes) [routes]
    (map? routes) (mapcat mounted-ids (vals routes))
    (and (vector? routes) (= 2 (count routes))
         (or (string? (first routes)) (keyword? (first routes))
             (and (vector? (first routes))
                  (every? #(or (keyword? %) (string? %)) (first routes)))))
    (mounted-ids (second routes))
    (and (vector? routes) (every? vector? routes)) (mapcat mounted-ids routes)
    :else (throw (ex-info "Unsupported Bidi route expression" {}))))

(defn- requested-routes [mounted selection]
  (let [available (set mounted)
        requested (or selection available)
        missing (remove available requested)]
    (when (or (empty? requested) (seq missing))
      (throw (ex-info "Selected routes must occur in the Bidi declaration"
                      {:missing-routes (vec (sort missing))})))
    (sort (set requested))))

(defn- qualified [ctx sym]
  (when (and (symbol? sym) (not (contains? (:locals ctx) sym)))
    (source/qualified-symbol (:snapshot ctx) sym)))

(defn- literal-scalar? [value]
  (or (nil? value) (boolean? value) (number? value)
      (string? value) (char? value) (keyword? value)))

(defn- branch-bodies [op [test then else]]
  (let [[truthy falsey] (if (= "if-not" op) [else then] [then else])]
    (cond
      (or (false? test) (nil? test)) [falsey]
      (literal-scalar? test) [truthy]
      :else [then else])))

(defn- cond-bodies [clauses]
  (when-let [[test body & more] (seq clauses)]
    (cond
      (or (false? test) (nil? test)) (cond-bodies more)
      (literal-scalar? test) [body]
      :else (cons body (cond-bodies more)))))

(defn- case-bodies [selector clauses]
  (let [pairs (partition-all 2 clauses)]
    (if (or (nil? selector) (boolean? selector) (keyword? selector))
      (loop [[[test value :as pair] & more] pairs]
        (cond
          (nil? pair) []
          (= 1 (count pair)) [test]
          (some #(= selector %) (if (seq? test) test [test])) [value]
          :else (recur more)))
      (map (fn [[test value :as pair]] (if (= 1 (count pair)) test value)) pairs))))

(defn- bind-value [ctx binding value origin]
  (if (symbol? binding)
    (assoc-in ctx [:locals binding] (when origin {:form value :context origin}))
    (reduce (fn [c sym] (assoc-in c [:locals sym] nil))
            ctx (filter symbol? (tree-seq coll? seq binding)))))

(defn- bind-locals [ctx bindings]
  (reduce (fn [c [binding value]] (bind-value c binding value c))
          ctx (partition 2 bindings)))

(defn- binding-branches [ctx op [[binding value] & body]]
  (let [many? (#{"when-let" "when-some"} op)
        pass? (if (#{"if-some" "when-some"} op) (some? value) (boolean value))
        then [(bind-value ctx binding value ctx) (if many? body (take 1 body))]
        else [ctx (when-not many? (next body))]]
    (if (literal-scalar? value) [(if pass? then else)] [then else])))

(defn- gap [ctx form reason detail]
  {:gap (merge {:root (:root ctx) :src (location ctx form) :reason reason} detail)})

(defn- dispatch-results [ctx form]
  (when (seq? form)
    (let [[operator & args] form
          qn (qualified ctx operator)
          op (core-op operator)]
      (if (#{'re-frame.core/dispatch 're-frame.core/dispatch-sync} qn)
        (let [arg (first args)]
          (if (and (vector? arg) (keyword? (first arg)))
            [{:event (first arg) :src (location ctx form)}]
            [(gap ctx form :dynamic-dispatch {})]))
        (case op
          "do" (mapcat #(dispatch-results ctx %) args)
          ("let" "let*")
          (let [[scope observed]
                (reduce (fn [[scope rows] [binding value]]
                          [(bind-value scope binding value scope)
                           (into rows (dispatch-results scope value))])
                        [ctx []] (partition 2 (first args)))]
            (into observed (mapcat #(dispatch-results scope %) (rest args))))
          ("if" "if-not") (mapcat #(dispatch-results ctx %) (branch-bodies op args))
          "when" (when-not (or (false? (first args)) (nil? (first args)))
                   (mapcat #(dispatch-results ctx %) (rest args)))
          ("if-let" "if-some" "when-let" "when-some")
          (concat (dispatch-results ctx (second (first args)))
                  (mapcat (fn [[scope body]] (mapcat #(dispatch-results scope %) body))
                          (binding-branches ctx op args)))
          "case" (mapcat #(dispatch-results ctx %) (case-bodies (first args) (rest args)))
          "cond" (mapcat #(dispatch-results ctx %) (cond-bodies args))
          ("quote" "fn" "fn*") []
          [(gap ctx form :opaque-handler-call {})])))))

(defn- handler-results [ctx handler]
  (loop [scope ctx
         form handler]
    (if-let [{value :form origin :context} (when (symbol? form)
                                           (get (:locals scope) form))]
      (recur origin value)
      (when (some? form)
        (let [[op params & body] (when (seq? form) form)]
          (if (and (#{"fn" "fn*"} (core-op op)) (vector? params))
            (let [local (reduce (fn [c param] (bind-value c param nil nil)) scope params)]
              (mapcat #(dispatch-results local %) body))
            [(gap scope form :opaque-handler {})]))))))

(defn- control-rows [ctx path attrs children]
  (when-not (true? (:disabled attrs))
    (mapcat
     (fn [[attr handler]]
       (when (and (keyword? attr) (str/starts-with? (name attr) "on-") (some? handler))
         (let [rows (handler-results ctx handler)
               events (filter :event rows)]
           (cond-> (into [] (filter :gap) rows)
             (seq events)
             (conj {:control
                    (cond-> {:id [(:root ctx) (:component ctx) path attr]
                             :root (:root ctx)
                             :dispatch (into [] (distinct) (map :event events))
                             :src (:src (first events))}
                      (some string? children)
                      (assoc :label (first (filter string? children))))})))))
     (sort-by (comp str key) attrs))))

(declare render)

(defn- component [ctx path qn args origin]
  (if-let [{:keys [definition] :as entry} (get (:defs ctx) qn)]
    (let [[params & body] (drop-while #(or (string? %) (map? %)) (drop 2 definition))]
      (cond
        (get (:active ctx) qn) [(gap ctx nil :recursive-component {:component qn})]
        (or (not (vector? params)) (some #{'&} params) (not= (count params) (count args)))
        [(gap ctx nil :unsupported-component {:component qn})]
        :else
        (let [local (merge ctx entry {:locals {} :component qn
                                      :active (conj (:active ctx) qn)})
              bound (reduce (fn [c [param arg]] (bind-value c param arg origin))
                            local (map vector params args))]
          (render bound path (last body)))))
    [(gap ctx nil :missing-component {:component qn})]))

(defn- rendered-forms [ctx path forms]
  (mapcat (fn [[index form]] (render ctx (conj path index) form))
          (map-indexed vector forms)))

(defn- render [ctx path form]
  (cond
    (vector? form)
    (let [[tag & args] form]
      (cond
        (keyword? tag)
        (let [attrs (when (map? (first args)) (first args))
              children (if attrs (rest args) args)]
          (concat (control-rows ctx path attrs children) (rendered-forms ctx path children)))
        (qualified ctx tag) (component ctx path (qualified ctx tag) args ctx)
        :else [(gap ctx form :dynamic-component {})]))

    (symbol? form)
    (if-let [{value :form origin :context} (get (:locals ctx) form)]
      (render (assoc origin :active (:active ctx)) path value)
      [(gap ctx form :dynamic-render {})])

    (seq? form)
    (let [[operator & args] form
          op (core-op operator)]
      (case op
        ("if" "if-not") (rendered-forms ctx path (branch-bodies op args))
        ("if-let" "if-some" "when-let" "when-some")
        (mapcat (fn [[index [scope body]]] (render scope (conj path index) (last body)))
                (map-indexed vector (binding-branches ctx op args)))
        "when" (when-not (or (false? (first args)) (nil? (first args)))
                 (render ctx path (last args)))
        ("let" "let*") (render (bind-locals ctx (first args)) path (last args))
        "for" (render (bind-locals ctx (first args)) path (last args))
        "do" (render ctx path (last args))
        "cond" (rendered-forms ctx path (cond-bodies args))
        "case" (rendered-forms ctx path (case-bodies (first args) (rest args)))
        [(gap ctx form :dynamic-render {})]))

    :else []))

(defn extract
  "Join literal Bidi targets to a literal page map, then walk supported
   rendered component branches. Opaque paths stay visible as diagnostics."
  [snapshots route-symbol page-symbol selection]
  (try
    (let [defs (definitions snapshots)
          [route routes] (declaration defs route-symbol vector?)
          [page pages] (declaration defs page-symbol map?)
          selected (requested-routes (mounted-ids routes) selection)
          roots (mapv (fn [id]
                        {:id [:page id]
                         :view (source/qualified-symbol (:snapshot page) (get pages id))
                         :src (location route nil)})
                      selected)
          rows (mapcat (fn [{:keys [id view]}]
                         (let [ctx (merge page {:root id :defs defs :active #{} :locals {}})]
                           (if view
                             (component ctx [] view [] ctx)
                             [(gap ctx nil :missing-page {:page (second id)})])))
                       roots)]
      (r/ok {:roots roots
             :controls (into [] (comp (keep :control) (distinct)) rows)
             :unresolved-controls (into [] (comp (keep :gap) (distinct)) rows)}))
    (catch clojure.lang.ExceptionInfo e
      (r/err :cljs/action-controls-invalid
             (assoc (ex-data e) :cause (.getMessage e))))))
