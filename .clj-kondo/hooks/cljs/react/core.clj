(ns hooks.cljs.react.core
  (:require [clj-kondo.hooks-api :as api]))

(defn defnc
  "Hook: defnc generates a React component wrapper that accepts (), (props),
  or (props & children). The wrapper's arg-vec is the props destructure.
  Emit a 2-arity defn — () and ([props & _children]) — so clj-kondo recognizes
  every call shape demos and tests actually use."
  [{:keys [node]}]
  (let [[_defnc name & args] (:children node)
        [arg-vec & body] (if (api/keyword-node? (first args))
                           (rest args)
                           args)
        arg-children (:children arg-vec)
        first-arg (if (seq arg-children)
                    (first arg-children)
                    (api/token-node '_props))
        ;; 0-arity: wrap body in (let [first-arg nil] body) so any names
        ;; introduced by destructuring still resolve during linting.
        arity-0 (api/list-node
                  (list (api/vector-node [])
                        (api/list-node
                          (list*
                            (api/token-node 'let)
                            (api/vector-node [first-arg (api/token-node 'nil)])
                            body))))
        ;; 1+ arity: variadic — props plus zero or more children.
        arity-n (api/list-node
                  (list*
                    (api/vector-node
                      [first-arg
                       (api/token-node '&)
                       (api/token-node '_children)])
                    body))
        new-node (api/list-node
                   (list (api/token-node 'defn)
                         name
                         arity-0
                         arity-n))]
    {:node new-node}))
