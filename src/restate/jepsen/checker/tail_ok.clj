; Copyright (c) 2023-2026 - Restate Software, Inc., Restate GmbH
;
; This file is part of the Restate Jepsen test suite,
; which is released under the MIT license.
;
; You can find a copy of the license in file LICENSE in the root
; directory of this repository or package, or at
; https://github.com/restatedev/jepsen/blob/main/LICENSE

(ns restate.jepsen.checker.tail-ok
  "Liveness checker verifying that every expected node ends the test with successful
  operations after the final nemesis heal."
  (:require
   [jepsen.checker :as checker]
   [restate.util :as u]))

(defn latest-nemesis-stop [history]
  (->> history
       (filter #(and (= :nemesis (:process %))
                     (= :stop (:f %))))
       last))

(defn events-after [history event]
  (if (nil? event)
    history
    (rest (drop-while #(not= % event) history))))

(defn- client-completions [events]
  (filter #(and (not= :nemesis (:process %))
                (#{:ok :fail :info} (:type %)))
          events))

(defn last-n-events-per-node [history n]
  (->> (client-completions history)
       (group-by :node)
       (map (fn [[node events]]
              [node (take-last n events)]))))

;; Availability failures include any indeterminate (:info) error as well as definite
;; transport/deployment failures (:fail with :connect or :not-found). CAS contention
;; (:fail with :precondition-failed) is expected under concurrency and not an outage.
(def ^:private availability-fail-errors #{:connect :not-found :unhandled-exception :server-internal :timeout})

(defn- availability-error? [event]
  (or (and (= :info (:type event))
           (or (contains? event :error)
               (contains? event :exception)
               (nil? (:value event))))
      (and (= :fail (:type event))
           (contains? availability-fail-errors (:error event)))))

;; A healed node can still see an occasional error, such as a write the backend throttled
;; through all its retries. Only repeated availability errors among a node's last events
;; or a complete absence of successful responses count as the node not having recovered.
(def ^:private max-tail-errors 1)

(defn- authoritative-response?
  "A response proving the node is alive and processing requests: either :ok or an
  authoritative CAS contention response (:fail :precondition-failed)."
  [event]
  (or (= :ok (:type event))
      (and (= :fail (:type event))
           (= :precondition-failed (:error event)))))

(defn- unrecovered? [events]
  (or (empty? events)
      (not (some authoritative-response? events))
      (> (count (filter availability-error? events)) max-tail-errors)))

(defn- expected-node-names [test]
  (when (seq (:nodes test))
    (let [cnt (if (number? (:dedicated-service-nodes test))
                (u/restate-server-node-count test)
                (count (:nodes test)))]
      (mapv #(str "n" %) (range 1 (inc cnt))))))

(defn check-nodes
  ([history n] (check-nodes {} history n))
  ([test history n]
   (let [nemesis-stop (latest-nemesis-stop history)
         events-after-stop (events-after history nemesis-stop)
         by-node (into {} (last-n-events-per-node events-after-stop n))
         expected (expected-node-names test)
         target-nodes (if (seq expected)
                        expected
                        (filter some? (keys by-node)))]
     (->> target-nodes
          (filter (fn [node]
                    (unrecovered? (get by-node node []))))
          (into #{})))))

(defn- missing-final-read-after-last-write?
  "When a history contains acknowledged writes (:add or :increment) and reads (:read),
  returns true if no :ok :read was invoked after the last acknowledged write completed."
  [history]
  (let [indexed (vec (map-indexed vector history))
        last-write-idx (->> indexed
                            (filter (fn [[_ op]]
                                      (and (= :ok (:type op))
                                           (#{:add :increment} (:f op)))))
                            (map first)
                            last)
        has-reads? (some #(= :read (:f %)) history)]
    (when (and last-write-idx has-reads?)
      (let [ok-read-invoked-after?
            (loop [i (inc last-write-idx)
                   open-read-procs #{}]
              (if (>= i (count indexed))
                false
                (let [[_ op] (nth indexed i)
                      p (:process op)]
                  (cond
                    (and (= :invoke (:type op)) (= :read (:f op)))
                    (recur (inc i) (conj open-read-procs p))

                    (and (= :ok (:type op)) (= :read (:f op)) (contains? open-read-procs p))
                    true

                    (#{:ok :fail :info} (:type op))
                    (recur (inc i) (disj open-read-procs p))

                    :else
                    (recur (inc i) open-read-procs)))))]
        (not ok-read-invoked-after?)))))

(defn all-nodes-ok-after-final-heal
  "A liveness checker that fails if any expected node lacks successful (:ok) responses,
  has more than one availability error in its final events after the last nemesis heal,
  or (for read/write workloads) lacks a successful :read invoked after the last acknowledged write."
  []
  (reify checker/Checker
    (check [_this test history _opts]
      (let [tail-responses-per-node 5
            nemesis-stop (latest-nemesis-stop history)
            events-after-stop (events-after history nemesis-stop)
            by-node (into {} (last-n-events-per-node events-after-stop tail-responses-per-node))
            expected (expected-node-names test)
            unattributed (get by-node nil [])
            nodes-with-errors (check-nodes test history tail-responses-per-node)
            missing-final-read? (missing-final-read-after-last-write? history)]
        (cond
          (and (empty? expected) (empty? (client-completions events-after-stop)))
          {:valid? false
           :description "No client completions observed after the final nemesis heal"}

          (seq nodes-with-errors)
          {:valid? false
           :description (str "Node(s) failed post-heal recovery (missing :ok or >" max-tail-errors
                             " availability errors in last " tail-responses-per-node " completions)")
           :unattributed-error-count (count (filter availability-error? unattributed))
           :errors (mapv (fn [node]
                           {:node node
                            :last-events (get by-node node [])})
                         (sort nodes-with-errors))}

          missing-final-read?
          {:valid? false
           :description "No successful :read was invoked after the last acknowledged write completed"}

          :else
          {:valid? true})))))
