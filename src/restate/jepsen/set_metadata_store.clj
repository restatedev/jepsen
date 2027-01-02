; Copyright (c) 2023-2026 - Restate Software, Inc., Restate GmbH
;
; This file is part of the Restate Jepsen test suite,
; which is released under the MIT license.
;
; You can find a copy of the license in file LICENSE in the root
; directory of this repository or package, or at
; https://github.com/restatedev/jepsen/blob/main/LICENSE

(ns restate.jepsen.set-metadata-store
  "A set client backed by the Restate Metadata Store HTTP API.
  Note: restate-server must be compiled with the metadata-api feature."
  (:require
   [cheshire.core :as json]
   [clojure.tools.logging :refer [info]]
   [hato.client :as hc]
   [jepsen [client :as client]
    [checker :as checker]
    [generator :as gen]]
   [restate
    [util :as u]
    [http :as hu]]
   [restate.jepsen.checker.tail-ok :refer [all-nodes-ok-after-final-heal]]
   [restate.jepsen.common :refer [aws-creds]]
   [restate.jepsen.set-ops :refer [r w]]
   [clj-commons.slingshot :refer [try+]]))

(defrecord
 SetMetadataStoreClient [key opts] client/Client

 (open! [this test node]
   (assoc this
          :node (str "n" (inc (.indexOf (:nodes test) node)))
          :endpoint (str (u/admin-url node opts) "/metadata/")
          :defaults (hu/defaults hu/client)
          :random (new java.util.Random)))

 (setup! [this _test]
   (info "Using service URL" (:endpoint this))
   ;; Jepsen sets up every node's client at once, before any operation runs. One client
   ;; creates the set: simultaneous writes of one object exceed GCS's per-object write limit.
   (when (= "n1" (:node this))
     (hc/put (str (:endpoint this) key)
             (merge (:defaults this)
                    {:body (json/generate-string #{})
                     :headers {"if-match" "*" "etag" "1"}}))))

 (invoke! [this _test op]
   (try+
    (case (:f op)
      :read (assoc op
                   :type :ok,
                   :value (->>
                           (hc/get (str (:endpoint this) key)
                                   (:defaults this))
                           (:body)
                           (json/parse-string)
                           set)
                   :node (:node this))

      :add
      (let [[new-set stored-version]
            (let [res
                  (hc/get (str (:endpoint this) key)
                          (:defaults this))]
              [(conj (->> (json/parse-string (:body res)) set) (:value op))
               (parse-long (get-in res [:headers "etag"]))])]
        (hc/put (str (:endpoint this) key)
                (merge (:defaults this)
                       {:body (json/generate-string new-set)
                        :headers {"if-match" (str stored-version)
                                  "etag" (str (inc stored-version))}}))
        (assoc op :type :ok :node (:node this))))
    (catch [:status 412] {} (assoc op :type :fail :error :precondition-failed :node (:node this)))
    (catch java.net.http.HttpTimeoutException {} (assoc op :type :info :error :timeout :node (:node this)))
    (catch Object {}
      (info "Exception:" (:throwable &throw-context))
      (assoc op :type :info :error :unhandled-exception :node (:node this)))))

 (teardown! [_ _test])

 (close! [_ _test]))

(def set-key "jepsen-set")

(defn- metadata-prefix [opts] (str "metadata-" (:unique-id opts)))

(defn workload
  "Restate Metadata Store-backed Set test workload, using the replicated store backend"
  [opts]
  {:client               (SetMetadataStoreClient. set-key opts)
   :checker              (checker/compose {:set (checker/set-full {:linearizable? true})
                                           :heal (all-nodes-ok-after-final-heal)})
   :generator            (gen/reserve 5 (repeat (r)) (w 0))
   :post-heal-generator  (gen/reserve 5 (repeat (r)) (w 10000000))
   :final-read-generator (repeat (r))
   :uses-backends        #{}
   :heal-time            10})

(defn- s3-endpoint-env [opts]
  (when-let [endpoint (:s3-endpoint-url opts)]
    (let [s3-manifest (get-in opts [:cluster-manifest :backends :s3])
          region (or (:aws-region opts) (:region s3-manifest) "us-east-1")]
      (cond-> {:RESTATE_METADATA_CLIENT__AWS_ENDPOINT_URL endpoint
               :RESTATE_METADATA_CLIENT__AWS_REGION region
               :RESTATE_METADATA_CLIENT__AWS_ALLOW_HTTP "true"}
        (:access-key-id opts) (assoc :RESTATE_METADATA_CLIENT__AWS_ACCESS_KEY_ID (:access-key-id opts))
        (:secret-access-key opts) (assoc :RESTATE_METADATA_CLIENT__AWS_SECRET_ACCESS_KEY (:secret-access-key opts))))))

(defn workload-s3
  "Restate Metadata Store-backed Set test workload, using the object-store backend with an S3 bucket"
  [opts]
  (let [metadata-bucket (:metadata-bucket opts)]
    (when (nil? metadata-bucket)
      (throw (IllegalArgumentException. "Required parameter missing: :metadata-bucket")))
    (merge (workload opts)
           {:uses-backends #{:s3}
            :metadata-backend {:store :s3
                               :bucket metadata-bucket
                               :key (str (metadata-prefix opts) "/" set-key)}
            :workload-opts
            {:restate-config-toml "restate-server-object-store-metadata.toml"
             :additional-env
             (merge {:RESTATE_METADATA_CLIENT__PATH (str "s3://" metadata-bucket "/" (metadata-prefix opts))}
                    (s3-endpoint-env opts))}})))

(def gcp-credentials-mount-path "/gcp-credentials.json")

;; GCS allows about one write per second to a single object and throttles the rest with
;; HTTP 429. Every add rewrites the same object, so beyond this rate extra requests only add
;; throttling, retry backoff and client timeouts, which fail the post-heal liveness check.
;; At 4 every test passed while committing about 1.5 writes per second; at 100 about half
;; of them failed that check.
(def gcs-max-rate 4)

(defn workload-gcs
  "Restate Metadata Store-backed Set test workload, using the object-store backend with a GCS
  bucket. Supports both real GCS (--gcp-credentials-file) and the local GCS XML+JSON emulator
  (:gcs-base-url from cluster manifest, using GOOGLE_SERVICE_ACCOUNT_KEY + GOOGLE_SKIP_SIGNATURE=true)."
  [opts]
  (let [gcs-bucket (:gcs-bucket opts)
        gcs-base-url (:gcs-base-url opts)
        credentials-file (:gcp-credentials-file opts)]
    (when (nil? gcs-bucket)
      (throw (IllegalArgumentException. "Required parameter missing: :gcs-bucket")))
    (when (and (nil? gcs-base-url) (nil? credentials-file))
      (throw (IllegalArgumentException. "Required parameter missing: :gcp-credentials-file")))
    (merge (workload opts)
           (cond-> {:uses-backends #{:gcs}
                    :metadata-backend (cond-> {:store :gcs
                                               :bucket gcs-bucket
                                               :key (str (metadata-prefix opts) "/" set-key)}
                                        credentials-file (assoc :credentials-file credentials-file))
                    :workload-opts
                    (cond-> {:restate-config-toml "restate-server-object-store-metadata.toml"
                             :additional-env
                             (cond-> {:RESTATE_METADATA_CLIENT__PATH (str "gs://" gcs-bucket "/" (metadata-prefix opts))}
                               gcs-base-url (assoc :GOOGLE_BASE_URL gcs-base-url
                                                   :GOOGLE_SKIP_SIGNATURE "true"
                                                   :GOOGLE_SERVICE_ACCOUNT_KEY
                                                   (json/generate-string
                                                    {:private_key "fake"
                                                     :private_key_id "fake"
                                                     :client_email "jepsen@local.invalid"
                                                     :disable_oauth true
                                                     :gcs_base_url gcs-base-url}))
                               credentials-file (assoc :GOOGLE_APPLICATION_CREDENTIALS gcp-credentials-mount-path))}
                      credentials-file (assoc :mounted-files {credentials-file gcp-credentials-mount-path}))}
             ;; Only cap rate against real GCS's ~1 write/sec single-object limit; local emulator handles full rate.
             (nil? gcs-base-url) (assoc :max-rate gcs-max-rate)))))

;; TODO: setup of the Minio server itself is not yet automated, start a server on a node as follows:
;;
;;   mkdir -p /minio-data/restate
;;   docker run --detach --name minio -p 9000:9000 -p 9001:9001 -v /minio-data:/data quay.io/minio/minio server /data --console-address :9001
;;
;; Pass the address of the minio host to the test using: --s3-endpoint-url http://<address>:9000
(defn workload-minio
  "Restate Metadata Store-backed Set test workload, using the object-store backend with Minio"
  [opts]
  (let [metadata-bucket (:metadata-bucket opts)
        {:keys [access-key-id secret-access-key]} (aws-creds opts)]
    (when (nil? metadata-bucket)
      (throw (IllegalArgumentException. "Required parameter missing: :metadata-bucket")))
    (when (nil? access-key-id)
      (throw (IllegalArgumentException. "Required parameter missing: :access-key-id (use --access-key-id or AWS_ACCESS_KEY_ID environment variable)")))
    (when (nil? secret-access-key)
      (throw (IllegalArgumentException. "Required parameter missing: :secret-access-key (use --secret-access-key or AWS_SECRET_ACCESS_KEY environment variable)")))
    (when (nil? (:s3-endpoint-url opts))
      (throw (IllegalArgumentException. "Required parameter missing: :s3-endpoint-url (use --s3-endpoint-url environment variable)")))
    (merge (workload opts)
           {:workload-opts
            {:restate-config-toml "restate-server-object-store-metadata.toml"
             :additional-env
             {:RESTATE_METADATA_CLIENT__PATH (str "s3://" metadata-bucket "/metadata-" (:unique-id opts))
              :RESTATE_METADATA_CLIENT__AWS_ENDPOINT_URL (:s3-endpoint-url opts)
              :RESTATE_METADATA_CLIENT__AWS_REGION "minio"
              :RESTATE_METADATA_CLIENT__AWS_ALLOW_HTTP "true"
              :RESTATE_METADATA_CLIENT__AWS_ACCESS_KEY_ID access-key-id
              :RESTATE_METADATA_CLIENT__AWS_SECRET_ACCESS_KEY secret-access-key}}})))

(defn- ddb-endpoint-env [opts]
  (when-let [endpoint (:dynamodb-endpoint-url opts)]
    (cond-> {:RESTATE_METADATA_CLIENT__AWS_ENDPOINT_URL endpoint}
      (:access-key-id opts) (assoc :RESTATE_METADATA_CLIENT__AWS_ACCESS_KEY_ID (:access-key-id opts))
      (:secret-access-key opts) (assoc :RESTATE_METADATA_CLIENT__AWS_SECRET_ACCESS_KEY (:secret-access-key opts)))))

(defn workload-ddb
  "Restate Metadata Store-backed Set test workload, using the DynamoDB backend"
  [opts]
  (when (nil? (:dynamodb-table opts))
    (throw (IllegalArgumentException. "Required parameter missing: :dynamodb-table")))
  (merge (workload opts)
         {:uses-backends #{:dynamodb}
          :metadata-backend {:store :dynamodb
                             :table (:dynamodb-table opts)
                             :key (str (:unique-id opts) "_" set-key)}
          :workload-opts
          {:restate-config-toml "restate-server-ddb-metadata.toml"
           :additional-env
           (merge {:RESTATE_METADATA_CLIENT__TYPE "dynamo-db"
                   :RESTATE_METADATA_CLIENT__TABLE (:dynamodb-table opts)
                   :RESTATE_METADATA_CLIENT__KEY_PREFIX (str (:unique-id opts) "_")
                   :RESTATE_METADATA_CLIENT__AWS_REGION (or (:aws-region opts) "us-east-1")}
                  (ddb-endpoint-env opts))}}))
