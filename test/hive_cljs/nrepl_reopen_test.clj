(ns hive-cljs.nrepl-reopen-test
  "A runtime channel whose connection broke must open a new one, not answer
   every later eval with the same transport error.

   Runs against a real nREPL server on the loopback interface, with the two
   shadow entry points the channel calls stubbed inside it."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [hive-cljs.ports :as ports]
            [hive-cljs.shadow.nrepl :as chan]
            [hive-dsl.result :as r]
            [nrepl.server :as server]))

;; Copyright (C) 2026 Pedro Gomes Branquinho (BuddhiLW) <pedrogbranquinho@gmail.com>
;;
;; SPDX-License-Identifier: MIT

(def ^:private entered (atom nil))

(defn- stub-cljs-eval
  "Answers a page token for the token read, blocks on `:slow`, else 1."
  [_build form _opts]
  (cond
    (= ":slow" form)
    (do (some-> @entered (deliver true)) (Thread/sleep 3000) {:results [":late"]})

    (= form (pr-str chan/token-read-form))
    {:results ["\"TOKEN\""]}

    :else {:results ["1"]}))

(defn- with-shadow-stub [t]
  (let [api 'shadow.cljs.devtools.api]
    (create-ns api)
    (intern api 'cljs-eval stub-cljs-eval)
    (intern api 'repl-runtimes (fn [_build] [{:client-id 7 :user-agent "ua" :host :browser}]))
    (try (t) (finally (remove-ns api)))))

(use-fixtures :each with-shadow-stub)

(defn- open! [port]
  (:ok (chan/connect! {:host "127.0.0.1" :nrepl-port port} {:timeout-ms 10000})))

(defn- interrupt-an-eval!
  "Start a slow eval on another thread and interrupt it while it reads, which is
   what a host does to a tool call that ran out of time. Returns its Result."
  [c]
  (reset! entered (promise))
  (let [res (promise)
        t   (Thread. #(deliver res (ports/eval-cljs c :app :slow)))]
    (.start t)
    (deref @entered 5000 nil)
    (Thread/sleep 100)
    (.interrupt t)
    (deref res 5000 ::hung)))

(deftest an-interrupted-eval-does-not-poison-the-channel
  (with-open [s (server/start-server :bind "127.0.0.1" :port 0)]
    (let [c (open! (:port s))]
      (testing "the channel works, and the interrupted eval is a transport failure"
        (is (= 1 (get-in (ports/eval-cljs c :app '(+ 0 1)) [:ok :value])))
        (is (= :cljs-eval/transport-failed (:error (interrupt-an-eval! c)))))
      (testing "the next eval reaches the runtime"
        (let [res (ports/eval-cljs c :app '(+ 0 1))]
          (is (= 1 (get-in res [:ok :value])) (pr-str res))))
      (testing "and so does a bind, which keeps its pin"
        (is (r/ok? (ports/bind-runtime! c :app "TOKEN")))
        (is (= 7 (ports/pinned-runtime c))))
      (chan/disconnect! c))))

(deftest a-bind-after-an-interrupted-eval-reaches-the-runtime
  (doseq [window [nil 5000]]
    (testing (str "readiness window " (pr-str window))
      (with-open [s (server/start-server :bind "127.0.0.1" :port 0)]
        (let [c (open! (:port s))]
          (interrupt-an-eval! c)
          (let [res (ports/bind-runtime! c :app "TOKEN" window)]
            (is (= 7 (:ok res)) (pr-str res)))
          (chan/disconnect! c))))))

(deftest a-pin-survives-the-new-connection
  (with-open [s (server/start-server :bind "127.0.0.1" :port 0)]
    (let [c (open! (:port s))]
      (is (r/ok? (ports/bind-runtime! c :app "TOKEN")))
      (interrupt-an-eval! c)
      (is (r/ok? (ports/eval-cljs c :app '(+ 0 1))))
      (is (= 7 (ports/pinned-runtime c)))
      (chan/disconnect! c))))

(deftest a-restarted-server-costs-one-failed-eval
  (let [s    (server/start-server :bind "127.0.0.1" :port 0)
        port (:port s)
        c    (open! port)]
    (is (r/ok? (ports/eval-cljs c :app 1)))
    (server/stop-server s)
    (testing "the eval on the lost connection fails: it is not sent twice"
      (is (r/err? (ports/eval-cljs c :app 1))))
    (testing "with nobody on the port, the failure names the port"
      (let [res (ports/eval-cljs c :app 1)]
        (is (= :cljs-eval/connect-failed (:error res)) (pr-str res))
        (is (= port (:port res)))))
    (with-open [_ (server/start-server :bind "127.0.0.1" :port port)]
      (testing "a server that is back is used again"
        (let [res (ports/eval-cljs c :app 1)]
          (is (r/ok? res) (pr-str res))))
      (chan/disconnect! c))))

(deftest a-closed-channel-stays-closed
  (with-open [s (server/start-server :bind "127.0.0.1" :port 0)]
    (let [c (open! (:port s))]
      (interrupt-an-eval! c)
      (chan/disconnect! c)
      (is (= :cljs-eval/not-connected (:error (ports/eval-cljs c :app 1)))))))
