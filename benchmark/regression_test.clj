(ns regression-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.test :refer [deftest is run-tests]]))

(deftest comparison-exit-status
  (fs/with-temp-dir [dir {}]
    (let [base (fs/file dir "base.edn")
          current (fs/file dir "current.edn")
          compare! (fn [data]
                     (spit current (pr-str data))
                     (:exit (p/shell {:continue true :out :string :err :string}
                                     "bb" "benchmark/regression.clj" (str base) (str current))))]
      (spit base (pr-str {:one {:median-ns 10}}))
      (is (= 0 (compare! {:one {:median-ns 10}})))
      (is (= 1 (compare! {:one {:median-ns 25}})))
      (is (= 2 (compare! {})))
      (is (= 2 (compare! {:other {:median-ns 10}}))))))

(let [{:keys [fail error]} (run-tests 'regression-test)]
  (when (pos? (+ fail error)) (System/exit 1)))
