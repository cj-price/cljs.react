(ns cljs.react.lifecycle-test
  (:require [cljs.test :refer [deftest is async use-fixtures]]
            [cljs.react.core :as r :refer [Element]]
            [cljs.react.component :as component]
            [cljs.react.sx :as sx]
            [cljs.react.sx.sheet :as sheet]
            ["react" :as react]
            ["global-jsdom/register"]
            ["@testing-library/react" :refer [render renderHook act cleanup]])
  (:require-macros [cljs.react.core :refer [defnc]]))

(use-fixtures :each {:after (fn [] (cleanup) (sheet/reset-sheet!))})

(defn- current [^js view] (.. view -result -current))
(defn- text [^js view] (.. view -container -textContent))
(defn- submit [h] ((r/on-submit h) #js {:preventDefault (fn [])}))
(defn- change [field v] ((:onChange field) #js {:target #js {:value v}}))

(deftest reset-stores-functions-without-running-them
  (let [calls (atom 0)
        f (fn [_] (swap! calls inc))
        view (renderHook #(r/use-state identity))]
    (act (fn [] (reset! (current view) f) js/undefined))
    (is (zero? @calls))
    (is (identical? f @(current view)))
    (act #(swap! (current view) (constantly identity)))
    (is (identical? identity @(current view)))))

(deftest only-functions-run-as-cleanup
  (doseq [effect [r/use-effect r/use-layout-effect]]
    (let [calls (atom 0)
          view (renderHook (fn []
                             (effect (fn [] nil) [])
                             (effect (fn [] (swap! calls inc)))
                             (effect (fn [] #(swap! calls inc)) [])))]
      (.unmount view)
      (is (= 2 @calls)))))

(defnc Row :as-element [props] (Element {:tag "li"} (.-label props)))
(defnc WithRef :forward-ref [{:keys [ref]}] (if (nil? @ref) "empty" "present"))

(deftest raw-props-need-no-react-alias
  (is (= "works" (text (render (Row {:label "works"}))))))

(deftest raw-props-components-use-the-custom-renderer
  (let [calls (atom [])]
    (binding [component/*create-element* (fn [& args]
                                           (swap! calls conj (- (count args) 2))
                                           (apply react/createElement args))]
      (Row)
      (Row {:label "x"})
      (Row {:label "x"} "a" "b"))
    (is (= [0 0 2] @calls))))

(deftest forwarded-refs-are-optional
  (is (= "empty" (text (render (WithRef)))))
  (is (= "present" (text (render (WithRef {:ref #js {:current 1}}))))))

(defnc Boom [] (throw (js/Error. "child broke")))
(defnc BadFallback [] (throw (js/Error. "fallback broke")))
(defnc ReadDb [] (str @(r/use-db [:n])))
(defnc ReadState [{:keys [n]}] (str @(r/use-state n)))

(deftest keys-remount-wrappers
  (doseq [[label make before]
          [["ErrorBoundary" #(r/ErrorBoundary {:key % :fallback "caught"} (if (= % 1) (Boom) "2")) "caught"]
           ["DBProvider" #(r/DBProvider {:key % :value {:n %}} (ReadDb)) "1"]
           ["ThemeProvider" #(sx/ThemeProvider {:key %} (ReadState {:n %})) "1"]
           ["BaselineProvider" #(sx/BaselineProvider {:key %} (ReadState {:n %})) "1"]]]
    (let [view (render (make 1) #js {:onCaughtError (fn [])})]
      (is (= before (text view)) label)
      (.rerender view (make 2))
      (is (= "2" (text view)) label))))

(deftest fallback-descendant-errors-show-both-failures
  (let [original (.-error js/console)
        logged (atom [])]
    (try
      (set! (.-error js/console) (fn [& args] (swap! logged conj args)))
      (let [view (render (r/ErrorBoundary {:fallback (BadFallback)} (Boom))
                         #js {:onCaughtError (fn [])})]
        (is (re-find #"child broke" (text view)))
        (is (re-find #"fallback broke" (text view)))
        (is (some? (.querySelector (.-container view) "pre[role=alert]")))
        (is (some #(re-find #"fallback broke" (str %)) @logged)))
      (finally (set! (.-error js/console) original)))))

(deftest fallback-errors-reach-on-error-once
  (let [original (.-error js/console)]
    (try
      (set! (.-error js/console) (fn [& _]))
      (doseq [fallback [(BadFallback) (fn [_] (throw (js/Error. "fallback broke")))]]
        (let [seen (atom [])]
          (render (r/ErrorBoundary {:fallback fallback
                                    :on-error (fn [e _] (swap! seen conj (.-message e)))}
                    (Boom))
                  #js {:onCaughtError (fn [])})
          (is (= {"child broke" 1 "fallback broke" 1} (frequencies @seen)))))
      (finally (set! (.-error js/console) original)))))

(deftest failed-fallbacks-log-once-and-stay-until-remount
  (let [original (.-error js/console)
        logged (atom 0)
        outer (atom 0)
        boundary (fn [k fallback]
                   (r/ErrorBoundary {:fallback "outer" :on-error (fn [& _] (swap! outer inc))}
                     (r/ErrorBoundary {:key k :fallback fallback} (Boom))))]
    (try
      (set! (.-error js/console)
            (fn [message & _] (when (re-find #"fallback threw" (str message)) (swap! logged inc))))
      (let [view (render (boundary 1 (fn [_] (throw (js/Error. "fallback broke"))))
                         #js {:onCaughtError (fn [])})]
        (.rerender view (boundary 1 (fn [_] "fixed")))
        (is (re-find #"fallback broke" (text view)))
        (is (= 1 @logged))
        (.rerender view (boundary 2 (fn [_] "fixed")))
        (is (= "fixed" (text view)))
        (is (zero? @outer)))
      (finally (set! (.-error js/console) original)))))

(defnc Parent [{:keys [children renders]}]
  (swap! renders inc)
  (Element {:tag "div"} children))

(deftest memo-compares-element-sequences
  (let [renders (atom 0)
        tree (fn [xs] (Parent {:renders renders} (for [x xs] (Element {:tag "b" :key x} x))))
        view (render (tree [1 2]))]
    (.rerender view (tree [1 2]))
    (is (= 1 @renders))
    (.rerender view (tree [1 3]))
    (is (= "13" (text view)))))

(deftest equal-deep-trees-do-not-rerender
  (let [renders (atom 0)
        tree (fn [leaf]
               (Parent {:renders renders}
                 (reduce (fn [child _] (Element {:tag "i"} child)) leaf (range 50))))
        view (render (tree "a"))]
    (.rerender view (tree "a"))
    (is (= 1 @renders))
    (.rerender view (tree "b"))
    (is (= "b" (text view)))))

(deftest cyclic-child-props-do-not-overflow-or-hide-changes
  (let [renders (atom 0)
        child (fn [props] (.. props -data -label))
        tree (fn [label]
               (let [data #js {}]
                 (set! (.-self data) data)
                 (set! (.-label data) label)
                 (Parent {:renders renders} (Element {:tag child :data data}))))
        view (render (tree "old"))]
    (.rerender view (tree "new"))
    (is (= "new" (text view)))))

(defnc Writer [{:keys [source]}]
  (r/use-effect (fn [] (reset! source {:id 2}) js/undefined) [])
  nil)

(defnc Subscriber [{:keys [source]}]
  (let [handle (r/use-form {:values source})
        field (r/use-field handle :id)]
    (Element {:tag "div"} (Writer {:source source}) (str (:value field)))))

(deftest reactive-defaults-catch-mount-writes
  (is (= "2" (text (render (Subscriber {:source (atom {:id 1})}))))))

(deftest defaults-follow-deletion-and-source-switch-without-losing-edits
  (let [a (atom {:id 1 :name "A" :note "old"})
        b (atom {:id 3 :note "new"})
        source (atom a)
        view (renderHook #(r/use-form {:values @source}))
        h (current view)
        field (renderHook #(r/use-field h :note))]
    (act #((:onChange (current field)) #js {:target #js {:value "mine"}}))
    (reset! a {:id 2})
    (is (= {:id 2 :note "mine"} (:values @(r/form-atom h))))
    (reset! source b)
    (.rerender view)
    (reset! a {:id 4})
    (is (= {:id 3 :note "mine"} (:values @(r/form-atom h))))))

(defnc DraftLoader [{:keys [load]}]
  (r/use-effect (fn [] (load)) [])
  nil)

(defnc DraftPage [{:keys [source load!]}]
  (let [handle (r/use-form {:values source})
        field (r/use-field handle :note)]
    (Element {:tag "div"} (DraftLoader {:load #(load! handle)}) (str (:value field)))))

(deftest mount-drafts-survive-unchanged-defaults
  (doseq [load! [#(r/set-values! % {:note "draft"}) #(r/reset-form! % {:note "draft"})]]
    (let [source (atom {:note "default"})
          view (render (DraftPage {:source source :load! load!}))]
      (is (= "draft" (text view)))
      (act (fn [] (reset! source {:note "updated"}) js/undefined))
      (is (= "updated" (text view))))))

(deftest source-changes-keep-programmatic-keys
  (let [source (atom {:a 1 :gone true})
        h (current (renderHook #(r/use-form {:values source})))]
    (r/set-values! h {:a 1 :gone true :b 2})
    (reset! source {:a 2})
    (is (= {:a 2 :b 2} (:values @(r/form-atom h))))))

(deftest blur-results-survive-edits-to-other-fields
  (async done
    (let [resolve (atom nil)
          pending (js/Promise. (fn [ok _] (reset! resolve ok)))
          h (current (renderHook #(r/use-form {:values {:user "taken" :email ""}
                                               :validate-on :blur
                                               :validate (fn [_] pending)})))
          user (renderHook #(r/use-field h :user))
          email (current (renderHook #(r/use-field h :email)))]
      (act (fn [] ((:onBlur (current user)) nil) js/undefined))
      (act (fn [] ((:onChange email) #js {:target #js {:value "a"}}) js/undefined))
      (@resolve {:user "taken"})
      (-> (js/Promise. (fn [ok] (js/setTimeout ok 0)))
          (.then (fn [] (is (= {:user "taken"} (:errors @(r/form-atom h))))))
          (.catch (fn [e] (is false (str e))))
          (.finally done)))))

(deftest submitted-tracks-user-edits-only
  (async done
    (let [source (atom {:name "a"})
          action (atom nil)
          h (current (renderHook #(r/use-form {:values source :on-submit (fn [v] (@action v))})))
          field (current (renderHook #(r/use-field h :name)))
          submitted? #(:submitted? @(r/form-atom h))]
      (reset! action (fn [v] (reset! source (assoc v :id 7))))
      (-> (submit h)
          (.then (fn []
                   (is (true? (submitted?)))
                   (is (= {:name "a" :id 7} (:values @(r/form-atom h))))
                   (reset! action (fn [_] (r/set-values! h {:name ""})))
                   (submit h)))
          (.then (fn []
                   (is (true? (submitted?)))
                   (reset! action (fn [_] ((:onChange field) #js {:target #js {:value "typed"}})))
                   (submit h)))
          (.then (fn []
                   (is (false? (submitted?)))
                   (is (false? (:submitting? @(r/form-atom h))))
                   (reset! action (fn [_] nil))
                   (submit h)))
          (.then (fn [] (is (true? (submitted?)))))
          (.catch (fn [e] (is false (str e))))
          (.finally done)))))

(deftest submit-surfaces-missing-fields-and-ignores-nil-errors
  (async done
    (let [calls (atom 0)
          errors (atom {:name "required"})
          h (current (renderHook #(r/use-form {:values {}
                                               :validate (fn [_] @errors)
                                               :on-submit (fn [_] (swap! calls inc))})))]
      (-> (submit h)
          (.then (fn []
                   (let [field (renderHook #(r/use-field h :name))]
                     (is (= "required" (:error (current field))))
                     (.unmount field))
                   (is (zero? @calls))
                   (reset! errors {:name nil})
                   (submit h)))
          (.then (fn [] (is (= 1 @calls))))
          (.catch (fn [e] (is false (str e))))
          (.finally done)))))

(deftest reset-cancels-not-yet-dispatched-submissions
  (async done
    (let [sent (atom [])
          h (current (renderHook #(r/use-form {:values {:id 1}
                                               :validate (fn [_] (js/Promise.resolve {}))
                                               :on-submit (fn [v] (swap! sent conj v))})))
          pending (submit h)]
      (r/reset-form! h {:id 2})
      (-> pending
          (.then (fn []
                   (is (empty? @sent))
                   (is (nil? (:submit-error @(r/form-atom h))))
                   (is (false? (:submitting? @(r/form-atom h))))
                   (is (false? (:submitted? @(r/form-atom h))))))
          (.catch (fn [e] (is false (str e))))
          (.finally done)))))

(deftest submits-without-async-validation-always-send
  (async done
    (let [runs (for [validate [nil (fn [_] nil)]
                     after [r/reset-form! #(r/set-values! % {:msg ""})]]
                 (let [sent (atom [])
                       h (current (renderHook #(r/use-form {:values {:msg "hi"}
                                                            :validate validate
                                                            :on-submit (fn [v] (swap! sent conj v))})))
                       pending (submit h)]
                   (after h)
                   (.then pending (fn []
                                    (is (= [{:msg "hi"}] @sent))
                                    (is (nil? (:submit-error @(r/form-atom h))))
                                    (is (false? (:submitting? @(r/form-atom h))))))))]
      (-> (js/Promise.all (into-array runs))
          (.catch (fn [e] (is false (str e))))
          (.finally done)))))

(deftest background-updates-do-not-cancel-a-validating-submit
  (async done
    (let [runs (for [update! [(fn [source _] (reset! source {:id 2 :server true}))
                              (fn [_ h] (r/set-values! h {:id 2}))]]
                 (let [sent (atom [])
                       source (atom {:id 1})
                       h (current (renderHook #(r/use-form {:values source
                                                            :validate (fn [_] (js/Promise.resolve {}))
                                                            :on-submit (fn [v] (swap! sent conj v))})))
                       pending (submit h)]
                   (update! source h)
                   (.then pending (fn []
                                    (is (= [{:id 1}] @sent))
                                    (is (= 2 (:id (:values @(r/form-atom h)))))
                                    (is (nil? (:submit-error @(r/form-atom h))))
                                    (is (true? (:submitted? @(r/form-atom h))))))))]
      (-> (js/Promise.all (into-array runs))
          (.catch (fn [e] (is false (str e))))
          (.finally done)))))

(deftest reverted-edits-still-count-as-submitted
  (async done
    (let [source (atom {:a "1"})
          h (current (renderHook #(r/use-form {:values source
                                               :validate (fn [_] (js/Promise.resolve {}))
                                               :on-submit (fn [v] (reset! source (assoc v :id 7)))})))
          field (current (renderHook #(r/use-field h :a)))
          pending (submit h)]
      (change field "2")
      (change field "1")
      (-> pending
          (.then (fn []
                   (is (= {:a "1" :id 7} @source))
                   (is (true? (:submitted? @(r/form-atom h))))))
          (.catch (fn [e] (is false (str e))))
          (.finally done)))))

(deftest blur-errors-apply-to-nan-values
  (async done
    (let [h (current (renderHook #(r/use-form {:values {:age js/NaN} :validate-on :blur
                                               :validate (fn [_] {:age "Enter a number"})})))
          field (current (renderHook #(r/use-field h :age)))]
      (act (fn [] ((:onBlur field) nil) js/undefined))
      (-> (js/Promise. (fn [ok] (js/setTimeout ok 0)))
          (.then (fn [] (is (= {:age "Enter a number"} (:errors @(r/form-atom h))))))
          (.catch (fn [e] (is false (str e))))
          (.finally done)))))

(defn- promised [v] (js/Promise.resolve v))
(defn- thenable [v] #js {:then (fn [ok] (js/queueMicrotask #(ok v)))})

(defn- form-case [opts act]
  (let [sent (atom [])
        h (current (renderHook #(r/use-form (assoc opts :on-submit (fn [v] (swap! sent conj v))))))
        field (fn [k] (current (renderHook #(r/use-field h k))))]
    (act {:h h :a (field :a) :b (field :b)})
    (js/Promise. (fn [ok]
                   (js/setTimeout #(let [state @(r/form-atom h)]
                                     (ok (assoc state :sent @sent
                                                :error-type (:type (ex-data (:submit-error state))))))
                                  0)))))

(defn- check-forms [done cases]
  (-> (js/Promise.all
        (into-array (for [[label opts act expected] cases]
                      (.then (form-case opts act)
                             (fn [state] (is (= expected (select-keys state (keys expected))) label))))))
      (.catch (fn [e] (is false (str e))))
      (.finally done)))

(deftest validators-without-errors-allow-submit
  (async done
    (check-forms done
      (for [result [nil false js/undefined {} {:a nil}]
            wrap [identity promised]]
        [(str "result " (pr-str result))
         {:values {:a "1"} :validate (fn [_] (wrap result))}
         #(submit (:h %))
         {:sent [{:a "1"}] :submit-error nil :submitted? true}]))))

(deftest sync-blur-results-survive-later-value-changes
  (async done
    (let [required (fn [{:keys [a]}] (when (= "" (.trim a)) {:a "Required"}))
          blur-and-trim (fn [typed]
                          (fn [{:keys [h a]}]
                            (r/set-errors! h {:a "old"})
                            (change a typed)
                            ((:onBlur a) nil)
                            (r/set-values! h {:a (.trim typed)})))]
      (check-forms done
        [["blank" {:values {:a ""} :validate-on :blur :validate required}
          (blur-and-trim " ") {:values {:a ""} :errors {:a "Required"}}]
         ["valid" {:values {:a ""} :validate-on :blur :validate required}
          (blur-and-trim " ada ") {:values {:a "ada"} :errors {:a nil}}]]))))

(deftest stopped-submits-keep-errors-for-unchanged-fields
  (async done
    (check-forms done
      [["edit b" {:values {:a "" :b ""}
                  :validate (fn [_] (promised {:a "Required" :b "Required"}))}
        #(do (submit (:h %)) (change (:b %) "x"))
        {:sent [] :errors {:a "Required"} :submitting? false}]])))

(deftest only-user-edits-made-during-a-submit-stop-it
  (async done
    (let [opts {:values {:a "1" :b "1"} :validate (fn [_] (promised nil))}
          sent {:sent [{:a "1" :b "1"}] :submit-error nil :submitted? true}]
      (check-forms done
        [["reverted edit, then set-values!" opts
          #(do (submit (:h %)) (change (:a %) "2") (change (:a %) "1")
               (r/set-values! (:h %) {:a "9" :b "1"}))
          sent]
         ["edit before the submit" opts
          #(do (change (:a %) "2") (r/set-values! (:h %) {:a "1" :b "1"}) (submit (:h %)))
          sent]
         ["edit to a, set-values! on b" opts
          #(do (submit (:h %)) (change (:a %) "2") (r/set-values! (:h %) {:a "2" :b "9"}))
          {:sent [] :submitted? false :error-type :cljs.react.form/values-changed}]]))))

(deftest thenable-validators-are-async
  (async done
    (let [opts {:values {:a "1"} :validate (fn [_] (thenable nil))}]
      (check-forms done
        [["no change" opts #(submit (:h %)) {:sent [{:a "1"}] :submitted? true :validating? false}]
         ["edit" opts #(do (submit (:h %)) (change (:a %) "2"))
          {:sent [] :submitting? false :error-type :cljs.react.form/values-changed}]
         ["reset" opts #(do (submit (:h %)) (is (:validating? @(r/form-atom (:h %)))) (r/reset-form! (:h %)))
          {:sent [] :submit-error nil}]]))))

(deftest thenable-blur-results-follow-the-blurred-value
  (async done
    (let [opts {:values {:a "1"} :validate-on :blur :validate (fn [_] (thenable {:a "Taken"}))}]
      (check-forms done
        [["no change" opts #((:onBlur (:a %)) nil) {:errors {:a "Taken"} :validating? false}]
         ["edit" opts #(do ((:onBlur (:a %)) nil) (change (:a %) "2"))
          {:errors {} :validating? false}]]))))

(deftest stopped-submits-keep-newer-blur-errors
  (async done
    (-> (js/Promise.all
          (into-array
            (for [wrap [identity promised]
                  submit-errors [nil {:name "Taken"}]]
              (let [resolve-submit (atom nil)
                    check (js/Promise. (fn [ok] (reset! resolve-submit ok)))
                    h (current (renderHook #(r/use-form {:values {:name "cj"} :validate-on :blur
                                                         :validate (fn [{:keys [name]}]
                                                                     (if (= "" name)
                                                                       (wrap {:name "Required"})
                                                                       check))})))
                    field (current (renderHook #(r/use-field h :name)))
                    pending (submit h)]
                (change field "")
                ((:onBlur field) nil)
                (-> (js/Promise. (fn [ok] (js/setTimeout ok 0)))
                    (.then (fn []
                             (is (= {:name "Required"} (:errors @(r/form-atom h))))
                             (@resolve-submit submit-errors)
                             pending))
                    (.then (fn []
                             (let [{:keys [errors submit-error submitting?]} @(r/form-atom h)]
                               (is (= {:name "Required"} errors))
                               (is (false? submitting?))
                               (is (= :cljs.react.form/values-changed
                                      (:type (ex-data submit-error))))))))))))
        (.catch (fn [e] (is false (str e))))
        (.finally done))))

(deftest edit-field-counts-as-a-user-edit
  (async done
    (check-forms done
      [["after a submit" {:values {:a "1" :b "1"}}
        #(do (submit (:h %)) (r/edit-field! (:h %) :a 2))
        {:sent [{:a "1" :b "1"}] :values {:a 2 :b "1"} :dirty #{:a} :submitted? false}]
       ["during async validation" {:values {:a "1"} :validate (fn [_] (promised nil))}
        #(do (submit (:h %)) (r/edit-field! (:h %) :a 2))
        {:sent [] :values {:a 2} :error-type :cljs.react.form/values-changed}]])))

(deftest defaults-follow-a-source-that-normalizes-itself
  (let [source (atom {:n ""})]
    (add-watch source :trim (fn [_ _ _ {:keys [n]}]
                              (when (not= n (.trim n)) (reset! source {:n (.trim n)}))))
    (let [h (current (renderHook #(r/use-form {:values source})))]
      (reset! source {:n " a "})
      (is (= {:n "a"} @source (:values @(r/form-atom h)))))))

(deftest edited-values-must-be-validated-again-before-dispatch
  (async done
    (let [sent (atom [])
          h (current (renderHook #(r/use-form {:values {:id 1}
                                               :validate (fn [_] (js/Promise.resolve {}))
                                               :on-submit (fn [v] (swap! sent conj v))})))
          field (current (renderHook #(r/use-field h :id)))
          pending (submit h)]
      (change field 2)
      (-> pending
          (.then (fn []
                   (is (empty? @sent))
                   (is (false? (:submitting? @(r/form-atom h))))
                   (is (= :cljs.react.form/values-changed
                          (:type (ex-data (:submit-error @(r/form-atom h))))))
                   (submit h)))
          (.then (fn []
                   (is (= [{:id 2}] @sent))
                   (is (nil? (:submit-error @(r/form-atom h))))))
          (.catch (fn [e] (is false (str e))))
          (.finally done)))))

(deftest old-blurs-cannot-replace-newer-values-or-submit-results
  (async done
    (let [resolve (atom nil)
          pending (js/Promise. (fn [ok _] (reset! resolve ok)))
          calls (atom 0)
          h (current (renderHook #(r/use-form {:values {:name "a"} :validate-on :blur
                                               :validate (fn [_] (when (< (swap! calls inc) 3) pending))})))
          view (renderHook #(r/use-field h :name))
          field (current view)]
      (.unmount view)
      ((:onBlur field) nil)
      ((:onChange field) #js {:target #js {:value "b"}})
      ((:onBlur field) nil)
      (-> (submit h)
          (.then (fn [] (@resolve {:name "obsolete"}) pending))
          (.then (fn []
                   (is (empty? (:errors @(r/form-atom h))))
                   (is (false? (:validating? @(r/form-atom h))))
                   ((:onChange field) #js {:target #js {:value "c"}})
                   (is (false? (:submitted? @(r/form-atom h))))))
          (.catch (fn [e] (is false (str e))))
          (.finally done)))))
