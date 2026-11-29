(ns hive-cljs.actions-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [hive-cljs.addon.registry :as registry]
            [hive-dsl.result :as r])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

;; Copyright (C) 2026 Pedro Gomes Branquinho (BuddhiLW) <pedrogbranquinho@gmail.com>
;;
;; SPDX-License-Identifier: MIT

(defn- with-source [source f]
  (let [root (.toFile (Files/createTempDirectory "hive-cljs-actions-"
                                               (make-array FileAttribute 0)))
        file (io/file root "events.cljs")]
    (try
      (spit file source)
      (f root file)
      (finally
        (io/delete-file file true)
        (io/delete-file root true)))))

(defn- event-command [root paths]
  (registry/dispatch {:command "actions events"
                      :directory (str root)
                      :action_paths paths}))

(def ^:private source
  "(ns demo.events
     \"A source docstring.\"
     {:author \"demo\"}
     (:require [re-frame.core :as rf :refer [reg-event-db]]
               [demo.config :as config]))
   (rf/reg-event-fx
     ::send
     []
     (fn [_ [_ id]]
       (if id
         {:db {:http-xhrio {:method :post :uri \"/not-an-effect\"}}
          :fx [[:http-xhrio {:method :put :uri (config/api-url (str \"/groups/\" id))
                            :on-success [::config/done]}]
               [:dispatch-n [[::notify] nil]]]}
         {:dispatch [::browse]})))
   (reg-event-db ::notify (fn [_ _] {:dispatch [::not-an-effect]}))
   (rf/reg-event-fx ::dynamic (fn [_ _] {:http-xhrio (build-request)}))
   (rf/reg-event-fx (event-id) (fn [_ _] nil))")

(deftest extracts-only-returned-re-frame-effects
  (with-source source
    (fn [root _]
      (let [answer (event-command root ["events.cljs"])
            {:keys [events sources unresolved-registrations]} (:ok answer)
            send (:demo.events/send events)]
        (is (r/ok? answer) (pr-str answer))
        (is (= [{:method :put :path ["/groups/" :param]}] (:http send)))
        (is (= #{:demo.config/done :demo.events/notify :demo.events/browse}
               (set (:dispatch send))))
        (is (= {:file "events.cljs" :line 6} (:src send)))
        (is (= ["events.cljs"] (mapv :file sources)))
        (is (= "bc53c929dc99af39ddfc5b11dc2ce7137a5b42023365dc24f173e7e26b29d417"
               (:sha256 (first sources))))
        (is (empty? (:dispatch (:demo.events/notify events))))
        (is (= [:http-xhrio] (:unresolved (:demo.events/dynamic events))))
        (is (= ["events.cljs"] (mapv :file unresolved-registrations)))))))

(deftest source-refusal-preserves-the-evidence-boundary
  (testing "source is parsed with read time evaluation disabled"
    (with-source "(ns demo.unreadable) #=(+ 1 2)"
      (fn [root _] (is (r/err? (event-command root ["events.cljs"]))))))
  (testing "duplicate registered identities are ambiguous"
    (with-source "(ns demo.dupe (:require [re-frame.core :as rf]))
                  (rf/reg-event-db :dup (fn [db _] db))
                  (rf/reg-event-db :dup (fn [db _] db))"
      (fn [root _] (is (r/err? (event-command root ["events.cljs"]))))))
  (testing "caller must select relative paths in the checkout"
    (with-source "(ns demo.empty)"
      (fn [root file]
        (is (r/err? (event-command root [(.getAbsolutePath file)])))
        (is (r/err? (event-command root [])))))))
