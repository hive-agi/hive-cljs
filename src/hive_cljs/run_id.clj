(ns hive-cljs.run-id
  "The id one run carries into its report: where it comes from, and what is
   refused. Pure but for the random default generator."
  (:require [clojure.string :as str]
            [hive-dsl.result :as r]))

;; Copyright (C) 2026 Pedro Gomes Branquinho (BuddhiLW) <pedrogbranquinho@gmail.com>
;;
;; SPDX-License-Identifier: MIT

(defn generate
  "A random UUID string: the default run-id generator."
  []
  (str (random-uuid)))

(defn- valid?
  [v]
  (and (string? v) (not (str/blank? v))))

(defn coerce
  "A caller's `:run/id` as a run-id string, or nil when it cannot be one.
   A non-blank string is itself; a keyword is its name without the colon
   (namespace kept, `:a/b` is \"a/b\"); a symbol, UUID or number is its `str`.
   A blank string and every other type give nil."
  [v]
  (cond
    (string? v)  (when (valid? v) v)
    (keyword? v) (subs (str v) 1)
    (or (symbol? v) (uuid? v) (number? v)) (str v)))

(defn- generated
  "An id from the injected `id-fn` (default `generate`). A result that is nil,
   blank or not a string falls back to the default generator, so a report always
   carries an id that validates."
  [id-fn]
  (let [v ((or id-fn generate))]
    (if (valid? v) v (generate))))

(defn resolve-id
  "The run id for one run, as a Result.

   The caller's `:run/id` wins and is coerced with `coerce`; one that cannot be
   an id (a blank string, a map, a boolean...) is refused as
   `:run/invalid-run-id` and never silently replaced. Absent (or nil), the id
   comes from the injected `:run/id-fn`, default a random UUID string.

   Called once per run, before any session is opened."
  [{:run/keys [id id-fn]}]
  (if (nil? id)
    (r/ok (generated id-fn))
    (if-let [s (coerce id)]
      (r/ok s)
      (r/err :run/invalid-run-id {:value id}))))
