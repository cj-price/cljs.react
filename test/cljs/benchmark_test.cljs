(ns cljs.benchmark-test
  (:require [cljs.test :refer [deftest is]]
            [cljs.benchmark.baseline :as baseline]
            [cljs.benchmark.props :as props]
            [cljs.benchmark.utils :as utils]))

(deftest benchmark-inputs-match
  (is (= props/props-with-vectors
         (js->clj (baseline/manual-props-with-array) :keywordize-keys true))))

(deftest baseline-comparisons-use-matching-ids
  (let [current [{:id :new :mean-ns 8} {:id :known :mean-ns 15}]]
    (is (= {:known 50} (utils/baseline-changes current {:known {:mean-ns 10}})))
    (is (thrown? js/Error (utils/baseline-changes current {:other {:mean-ns 10}})))
    (is (thrown? js/Error (utils/baseline-changes current {:known {:mean-ns 0}})))))
