(ns hive-cljs.browser-network-live-test
  (:require [clojure.test :refer [deftest is testing]]
            [hive-cljs.browser.playwright :as pw]
            [hive-cljs.network :as net]
            [hive-cljs.ports :as ports]
            [hive-cljs.schema :as s]
            [hive-dsl.result :as r]
            [malli.core :as m])
  (:import [com.microsoft.playwright Page Route Route$FulfillOptions]
           [java.util.function Consumer]))

(def origin "http://witness.test")

(defn fulfil [^Route rt st bd]
  (.fulfill rt (-> (Route$FulfillOptions.)
                   (.setStatus st)
                   (.setContentType "text/html")
                   (.setBody bd))))

(defn serve! [^Page page path status]
  (.route page (str "**" path)
          (reify Consumer (accept [_ rt] (fulfil rt status "{}")))))

(defn document! [^Page page]
  (.route page "**/"
          (reify Consumer (accept [_ rt] (fulfil rt 200 "<html><body>ok</body></html>")))))

(defn open []
  (let [drv (pw/driver)
        ses (:ok (ports/open-session! drv {:browser :chromium :headless true}))]
    [drv ses]))

(defn- post-usage! [^Page page]
  (.evaluate page "async () => { await fetch('/api/unrelated'); await fetch('/api/usage', {method:'POST'}); }"))

(deftest a-real-browser-correlates-the-declared-request
  (let [[drv ses] (open)
        ^Page page (:page ses)]
    (try
      (serve! page "/api/unrelated" 200)
      (serve! page "/api/usage" 201)
      (document! page)
      (.navigate page (str origin "/"))
      (let [spec {:check-id :live/usage-post :method :post :origin origin
                  :path "/api/usage" :status 201}
            armed-at (System/currentTimeMillis)
            tok (:ok (ports/arm-witness! drv ses spec))]
        (is (uuid? tok))
        (post-usage! page)
        (Thread/sleep 500)
        (let [evs (:ok (ports/witness-events drv ses tok))
              w (net/judge (net/normalize-arm spec armed-at) evs)]
          (testing "one request is ONE observation, not a send plus a response"
            (is (= 2 (count evs)) (pr-str evs)))
          (testing "the unrelated request is seen but is not the match"
            (is (= 2 (get-in w [:witness/capture :visited])))
            (is (= 1 (get-in w [:witness/capture :matching])))
            (is (= 1 (get-in w [:witness/capture :unrelated]))))
          (testing "the verdict is about the DECLARED method+path, with its status"
            (is (= :ok (:witness/observed w)) (pr-str w))
            (is (= :post (get-in w [:witness/request :request/method])))
            (is (= "/api/usage" (get-in w [:witness/request :request/path])))
            (is (= 201 (get-in w [:witness/request :request/status]))))
          (testing "correlation and observation time are both recorded, and distinct"
            (let [req (:witness/request w)]
              (is (some? (:request/correlation req)))
              (is (integer? (:request/at req)))
              (is (>= (:request/at req) armed-at)
                  "the timestamp is a clock reading, not a sequence number")
              (is (not= (:request/correlation req) (:request/at req)))))
          (testing "and it renders as :browser evidence"
            (let [e (net/witness-evidence w :run/live)]
              (is (= :browser (:evidence/source e)))
              (is (= :ok (:evidence/observed e)))))))
      (finally (ports/close-session! drv ses)))))

