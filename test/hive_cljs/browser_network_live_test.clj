(ns hive-cljs.browser-network-live-test
  (:require [clojure.test :refer [deftest is testing]]
            [hive-cljs.browser.playwright :as pw]
            [hive-cljs.network :as net]
            [hive-cljs.ports :as ports]
            [hive-dsl.result :as r])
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
