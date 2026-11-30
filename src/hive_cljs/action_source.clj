(ns hive-cljs.action-source
  "Read pinned ClojureScript source snapshots as inert data."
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
            (assoc bindings :namespace ns-name :forms
                   (into [] (take-while #(not (identical? end %)))
                         (repeatedly #(read opts reader))))))))))

(defn qualified-symbol
  "Resolve a symbol against a source snapshot's namespace and imports."
  [{:keys [aliases referred] ns-name :namespace} sym]
  (when (symbol? sym)
    (if-let [ns (namespace sym)]
      (symbol (str (get aliases (symbol ns) ns)) (name sym))
      (get referred sym (symbol (str ns-name) (name sym))))))

(defn- snapshot [^Path root-path ^Path file]
  (let [bytes (Files/readAllBytes file)
        text (str (.decode (.newDecoder StandardCharsets/UTF_8) (ByteBuffer/wrap bytes)))
        digest (.digest (MessageDigest/getInstance "SHA-256") bytes)]
    (assoc (read-source text)
           :source {:file (str (.relativize root-path file))
                    :sha256 (apply str (map #(format "%02x" (bit-and 0xff %)) digest))})))

(defn- project-file [^Path root-path relative]
  (let [relative-path (.toPath (io/file relative))
        path (.normalize (.resolve root-path relative-path))]
    (when (or (.isAbsolute relative-path) (not (.startsWith path root-path)))
      (throw (ex-info "Expected a project-relative .cljs or .cljc source file" {})))
    (let [file (.toRealPath path (make-array LinkOption 0))
          filename (str (.getFileName file))]
      (when (or (not (.startsWith file root-path))
                (not (or (str/ends-with? filename ".cljs")
                         (str/ends-with? filename ".cljc")))
                (not (.isFile (.toFile file))))
        (throw (ex-info "Expected a project-relative .cljs or .cljc source file" {})))
      file)))

(defn read-project
  "Read selected .cljs files and literal .cljc source as data.
   ClojureScript reader conditionals are outside this literal projection."
  [root paths]
  (if-not (and (sequential? paths) (seq paths)
               (every? #(and (string? %) (not (str/blank? %))) paths))
    (r/err :params/missing {:param :action_paths})
    (try
      (let [root-path (.toRealPath (.toPath (io/file root)) (make-array LinkOption 0))]
        (r/ok (mapv (fn [path]
                      (try
                        (snapshot root-path (project-file root-path path))
                        (catch Exception e
                          (throw (ex-info "Unable to inspect action source"
                                          {:path path :cause (.getMessage e)} e)))))
                    (sort (distinct paths)))))
      (catch Exception e
        (r/err :cljs/action-source-unreadable
               (merge {:cause (.getMessage e)} (ex-data e)))))))
