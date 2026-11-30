(ns hive-cljs.re-frame-contract-runner
  (:require [cljs.test :as t]
            [hive-cljs.re-frame-contract-test]))

(defn -main []
  (t/run-tests 'hive-cljs.re-frame-contract-test))

(set! *main-cli-fn* -main)
