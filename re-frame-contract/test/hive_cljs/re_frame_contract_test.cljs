(ns hive-cljs.re-frame-contract-test
  (:require [cljs.test :refer-macros [deftest is testing run-tests]]
            [malli.core :as m]
            [re-frame.core :as rf]
            [re-frame.db :as rf-db]
            [hive-cljs.re-frame-contract :as contract]
            [malli.registry :as mr]))

(def ^:private registry
  {:contract/name [:string {:min 1}]})

(def ^:private schema
  [:vector :string])


(def ^:private observations (atom []))
(def ^:private effect-runs (atom []))

(defn- setup!
  []
  (reset! observations [])
  (reset! effect-runs [])
  (reset! rf-db/app-db {})
  (rf/reg-fx :contract-test/record #(swap! effect-runs conj %))
  (contract/register!
   {:event-id :contract-test/submit
    :contract-id :contract/person-name
    :action-id :person/rename
    :schema schema
    :registry registry
    :observe! #(swap! observations conj %)
    :handler (fn [{:keys [db]} [_ value]]
               {:db (assoc db :name value)
                :contract-test/record {:name value}})}))

(deftest registration-is-opt-in-and-event-fx-semantics-are-preserved
  (setup!)
  (testing "normal dispatch preserves the handler database and effect"
    (rf/dispatch-sync [:contract-test/submit "Ada"])
    (is (= {:name "Ada"} @rf-db/app-db))
    (is (= [{:name "Ada"}] @effect-runs)))
  (testing "the permitted observer sees IDs and validity, not payload/effects"
    (is (= [{:contract/id :contract/person-name
             :action/id :person/rename
             :event/id :contract-test/submit
             :valid? true}]
           @observations)))
  (testing "registration returns the actual event's interceptor"
    (is (= :hive-cljs.contract/second
           (:id (contract/register!
                 {:event-id :contract-test/second
                  :contract-id :contract/second
                  :action-id :person/second
                  :schema schema
                  :registry registry
                  :handler (fn [{:keys [db]} _] {:db db})}))))))

(deftest invalid-payload-is-rejected-before-handler-and-reports-only-contract-evidence
  (setup!)
  (try
    (rf/dispatch-sync [:contract-test/submit 42])
    (catch :default _))
  (is (= [] @effect-runs) "invalid payload never reaches the event-fx handler")
  (is (= {} @rf-db/app-db) "invalid payload preserves initial application state")
  (is (= [{:contract/id :contract/person-name
           :action/id :person/rename
           :event/id :contract-test/submit
           :valid? false}]
         @observations)))

(deftest explicit-registry-is-used-to-resolve-malli-schema-reference
  (let [registry (mr/composite-registry (m/default-schemas) registry)
        compiled (m/schema schema {:registry registry})]
    (is (m/validate compiled ["Grace"]))
    (is (not (m/validate compiled [42])))))

(defn -main []
  (run-tests 'hive-cljs.re-frame-contract-test))

(set! *main-cli-fn* -main)
