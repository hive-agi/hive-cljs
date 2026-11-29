(ns hive-cljs.action-controls-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [hive-cljs.addon.registry :as registry]
            [hive-dsl.result :as r])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

;; Copyright (C) 2026 Pedro Gomes Branquinho (BuddhiLW) <pedrogbranquinho@gmail.com>
;;
;; SPDX-License-Identifier: MIT

(def ^:private sources
  {"routes.cljs" "(ns demo.routes)
                   (def routes [\"/\" {\"flowers\" :flowers
                                         \"nested\" {[\"/\" :id] :detail}}])"
   "pages.cljs" "(ns demo.pages (:require [demo.flowers :as flowers]))
                  (def pages {:flowers flowers/index
                              :detail flowers/index
                              :ghost flowers/unmounted})"
   "panel.cljs" "(ns demo.panel)
                  (defn show [child]
                    (if allowed? child [:p \"Denied\"]))"
   "flowers.cljs" "(ns demo.flowers
                     (:require [re-frame.core :as rf :refer [dispatch]]
                               [demo.panel :as panel]))
                    (defn unmounted [] [:button {:on-click #(rf/dispatch [:ghost])}])
                    (defn index []
                      (let [unused [:button {:on-click #(dispatch [:unused])}]]
                        [:div
                         [panel/show
                          [:button {:on-click #(rf/dispatch [:flowers/submit])} \"Confirm\"]]
                         (when false [:button {:on-click #(dispatch [:dead-branch])}])
                         [:button {:disabled true :on-click #(dispatch [:disabled])}]
                         [:button {:on-click (fn [] (let [dispatch (fn [_] nil)]
                                                      (dispatch [:shadowed])))}]
                         [:button {:on-click (fn []
                                                (let [dispatch (fn [_] nil)
                                                      ignored (dispatch [:shadowed-initializer])]
                                                  ignored))}]
                         [:button {:on-click (fn []
                                                (when-let [dispatch (maybe-handler)]
                                                  (dispatch [:shadowed-when-let])))}]
                         [:button {:on-click (fn []
                                                (if-some [dispatch (maybe-handler)]
                                                  (dispatch [:shadowed-if-some])
                                                  nil))}]
                         (if-let [child nil]
                           [:button {:on-click #(dispatch [:absent-binding])}]
                           [:div])
                         (case :open
                           :closed [:button {:on-click #(dispatch [:other-render-branch])}]
                           (:open :ready) [:div]
                           [:button {:on-click #(dispatch [:render-default])}])
                         [:button {:on-click #(case :open
                                               :closed (dispatch [:other-handler-branch])
                                               (:open :ready) nil
                                               (dispatch [:handler-default]))}]
                         [:button {:on-click #(dispatch [(event-id)])}]
                         [outside/missing]]))
                    (rf/reg-event-fx :flowers/submit
                      (fn [_ _] {:http-xhrio {:method :post :uri \"/api/flowers\"}}))"})

(defn- with-sources [f]
  (let [root (.toFile (Files/createTempDirectory "hive-cljs-controls-"
                                               (make-array FileAttribute 0)))]
    (try
      (doseq [[path content] sources] (spit (io/file root path) content))
      (f {:command "actions" :directory (str root)
          :action_paths (vec (keys sources))
          :action_routes "demo.routes/routes" :action_pages "demo.pages/pages"})
      (finally
        (doseq [path (keys sources)] (io/delete-file (io/file root path) true))
        (io/delete-file root true)))))

(deftest mounted-graph-follows-rendered-components-and-keeps-evidence
  (with-sources
    (fn [params]
      (let [answer (registry/dispatch params)
            {:keys [roots controls events unresolved-controls sources]} (:ok answer)]
        (is (r/ok? answer) (pr-str answer))
        (is (= #{[:page :flowers] [:page :detail]} (set (map :id roots))))
        (is (= 2 (count (distinct (map :id controls)))))
        (is (= #{[:flowers/submit]} (set (map :dispatch controls))))
        (is (= #{"Confirm"} (set (map :label controls))))
        (is (= #{'demo.flowers/index} (set (map (comp :qn :src) controls))))
        (is (every? pos-int? (map (comp :line :src) controls)))
        (is (= [{:method :post :path "/api/flowers"}] (get-in events [:flowers/submit :http])))
        (is (some #(= :dynamic-dispatch (:reason %)) unresolved-controls))
        (is (some #(= 'outside/missing (:component %)) unresolved-controls))
        (is (= 4 (count sources)))))))

(deftest removing-the-only-control-removes-reachability
  (with-sources
    (fn [params]
      (let [path (io/file (:directory params) "flowers.cljs")
            original (slurp path)
            edited (str/replace original
                                "[:button {:on-click #(rf/dispatch [:flowers/submit])} \"Confirm\"]"
                                "[:span \"Confirm\"]")]
        (is (not= original edited))
        (spit path edited)
        (let [{:keys [controls events]} (:ok (registry/dispatch params))]
          (is (= [] controls))
          (is (= [{:method :post :path "/api/flowers"}]
                 (get-in events [:flowers/submit :http]))))))))

(deftest mounted-component-handlers-follow-the-caller-binding
  (with-sources
    (fn [params]
      (let [path (io/file (:directory params) "flowers.cljs")
            params (assoc params :action_route_ids ["flowers"])
            observe (fn [callback]
                      (spit path (str "(ns demo.flowers
  (:require [re-frame.core :as rf :refer [dispatch]] [demo.panel :as panel]))
(defn index []
  (let [dispatch (fn [_] nil)]
    [panel/show "
                                      callback
                                      "]))
(rf/reg-event-fx :flowers/save-item-create
  (fn [_ _] {:http-xhrio {:method :post :uri \"/api/flowers\"}}))"))
                      (let [result (registry/dispatch params)]
                        (is (r/ok? result) (pr-str result))
                        (:ok result)))]
        (spit (io/file (:directory params) "panel.cljs")
              "(ns demo.panel)
(defn actions-footer [on-close on-confirm]
  (let [callback on-confirm]
    [:div
     [:button {:on-click callback} \"Cadastrar\"]
     [:button {:on-click on-close} \"Voltar\"]]))
(defn show [on-confirm] [actions-footer nil on-confirm])")
        (let [{:keys [controls unresolved-controls]}
              (observe "#(rf/dispatch [:flowers/save-item-create])")]
          (is (= [{:label "Cadastrar" :dispatch [:flowers/save-item-create]}]
                 (mapv #(select-keys % [:label :dispatch]) controls)))
          (is (= [{:file "flowers.cljs" :qn 'demo.flowers/index}]
                 (mapv #(select-keys (:src %) [:file :qn]) controls)))
          (is (empty? unresolved-controls)))
        (let [{:keys [controls unresolved-controls events]} (observe "nil")]
          (is (empty? controls))
          (is (empty? unresolved-controls))
          (is (= [{:method :post :path "/api/flowers"}]
                 (get-in events [:flowers/save-item-create :http]))))
        (let [{:keys [controls unresolved-controls]} (observe "(choose-handler)")]
          (is (empty? controls))
          (is (= [:opaque-handler] (mapv :reason unresolved-controls))))
        (let [{:keys [controls unresolved-controls]}
              (observe "#(dispatch [:flowers/save-item-create])")]
          (is (empty? controls))
          (is (= [:opaque-handler-call] (mapv :reason unresolved-controls))))))))

(deftest conditional-handlers-keep-reachable-dispatch
  (with-sources
    (fn [params]
      (let [path (io/file (:directory params) "flowers.cljs")
            original (slurp path)
            params (assoc params :action_route_ids ["flowers"])]
        (doseq [handler ["(fn [] (if-let [dispatch nil] (dispatch [:wrong]) (dispatch [:flowers/submit])))"
                         "(fn [] (when-some [flag false] (dispatch [:flowers/submit])))"
                         "(fn [] (let [sent (dispatch [:flowers/submit]) dispatch nil] sent))"
                         "(fn [] (case :open (:open :ready) (dispatch [:flowers/submit]) (dispatch [:wrong])))"]]
          (spit path (str/replace original "#(rf/dispatch [:flowers/submit])" handler))
          (is (= [[:flowers/submit]]
                 (mapv :dispatch (get-in (registry/dispatch params) [:ok :controls])))
              handler))))))

(deftest negated-conditionals-follow-reachable-render-and-dispatch
  (with-sources
    (fn [params]
      (spit (io/file (:directory params) "flowers.cljs")
            "(ns demo.flowers (:require [re-frame.core :as rf]))
(defn index []
  [:main
   (if-not true
     [:button {:on-click #(rf/dispatch [:unreachable-render])}]
     [:button {:on-click #(if-not nil
                           (rf/dispatch [:flowers/submit])
                           (rf/dispatch [:unreachable-handler]))}])
   (cljs.core/if-not false
     [:button {:on-click #(rf/dispatch [:negative])}]
     [:button {:on-click #(rf/dispatch [:unreachable-positive])}])
   (if-not allowed?
     [:button {:on-click #(rf/dispatch [:when-denied])}]
     [:button {:on-click #(rf/dispatch [:when-allowed])}])])
(rf/reg-event-fx :flowers/submit
  (fn [_ _] {:http-xhrio {:method :post :uri \"/api/flowers/counts\"}}))")
      (let [result (registry/dispatch (assoc params :action_route_ids ["flowers"]))
            {:keys [controls events unresolved-controls]} (:ok result)]
        (is (r/ok? result) (pr-str result))
        (is (= #{[:flowers/submit] [:negative] [:when-denied] [:when-allowed]}
               (set (map :dispatch controls))))
        (is (= [{:method :post :path "/api/flowers/counts"}]
               (get-in events [:flowers/submit :http])))
        (is (empty? unresolved-controls))))))

(deftest shared-literal-route-source-is-supported
  (with-sources
    (fn [params]
      (let [root (:directory params)
            shared (io/file root "routes.cljc")
            source (slurp (io/file root "routes.cljs"))
            with-shared (update params :action_paths
                                #(mapv (fn [file] (if (= "routes.cljs" file) "routes.cljc" file)) %))]
        (try
          (spit shared source)
          (let [answer (registry/dispatch with-shared)
                projection (:ok answer)]
            (is (r/ok? answer) (pr-str answer))
            (is (= #{[:page :flowers] [:page :detail]} (set (map :id (:roots projection)))))
            (is (some #(and (= "routes.cljc" (:file %)) (= 64 (count (:sha256 %))))
                      (:sources projection))))
          (spit shared (str source "\n#?(:clj (def jvm-only 1) :cljs (def browser-only 2))\n"))
          (is (= :cljs/action-source-unreadable (:error (registry/dispatch with-shared))))
          (finally
            (io/delete-file shared true)))))))

(deftest selected-roots-must-be-mounted
  (with-sources
    (fn [params]
      (is (= [[:page :detail]] (mapv :id (get-in (registry/dispatch
                                                (assoc params :action_route_ids [":detail"]))
                                               [:ok :roots]))))
      (is (= :cljs/action-controls-invalid
             (:error (registry/dispatch (assoc params :action_route_ids ["ghost"])))))
      (is (r/err? (registry/dispatch (assoc params :action_route_ids [])))))))
