; Copyright (c) 2023-2026 - Restate Software, Inc., Restate GmbH
;
; This file is part of the Restate Jepsen test suite,
; which is released under the MIT license.
;
; You can find a copy of the license in file LICENSE in the root
; directory of this repository or package, or at
; https://github.com/restatedev/jepsen/blob/main/LICENSE

(ns restate.jepsen.idem-ingress
  "Idempotent HTTP ingress & durable ctx.run side-effect uniqueness workload.

  Fans out concurrent duplicate HTTP requests carrying the SAME `idempotency-key` across
  all Restate nodes under network/storage/service faults and checks via the external
  Witness service that:
    1. No `idempotency-key` ever spawns two distinct Restate invocation IDs.
    2. Every `:ok` response for a given `idempotency-key` returns the exact same
       `invocationId` and `effectSeq`.
    3. All nodes recover cleanly after the final heal."
  (:require
   [cheshire.core :as json]
   [clj-commons.slingshot :refer [try+]]
   [clojure.tools.logging :refer [info]]
   [hato.client :as hc]
   [jepsen
    [checker :as checker]
    [client :as client]
    [util :as util]]
   [restate
    [http :as hu]
    [util :as u]]
   [restate.jepsen.checker.tail-ok :refer [all-nodes-ok-after-final-heal]]
   [restate.jepsen.common :refer [with-retry]]
   [restate.jepsen.vo-exclusive :refer [fetch-witness-report]]))

(defn- idem-gen
  "Emits each idempotency key 3 times consecutively so concurrent workers race across nodes."
  [prefix start]
  (mapcat (fn [i]
            (let [k (str prefix "-" i)]
              (repeat 3 {:type :invoke :f :execute :value k})))
          (iterate inc start)))

(defrecord IdemIngressClient [opts]
  client/Client

  (open! [this test node]
    (assoc this
           :node (str "n" (inc (.indexOf (:nodes test) node)))
           :ingress-url (u/ingress-url node opts)
           :defaults (hu/defaults hu/client)))

  (setup! [this _test]
    (info "Using IdemWorker URL" (str (:ingress-url this) "/restate/call/IdemWorker/execute"))
    (util/await-fn
     (fn []
       (->> (with-retry
              #(hc/post (str (:ingress-url this) "/restate/call/Set/0/get")
                        (:defaults this)))
            :status
            (= 200)))))

  (invoke! [this _test op]
    (try+
     (case (:f op)
       :execute
       (let [op-id (:value op)
             res (hc/post (str (:ingress-url this) "/restate/call/IdemWorker/execute")
                          (-> (:defaults this)
                              (update :headers assoc "idempotency-key" op-id)
                              (assoc :body (json/generate-string op-id))))
             parsed (json/parse-string (:body res) true)]
         (assoc op :type :ok :requested-op-id op-id :value parsed :node (:node this))))

     (catch [:status 404] {} (assoc op :type :fail :error :not-found :node (:node this)))
     (catch java.net.ConnectException {} (assoc op :type :fail :error :connect :node (:node this)))
     (catch [:status 500] {} (assoc op :type :info :error :server-internal :node (:node this)))
     (catch java.net.http.HttpTimeoutException {} (assoc op :type :info :error :timeout :node (:node this)))
     (catch Object {} (assoc op :type :info :error :unhandled-exception :node (:node this)))))

  (teardown! [_ _test])
  (close! [_ _test]))

