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

(deftest guarded-association-projects-a-method-from-pinned-source
  (with-source "(ns demo.events
  (:require [re-frame.core :as rf] [demo.view-model :as vm]))
(rf/reg-event-fx ::save
  (fn [{:keys [db]} _]
    (let [{request :request} (vm/save db)]
      (cond-> {:db db}
        request (assoc :http-xhrio {:method (:method request)
                                    :uri (str \"/api/flowers/items/\" (:item-id request))
                                    :on-success [::saved]})))))
(rf/reg-event-fx ::ambiguous
  (fn [_ _]
    (let [{request :request} (vm/ambiguous)]
      (cond-> {} request (assoc :http-xhrio {:method (:method request) :uri \"/ambiguous\"})))))
(rf/reg-event-fx ::shadowed
  (fn [_ _]
    (let [{request :request} (vm/save {})
          request (computed-request)]
      (cond-> {} request (assoc :http-xhrio {:method (:method request) :uri \"/shadowed\"})))))
(rf/reg-event-fx ::loop-request
  (fn [_ _]
    (loop [{request :request} (vm/save {})]
      (if retry?
        (recur (computed-request))
        (cond-> {} request (assoc :http-xhrio {:method (:method request) :uri \"/loop\"}))))))
(rf/reg-event-fx ::shadowed-assoc
  (fn [_ _]
    (let [assoc opaque]
      (cond-> {} true (assoc :http-xhrio {:method :delete :uri \"/opaque\"})))))
(rf/reg-event-fx ::vector-method
  (fn [_ _]
    (let [{request :request} (vm/save {})]
      (cond-> {} request (assoc :http-xhrio {:method [:method request] :uri \"/vector\"})))))
(rf/reg-event-fx ::never
  (fn [_ _]
    (cond-> {} false (assoc :http-xhrio {:method :delete :uri \"/never\"}))))"
    (fn [root _]
      (let [file (io/file root "view_model.cljc")]
        (try
          (spit file "(ns demo.view-model)
(defn save [db]
  (let [id (:id db)]
    (if id {:request {:method :put :item-id id}} {:db db})))
(defn ambiguous []
  (if data-dependent? {:request {:method :put}} {:request {:method :delete}}))")
          (let [answer (event-command root ["events.cljs" "view_model.cljc"])
                {:keys [events sources]} (:ok answer)]
            (is (r/ok? answer) (pr-str answer))
            (is (= ["events.cljs" "view_model.cljc"] (mapv :file sources)))
            (is (= [{:method :put :path ["/api/flowers/items/" :param]}]
                   (get-in events [:demo.events/save :http])))
            (is (= [:demo.events/saved] (get-in events [:demo.events/save :dispatch])))
            (is (empty? (get-in events [:demo.events/save :unresolved])))
            (doseq [event [:demo.events/ambiguous :demo.events/shadowed :demo.events/vector-method]]
              (is (empty? (get-in events [event :http])))
              (is (= [:http-xhrio] (get-in events [event :unresolved]))))
            (is (empty? (get-in events [:demo.events/loop-request :http])))
            (is (some #{:http-xhrio} (get-in events [:demo.events/loop-request :unresolved])))
            (is (empty? (get-in events [:demo.events/shadowed-assoc :http])))
            (is (= [:handler] (get-in events [:demo.events/shadowed-assoc :unresolved])))
            (is (empty? (get-in events [:demo.events/never :http])))
            (is (empty? (get-in events [:demo.events/never :unresolved]))))
          (let [without-producer (:ok (event-command root ["events.cljs"]))]
            (is (empty? (get-in without-producer [:events :demo.events/save :http])))
            (is (= [:http-xhrio] (get-in without-producer [:events :demo.events/save :unresolved]))))
          (finally
            (io/delete-file file true)))))))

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
