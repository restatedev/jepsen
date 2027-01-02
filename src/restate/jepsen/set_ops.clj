; Copyright (c) 2023-2026 - Restate Software, Inc., Restate GmbH
;
; This file is part of the Restate Jepsen test suite,
; which is released under the MIT license.
;
; You can find a copy of the license in file LICENSE in the root
; directory of this repository or package, or at
; https://github.com/restatedev/jepsen/blob/main/LICENSE

(ns restate.jepsen.set-ops)

(defn w
  "Pure generator of unique integer set additions starting at `start` (default 0).
  Use disjoint starting offsets across generator phases (e.g. post-heal) so a
  re-added element can never reset jepsen.checker/set-full tracking and hide lost writes."
  ([] (w 0))
  ([start]
   (->> (iterate inc start)
        (map (fn [x] {:type :invoke, :f :add, :value x})))))

(defn r
  []
  {:type :invoke, :f :read, :value nil})