(defn analyze-idem-ingress
  "Pure analyzer for idempotency-key deduplication and Witness invocation reconciliation.
  Groups by the requested idempotency key (never trusting the returned opId), rejects any
  mismatched opId, reconciles every acknowledged (op-id, invocationId, effectSeq) against
  Witness ground truth, and flags unexpected repeated ctx.run executions when SDK crashes
  were not injected."
  ([history witness-report] (analyze-idem-ingress history witness-report {}))
  ([history witness-report {:keys [allow-ctx-run-retries?] :or {allow-ctx-run-retries? false}}]
   (let [ok-ops (filter #(and (= :ok (:type %)) (= :execute (:f %))) history)
         key-of (fn [op] (or (:requested-op-id op) (get-in op [:value :opId])))
         mismatched-op-ids
         (->> ok-ops
              (filter (fn [op]
                        (and (:requested-op-id op)
                             (not= (:requested-op-id op) (get-in op [:value :opId])))))
              (mapv (fn [op] {:requested (:requested-op-id op)
                              :returned (get-in op [:value :opId])})))
         by-op-id (group-by key-of ok-ops)
         divergent-responses
         (->> by-op-id
              (keep (fn [[op-id ops]]
                      (let [distinct-results (set (map (fn [o]
                                                         {:invocationId (get-in o [:value :invocationId])
                                                          :effectSeq (get-in o [:value :effectSeq])})
                                                       ops))]
                        (when (> (count distinct-results) 1)
                          {:op-id op-id :results (vec distinct-results)}))))
              vec)
         ;; Normalize witness side_effect_records map keys to strings for exact reconciliation.
         ;; Always reconcile every acknowledged op whenever witness-report is present (even if
         ;; side_effect_records is empty!) so missing ledger records cannot silently pass.
         witness-records (into {} (map (fn [[k v]] [(name k) v]) (:side_effect_records witness-report)))
         unreconciled-acks
         (if (some? witness-report)
           (->> by-op-id
                (keep (fn [[op-id ops]]
                        (let [sample (:value (first ops))
                              recs (get witness-records (str op-id))
                              matched? (some (fn [r]
                                               (and (= (:invocation_id r) (:invocationId sample))
                                                    (= (:effect_seq r) (:effectSeq sample))))
                                             recs)]
                          (when-not matched?
                            {:op-id op-id
                             :acknowledged sample
                             :witness-records recs}))))
                vec)
           [])
         dup-invocations (vec (:duplicate_invocations_for_op witness-report))
         multi-execs (vec (:multiple_executions_for_op witness-report))
         total-effects (:total_side_effects witness-report 0)
         errors (cond-> []
                  (nil? witness-report)
                  (conj :missing-witness-report)

                  (and witness-report (<= total-effects 0))
                  (conj :witness-observed-zero-side-effects)

                  (empty? ok-ops)
                  (conj :no-acknowledged-executions)

                  (seq mismatched-op-ids)
                  (conj {:error :mismatched-returned-op-id
                         :count (count mismatched-op-ids)
                         :sample (take 5 mismatched-op-ids)})

                  (seq dup-invocations)
                  (conj {:error :duplicate-invocations-for-idempotency-key
                         :count (count dup-invocations)
                         :sample (take 5 dup-invocations)})

                  (and (not allow-ctx-run-retries?) (seq multi-execs))
                  (conj {:error :unexpected-repeated-ctx-run-side-effect
                         :count (count multi-execs)
                         :sample (take 5 multi-execs)})

                  (seq divergent-responses)
                  (conj {:error :divergent-idempotent-responses
                         :count (count divergent-responses)
                         :sample (take 5 divergent-responses)})

                  (seq unreconciled-acks)
                  (conj {:error :unreconciled-witness-records
                         :count (count unreconciled-acks)
                         :sample (take 5 unreconciled-acks)}))]
     {:valid? (empty? errors)
      :acknowledged-executions (count ok-ops)
      :unique-acknowledged-keys (count by-op-id)
      :witness-total-side-effects total-effects
      :witness-duplicate-invocations dup-invocations
      :witness-multiple-ctx-run-executions multi-execs
      :mismatched-op-ids mismatched-op-ids
      :unreconciled-acks unreconciled-acks
      :divergent-responses divergent-responses
      :errors errors})))

(defn idem-ingress-checker []
  (reify checker/Checker
    (check [_this test history _opts]
      ;; ctx.run is at-least-once under any failure/failover (leader loss, partition, disk stall,
      ;; or SDK crash), while strict single-invocation-per-key and Witness reconciliation always hold.
      ;; Use :nemesis-name (preserved before restate-test replaces :nemesis with the Nemesis object)
      ;; so --nemesis none enforces strict zero-retry baseline verification.
      (let [nem-name (or (:nemesis-name test) (when (string? (:nemesis test)) (:nemesis test)))
            allow-retries? (and (some? nem-name) (not= "none" nem-name))]
        (analyze-idem-ingress history
                              (fetch-witness-report test)
                              {:allow-ctx-run-retries? allow-retries?})))))

(defn workload
  "Idempotent ingress & durable ctx.run uniqueness workload."
  [opts]
  (let [run-tag (or (:unique-id opts) "run")]
    {:client               (IdemIngressClient. opts)
     :checker              (checker/compose {:idem-ingress (idem-ingress-checker)
                                             :heal (all-nodes-ok-after-final-heal)})
     :generator            (idem-gen (str "pre-" run-tag) 0)
     :post-heal-generator  (idem-gen (str "post-" run-tag) 10000000)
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
