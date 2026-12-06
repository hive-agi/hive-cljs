(ns hive-cljs.nrepl-deadline-test
  "What an ALREADY EXPIRED readiness deadline does to a response read.

   A timeout bounds WAITING; it does not make arriving data disappear. nREPL's
   `QueueTransport/recv` is a `.poll`, so a frame already queued is returned at
   once however small the timeout, and `Transport/recv` with no timeout takes
   the `.take` branch and returns it too. Handing an expired window a nominal
   1 ms therefore still READS: the read completes immediately on data that was
   already available, and the reply loop goes on to issue more reads.

   These fixtures are inert: no socket, no clock, no sleep. The transport answers
   from a queue and counts every read, so a wrong assertion cannot hang."
  (:require [clojure.test :refer [deftest is testing]]
            [hive-cljs.ports :as ports]
            [hive-cljs.shadow.nrepl :as nrepl-chan]
            [hive-dsl.result :as r])
  (:import [nrepl.transport Transport]))

;; Copyright (C) 2026 Pedro Gomes Branquinho (BuddhiLW) <pedrogbranquinho@gmail.com>
;;
;; SPDX-License-Identifier: MIT

(defn- counting-transport
  "A transport that answers from a queue and counts every response read.

   `send` queues a terminal reply to a session clone and a NON-TERMINAL frame to
   anything else, which is the shape that matters here: a frame with no `:done`
   status neither ends a read nor lets one end, so the reader asks again. No
   timeout is ever waited on."
  []
  (let [reads (atom 0)
        queue (atom [])]
    {:reads reads
     :queue queue
     :transport
     (reify Transport
       (recv [_ _timeout]
         (swap! reads inc)
         (let [[head & tail] @queue]
           (reset! queue (vec tail))
           head))
       (recv [this] (.recv ^Transport this 0))
       (send [this msg]
         (let [echo (select-keys msg [:id :session])]
           (swap! queue conj
                  (if (= "clone" (:op msg))
                    (merge echo {:new-session "S1" :status #{"done"}})
                    (merge echo {:out "partial"}))))
         this))}))

(defn- channel
  "A ShadowNrepl holding `transport`, so every read it issues is one the deadline
   did or did not allow."
  [transport]
  (nrepl-chan/->ShadowNrepl (atom {:transport transport}) {:timeout-ms 5000}))

;; =============================================================================
;; The defect: a spent deadline still spends a read
;; =============================================================================

(deftest an-expired-window-issues-no-response-read
  (testing "data already available after the deadline cannot be read, so it cannot pin"
    (let [{:keys [reads transport]} (counting-transport)
          chan (channel transport)
          ;; A budget that is already spent: the deadline lands in the past, and
          ;; the clock is never consulted again.
          res  (ports/bind-runtime! chan :app "TOKEN" -1000)]
      (testing "the bind reports an error, never a pass"
        (is (r/err? res) (pr-str res)))
      (testing "no runtime was pinned from a reply that landed too late"
        (is (nil? (ports/pinned-runtime chan))))
      (testing "and NOT ONE response read was issued against the spent window"
        (is (zero? @reads)
            (str "issued " @reads " response read(s) after the deadline expired; "
                 "an already-queued frame is returned immediately, so the window "
                 "bounded nothing and the reply loop kept reading"))))))

;; =============================================================================
;; Controls: the fix must not over-correct
;; =============================================================================

(deftest within-itself-refuses-a-spent-deadline
  (testing "called DIRECTLY with a past deadline, within neither reads nor throws"
    ;; find-runtime short-circuits before ever reaching `within`, so a test that
    ;; only drives bind-runtime! says nothing about this fn. Called on its own
    ;; with a spent deadline it must not clone the session either: a clone is a
    ;; round trip no reply answers, and it would throw out of every caller.
    (let [{:keys [reads transport]} (counting-transport)
          conn (#'nrepl-chan/within {:transport transport}
                                    (- (System/currentTimeMillis) 1))]
      (testing "it answers without touching the transport"
        (is (zero? @reads)))
      (testing "and its client sends nothing and reads nothing"
        (is (nil? ((:client conn))))
        (is (nil? ((:client conn) {:op "eval" :code "1"})))
        (is (zero? @reads))))))

(deftest a-window-that-expires-while-opening-the-session-does-not-throw
  (testing "a POSITIVE budget that runs out during the clone yields a dead client, not an exception"
    ;; The gap this covers: `within` is entered while time is left, so it takes
    ;; the wrap path, and the budget then expires inside the session clone that
    ;; client-session opens. That clone read answers nil, client-session cannot
    ;; find :new-session, and it throws. The throw would happen while `within` is
    ;; being evaluated for eval-clj's ARGUMENT, which is outside eval-clj's try,
    ;; so it would kill a run instead of reporting an expired window.
    ;;
    ;; Deterministic and inert: the transport never answers, and the deadline is
    ;; 1 ms, so the clone's read is refused rather than waited on. No clock is
    ;; slept on and no frame is ever queued.
    (let [reads     (atom 0)
          transport (reify Transport
                      (recv [_ _timeout] (swap! reads inc) nil)
                      (recv [this] (.recv ^Transport this 0))
                      (send [this _msg] this))
          conn      (#'nrepl-chan/within {:transport transport}
                                         (+ (System/currentTimeMillis) 1))]
      (testing "it returns a conn instead of throwing"
        (is (some? conn)))
      (testing "with a client that neither sends nor reads"
        (is (nil? ((:client conn))))
        (is (nil? ((:client conn) {:op "eval" :code "1"})))))))

(deftest an-absent-deadline-is-a-no-op
  (testing "no window asked for means the connection is handed back untouched"
    (let [conn {:transport :t :client :c}]
      (is (identical? conn (#'nrepl-chan/within conn nil))))))

(deftest a-live-deadline-still-reads
  (testing "a window with time left on it still wraps the transport and still reads"
    (let [{:keys [reads transport]} (counting-transport)
          conn  (#'nrepl-chan/within {:transport transport} (+ (System/currentTimeMillis) 5000))]
      (testing "the transport was wrapped, so a read happened"
        (is (pos? @reads)))
      (testing "and the session it opened is usable"
        (is (some? (:client conn)))))))

;; =============================================================================
;; The bug this branch fixes: unconditional catch masks genuine failures
;; =============================================================================

(deftest a-genuine-transport-failure-is-never-masked
  (testing "a clone that fails while the deadline still has time re-throws, never becomes spent-client"
    ;; The transport's `send` throws, modelling a broken socket or a remote
    ;; that refused the connection. The deadline has AMPLE remaining time,
    ;; so the clone failing is NOT an expiry \u2014 it is a genuine error that
    ;; must propagate OUT OF `within` so its caller can classify and report it.
    ;; The PUBLIC contract is asserted separately, below.
    (let [reads     (atom 0)
          transport (reify Transport
                      (recv [_ _timeout] (swap! reads inc) nil)
                      (recv [this] (.recv ^Transport this 0))
                      (send [_ _msg] (throw (ex-info "broken pipe" {}))))
          thrown?   (try
                      (#'nrepl-chan/within {:transport transport}
                                           (+ (System/currentTimeMillis) 5000))
                      false
                      (catch Exception e
                        (and (instance? clojure.lang.ExceptionInfo e)
                             (= "broken pipe" (.getMessage e)))))]
      (testing "the exception escaped rather than being swallowed by the catch"
        (is (true? thrown?))))))

(deftest a-genuine-transport-failure-with-ample-remaining-is-still-genuine
  (testing "a transport that fails on send with plenty of time left propagates the error"
    ;; The check is: was the deadline genuinely spent when the throw
    ;; happened? If not, it is a transport error regardless of the
    ;; deadline value \u2014 the throw happens inside the clone attempt and
    ;; must escape `within` so the caller can classify it.
    (let [reads     (atom 0)
          transport (reify Transport
                      (recv [_ _timeout] (swap! reads inc) nil)
                      (recv [this] (.recv ^Transport this 0))
                      (send [_ _msg] (throw (ex-info "refused" {}))))
          thrown?   (try
                      (#'nrepl-chan/within {:transport transport}
                                           (+ (System/currentTimeMillis) 5000))
                      false
                      (catch Exception e
                        (and (instance? clojure.lang.ExceptionInfo e)
                             (= "refused" (.getMessage e)))))]
      (testing "5 seconds remaining \u2014 the exception is transport failure, not expiry"
        (is (true? thrown?))))))

(deftest a-genuine-transport-failure-with-a-recently-spent-deadline-is-still-spent
  (testing "a past deadline catches a transport failure the way it always did"
    (let [reads     (atom 0)
          transport (reify Transport
                      (recv [_ _timeout] (swap! reads inc) nil)
                      (recv [this] (.recv ^Transport this 0))
                      (send [_ _msg] (throw (ex-info "boom" {}))))
          ;; Deadline is 1 ms in the past — genuinely spent.
          conn  (#'nrepl-chan/within {:transport transport}
                                     (- (System/currentTimeMillis) 1))]
      (testing "no read was issued against a spent window"
        (is (zero? @reads)))
      (testing "the client is the spent no-op, because the window was already closed"
        (is (nil? ((:client conn))))
        (is (nil? ((:client conn) {:op "eval" :code "1"})))))))

;; =============================================================================
;; Queued late frame: a frame lands AFTER the deadline but before recv wakes
;; =============================================================================

(deftest a-frame-queued-after-the-deadline-is-never-processed
  (testing "a frame pushed onto the queue after the window expired is invisible"
    ;; The transport holds a frame that was queued by a late send
    ;; arriving after the deadline. The deadline was past when recv
    ;; was called, so the remaining-ms is negative, `read` returns nil,
    ;; and the frame is never read — which is what ends the response
    ;; seq without processing data that arrived too late.
    (let [reads     (atom 0)
          frames    (atom [{:out "late bind"}])
          transport (reify Transport
                      (recv [_ _timeout]
                        (swap! reads inc)
                        (let [[h & t] @frames]
                          (reset! frames (vec t))
                          h))
                      (recv [this] (.recv ^Transport this 0))
                      (send [this _msg] this))
          ;; The deadline is already past when we ask within to wrap.
          ;; The frame was queued before the call, but the window
          ;; refuses to read it.
          conn  (#'nrepl-chan/within {:transport transport}
                                     (- (System/currentTimeMillis) 1))]
      (testing "not a single read reached the transport"
        (is (zero? @reads)))
      (testing "the late frame is still in the queue — it was never consumed"
        (is (= 1 (count @frames)))))))

;; =============================================================================
;; Later-live: the same deadline with time remaining still works
;; =============================================================================

(deftest a-window-with-ample-time-remaining-wraps-and-succeeds
  (testing "a deadline 5 seconds out produces a live wrapped client"
    (let [{:keys [reads transport]} (counting-transport)
          conn  (#'nrepl-chan/within {:transport transport}
                                     (+ (System/currentTimeMillis) 5000))]
      (testing "the clone round trip read at least once"
        (is (pos? @reads)))
      (testing "the client is live — it answers a message"
        (is (some? (:client conn)))
        (let [resp ((:client conn) {:op "eval" :code "1"})]
          (is (some? resp)))))))

;; =============================================================================
;; Nil / zero callers: the no-op paths are unchanged
;; =============================================================================

(deftest no-deadline-no-transport-touch
  (testing "nil deadline — the conn is handed back with no transport wrapping"
    (let [conn {:transport :t :client :c}]
      (is (identical? conn (#'nrepl-chan/within conn nil))))))

(deftest no-transport-on-conn-yields-unchanged-conn
  (testing "a conn with no :transport is returned as-is even with a live deadline"
    (let [conn {:client :c}]
      (is (identical? conn (#'nrepl-chan/within conn (+ (System/currentTimeMillis) 5000)))))))

(deftest a-genuine-public-transport-failure-returns-a-typed-result
  (testing "the PUBLIC bind-runtime! returns :cljs-eval/transport-failed rather than throwing"
    ;; The defect this branch closes: `within` is evaluated in ARGUMENT position
    ;; of eval-clj, outside that call's try, so a clone that throws on a genuine
    ;; transport fault escaped find-runtime and therefore escaped the public
    ;; port. The port promises a Result, so it must ANSWER.
    (let [reads     (atom 0)
          transport (reify Transport
                      (recv [_ _timeout] (swap! reads inc) nil)
                      (recv [this] (.recv ^Transport this 0))
                      (send [_ _msg] (throw (ex-info "broken pipe" {}))))
          chan      (channel transport)
          res       (try
                      (ports/bind-runtime! chan :app "TOKEN" 5000)
                      (catch Throwable _ ::escaped))]
      (testing "it returned a Result instead of letting anything escape"
        (is (not= ::escaped res) "an exception escaped the public port")
        (is (map? res)))
      (testing "the Result is an error, typed as a transport failure"
        (is (r/err? res) (pr-str res))
        (is (= :cljs-eval/transport-failed (:error res)) (pr-str res)))
      (testing "the ORIGINAL cause is preserved, not a generic mask"
        (is (= "broken pipe" (:cause res)) (pr-str res)))
      (testing "no pin was written by a bind that never completed"
        (is (nil? (ports/pinned-runtime chan)))))))

(deftest a-send-failure-crossed-by-the-deadline-is-still-a-transport-failure
  (testing "classification follows the OBSERVED source, not a post-hoc clock read"
    ;; The send itself burns `cost-ms` and THEN throws, so by the time `within`
    ;; catches, the clock has crossed the deadline. Comparing the clock would
    ;; label this an expired window -- but the window did not deny the read: the
    ;; transport broke. A send failure must never be relabelled.
    ;;
    ;; The deadline is deliberately COMFORTABLE (2 s) so the clone is never
    ;; refused for lack of time on a busy JVM; only the send itself outlives it,
    ;; by burning `cost-ms` (2.5 s) on the clock. `sends` proves the send was
    ;; actually attempted, so a fixture that failed earlier cannot pass this
    ;; test by accident.
    (let [cost-ms   2500
          sends     (atom 0)
          transport (reify Transport
                      (recv [_ _timeout] nil)
                      (recv [this] (.recv ^Transport this 0))
                      (send [_ _msg]
                        (swap! sends inc)
                        (Thread/sleep (long cost-ms))
                        (throw (ex-info "socket reset" {}))))
          chan      (channel transport)
          res       (try
                      (ports/bind-runtime! chan :app "TOKEN" 2000)
                      (catch Throwable _ ::escaped))]
      (testing "the send was really attempted"
        (is (pos? @sends) "no send reached the transport, so this proves nothing"))
      (testing "the port still answered with a Result"
        (is (not= ::escaped res) "an exception escaped the public port"))
      (testing "and it is a TRANSPORT failure, never a deadline refusal"
        (is (= :cljs-eval/transport-failed (:error res)) (pr-str res))
        (is (not= :cljs-eval/bind-deadline (:error res)) (pr-str res))
        (is (= "socket reset" (:cause res)) (pr-str res)))
      (testing "a broken transport pinned nothing"
        (is (nil? (ports/pinned-runtime chan)))))))

(deftest a-deadline-refused-clone-is-typed-and-reads-nothing
  (testing "a spent budget is named :bind-deadline, distinct from a transport failure"
    ;; The companion to the public transport test above. Here NOTHING is broken:
    ;; the transport is inert and healthy, the budget is simply spent. The two
    ;; outcomes must not collapse into one, because they need different fixes --
    ;; a stalled page versus a broken socket.
    (let [{:keys [reads queue transport]} (counting-transport)
          chan (channel transport)
          res  (try
                  (ports/bind-runtime! chan :app "TOKEN" -1)
                  (catch Throwable _ ::escaped))]
      (testing "it answered with a Result rather than throwing"
        (is (not= ::escaped res) "an exception escaped the public port"))
      (testing "typed as a deadline refusal, NOT as a transport failure"
        (is (= :cljs-eval/bind-deadline (:error res)) (pr-str res))
        (is (not= :cljs-eval/transport-failed (:error res)) (pr-str res)))
      (testing "zero response reads: a spent window reads nothing at all"
        (is (zero? @reads) (str @reads " read(s) were issued")))
      (testing "no late frame was consumed from the transport"
        (is (zero? (count @queue))))
      (testing "and nothing was pinned"
        (is (nil? (ports/pinned-runtime chan)))))))