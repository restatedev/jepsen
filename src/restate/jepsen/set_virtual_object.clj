; Copyright (c) 2023-2026 - Restate Software, Inc., Restate GmbH
;
; This file is part of the Restate Jepsen test suite,
; which is released under the MIT license.
;
; You can find a copy of the license in file LICENSE in the root
; directory of this repository or package, or at
; https://github.com/restatedev/jepsen/blob/main/LICENSE

(ns restate.jepsen.set-virtual-object
  "A set service client backed by a Restate Virtual Object.
  Uses the versioned /restate/call HTTP ingress API and requires the Set service to be deployed."
  (:require
   [cheshire.core :as json]
   [clojure.tools.logging :refer [info]]
   [hato.client :as hc]
   [jepsen [client :as client]
    [checker :as checker]
    [generator :as gen]
    [util :as util]]
   [restate
    [util :as u]
    [http :as hu]]
   [restate.jepsen.checker.tail-ok :refer [all-nodes-ok-after-final-heal]]
   [restate.jepsen.common :refer [with-retry]]
   [restate.jepsen.set-ops :refer [r w]]
   [clj-commons.slingshot :refer [try+]]))

(defrecord
 SetServiceClient [key opts] client/Client

 (open! [this test node]
   (assoc this
          :node (str "n" (inc (.indexOf (:nodes test) node)))
          :ingress-url (u/ingress-url node opts)
          :defaults (hu/defaults hu/client)))

 (setup! [this _test]
   (info "Using service URL" (str (:ingress-url this) "/restate/call/Set/"))
   (util/await-fn (fn [] (->> (with-retry
                                #(hc/get (str (:ingress-url this) "/restate/call/Set/" key "/get") (:defaults this)))
                              (:status)
                              (= 200))))
   (when (and (:dummy? (:ssh opts))
              (nil? (:cluster-manifest opts)))
     (with-retry
       #(hc/post (str (:ingress-url this) "/restate/call/Set/" key "/clear") (:defaults this)))))

 (invoke! [this _test op]
   (try+
    (case (:f op)
      :read (assoc op :type :ok  :value
                   (->> (hc/post (str (:ingress-url this) "/restate/call/Set/" key "/get")
                                 (:defaults this))
                        (:body)
                        (json/parse-string))
                   :node (:node this))

      :add (do (hc/post (str (:ingress-url this) "/restate/call/Set/" key "/add")
                        (merge (:defaults this)
                               {:body (json/generate-string (:value op))}))
               (assoc op :type :ok :node (:node this))))

     ;; for Restate services, a 404 means deployment hasn't yet completed - unexpected during this phase!
    (catch [:status 404] {} (assoc op :type :fail :error :not-found :node (:node this)))

    (catch java.net.ConnectException {} (assoc op :type :fail :error :connect :node (:node this)))

    (catch [:status 500] {} (assoc op :type :info :error :server-internal :node (:node this)))
    (catch java.net.http.HttpTimeoutException {} (assoc op :type :info :error :timeout :node (:node this)))
    (catch Object {} (assoc op :type :info :error :unhandled-exception :node (:node this)))))

 (teardown! [_ _test])

 (close! [_ _test]))

(defn workload
  "Restate service-backed Set test workload."
  [opts]
  {:client               (SetServiceClient. "jepsen-set" opts)
   :checker              (checker/compose {:set (checker/set-full {:linearizable? true})
                                           :heal (all-nodes-ok-after-final-heal)})
   :generator            (gen/reserve 5 (repeat (r)) (w 0))
   :post-heal-generator  (gen/reserve 5 (repeat (r)) (w 10000000))
   :final-read-generator (repeat (r))
   :uses-backends        #{}
   :heal-time            10
   ;; Raise Restate server logging (via RUST_LOG, which overrides the toml log-filter) to
   ;; capture partition placement, leadership, replay/catch-up and failure-detector detail
   ;; while debugging post-heal recovery. Scoped to this workload only.
   :workload-opts
   {:additional-env
    {:RUST_LOG (str "restate=info,slog=info,info"
                    ",restate_admin::cluster_controller=debug"
                    ",restate_worker::partition=debug"
                    ",restate_worker::partition_processor_manager=debug"
                    ",restate_bifrost::providers::replicated_loglet=debug"
                    ",restate_node::failure_detector=debug")}}})

(defn- snapshot-s3-endpoint-env [opts]
  (when-let [endpoint (:s3-endpoint-url opts)]
    (let [s3-manifest (get-in opts [:cluster-manifest :backends :s3])
          region (or (:aws-region opts) (:region s3-manifest) "us-east-1")]
      (cond-> {:RESTATE_WORKER__SNAPSHOTS__AWS_ENDPOINT_URL endpoint
               :RESTATE_WORKER__SNAPSHOTS__AWS_REGION region
               :RESTATE_WORKER__SNAPSHOTS__AWS_ALLOW_HTTP "true"}
        (:access-key-id opts) (assoc :RESTATE_WORKER__SNAPSHOTS__AWS_ACCESS_KEY_ID (:access-key-id opts))
        (:secret-access-key opts) (assoc :RESTATE_WORKER__SNAPSHOTS__AWS_SECRET_ACCESS_KEY (:secret-access-key opts))))))

(defn workload-s3
  "Restate service-backed Set test workload with snapshots."
  [opts]
  (let [snapshot-bucket (:snapshot-bucket opts)
        snapshot-prefix (str "snapshots-" (:unique-id opts) "/")]
    (when (nil? snapshot-bucket)
      (throw (IllegalArgumentException. "Required parameter missing: :snapshot-bucket")))
    {:client               (SetServiceClient. "jepsen-set" opts)
     :checker              (checker/compose {:set (checker/set-full {:linearizable? true})
                                             :heal (all-nodes-ok-after-final-heal)})
     :generator            (gen/reserve 5 (repeat (r)) (w 0))
     :post-heal-generator  (gen/reserve 5 (repeat (r)) (w 10000000))
     :final-read-generator (repeat (r))
     :uses-backends        #{:s3}
     :metadata-backend     {:store :s3-snapshot
                            :bucket snapshot-bucket
                            :prefix snapshot-prefix
                            :num-partitions (:num-partitions opts 1)}
     :heal-time            10
     :workload-opts {:additional-env
                     (merge {:RESTATE_WORKER__SNAPSHOTS__DESTINATION (str "s3://" snapshot-bucket "/snapshots-" (:unique-id opts))
                             :RESTATE_WORKER__SNAPSHOTS__SNAPSHOT_INTERVAL_NUM_RECORDS "100"
                             :RESTATE_ADMIN__LOG_TRIM_CHECK_INTERVAL "1s"}
                            (snapshot-s3-endpoint-env opts))}}))
