(ns cljs.react.db
  "Global state via a single Clojure atom held in React context. `DBProvider`
  installs the atom; `use-db` subscribes to all or part of it with per-path
  fan-out.

  Re-exported from `cljs.react.core`; prefer that namespace in consumer code."
  (:require
   ["react" :as react]
   [cljs.react.hook :as hook]))

(declare ^:no-doc Cursor)

(defn- swap-cursor! [^Cursor cursor update-fn]
  (let [new-val (volatile! nil)
        path (.-path cursor)]
    (swap! (.-atom cursor)
           (fn [s]
             (let [nv (update-fn (if (seq path) (get-in s path) s))]
               (vreset! new-val nv)
               (if (seq path) (assoc-in s path nv) nv))))
    @new-val))

(deftype ^:no-doc Cursor [atom path]
  IDeref
  (-deref [_] (if (seq path) (get-in @atom path) @atom))

  IReset
  (-reset! [_ v]
    (if (seq path)
      (swap! atom assoc-in path v)
      (reset! atom v))
    v)

  ISwap
  (-swap! [cursor f]         (swap-cursor! cursor f))
  (-swap! [cursor f a]       (swap-cursor! cursor #(f % a)))
  (-swap! [cursor f a b]     (swap-cursor! cursor #(f % a b)))
  (-swap! [cursor f a b xs]  (swap-cursor! cursor #(apply f % a b xs)))

  IWatchable
  (-notify-watches [_ _ _]
    (throw (ex-info
             "Cursor does not support -notify-watches directly; use swap!/reset! which propagate through the underlying atom's watches."
             {:type ::notify-watches-unsupported})))
  (-add-watch [cursor k f]
    (add-watch (.-atom cursor) [::cursor k cursor]
      (fn [_ _ old-state new-state]
        (let [path    (.-path cursor)
              old-val (if (seq path) (get-in old-state path) old-state)
              new-val (if (seq path) (get-in new-state path) new-state)]
          (when (not= old-val new-val)
            (f k cursor old-val new-val))))))
  (-remove-watch [cursor k]
    (remove-watch (.-atom cursor) [::cursor k cursor]))

  ;; Two cursors are equal when they read/write the same slot: same underlying
  ;; atom (by identity) and same path (by `=`). This lets cursors compare equal
  ;; across renders and across components — `use-db` memoizes per-render, but
  ;; consumers that pass a cursor down or rebuild one elsewhere still see `=`.
  IEquiv
  (-equiv [_ other]
    (and (instance? Cursor other)
         (identical? atom (.-atom ^Cursor other))
         (= path (.-path ^Cursor other))))

  IHash
  (-hash [_] (hash [(goog/getUid atom) path])))

;; defonce so hot-reload preserves context identity — otherwise existing
;; <Provider> instances and their consumers would orphan on every reload.
(defonce ^:private db-context (react/createContext nil))

;; Shared sentinel for the 0-arity root cursor — avoids allocating a fresh `[]`
;; per call. cljs-deps still sees `=` between renders, but using one canonical
;; instance also keeps hash + identity stable for any downstream consumer.
(def ^:private root-path [])

(defn- db-provider-inner
  [^js props]
  (let [value (.-value props)
        children (.-children props)
        db-ref (hook/use-ref nil)
        _ (when (nil? @db-ref)
            (reset! db-ref (if (satisfies? IDeref value) value (atom value))))
        db @db-ref]
    (react/createElement
      (.-Provider db-context)
      #js {:value db}
      children)))

(defn DBProvider
  "Provide a database context for child components.

  Props map (all keys optional):
    :value - the db. Accepts either:
             • an atom (or any IDeref+IReset+ISwap+IWatchable) — used as-is so
               the caller owns it and can watch/snapshot it from outside React
             • a plain CLJS value — atom-ified internally on first render
             • omitted/nil — defaults to (atom {})
             Captured once on mount; later re-renders with a different :value
             do not replace the running atom.

  Usage:
    (DBProvider {} child)                          ; defaults to (atom {})
    (DBProvider {:value {:user nil}} child)        ; plain value, atom-ified
    (DBProvider {:value my-atom} child)            ; caller-owned atom"
  [{:keys [value key]} & children]
  (apply react/createElement
         db-provider-inner
         #js {:key (if (nil? key) js/undefined key)
              :value (if (nil? value) {} value)}
         children))

(defn use-db
  "Subscribe to the db. Returns a Cursor (deref / reset! / swap!) that re-renders
  only when the value at `path` changes.

  0-arity: root cursor — `@cursor` is the whole db; `reset!`/`swap!` replace
  the root value. 1-arity: cursor scoped to a vector path; an empty vector is
  equivalent to the 0-arity root cursor.

  Path must be a vector. Non-vector paths are rejected with ex-info
  `:type ::invalid-cursor-path`.

  Cursor identity is memoized on `path` — calling `use-db` with the same path
  across renders returns the same Cursor (safe in use-effect / use-memo deps).
  Calling with a different path returns a different Cursor."
  ([] (use-db root-path))
  ([path]
   (when-not (vector? path)
     (throw (ex-info (str "use-db: path must be a vector (got "
                          (pr-str path) ")")
                     {:type ::invalid-cursor-path :got path})))
   (let [atom    (or (hook/use-context db-context)
                     (throw (ex-info
                              "use-db called outside a DBProvider — wrap your tree in (DBProvider {:value ...} ...)"
                              {:type ::no-provider})))
         ;; Avoid `(seq path)` inside the per-call closures below — on a
         ;; PersistentVector, seq allocates a ChunkedSeq each call, which
         ;; use-selector invokes multiple times per render. `count` is O(1)
         ;; on a vector and allocation-free.
         pathed? (pos? (count path))]
     ;; use-selector is called for its subscription side-effect: it wires the
     ;; component up to re-render when the value at `path` changes. We discard
     ;; the returned snapshot — callers read through the Cursor instead.
     (hook/use-selector atom
                        (fn [o n]
                          (if pathed?
                            (not= (get-in o path) (get-in n path))
                            (not= o n)))
                        (fn [s] (if pathed? (get-in s path) s))
                        [path])
     (hook/use-memo (fn [] (Cursor. atom path)) [path]))))
