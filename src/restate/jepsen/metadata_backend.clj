; Copyright (c) 2023-2026 - Restate Software, Inc., Restate GmbH
;
; This file is part of the Restate Jepsen test suite,
; which is released under the MIT license.
;
; You can find a copy of the license in file LICENSE in the root
; directory of this repository or package, or at
; https://github.com/restatedev/jepsen/blob/main/LICENSE

(ns restate.jepsen.metadata-backend
  "Positive check that a workload's metadata or snapshots really live in the external store it
  configures.

  A misconfigured metadata client can silently fall back to another store while every
  linearizability check still passes. Workloads that target an external store describe where
  their key (or per-partition snapshot latest.json) must end up; after the run, the nemesis
  looks it up directly in that store, and the checker fails the test unless every expected
  object exists."
  (:require
   [cheshire.core :as json]
   [clojure.java.shell :as sh]
   [clojure.string :as str]
   [clojure.tools.logging :refer [info]]
   [hato.client :as hc]
   [jepsen
    [checker :as checker]
    [control :as c]
    [generator :as gen]
    [nemesis :as nemesis]]
   [restate.http :as hu]
   [restate.jepsen.aws-sigv4 :as sigv4]
   [restate.jepsen.cluster-manifest :as manifest]
   [restate.util :as u])
  (:import
   (java.net URI URLEncoder)
   (java.nio.charset StandardCharsets)
   (java.time ZoneOffset ZonedDateTime)
   (java.time.format DateTimeFormatter)
   (java.util Base64 Locale)
   (javax.crypto Mac)
   (javax.crypto.spec SecretKeySpec)))

(def ^:private verify-f :verify-metadata-backend)
(def ^:private script-local-path "resources/verify-metadata.sh")
(def ^:private script-node-path "/tmp/verify-metadata.sh")

(defn location
  "A human-readable address of the expected key or prefix, e.g. s3://bucket/prefix/key."
  [{:keys [store bucket container table key prefix]}]
  (case store
    :s3 (str "s3://" bucket "/" key)
    :s3-snapshot (str "s3://" bucket "/" prefix)
    :gcs (str "gs://" bucket "/" key)
    :gcs-snapshot (str "gs://" bucket "/" prefix)
    :azure-snapshot (str "az://" container "/" prefix)
    :dynamodb (str "dynamodb://" table "/" key)))

