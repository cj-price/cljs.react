(ns cljs.react.exit-guard-test
  "Exit non-zero when a hung async test leaves Node with no pending work.
  The runner sets the real status when it finishes.")

(set! (.-exitCode js/process) 1)
