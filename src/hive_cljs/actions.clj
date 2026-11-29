(ns hive-cljs.actions
  "Project re-frame event declarations into the portable action graph."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [hive-dsl.result :as r])
  (:import (clojure.lang LineNumberingPushbackReader LispReader$Resolver)
           (java.io StringReader)
           (java.nio ByteBuffer)
           (java.nio.charset StandardCharsets)
           (java.nio.file Files LinkOption Path)
           (java.security MessageDigest)))

;; Copyright (C) 2026 Pedro Gomes Branquinho (BuddhiLW) <pedrogbranquinho@gmail.com>
;;
;; SPDX-License-Identifier: MIT

(defn- imports [declaration]
  (let [specs (for [clause (drop 2 declaration)
                    :when (and (seq? clause) (= :require (first clause)))
                    spec (rest clause)
                    :when (vector? spec)]
                spec)]
    {:aliases (into {} (keep (fn [[ns & opts]]
                              (when-let [alias (second (drop-while #(not= :as %) opts))]
                                [alias ns]))) specs)
     :referred (into {} (mapcat (fn [[ns & opts]]
                                (let [syms (second (drop-while #(not= :refer %) opts))]
                                  (for [sym (when (sequential? syms) syms)]
                                    [sym (symbol (str ns) (name sym))])))) specs)}))

(defn- read-source [text]
  (with-open [reader (LineNumberingPushbackReader. (StringReader. text))]
    (binding [*read-eval* false
              *data-readers* {'js identity}
              *default-data-reader-fn* tagged-literal]
      (let [end (Object.)
            opts {:eof end}
            declaration (read opts reader)]
        (when-not (and (seq? declaration) (= 'ns (first declaration))
                       (symbol? (second declaration)))
          (throw (ex-info "Expected a ClojureScript namespace declaration" {})))
        (let [ns-name (second declaration)
              {:keys [aliases] :as bindings} (imports declaration)
              resolver (reify LispReader$Resolver
                         (currentNS [_] ns-name)
                         (resolveAlias [_ sym] (get aliases sym))
                         (resolveClass [_ _] nil)
                         (resolveVar [_ sym] sym))]
          (binding [*reader-resolver* resolver]
            (assoc bindings :forms
                   (into [] (take-while #(not (identical? end %)))
                         (repeatedly #(read opts reader))))))))))

(defn- qualified-symbol [{:keys [aliases referred]} sym]
  (when (symbol? sym)
    (if-let [ns (namespace sym)]
      (symbol (str (get aliases (symbol ns) ns)) (name sym))
      (get referred sym sym))))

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

(defn- snapshot-events [^Path root-path ^Path file]
  (let [bytes (Files/readAllBytes file)
        text (str (.decode (.newDecoder StandardCharsets/UTF_8) (ByteBuffer/wrap bytes)))
        digest (.digest (MessageDigest/getInstance "SHA-256") bytes)
        {:keys [forms] :as bindings} (read-source text)
        relative (str (.relativize root-path file))
        source {:file relative
                :sha256 (apply str (map #(format "%02x" (bit-and 0xff %)) digest))}]
    {:source source
     :events
     (for [[op id :as form] (filter seq? forms)
          :let [registration (qualified-symbol bindings op)]
          :when (#{'re-frame.core/reg-event-fx 're-frame.core/reg-event-db} registration)
          :let [initial {:src {:file relative :line (:line (meta form))}
                         :http [] :dispatch [] :unresolved []}
                event (if (= 're-frame.core/reg-event-fx registration)
                        (reduce collect-effect initial
                                (mapcat effects (result-expressions (last form))))
                        initial)]]
       [(when (keyword? id) id)
        (reduce (fn [m k] (update m k #(vec (distinct %))))
                event [:dispatch :http :unresolved])])}))

(defn- project-file [^Path root-path relative]
  (let [relative-path (.toPath (io/file relative))
        path (.normalize (.resolve root-path relative-path))]
    (when (or (.isAbsolute relative-path) (not (.startsWith path root-path)))
      (throw (ex-info "Expected a project-relative .cljs source file" {})))
    (let [file (.toRealPath path (make-array LinkOption 0))]
      (when (or (not (.startsWith file root-path))
                (not (str/ends-with? (str file) ".cljs"))
                (not (.isFile (.toFile file))))
        (throw (ex-info "Expected a project-relative .cljs source file" {})))
      file)))

(defn events-in-files
  "Read selected project-relative .cljs files as data. Emit stable event
   identities and source locations with any unresolved effect kinds."
  [root paths]
  (if-not (and (sequential? paths) (seq paths)
               (every? #(and (string? %) (not (str/blank? %))) paths))
    (r/err :params/missing {:param :action_paths})
    (try
      (let [root-path (.toRealPath (.toPath (io/file root))
                                   (make-array LinkOption 0))
            snapshots (mapv (fn [path]
                              (try
                                (snapshot-events root-path (project-file root-path path))
                                (catch Exception e
                                  (throw (ex-info "Unable to inspect action source"
                                                  {:path path :cause (.getMessage e)} e)))))
                            (sort (distinct paths)))
            found (mapcat :events snapshots)
            named (filter first found)
            by-id (group-by first named)
            duplicate-ids (into (sorted-set)
                                (keep (fn [[id rows]] (when (next rows) id))) by-id)]
        (if (seq duplicate-ids)
          (r/err :cljs/duplicate-action-event {:events (vec duplicate-ids)})
          (r/ok {:events (into (sorted-map) named)
                 :sources (mapv :source snapshots)
                 :unresolved-registrations
                 (into [] (keep (fn [[id event]] (when-not id (:src event)))) found)})))
      (catch Exception e
        (r/err :cljs/action-source-unreadable
               (merge {:cause (.getMessage e)} (ex-data e)))))))