(defn snapshot-latest-keys
  "Returns the expected object keys for every partition's published latest.json snapshot manifest."
  [{:keys [prefix num-partitions]}]
  (mapv #(str prefix % "/latest.json") (range (or num-partitions 1))))

(defn- script-args [{:keys [store bucket table key credentials-file]}]
  (case store
    :s3 [:s3 bucket key]
    :gcs [:gcs bucket key (u/mounted-file-node-path credentials-file)]
    :dynamodb [:dynamodb table key]))

(defn- lookup! [backend]
  (c/su
   (c/upload script-local-path script-node-path)
   (apply c/exec :bash script-node-path (script-args backend))))

(defn- check-snapshot-cli-output! [output]
  (when (re-find #"(?i)(failed|error|unable to create)" (or output ""))
    (throw (ex-info (str "restatectl snapshot creation reported failure: " (str/trim output))
                    {:output output}))))

(defn- snapshot-export-in-progress? [output]
  (boolean (re-find #"(?i)snapshot export in progress" (or output ""))))

(defn- run-create-snapshot-once! [test node]
  (if (manifest/local-docker? test)
    (let [container (:container_name (manifest/node-spec test node))
          {:keys [exit out err]} (sh/sh "docker" "exec" container "restatectl"
                                        "snapshots" "create-snapshot" "--yes" "--trim-log")
          combined (str out "\n" err)]
      {:exit exit :out out :err err :combined combined :container container})
    (try
      (let [out (c/on-nodes test [node]
                            (fn [_test _node]
                              (c/su (u/restatectl :snapshots :create-snapshot :--yes :--trim-log))))
            combined (str (get out node))]
        {:exit 0 :out out :err "" :combined combined})
      (catch Exception e
        (let [data (ex-data e)
              combined (str (:out data) "\n" (:err data) "\n" (.getMessage e))]
          {:exit (or (:exit data) 1)
           :out (:out data)
           :err (:err data)
           :combined combined
           :exception e})))))

(defn trigger-snapshot!
  "Triggers an explicit partition snapshot on the cluster so short runs deterministically
  exercise snapshot creation rather than waiting for Restate's randomized 30-59s timer.
  Retries transient 'Snapshot export in progress' conflicts (from Restate's periodic
  snapshotter) up to :timeout-ms. If :already-present? is supplied and returns truthy
  after an in-progress conflict, stops early so an already-published manifest is verified
  rather than overwritten."
  ([test node]
   (trigger-snapshot! test node {}))
  ([test node {:keys [timeout-ms poll-ms already-present?]
               :or {timeout-ms 15000 poll-ms 500}}]
   (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
     (loop []
       (let [{:keys [exit out err combined container exception]} (run-create-snapshot-once! test node)]
         (if (and (snapshot-export-in-progress? combined)
                  (< (System/currentTimeMillis) deadline))
           (do
             (info "Snapshot export already in progress; waiting before retrying create-snapshot")
             (Thread/sleep (long poll-ms))
             (if (and already-present? (already-present?))
               (do
                 (info "In-progress snapshot published latest.json; skipping explicit trigger")
                 nil)
               (recur)))
           (do
             (when exception
               (throw exception))
             (when-not (zero? exit)
               (throw (ex-info (str "restatectl snapshots create-snapshot failed: " (str/trim combined))
                               {:exit exit :out out :err err})))
             (check-snapshot-cli-output! combined)
             (when container
               (info "Triggered snapshot via" container ":" (str/trim out)))
             out)))))))

(defn- url-encode-path-segment [s]
  (-> (URLEncoder/encode (str s) "UTF-8")
      (str/replace "+" "%20")))

(def ^:private azure-http-date-fmt
  (.withLocale (DateTimeFormatter/ofPattern "EEE, dd MMM yyyy HH:mm:ss 'GMT'") Locale/US))

(defn- encode-path-segments [path]
  (->> (str/split (str path) #"/")
       (map url-encode-path-segment)
       (str/join "/")))

(defn- gcs-object-url [endpoint bucket key media?]
  (str (str/replace endpoint #"/+$" "")
       "/storage/v1/b/" (url-encode-path-segment bucket)
       "/o/" (url-encode-path-segment key)
       (when media? "?alt=media")))

(defn- gcs-object-exists? [{:keys [endpoint bucket key]}]
  (let [url (gcs-object-url endpoint bucket key false)
        res (hc/get url {:http-client hu/client
                         :timeout 10000
                         :throw-exceptions? false})]
    (if (= 200 (:status res))
      (let [meta (try (json/parse-string (:body res) true) (catch Exception _ nil))]
        {:found? true
         :status 200
         :content-length (some-> (:size meta) str parse-long)})
      {:found? false
       :status (:status res)
       :not-found? (= 404 (:status res))
       :error (str "GCS GET " url " returned HTTP " (:status res))})))

(defn- gcs-get-object [{:keys [endpoint bucket key]}]
  (let [url (gcs-object-url endpoint bucket key true)
        res (hc/get url {:http-client hu/client
                         :timeout 10000
                         :throw-exceptions? false})]
    (if (= 200 (:status res))
      {:found? true :status 200 :body (:body res)}
      {:found? false
       :status (:status res)
       :not-found? (= 404 (:status res))
       :error (str "GCS GET " url " returned HTTP " (:status res))})))

(defn azure-shared-key-headers
  "Computes Azure Blob SharedKey authorization headers using fixed-width RFC 1123 x-ms-date."
  [{:keys [method account-name account-key resource-path date-time]}]
  (let [x-ms-date (.format azure-http-date-fmt (or date-time (ZonedDateTime/now ZoneOffset/UTC)))
        x-ms-version "2023-11-03"
        canonical-headers (str "x-ms-date:" x-ms-date "\nx-ms-version:" x-ms-version "\n")
        canonical-resource (str "/" account-name resource-path)
        string-to-sign (str/join "\n"
                                 [(str/upper-case (name method))
                                  "" "" "" "" "" "" "" "" "" "" ""
                                  (str canonical-headers canonical-resource)])
        key-bytes (.decode (Base64/getDecoder) ^String account-key)
        mac (doto (Mac/getInstance "HmacSHA256")
              (.init (SecretKeySpec. key-bytes "HmacSHA256")))
        sig (.encodeToString (Base64/getEncoder)
                             (.doFinal mac (.getBytes string-to-sign StandardCharsets/UTF_8)))]
    {"x-ms-date" x-ms-date
     "x-ms-version" x-ms-version
     "authorization" (str "SharedKey " account-name ":" sig)}))

(defn- azure-blob-request [{:keys [method endpoint account-name account-key container key]}]
  (let [encoded-path (str "/" (url-encode-path-segment container) "/" (encode-path-segments key))
        url (str (str/replace endpoint #"/+$" "") encoded-path)
        url-path (.getRawPath (URI. url))
        headers (azure-shared-key-headers {:method method
                                           :account-name account-name
                                           :account-key account-key
                                           :resource-path url-path})
        req-fn (if (= method :head) hc/head hc/get)
        res (req-fn url {:http-client hu/client
                         :headers headers
                         :timeout 10000
                         :throw-exceptions? false})]
    (if (= 200 (:status res))
      {:found? true
       :status 200
       :content-length (some-> (get-in res [:headers "content-length"]) parse-long)
       :body (:body res)}
      {:found? false
       :status (:status res)
       :not-found? (= 404 (:status res))
       :error (str "Azure " (str/upper-case (name method)) " " url " returned HTTP " (:status res))})))

(defn verify-snapshot-manifest-with-ops!
  "Validates a partition's latest.json AND every referenced snapshot metadata.json and SST
  file in any object store (S3, GCS, or Azure Blob) so a dangling latest.json always fails.
  Retries once if latest.json rotated to a newer snapshot_id during verification (retention race)."
  ([get-fn exists-fn latest-key]
   (verify-snapshot-manifest-with-ops! get-fn exists-fn latest-key 0))
  ([get-fn exists-fn latest-key attempt]
   (let [latest-res (get-fn latest-key)]
     (if-not (:found? latest-res)
       {:found? false :key latest-key :status (:status latest-res) :not-found? (:not-found? latest-res) :error (:error latest-res)}
       (let [latest (json/parse-string (:body latest-res) true)
             snap-path (:path latest)
             snap-id (:snapshot_id latest)
             part-dir (str/replace latest-key #"/latest\.json$" "")
             maybe-retry (fn [failure]
                           (if (< attempt 1)
                             (let [reread (get-fn latest-key)
                                   new-id (when (:found? reread)
                                            (:snapshot_id (try (json/parse-string (:body reread) true)
                                                               (catch Exception _ nil))))]
                               (if (and (some? new-id) (not= new-id snap-id))
                                 (verify-snapshot-manifest-with-ops! get-fn exists-fn latest-key (inc attempt))
                                 failure))
                             failure))]
         (if (str/blank? snap-path)
           {:found? false :key latest-key :error (str latest-key " missing :path field")}
           (let [meta-key (str part-dir "/" snap-path "/metadata.json")
                 meta-res (get-fn meta-key)]
             (if-not (:found? meta-res)
               (maybe-retry
                {:found? false :key meta-key
                 :error (str "dangling snapshot manifest " latest-key " -> missing " meta-key
                             (when (:error meta-res) (str " (" (:error meta-res) ")")))})
               (let [meta-doc (json/parse-string (:body meta-res) true)
                     meta-snap-id (:snapshot_id meta-doc)
                     files (vec (:files meta-doc))
                     file-checks (mapv (fn [f]
                                         (let [fname (str/replace (str (:name f)) #"^/+" "")
                                               fkey (str part-dir "/" snap-path "/" fname)
                                               expected-size (:size f)
                                               ex (exists-fn fkey)]
                                           {:key fkey
                                            :found? (:found? ex)
                                            :error (:error ex)
                                            :expected-size expected-size
                                            :actual-size (:content-length ex)}))
                                       files)
                     missing-files (vec (remove :found? file-checks))
                     size-mismatches (vec (filter (fn [{:keys [found? expected-size actual-size]}]
                                                    (and found?
                                                         (or (and (some? expected-size) (not (number? expected-size)))
                                                             (and (number? expected-size)
                                                                  (number? actual-size)
                                                                  (not= (long expected-size) (long actual-size))))))
                                                  file-checks))]
                 (cond
                   (nil? snap-id)
                   {:found? false :key latest-key
                    :error (str latest-key " missing :snapshot_id field")}

                   (and (some? meta-snap-id) (not= snap-id meta-snap-id))
                   {:found? false :key meta-key
                    :error (str "snapshot_id mismatch between latest.json (" snap-id
                                ") and metadata.json (" meta-snap-id ")")}

                   (empty? files)
                   {:found? false :key meta-key
                    :error (str "snapshot metadata " meta-key " lists zero SST files")}

                   (seq missing-files)
                   (maybe-retry
                    {:found? false :key latest-key
                     :error (str "dangling snapshot " snap-path " missing SST file(s): "
                                 (str/join ", " (map :key missing-files)))})

                   (seq size-mismatches)
                   (maybe-retry
                    {:found? false :key latest-key
                     :error (str "snapshot " snap-path " SST size mismatch: "
                                 (pr-str size-mismatches))})

                   :else
                   {:found? true
                    :key latest-key
                    :snapshot-id snap-id
                    :verified-files (cons meta-key (mapv :key file-checks))}))))))))))

(defn- snapshot-ops-for-test [test backend]
  (let [store (:store backend)]
    (case store
      :s3-snapshot
      (let [cfg (get-in test [:cluster-manifest :backends :s3])]
        (when-let [endpoint (:direct_endpoint cfg)]
          (let [{:keys [access-key-id secret-access-key]} (manifest/backend-creds test :s3)
                s3-opts {:endpoint endpoint
                         :region (:region cfg "us-east-1")
                         :access-key-id access-key-id
                         :secret-access-key secret-access-key
                         :bucket (:bucket backend)}]
            {:get-fn #(sigv4/s3-get-object (assoc s3-opts :key %))
             :exists-fn #(sigv4/s3-object-exists? (assoc s3-opts :key %))})))

      :gcs-snapshot
      (let [cfg (get-in test [:cluster-manifest :backends :gcs])]
        (when-let [endpoint (:direct_endpoint cfg)]
          {:get-fn #(gcs-get-object {:endpoint endpoint :bucket (:bucket backend) :key %})
           :exists-fn #(gcs-object-exists? {:endpoint endpoint :bucket (:bucket backend) :key %})}))

      :azure-snapshot
      (let [cfg (get-in test [:cluster-manifest :backends :azure])]
        (when-let [endpoint (:direct_endpoint cfg)]
          (let [{:keys [account-name account-key]} (manifest/backend-creds test :azure)
                base {:endpoint endpoint
                      :account-name (or account-name (:account_name cfg))
                      :account-key account-key
                      :container (:container backend)}]
            {:get-fn #(azure-blob-request (assoc base :method :get :key %))
             :exists-fn #(azure-blob-request (assoc base :method :head :key %))})))

      nil)))

(defn verify-snapshot-manifest-if-present!
  "Immediately checks any published latest.json -> metadata.json -> *.sst chain during a
  fault window (e.g., right after snapshot-latest-commit-drop) before a later periodic
  snapshot could overwrite a dangling manifest.
  Fails closed on any non-404 storage/auth error rather than silently returning {:checked? false}."
  [test]
  (let [backend (:metadata-backend test)
        snapshot-store? (#{:s3-snapshot :gcs-snapshot :azure-snapshot} (:store backend))]
    (if-not snapshot-store?
      {:checked? false :valid? true}
      (if-let [{:keys [get-fn exists-fn]} (snapshot-ops-for-test test backend)]
        (let [probes (mapv (fn [k] (assoc (exists-fn k) :key k))
                           (snapshot-latest-keys backend))
              probe-errors (vec (filter (fn [p] (and (not (:found? p)) (not (:not-found? p)))) probes))
              present-keys (mapv :key (filter :found? probes))]
          (cond
            (seq probe-errors)
            {:checked? true
             :valid? false
             :errors (mapv :error probe-errors)}

            (empty? present-keys)
            {:checked? false :valid? true}

            :else
            (let [results (mapv #(verify-snapshot-manifest-with-ops! get-fn exists-fn %) present-keys)
                  failed (filter (complement :found?) results)]
              {:checked? true
               :valid? (empty? failed)
               :verified-snapshots (mapv :snapshot-id results)
               :errors (mapv :error failed)})))
        {:checked? true
         :valid? false
         :errors [(str "No direct verification endpoint configured for snapshot store " (:store backend))]}))))

(defn- direct-lookup!
  "Verifies the key or every partition's latest.json (plus referenced metadata.json & SSTs)
  directly from the test driver host against a manifest backend's direct_endpoint, reading
  credentials on-demand from disk. Never overwrites an existing latest.json before checking it."
  [test node backend]
  (let [store (:store backend)]
    (cond
      (#{:s3-snapshot :gcs-snapshot :azure-snapshot} store)
      (when-let [{:keys [get-fn exists-fn]} (snapshot-ops-for-test test backend)]
        (let [keys (snapshot-latest-keys backend)
              probes (mapv (fn [k] (assoc (exists-fn k) :key k)) keys)
              probe-errors (vec (filter (fn [p] (and (not (:found? p)) (not (:not-found? p)))) probes))]
          (if (seq probe-errors)
            {:found? false
             :error (str "Snapshot existence probe failed before verification: "
                         (str/join "; " (map :error probe-errors)))}
            (do
              ;; Only trigger a fresh snapshot when every partition's latest.json is confirmed 404.
              ;; If Restate's periodic snapshotter already has an export in flight, wait for it
              ;; and skip overwriting if it publishes latest.json (or surfaces a non-404 probe error).
              (when (every? :not-found? probes)
                (trigger-snapshot!
                 test node
                 {:already-present?
                  (fn []
                    (let [reprobes (mapv exists-fn keys)]
                      (or (some (fn [p] (and (not (:found? p)) (not (:not-found? p)))) reprobes)
                          (every? :found? reprobes))))}))
              (let [results (mapv #(verify-snapshot-manifest-with-ops! get-fn exists-fn %) keys)
                    failed (filter (complement :found?) results)]
                (if (empty? failed)
                  {:found? true
                   :verified-keys keys
                   :verified-snapshots (mapv :snapshot-id results)}
                  {:found? false
                   :error (str/join "; " (map :error failed))}))))))

      (= :gcs store)
      (when-let [endpoint (get-in test [:cluster-manifest :backends :gcs :direct_endpoint])]
        (gcs-object-exists? {:endpoint endpoint
                             :bucket (:bucket backend)
                             :key (:key backend)}))

      :else
      (let [cfg (get-in test [:cluster-manifest :backends store])]
        (when-let [endpoint (:direct_endpoint cfg)]
          (let [{:keys [access-key-id secret-access-key]} (manifest/backend-creds test store)
                region (:region cfg "us-east-1")]
            (case store
              :s3 (sigv4/s3-object-exists?
                   {:endpoint endpoint
                    :region region
                    :access-key-id access-key-id
                    :secret-access-key secret-access-key
                    :bucket (:bucket backend)
                    :key (:key backend)})
              :dynamodb (sigv4/dynamodb-item-exists?
                         {:endpoint endpoint
                          :region region
                          :access-key-id access-key-id
                          :secret-access-key secret-access-key
                          :table (:table backend)
                          :key (:key backend)})
              nil)))))))

(defn verifying-nemesis
  "Wraps a nemesis so that it also handles the final lookup of the expected key or snapshot."
  [base backend]
  (nemesis/compose
   {#{:start :stop} base
    #{verify-f}
    (reify nemesis/Nemesis
      (setup! [this _test] this)
      (invoke! [_this test op]
        (let [node (first (:nodes test))
              result (try
                       (or (direct-lookup! test node backend)
                           (if (= :s3-snapshot (:store backend))
                             (do
                               (trigger-snapshot! test node)
                               (let [keys (snapshot-latest-keys backend)]
                                 (doseq [k keys]
                                   (c/on-nodes test [node]
                                               (fn [_test _node]
                                                 (lookup! {:store :s3
                                                           :bucket (:bucket backend)
                                                           :key k}))))
                                 {:found? true :verified-keys keys}))
                             (do
                               (c/on-nodes test [node] (fn [_test _node] (lookup! backend)))
                               {:found? true})))
                       (catch Exception e
                         {:found? false
                          :error (or (:err (ex-data e)) (.getMessage e))}))]
          (info "Metadata backend check for" (location backend) "on" node ":" result)
          (assoc op :value (assoc result :location (location backend)))))
      (teardown! [_this _test]))}))

(def final-phase
  "Generator phase that runs the lookup once, after the workload has finished."
  (gen/nemesis {:type :info, :f verify-f}))

(defn checker
  "Valid only if the final lookup found the expected key or every partition's latest.json."
  [backend]
  (reify checker/Checker
    (check [_this _test history _opts]
      (let [result (->> history
                        (filter #(and (= :nemesis (:process %))
                                      (= verify-f (:f %))
                                      (map? (:value %))))
                        last
                        :value)]
        (merge {:location (location backend)}
               (cond
                 (nil? result) {:valid? false, :error "the expected key was never looked up"}
                 (:found? result) (cond-> {:valid? true}
                                    (:verified-keys result) (assoc :verified-keys (:verified-keys result)))
                 :else {:valid? false, :error (:error result)}))))))