(deftest chromium-projects-a-record-from-the-selected-response-only
  (let [[drv ses] (open)
        ^Page page (:page ses)
        record-id "197ccb26-8598-480e-956d-2eac004db994"
        version "2026-11-29T12:00:00.123456Z"
        unrelated-id "93fdd712-ecc6-46b6-983d-3a5144e79db3"
        project {:id-field "id" :version-field "updated_at"}
        spec {:check-id :live/record :method :post :origin origin
              :path "/api/usage" :status 201}
        respond! (fn [path id instant]
                   (.route page (str "**" path)
                           (reify Consumer
                             (accept [_ rt]
                               (.fulfill ^Route rt
                                         (-> (Route$FulfillOptions.)
                                             (.setStatus 201)
                                             (.setContentType "application/json")
                                             (.setBody (str "{\"id\":\"" id
                                                            "\",\"updated_at\":\"" instant
                                                            "\",\"unrequested\":\"scratch-marker\"}"))))))))]
    (try
      (respond! "/api/unrelated" unrelated-id version)
      (respond! "/api/usage" record-id "2026-11-29T09:00:00.123456-03:00")
      (document! page)
      (.navigate page (str origin "/"))
      (doseq [projection [nil project]]
        (let [spec (cond-> spec projection (assoc :response-record projection))
              armed-at (System/currentTimeMillis)
              token (:ok (ports/arm-witness! drv ses spec))]
          (try
            (.evaluate page "async () => {
              await (await fetch('/api/unrelated')).text();
              await (await fetch('/api/usage', {method: 'POST'})).text();
            }")
            (let [events (:ok (ports/witness-events drv ses token))
                  witness (net/judge (net/normalize-arm spec armed-at) events)]
              (is (= :ok (:witness/observed witness)))
              (is (m/validate s/StepResult
                              {:step/index 0 :step/kind :expect-request
                               :step/state :pass :step/witness witness}))
              (is (= (when projection {:record/id record-id :record/version version})
                     (get-in witness [:witness/request :response/record])))
              (is (not-any? :response/record (filter #(= "GET" (:request/method %)) events)))
              (is (not (.contains (pr-str [events witness]) "scratch-marker")))
              (is (not (.contains (pr-str [events witness]) unrelated-id))))
            (finally (ports/disarm-witness! drv ses token)))))
      (finally (ports/close-session! drv ses)))))

(deftest chromium-capture-overflow-cannot-establish-absence-or-a-unique-match
  (let [[drv ses] (open)
        ^Page page (:page ses)]
    (try
      (serve! page "/api/unrelated" 200)
      (serve! page "/api/usage" 201)
      (document! page)
      (.navigate page (str origin "/"))
      (doseq [[want first-path]
              [[:absent "/api/unrelated"] [:present "/api/usage"]]]
        (let [spec {:check-id :live/overflow :method :post :origin origin
                    :path "/api/usage" :want want :limit 1}
              armed-at (System/currentTimeMillis)
              token (:ok (ports/arm-witness! drv ses spec))]
          (try
            (.evaluate page
                       "async (firstPath) => {
                         await (await fetch(firstPath, {method: 'POST'})).text();
                         await (await fetch('/api/usage', {method: 'POST'})).text();
                       }"
                       first-path)
            (let [events (:ok (ports/witness-events drv ses token))
                  witness (net/judge (net/normalize-arm spec armed-at) events)]
              (is (= 1 (count events)))
              (is (= 1 (get-in witness [:witness/capture :dropped])))
              (is (= :unavailable (:witness/observed witness)) (pr-str witness))
              (is (= :incomplete (:state (net/outcome witness)))))
            (finally (ports/disarm-witness! drv ses token)))))
      (finally (ports/close-session! drv ses)))))

(deftest a-disarmed-witness-cannot-produce-evidence-for-a-later-fetch
  (let [[drv ses] (open)
        ^Page page (:page ses)]
    (try
      (serve! page "/api/unrelated" 200)
      (serve! page "/api/usage" 201)
      (document! page)
      (.navigate page (str origin "/"))
      (let [spec {:check-id :live/usage-post :method :post :origin origin
                  :path "/api/usage" :status 201}
            armed-at (System/currentTimeMillis)
            tok (:ok (ports/arm-witness! drv ses spec))]
        (post-usage! page)
        (Thread/sleep 400)
        (is (= :ok (:witness/observed
                    (net/judge (net/normalize-arm spec armed-at)
                               (:ok (ports/witness-events drv ses tok))))))
        (testing "disarm drops the arm itself, so the token addresses nothing"
          (is (r/ok? (ports/disarm-witness! drv ses tok)))
          (let [after (ports/witness-events drv ses tok)]
            (is (r/err? after))
            (is (= :browser/witness-unknown-arm (:error after)))))
        (testing "a fetch AFTER the disarm leaves no evidence anywhere"
          (post-usage! page)
          (Thread/sleep 400)
          (is (r/err? (ports/witness-events drv ses tok))
              "the old token still addresses nothing")
          (let [fresh (:ok (ports/arm-witness! drv ses spec))
                bare  (:ok (ports/witness-events drv ses fresh))]
            (is (empty? bare)
                (str "nothing was recorded while disarmed: " (pr-str bare))))))
      (finally (ports/close-session! drv ses)))))
