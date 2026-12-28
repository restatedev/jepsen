; Copyright (c) 2023-2026 - Restate Software, Inc., Restate GmbH
;
; This file is part of the Restate Jepsen test suite,
; which is released under the MIT license.
;
; You can find a copy of the license in file LICENSE in the root
; directory of this repository or package, or at
; https://github.com/restatedev/jepsen/blob/main/LICENSE

(ns restate.jepsen.vo-exclusive
  "Virtual Object strict mutual-exclusion and monotonic-counter workload backed by an
  external append-only Witness service.

  Catches bugs invisible to idempotent Set/Register workloads:
    1. Dual-leader concurrent Virtual Object execution (Witness /enter overlap on distinct
       invocation IDs for the same VO key).
    2. Lost acknowledged increments or duplicate sequence numbers across failovers/partitions.
    3. Post-heal node unavailability (via all-nodes-ok-after-final-heal)."
  (:require
   [cheshire.core :as json]
   [clj-commons.slingshot :refer [try+]]
   [clojure.tools.logging :refer [info]]
   [hato.client :as hc]
   [jepsen
    [checker :as checker]
    [client :as client]
    [generator :as gen]
    [util :as util]]
   [restate
    [http :as hu]
    [util :as u]]
   [restate.jepsen.checker.tail-ok :refer [all-nodes-ok-after-final-heal]]
   [restate.jepsen.common :refer [with-retry]]))

(defn witness-url [test]
  (get-in test [:cluster-manifest :fault_plane :witness_url]))

(defn fetch-witness-report
  "Fetches the external Witness report JSON map, or nil if no witness URL is configured."
  [test]
  (when-let [base (witness-url test)]
    (let [res (hc/get (str base "/report")
                      {:http-client hu/client
                       :timeout 5000
                       :throw-exceptions? false})]
      (when (= 200 (:status res))
        (json/parse-string (:body res) true)))))

(defn- inc-gen [prefix start]
  (map (fn [i] {:type :invoke :f :increment :value (str prefix "-" i)})
       (iterate inc start)))

(defn- read-gen []
  (repeat {:type :invoke :f :read :value nil}))

(defrecord ExclusiveCounterClient [key opts]
  client/Client

  (open! [this test node]
    (assoc this
           :node (str "n" (inc (.indexOf (:nodes test) node)))
           :ingress-url (u/ingress-url node opts)
           :defaults (hu/defaults hu/client)))

  (setup! [this _test]
    (info "Using ExclusiveCounter URL" (str (:ingress-url this) "/restate/call/ExclusiveCounter/" key))
    (util/await-fn
     (fn []
       (->> (with-retry
              #(hc/post (str (:ingress-url this) "/restate/call/ExclusiveCounter/" key "/get")
                        (:defaults this)))
            :status
            (= 200)))))

  (invoke! [this _test op]
    (try+
     (case (:f op)
       :read
       (let [res (hc/post (str (:ingress-url this) "/restate/call/ExclusiveCounter/" key "/get")
                          (:defaults this))
             val (json/parse-string (:body res))]
         (assoc op :type :ok :value val :node (:node this)))

       :increment
       (let [res (hc/post (str (:ingress-url this) "/restate/call/ExclusiveCounter/" key "/increment")
                          (merge (:defaults this)
                                 {:body (json/generate-string (:value op))}))
             parsed (json/parse-string (:body res) true)]
         (assoc op :type :ok :value parsed :node (:node this))))

     (catch [:status 404] {} (assoc op :type :fail :error :not-found :node (:node this)))
     (catch java.net.ConnectException {} (assoc op :type :fail :error :connect :node (:node this)))
     (catch [:status 500] {} (assoc op :type :info :error :server-internal :node (:node this)))
     (catch java.net.http.HttpTimeoutException {} (assoc op :type :info :error :timeout :node (:node this)))
     (catch Object {} (assoc op :type :info :error :unhandled-exception :node (:node this)))))

  (teardown! [_ _test])
  (close! [_ _test]))

