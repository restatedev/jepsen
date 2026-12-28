; Copyright (c) 2023-2026 - Restate Software, Inc., Restate GmbH
;
; This file is part of the Restate Jepsen test suite,
; which is released under the MIT license.
;
; You can find a copy of the license in file LICENSE in the root
; directory of this repository or package, or at
; https://github.com/restatedev/jepsen/blob/main/LICENSE

(ns restate.jepsen.cluster-manifest
  "Loads a TopologyManifest (cluster.json) emitted by an external infrastructure provider
  (local Docker Compose, AWS CDK, alchemy.run, or Service Catalog) so the Jepsen runner
  stays decoupled from cluster provisioning.

  Credentials are stripped before the manifest enters the Jepsen test map and loaded
  on-demand from disk via `backend-creds` so secrets never persist in Jepsen logs."
  (:require
   [cheshire.core :as json]
   [clojure.java.io :as io]))

(defn- sanitize-backends [backends]
  (into {}
        (map (fn [[k v]]
               [k (if (map? v)
                    (dissoc v :access_key_id :secret_access_key :account_key)
                    v)])
             backends)))

(defn load-manifest
  "Reads and validates a v1 TopologyManifest JSON file, stripping credential fields
  from the returned map so they are never serialized into Jepsen test logs."
  [path]
  (let [f (io/file path)]
    (when-not (.exists f)
      (throw (IllegalArgumentException. (str "Cluster manifest not found: " path))))
    (let [raw (json/parse-string (slurp f) true)
          nodes (:nodes raw)]
      (when-not (= 1 (:version raw))
        (throw (IllegalArgumentException. (str "Unsupported cluster manifest version: " (:version raw)))))
      (when-not (seq nodes)
        (throw (IllegalArgumentException. "Cluster manifest must define at least one node")))
      (-> raw
          (update :backends sanitize-backends)
          (assoc :nodes-by-id (into {} (map (juxt :id identity) nodes)))))))

(defn backend-creds
  "Reads credentials for a manifest backend directly from disk on demand (never stored in the test map)."
  [opts store-key]
  (when-let [path (:cluster-manifest-file opts)]
    (let [f (io/file path)]
      (when (.exists f)
        (let [cfg (get-in (json/parse-string (slurp f) true) [:backends store-key])]
          (cond-> {}
            (:access_key_id cfg) (assoc :access-key-id (:access_key_id cfg))
            (:secret_access_key cfg) (assoc :secret-access-key (:secret_access_key cfg))
            (:account_name cfg) (assoc :account-name (:account_name cfg))
            (:account_key cfg) (assoc :account-key (:account_key cfg))))))))

(defn local-docker?
  "Returns true when opts reference a local-docker TopologyManifest."
  [opts]
  (= "local-docker" (get-in opts [:cluster-manifest :provider])))

(defn node-spec
  "Looks up a node's manifest entry by id, or nil if no manifest is active."
  [opts node]
  (get-in opts [:cluster-manifest :nodes-by-id node]))

(defn apply-manifest
  "Merges TopologyManifest defaults into CLI opts without overriding explicit CLI flags."
  [opts manifest]
  (let [s3 (get-in manifest [:backends :s3])
        ddb (get-in manifest [:backends :dynamodb])
        gcs (get-in manifest [:backends :gcs])
        azure (get-in manifest [:backends :azure])
        node-ids (mapv :id (:nodes manifest))
        local? (= "local-docker" (:provider manifest))]
    (cond-> (assoc opts
                   :cluster-manifest manifest
                   :nodes node-ids)
      local?
      (assoc :ssh {:dummy? true})

      (and s3 (nil? (:metadata-bucket opts)))
      (assoc :metadata-bucket (:bucket s3))

      (and s3 (nil? (:snapshot-bucket opts)))
      (assoc :snapshot-bucket (:bucket s3))

      (and s3 (nil? (:s3-endpoint-url opts)) (:endpoint s3))
      (assoc :s3-endpoint-url (:endpoint s3))

      (and ddb (nil? (:dynamodb-table opts)))
      (assoc :dynamodb-table (:table ddb))

      (and ddb (nil? (:dynamodb-endpoint-url opts)) (:endpoint ddb))
      (assoc :dynamodb-endpoint-url (:endpoint ddb))

      (and gcs (nil? (:gcs-bucket opts)))
      (assoc :gcs-bucket (:bucket gcs))

      (and gcs (nil? (:gcs-base-url opts)) (:endpoint gcs))
      (assoc :gcs-base-url (:endpoint gcs))

      (and azure (nil? (:azure-container opts)))
      (assoc :azure-container (:container azure))

      (and azure (nil? (:azure-endpoint-url opts)) (:endpoint azure))
      (assoc :azure-endpoint-url (:endpoint azure))

      (and (or s3 ddb) (nil? (:aws-region opts)))
      (assoc :aws-region (or (:region s3) (:region ddb))))))
