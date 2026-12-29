(ns hooks.cljs.react.sx
  (:require [clj-kondo.hooks-api :as api]))

(defn defstyle
  "Hook: defstyle defs a StaticStyle built from an sx map.

  Rewriting to `(def name <sx>)` would be simpler but wrong — clj-kondo would
  then infer the var AS the map and flag `@style` as a deref of a map. Wrapping
  the map in a call, exactly as the macro does, keeps the sx map analyzed while
  leaving the var's type opaque."
  [{:keys [node]}]
  (let [[_defstyle name & args] (:children node)
        sx      (last args)
        leading (butlast args)]
    {:node (api/list-node
             (concat [(api/token-node 'def) name]
                     leading
                     [(api/list-node
                        [(api/token-node 'cljs.react.sx.sheet/static-style)
                         sx])]))}))