(defn- linearizable-monotonic-violations
  "Checks real-time monotonicity across ALL completed :increment and :read operations:
  any operation invoked after an earlier completed op returned seq V must never observe a
  value < V (and for an increment, its :before must be >= V). Also checks that no completed
  op observes an impossible future value beyond total started/completed increments."
  [history]
  (let [;; Track invoke index per process to map each completion back to its invocation time.
        {:keys [invokes]}
        (reduce (fn [{:keys [invokes open] :as acc} [idx op]]
                  (let [p (:process op)]
                    (cond
                      (= :invoke (:type op))
                      (assoc-in acc [:open p] idx)

                      (#{:ok :fail :info} (:type op))
                      (let [inv-idx (get open p idx)]
                        (-> acc
                            (assoc-in [:invokes idx] inv-idx)
                            (update :open dissoc p)))

                      :else acc)))
                {:invokes {} :open {}}
                (map-indexed vector history))
        ;; Collect completed observations: {:invoke-idx i :complete-idx c :f f :obs-min :obs-max}
        obs (->> (map-indexed vector history)
                 (keep (fn [[c-idx op]]
                         (when (= :ok (:type op))
                           (let [inv-idx (get invokes c-idx c-idx)]
                             (case (:f op)
                               :increment
                               (let [{:keys [before after]} (:value op)]
                                 (when (and (number? before) (number? after))
                                   {:invoke-idx inv-idx :complete-idx c-idx :f :increment
                                    :before before :after after :op op}))
                               :read
                               (when (number? (:value op))
                                 {:invoke-idx inv-idx :complete-idx c-idx :f :read
                                  :val (:value op) :op op})
                               nil)))))
                 vec)
        total-inc-invokes (count (filter #(and (= :invoke (:type %)) (= :increment (:f %))) history))
        max-observed (if (seq obs)
                       (apply max (map #(or (:after %) (:val %) 0) obs))
                       0)
        ;; Check every completed op against the highest value completed BEFORE its invocation.
        regressions
        (for [cur obs
              :let [prior-max (->> obs
                                   (filter #(< (:complete-idx %) (:invoke-idx cur)))
                                   (map #(or (:after %) (:val %) 0))
                                   (reduce max 0))
                    observed (if (= :increment (:f cur)) (:before cur) (:val cur))]
              :when (< observed prior-max)]
          {:op-type (:f cur)
           :observed observed
           :prior-completed-max prior-max
           :complete-idx (:complete-idx cur)})
        impossible-jump? (and (pos? total-inc-invokes)
                              (> max-observed total-inc-invokes))]
    {:regressions (vec regressions)
     :impossible-jump? impossible-jump?
     :max-observed max-observed
     :total-increment-invokes total-inc-invokes}))

(defn analyze-vo-exclusive
  "Pure analyzer for Virtual Object mutual-exclusion and linearizable monotonic-counter invariants."
  [history witness-report]
  (let [ok-incs (filter #(and (= :ok (:type %)) (= :increment (:f %))) history)
        ok-reads (filter #(and (= :ok (:type %)) (= :read (:f %))) history)
        bad-step (filter (fn [op]
                           (let [{:keys [before after]} (:value op)]
                             (or (not (number? before))
                                 (not (number? after))
                                 (not= after (inc before)))))
                         ok-incs)
        after-vals (map #(get-in % [:value :after]) ok-incs)
        dup-seqs (->> (frequencies after-vals)
                      (filter (fn [[_ cnt]] (> cnt 1)))
                      (into {}))
        max-ack-seq (if (seq after-vals) (apply max after-vals) 0)
        final-read-seq (when (seq ok-reads) (:value (last ok-reads)))
        lost-ack? (and (pos? max-ack-seq)
                       (or (nil? final-read-seq)
                           (< final-read-seq max-ack-seq)))
        {:keys [regressions impossible-jump? max-observed total-increment-invokes]}
        (linearizable-monotonic-violations history)
        overlaps (vec (:overlaps witness-report))
        total-enters (:total_enters witness-report 0)
        errors (cond-> []
                 (nil? witness-report)
                 (conj :missing-witness-report)

                 (and witness-report (<= total-enters 0))
                 (conj :witness-observed-zero-enters)

                 (seq overlaps)
                 (conj {:error :concurrent-vo-overlap :count (count overlaps) :sample (take 5 overlaps)})

                 (empty? ok-incs)
                 (conj :no-acknowledged-increments)

                 (seq bad-step)
                 (conj {:error :non-unit-increment :count (count bad-step)})

                 (seq dup-seqs)
                 (conj {:error :duplicate-acknowledged-seq :duplicates dup-seqs})

                 (seq regressions)
                 (conj {:error :monotonic-regression :count (count regressions) :sample (take 5 regressions)})

                 impossible-jump?
                 (conj {:error :impossible-sequence-jump
                        :max-observed max-observed
                        :total-increment-invokes total-increment-invokes})

                 lost-ack?
                 (conj {:error :lost-acknowledged-increment
                        :max-acknowledged-seq max-ack-seq
                        :final-read-seq final-read-seq}))]
    {:valid? (empty? errors)
     :acknowledged-increments (count ok-incs)
     :ok-reads (count ok-reads)
     :max-acknowledged-seq max-ack-seq
     :final-read-seq final-read-seq
     :monotonic-regressions regressions
     :witness-total-enters total-enters
     :witness-total-exits (:total_exits witness-report 0)
     :witness-overlaps overlaps
     :duplicate-seqs dup-seqs
     :errors errors}))

(defn vo-exclusive-checker []
  (reify checker/Checker
    (check [_this test history _opts]
      (analyze-vo-exclusive history (fetch-witness-report test)))))

(defn workload
  "Virtual Object mutual-exclusion & monotonic-counter workload."
  [opts]
  (let [vo-key (str "jepsen-vo-" (:unique-id opts "default"))]
    {:client               (ExclusiveCounterClient. vo-key opts)
     :checker              (checker/compose {:vo-exclusive (vo-exclusive-checker)
                                             :heal (all-nodes-ok-after-final-heal)})
     :generator            (gen/reserve 3 (read-gen) (inc-gen "pre" 0))
     :post-heal-generator  (gen/reserve 3 (read-gen) (inc-gen "post" 10000000))
     :final-read-generator (read-gen)
     :uses-backends        #{:witness}
     :heal-time            10
     :workload-opts
     {:additional-env
      {:RUST_LOG (str "restate=info,slog=info,info"
                      ",restate_admin::cluster_controller=debug"
                      ",restate_worker::partition=debug"
                      ",restate_worker::partition_processor_manager=debug"
                      ",restate_bifrost::providers::replicated_loglet=debug"
                      ",restate_node::failure_detector=debug")}}}))
