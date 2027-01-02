; Copyright (c) 2023-2026 - Restate Software, Inc., Restate GmbH
;
; This file is part of the Restate Jepsen test suite,
; which is released under the MIT license.
;
; You can find a copy of the license in file LICENSE in the root
; directory of this repository or package, or at
; https://github.com/restatedev/jepsen/blob/main/LICENSE

(ns restate.jepsen.test
  (:require [clojure.test :refer :all]
            [restate.jepsen :refer [restate-test]]
            [restate.jepsen.common :refer [aws-creds get-env]]
            [jepsen.checker :as checker]
            [jepsen.client :as client]
            [jepsen.history :as h]
            [restate.jepsen.aws-sigv4 :as sigv4]
            [restate.jepsen.cluster-manifest :as manifest]
            [restate.jepsen.fault-actuator :as fault]
            [restate.jepsen.idem-ingress :as idem-ingress]
            [restate.jepsen.local-docker :as local-docker]
            [restate.jepsen.metadata-backend :as metadata-backend]
            [restate.jepsen.checker.tail-ok :refer [all-nodes-ok-after-final-heal]]
            [restate.jepsen.set-metadata-store :as set-mds]
            [restate.jepsen.set-ops :as set-ops]
            [restate.jepsen.set-virtual-object :as set-vo]
            [restate.jepsen.vo-exclusive :as vo-exclusive]
            [restate.util :as u]))

(deftest aws-creds-test
  (testing "CLI opts take precedence over environment variables"
    (with-redefs [get-env (fn [var]
                            (case var
                              "AWS_ACCESS_KEY_ID" "env-access-key"
                              "AWS_SECRET_ACCESS_KEY" "env-secret-key"
                              nil))]
      (let [opts {:access-key-id "cli-access-key"
                  :secret-access-key "cli-secret-key"}
            result (aws-creds opts)]
        (is (= "cli-access-key" (:access-key-id result)))
        (is (= "cli-secret-key" (:secret-access-key result))))))

  (testing "Environment variables are used when CLI opts not provided"
    (with-redefs [get-env (fn [var]
                            (case var
                              "AWS_ACCESS_KEY_ID" "env-access-key"
                              "AWS_SECRET_ACCESS_KEY" "env-secret-key"
                              nil))]
      (let [opts {}
            result (aws-creds opts)]
        (is (= "env-access-key" (:access-key-id result)))
        (is (= "env-secret-key" (:secret-access-key result))))))

  (testing "Returns nil when neither CLI opts nor env vars are available"
    (with-redefs [get-env (fn [var] nil)]
      (let [opts {}
            result (aws-creds opts)]
        (is (= nil (:access-key-id result)))
        (is (= nil (:secret-access-key result))))))

  (testing "Mixed precedence - CLI access key with env secret key"
    (with-redefs [get-env (fn [var]
                            (case var
                              "AWS_ACCESS_KEY_ID" "env-access-key"
                              "AWS_SECRET_ACCESS_KEY" "env-secret-key"
                              nil))]
      (let [opts {:access-key-id "cli-access-key"}
            result (aws-creds opts)]
        (is (= "cli-access-key" (:access-key-id result)))
        (is (= "env-secret-key" (:secret-access-key result)))))))

(deftest workload-gcs-validation-test
  (let [credentials-file (doto (java.io.File/createTempFile "gcp-credentials" ".json") .deleteOnExit)]
    (spit credentials-file "{}")

    (testing "workload-gcs requires a bucket"
      (is (thrown-with-msg? IllegalArgumentException
                            #"Required parameter missing: :gcs-bucket"
                            (set-mds/workload-gcs {:unique-id "test-id"
                                                   :gcp-credentials-file (.getPath credentials-file)}))))

    (testing "workload-gcs requires a credentials file"
      (is (thrown-with-msg? IllegalArgumentException
                            #"Required parameter missing: :gcp-credentials-file"
                            (set-mds/workload-gcs {:gcs-bucket "test-bucket"
                                                   :unique-id "test-id"}))))

    (testing "workload-gcs mounts the credentials file and points Restate at the bucket"
      (let [workload-opts (:workload-opts (set-mds/workload-gcs {:gcs-bucket "test-bucket"
                                                                 :unique-id "test-id"
                                                                 :gcp-credentials-file (.getPath credentials-file)}))]
        (is (= {(.getPath credentials-file) set-mds/gcp-credentials-mount-path}
               (:mounted-files workload-opts)))
        (is (= "gs://test-bucket/metadata-test-id"
               (get-in workload-opts [:additional-env :RESTATE_METADATA_CLIENT__PATH])))
        (is (= set-mds/gcp-credentials-mount-path
               (get-in workload-opts [:additional-env :GOOGLE_APPLICATION_CREDENTIALS])))))))

(defn- metadata-client-type
  "The metadata client type a workload configures, via its environment or its config file."
  [workload]
  (let [{:keys [additional-env restate-config-toml]} (:workload-opts workload)]
    (or (:RESTATE_METADATA_CLIENT__TYPE additional-env)
        (second (re-find #"(?m)^type = \"([^\"]+)\"" (slurp (str "resources/" restate-config-toml)))))))

(deftest external-metadata-workloads-select-their-backend-test
  ;; Without an explicit type, Restate falls back to the replicated metadata store and ignores
  ;; the object-store path, so these workloads would silently test the wrong backend.
  (let [opts {:unique-id "test-id"
              :metadata-bucket "test-bucket"
              :dynamodb-table "test-table"
              :access-key-id "test-key"
              :secret-access-key "test-secret"
              :s3-endpoint-url "http://minio:9000"}]
    (is (= "object-store" (metadata-client-type (set-mds/workload-s3 opts))))
    (is (= "object-store" (metadata-client-type (set-mds/workload-gcs
                                                  (assoc opts
                                                         :gcs-bucket "test-bucket"
                                                         :gcp-credentials-file (.getPath (doto (java.io.File/createTempFile "gcp-credentials" ".json") .deleteOnExit)))))))
    (is (= "object-store" (metadata-client-type (set-mds/workload-minio opts))))
    (is (= "dynamo-db" (metadata-client-type (set-mds/workload-ddb opts))))))

(deftest workloads-declare-their-metadata-backend-test
  (let [opts {:unique-id "test-id" :metadata-bucket "test-bucket" :dynamodb-table "test-table"}]
    (is (= "s3://test-bucket/metadata-test-id/jepsen-set"
           (metadata-backend/location (:metadata-backend (set-mds/workload-s3 opts)))))
    (is (= "dynamodb://test-table/test-id_jepsen-set"
           (metadata-backend/location (:metadata-backend (set-mds/workload-ddb opts)))))
    (is (= "gs://test-bucket/metadata-test-id/jepsen-set"
           (metadata-backend/location
            (:metadata-backend (set-mds/workload-gcs
                                (assoc opts
                                       :gcs-bucket "test-bucket"
                                       :gcp-credentials-file (.getPath (doto (java.io.File/createTempFile "gcp-credentials" ".json") .deleteOnExit))))))))
    (is (nil? (:metadata-backend (set-mds/workload opts))))))

(deftest metadata-backend-checker-test
  (let [backend {:store :s3 :bucket "b" :key "k"}
        check (fn [history] (checker/check (metadata-backend/checker backend) {} history {}))
        verify-op (fn [value] {:process :nemesis :type :info :f :verify-metadata-backend :value value})
        client-ops [{:process 0 :type :invoke :f :read} {:process 0 :type :ok :f :read :value #{}}]]
    (testing "passes when the lookup found the key"
      (is (= {:valid? true :location "s3://b/k"}
             (check (concat client-ops [(verify-op nil) (verify-op {:found? true})])))))
    (testing "fails when the lookup did not find the key"
      (is (= {:valid? false :location "s3://b/k" :error "404"}
             (check (concat client-ops [(verify-op nil) (verify-op {:found? false :error "404"})])))))
    (testing "fails when no lookup happened"
      (is (false? (:valid? (check client-ops)))))))

(deftest workload-rate-cap-test
  (let [opts {:nodes ["n1" "n2" "n3"] :concurrency 3 :time-limit 10 :dedicated-service-nodes 0
              :num-partitions 1 :nemesis "none" :ssh {:dummy? true}}]
    (testing "a workload's max-rate caps --rate"
      (is (= set-mds/gcs-max-rate
             (:rate (restate-test
                     (assoc opts :workload "set-mds-gcs" :rate 100 :gcs-bucket "b"
                            :gcp-credentials-file (.getPath (doto (java.io.File/createTempFile "gcp-credentials" ".json") .deleteOnExit))))))))
    (testing "workloads without a cap keep --rate"
      (is (= 100 (:rate (restate-test (assoc opts :workload "set-mds" :rate 100))))))
    (testing "a lower --rate stays below the cap"
      (is (= 1 (:rate (restate-test
                       (assoc opts :workload "set-mds-gcs" :rate 1 :gcs-bucket "b"
                              :gcp-credentials-file (.getPath (doto (java.io.File/createTempFile "gcp-credentials" ".json") .deleteOnExit))))))))))

(deftest unique-run-ids-test
  (let [opts {:nodes ["n1"] :concurrency 1 :rate 10 :time-limit 10 :dedicated-service-nodes 0
              :num-partitions 1 :nemesis "none" :ssh {:dummy? true} :workload "set-mds"}]
    (is (not= (:cluster-name (restate-test opts)) (:cluster-name (restate-test opts))))))

(deftest set-metadata-store-setup-writes-once-test
  (let [nodes ["a.example" "b.example" "c.example"]
        writes (atom [])
        client (:client (set-mds/workload {:unique-id "test-id"
                                           :nodes nodes
                                           :dedicated-service-nodes 0}))]
    (with-redefs [hato.client/put (fn [url _] (swap! writes conj url))]
      (doall (pmap #(client/setup! (client/open! client {:nodes nodes} %) {:nodes nodes}) nodes)))
    (is (= 1 (count @writes)))
    (is (clojure.string/includes? (first @writes) "a.example"))))

(deftest heal-checker-tolerates-one-error-per-node-test
  (let [heal {:process :nemesis :type :info :f :stop}
        op (fn [type & [error]] (cond-> {:process 0 :type type :f :add :node "n1"}
                                  error (assoc :error error)))
        valid? (fn [before-heal after-heal]
                 (:valid? (checker/check (all-nodes-ok-after-final-heal) {}
                                         (concat before-heal [heal] after-heal) {})))]
    (testing "a single throttled write at the end of an otherwise healthy tail"
      (is (true? (valid? [] (concat (repeat 5 (op :ok)) [(op :info :unhandled-exception)])))))
    (testing "lost preconditions are definite failures, not errors"
      (is (true? (valid? [] (repeat 5 (op :fail :precondition-failed))))))
    (testing "repeated timeouts after the heal, even when the node answers again"
      (is (false? (valid? [] (concat (repeat 3 (op :info :timeout)) [(op :ok)])))))
    (testing "errors before the final heal do not count"
      (is (true? (valid? (repeat 5 (op :info :timeout)) (repeat 5 (op :ok))))))))

(deftest cluster-manifest-apply-and-routing-test
  (let [tmp (doto (java.io.File/createTempFile "cluster-manifest" ".json") .deleteOnExit)]
    (spit tmp (str "{\"version\":1,\"provider\":\"local-docker\",\"cluster_id\":\"local\","
                   "\"networks\":{\"mesh\":\"restate-jepsen-mesh\",\"mgmt\":\"restate-jepsen-mgmt\"},"
                   "\"service_url\":\"http://10.99.0.12:9080\","
                   "\"nodes\":["
                   "{\"id\":\"n1\",\"node_id\":1,\"zone\":\"az-a\",\"container_name\":\"c1\","
                   "\"mesh_ip\":\"10.99.1.11\",\"internal_addr\":\"http://10.99.1.11:5122\","
                   "\"ingress_url\":\"http://127.0.0.1:28081\",\"admin_url\":\"http://127.0.0.1:29071\","
                   "\"ingress_port\":28081,\"admin_port\":29071}],"
                   "\"backends\":{"
                   "\"s3\":{\"bucket\":\"b1\",\"endpoint\":\"http://10.99.0.10:7070\","
                   "\"direct_endpoint\":\"http://127.0.0.1:29000\",\"region\":\"us-east-1\","
                   "\"access_key_id\":\"k\",\"secret_access_key\":\"s\"},"
                   "\"dynamodb\":{\"table\":\"t1\",\"endpoint\":\"http://10.99.0.11:8000\","
                   "\"direct_endpoint\":\"http://127.0.0.1:28000\",\"region\":\"us-east-1\","
                   "\"access_key_id\":\"k\",\"secret_access_key\":\"s\"}}}"))
    (let [m (manifest/load-manifest (.getPath tmp))
          opts (manifest/apply-manifest {:dedicated-service-nodes 0} m)]
      (is (true? (manifest/local-docker? opts)))
      (is (= ["n1"] (:nodes opts)))
      (is (= {:dummy? true} (:ssh opts)))
      (is (= "http://127.0.0.1:28081" (u/ingress-url "n1" opts)))
      (is (= "http://127.0.0.1:29071" (u/admin-url "n1" opts)))
      (is (= "http://10.99.0.10:7070"
             (get-in (set-mds/workload-s3 (assoc opts :unique-id "u1"))
                     [:workload-opts :additional-env :RESTATE_METADATA_CLIENT__AWS_ENDPOINT_URL])))
      (is (= "http://10.99.0.11:8000"
             (get-in (set-mds/workload-ddb (assoc opts :unique-id "u1"))
                     [:workload-opts :additional-env :RESTATE_METADATA_CLIENT__AWS_ENDPOINT_URL])))
      (is (= "http://10.99.0.10:7070"
             (get-in (set-vo/workload-s3 (assoc opts :unique-id "u1"))
                     [:workload-opts :additional-env :RESTATE_WORKER__SNAPSHOTS__AWS_ENDPOINT_URL]))))))

(deftest sigv4-header-signing-test
  (let [headers (sigv4/sign-headers {:method :head
                                     :url "http://127.0.0.1:29000/restate-jepsen/metadata-1/jepsen-set"
                                     :service "s3"
                                     :region "us-east-1"
                                     :access-key-id "jepsen"
                                     :secret-access-key "jepsen-secret"
                                     :timestamp (java.time.ZonedDateTime/parse "2026-12-28T00:00:00Z")})]
    (is (= "20261228T000000Z" (get headers "x-amz-date")))
    (is (clojure.string/starts-with? (get headers "authorization")
                                     "AWS4-HMAC-SHA256 Credential=jepsen/20261228/us-east-1/s3/aws4_request, SignedHeaders=host;x-amz-content-sha256;x-amz-date, Signature="))))

(deftest fis-nemesis-requires-local-manifest-test
  (let [opts {:nodes ["n1" "n2" "n3"] :concurrency 3 :time-limit 10 :rate 10
              :dedicated-service-nodes 0 :num-partitions 1 :ssh {:dummy? true}
              :workload "set-vo" :nemesis "zonal-partition"}]
    (is (thrown-with-msg? IllegalArgumentException
                          #"requires --cluster-manifest"
                          (restate-test opts)))))

(deftest fault-actuator-zone-resolution-test
  (let [test {:cluster-manifest
              {:nodes [{:id "n1" :zone "az-a"}
                       {:id "n2" :zone "az-b"}
                       {:id "n3" :zone "az-c"}]
               :fault_plane {:zones {:az-a "10.99.1.0/24"
                                     :az-b "10.99.2.0/24"
                                     :az-c "10.99.3.0/24"}}}}]
    (is (= {"az-a" "10.99.1.0/24" "az-b" "10.99.2.0/24" "az-c" "10.99.3.0/24"}
           (fault/zones-map test)))
    (is (= ["n2"] (fault/nodes-in-zone test "az-b")))
    (is (= ["n3"] (fault/nodes-in-zone test :az-c)))))

(deftest post-heal-disjoint-set-ops-catches-lost-write-test
  (let [check (fn [history]
                (:valid? (checker/check (checker/set-full {:linearizable? true}) {} (h/history history) {})))
        first-post-heal-val (:value (first (set-ops/w 10000000)))
        history [{:process 0 :type :invoke :f :add :value 0 :index 0 :time 1}
                 {:process 0 :type :ok     :f :add :value 0 :index 1 :time 2}
                 {:process 1 :type :invoke :f :read :value nil :index 2 :time 3}
                 {:process 1 :type :ok     :f :read :value #{} :index 3 :time 4}
                 {:process 0 :type :invoke :f :add :value first-post-heal-val :index 4 :time 5}
                 {:process 0 :type :ok     :f :add :value first-post-heal-val :index 5 :time 6}
                 {:process 1 :type :invoke :f :read :value nil :index 6 :time 7}
                 {:process 1 :type :ok     :f :read :value #{first-post-heal-val} :index 7 :time 8}]]
    (is (false? (check history)))))

(deftest tail-ok-rejects-missing-and-unavailable-nodes-test
  (let [heal {:process :nemesis :type :info :f :stop}
        test-3 {:nodes ["n1" "n2" "n3"] :dedicated-service-nodes 0}
        check (fn [t history]
                (:valid? (checker/check (all-nodes-ok-after-final-heal) t history {})))]
    (testing "fails when no client operations occur after heal"
      (is (false? (check test-3 [heal]))))
    (testing "fails when n2 and n3 have no post-heal responses"
      (is (false? (check test-3 [heal {:process 0 :type :ok :f :read :node "n1"}]))))
    (testing "fails when a node returns :fail :connect repeatedly"
      (is (false? (check test-3
                         (concat [heal
                                  {:process 0 :type :ok :f :read :node "n1"}
                                  {:process 2 :type :ok :f :read :node "n3"}]
                                 (repeat 5 {:process 1 :type :fail :f :read :error :connect :node "n2"}))))))
    (testing "passes when all 3 expected nodes have post-heal authoritative responses"
      (is (true? (check test-3
                        [heal
                         {:process 0 :type :ok :f :read :node "n1"}
                         {:process 1 :type :ok :f :read :node "n2"}
                         {:process 2 :type :ok :f :read :node "n3"}]))))))

(deftest fault-coverage-checker-test
  (let [check (fn [history]
                (checker/check (fault/fault-coverage-checker) {} history {}))]
    (testing "fails when nemesis throws an exception"
      (is (false? (:valid? (check [{:process :nemesis :type :info :f :start :exception "boom"}])))))
    (testing "fails on :no-target followed by :not-started"
      (is (false? (:valid? (check [{:process :nemesis :type :info :f :start :value :no-target}
                                   {:process :nemesis :type :info :f :stop :value :not-started}])))))
    (testing "fails on empty start and stop maps"
      (is (false? (:valid? (check [{:process :nemesis :type :info :f :start :value {}}
                                   {:process :nemesis :type :info :f :stop :value {}}])))))
    (testing "fails on stop followed by unhealed start"
      (is (false? (:valid? (check [{:process :nemesis :type :info :f :stop :value :not-started}
                                   {:process :nemesis :type :info :f :start
                                    :value {:fault :zonal-partition :nodes ["n1"] :verified-active? true}}])))))
    (testing "fails on mismatched fault start and heal"
      (is (false? (:valid? (check [{:process :nemesis :type :info :f :start
                                    :value {:fault :zonal-partition :nodes ["n1"] :verified-active? true}}
                                   {:process :nemesis :type :info :f :stop
                                    :value {:healed :asymmetric-partition :verified-healed? true}}])))))
    (testing "fails when ebs-pause blocked zero FUSE operations or zero ms"
      (is (false? (:valid? (check [{:process :nemesis :type :info :f :start
                                    :value {:fault :ebs-pause :nodes ["n1"]}}
                                   {:process :nemesis :type :info :f :stop
                                    :value {:healed :ebs-pause :paused-ops-delta 0 :blocked-ms-delta 0 :in-flight-paused 0}}]))))
      (is (false? (:valid? (check [{:process :nemesis :type :info :f :start
                                    :value {:fault :ebs-pause :nodes ["n1"]}}
                                   {:process :nemesis :type :info :f :stop
                                    :value {:healed :ebs-pause :paused-ops-delta 1 :blocked-ms-delta 0 :in-flight-paused 0}}])))))
    (testing "fails when s3-commit-drop confirmed zero 2xx commits dropped"
      (is (false? (:valid? (check [{:process :nemesis :type :info :f :start
                                    :value {:fault :s3-commit-drop :nodes ["n1"]}}
                                   {:process :nemesis :type :info :f :stop
                                    :value {:healed :s3-commit-drop :faulted-delta 5 :committed-and-dropped-delta 0}}])))))
    (testing "passes when ebs-pause proves blocked ops, positive blocked-ms, and clean drain"
      (is (true? (:valid? (check [{:process :nemesis :type :info :f :start
                                   :value {:fault :ebs-pause :nodes ["n1"]}}
                                  {:process :nemesis :type :info :f :stop
                                   :value {:healed :ebs-pause :paused-ops-delta 12 :blocked-ms-delta 5100 :in-flight-paused 0}}])))))
    (testing "passes on legacy partition cycle with trailing idle :not-started heal"
      (is (true? (:valid? (check [{:process :nemesis :type :info :f :start :value {"n1" [:isolated "n1" "az-a"]}}
                                  {:process :nemesis :type :info :f :stop :value {"n1" [:reconnected "n1" "az-a"]}}
                                  {:process :nemesis :type :info :f :stop :value :not-started}])))))))

(deftest manifest-strips-secrets-from-test-map-test
  (let [tmp (doto (java.io.File/createTempFile "cluster-secret" ".json") .deleteOnExit)]
    (spit tmp (str "{\"version\":1,\"provider\":\"local-docker\",\"cluster_id\":\"c\","
                   "\"networks\":{\"mesh\":\"m\",\"mgmt\":\"g\"},"
                   "\"nodes\":[{\"id\":\"n1\",\"node_id\":1,\"zone\":\"az-a\"}],"
                   "\"backends\":{\"s3\":{\"bucket\":\"b\",\"endpoint\":\"http://s3:7070\","
                   "\"access_key_id\":\"secret-ak\",\"secret_access_key\":\"secret-sk\"},"
                   "\"azure\":{\"container\":\"c\",\"endpoint\":\"http://az:10000/acct\","
                   "\"account_name\":\"acct\",\"account_key\":\"c2VjcmV0LWtleQ==\"}}}"))
    (let [m (manifest/load-manifest (.getPath tmp))]
      (is (nil? (get-in m [:backends :s3 :access_key_id])))
      (is (nil? (get-in m [:backends :s3 :secret_access_key])))
      (is (nil? (get-in m [:backends :azure :account_key])))
      (is (= {:access-key-id "secret-ak" :secret-access-key "secret-sk"}
             (manifest/backend-creds {:cluster-manifest-file (.getPath tmp)} :s3)))
      (is (= {:account-name "acct" :account-key "c2VjcmV0LWtleQ=="}
             (manifest/backend-creds {:cluster-manifest-file (.getPath tmp)} :azure)))))
  (testing "redact-cmd scrubs AWS, Azure, and generic *_KEY arguments"
    (let [redacted (local-docker/redact-cmd
                    ["create" "--env" "AZURE_STORAGE_ACCOUNT_KEY=supersecret=="
                     "--env" "RESTATE_METADATA_CLIENT__AWS_SECRET_ACCESS_KEY=awssec"
                     "--env" "GOOGLE_SERVICE_ACCOUNT_KEY={\"private_key\":\"x\"}"
                     "--env" "RESTATE_ADVERTISED_ADDRESS=http://10.99.1.11:5122"])]
      (is (not (some #(clojure.string/includes? % "supersecret") redacted)))
      (is (not (some #(clojure.string/includes? % "awssec") redacted)))
      (is (not (some #(clojure.string/includes? % "private_key") redacted)))
      (is (some #(= "AZURE_STORAGE_ACCOUNT_KEY=<redacted>" %) redacted))
      (is (some #(= "RESTATE_ADVERTISED_ADDRESS=http://10.99.1.11:5122" %) redacted)))))

(deftest parse-partition-processors-and-net-counters-test
  (let [sample (str "Alive partition processors (nodes config v4, partition table v1)\n"
                    " ID  NODE  MODE      STATUS  EPOCH  APPLIED\n"
                    " 0   N2:3  Leader    Active  e2     42\n"
                    " 0   N1:2  Follower  Active  e2     42\n"
                    " 1   N3:1  Leader    Active  e2     10\n")]
    (is (= [{:partition 0 :node "n2" :mode "Leader" :status "Active"}
            {:partition 0 :node "n1" :mode "Follower" :status "Active"}
            {:partition 1 :node "n3" :mode "Leader" :status "Active"}]
           (fault/parse-partition-processors sample))))
  (let [ipt (str "Chain JEPSEN_OUT (1 references)\n"
                 "    pkts      bytes target     prot opt in     out     source               destination\n"
                 "      120    14400 DROP       all  --  *      eth1    0.0.0.0/0            10.99.2.0/24\n"
                 "       45     5400 REJECT     tcp  --  *      eth1    0.0.0.0/0            10.99.3.0/24\n")]
    (is (= 165 (fault/parse-iptables-packet-count ipt)))))

(deftest sigv4-canonical-query-signing-test
  (let [headers (sigv4/sign-headers {:method :get
                                     :url "http://127.0.0.1:29000/restate-jepsen?prefix=snapshots-1%2F&list-type=2&max-keys=1"
                                     :service "s3"
                                     :region "us-east-1"
                                     :access-key-id "jepsen"
                                     :secret-access-key "jepsen-secret"
                                     :timestamp (java.time.ZonedDateTime/parse "2026-12-28T00:00:00Z")})]
    (is (clojure.string/includes? (get headers "authorization") "Signature="))))

(deftest nemesis-compatibility-validation-test
  (let [opts {:workload "set-vo"
              :nemesis "s3-brownout"
              :cluster-manifest {:fault_plane {:disk_fault_enabled false}}}]
    (is (thrown-with-msg? IllegalArgumentException
                          #"requires a workload using S3"
                          (fault/validate-nemesis-compatibility! opts {:uses-backends #{}})))
    (is (thrown-with-msg? IllegalArgumentException
                          #"requires disk-fault-fs"
                          (fault/validate-nemesis-compatibility! (assoc opts :nemesis "ebs-pause")
                                                                 {:uses-backends #{}})))
    (is (thrown-with-msg? IllegalArgumentException
                          #"requires a workload using GCS"
                          (fault/validate-nemesis-compatibility! (assoc opts :nemesis "gcs-brownout")
                                                                 {:uses-backends #{:s3}})))
    (is (thrown-with-msg? IllegalArgumentException
                          #"requires a workload using Azure Blob"
                          (fault/validate-nemesis-compatibility! (assoc opts :nemesis "azure-brownout")
                                                                 {:uses-backends #{:gcs}})))
    (is (nil? (fault/validate-nemesis-compatibility! (assoc opts :nemesis "gcs-commit-drop")
                                                     {:uses-backends #{:gcs}})))
    (is (nil? (fault/validate-nemesis-compatibility! (assoc opts :nemesis "azure-commit-drop")
                                                     {:uses-backends #{:azure}})))
    (is (thrown-with-msg? IllegalArgumentException
                          #"requires an S3 snapshot workload"
                          (fault/validate-nemesis-compatibility! (assoc opts :nemesis "snapshot-latest-commit-drop")
                                                                 {:uses-backends #{:s3}
                                                                  :metadata-backend {:store :s3}})))
    (is (nil? (fault/validate-nemesis-compatibility! (assoc opts :nemesis "snapshot-latest-commit-drop")
                                                     {:uses-backends #{:s3}
                                                      :metadata-backend {:store :s3-snapshot}})))))

(deftest vo-exclusive-analyzer-test
  (let [good-history [{:process 0 :type :invoke :f :increment :value "a"}
                      {:process 0 :type :ok :f :increment :value {:before 0 :after 1}}
                      {:process 1 :type :invoke :f :increment :value "b"}
                      {:process 1 :type :ok :f :increment :value {:before 1 :after 2}}
                      {:process 2 :type :invoke :f :read :value nil}
                      {:process 2 :type :ok :f :read :value 2}]
        good-witness {:total_enters 2 :total_exits 2 :overlaps []}]
    (testing "passes on monotonic increments with zero witness overlaps"
      (is (true? (:valid? (vo-exclusive/analyze-vo-exclusive good-history good-witness)))))
    (testing "fails when witness detects concurrent VO overlap"
      (is (false? (:valid? (vo-exclusive/analyze-vo-exclusive
                            good-history
                            (assoc good-witness :overlaps [{:key "k" :active_invocation_id "a" :incoming_invocation_id "b"}]))))))
    (testing "fails when intermediate read regresses even if final read matches max"
      (is (false? (:valid? (vo-exclusive/analyze-vo-exclusive
                            [{:process 0 :type :invoke :f :increment :value "a"}
                             {:process 0 :type :ok :f :increment :value {:before 0 :after 1}}
                             {:process 1 :type :invoke :f :increment :value "b"}
                             {:process 1 :type :ok :f :increment :value {:before 1 :after 2}}
                             {:process 2 :type :invoke :f :read :value nil}
                             {:process 2 :type :ok :f :read :value 1}
                             {:process 2 :type :invoke :f :read :value nil}
                             {:process 2 :type :ok :f :read :value 2}]
                            good-witness)))))
    (testing "fails on impossible sequence jump exceeding invoked increments"
      (is (false? (:valid? (vo-exclusive/analyze-vo-exclusive
                            [{:process 0 :type :invoke :f :increment :value "a"}
                             {:process 0 :type :ok :f :increment :value {:before 4 :after 5}}
                             {:process 2 :type :invoke :f :read :value nil}
                             {:process 2 :type :ok :f :read :value 5}]
                            good-witness)))))
    (testing "fails when acknowledged increment is lost"
      (is (false? (:valid? (vo-exclusive/analyze-vo-exclusive
                            [{:process 0 :type :invoke :f :increment :value "a"}
                             {:process 0 :type :ok :f :increment :value {:before 0 :after 1}}
                             {:process 1 :type :invoke :f :increment :value "b"}
                             {:process 1 :type :ok :f :increment :value {:before 1 :after 2}}
                             {:process 2 :type :invoke :f :read :value nil}
                             {:process 2 :type :ok :f :read :value 1}]
                            good-witness)))))
    (testing "fails when two increments return duplicate seq"
      (is (false? (:valid? (vo-exclusive/analyze-vo-exclusive
                            [{:process 0 :type :invoke :f :increment :value "a"}
                             {:process 0 :type :ok :f :increment :value {:before 0 :after 1}}
                             {:process 1 :type :invoke :f :increment :value "b"}
                             {:process 1 :type :ok :f :increment :value {:before 0 :after 1}}
                             {:process 2 :type :invoke :f :read :value nil}
                             {:process 2 :type :ok :f :read :value 1}]
                            good-witness)))))))

(deftest idem-ingress-analyzer-test
  (let [good-history [{:type :ok :f :execute :requested-op-id "k1" :value {:opId "k1" :invocationId "inv1" :effectSeq 1}}
                      {:type :ok :f :execute :requested-op-id "k1" :value {:opId "k1" :invocationId "inv1" :effectSeq 1}}]
        good-witness {:total_side_effects 1
                      :duplicate_invocations_for_op []
                      :multiple_executions_for_op []
                      :side_effect_records {:k1 [{:invocation_id "inv1" :effect_seq 1}]}}]
    (testing "passes when duplicate requests match witness ledger"
      (is (true? (:valid? (idem-ingress/analyze-idem-ingress good-history good-witness)))))
    (testing "fails when returned opId does not match requested idempotency key"
      (is (false? (:valid? (idem-ingress/analyze-idem-ingress
                            [{:type :ok :f :execute :requested-op-id "k1" :value {:opId "k2" :invocationId "inv1" :effectSeq 1}}]
                            good-witness)))))
    (testing "fails when acknowledged effectSeq does not match witness side_effect_records"
      (is (false? (:valid? (idem-ingress/analyze-idem-ingress
                            [{:type :ok :f :execute :requested-op-id "k1" :value {:opId "k1" :invocationId "inv1" :effectSeq 999}}]
                            good-witness)))))
    (testing "fails on unexpected repeated ctx.run execution unless kill-services retries allowed"
      (let [w (assoc good-witness :multiple_executions_for_op [{:op_id "k1" :invocation_ids ["inv1"] :count 2}])]
        (is (false? (:valid? (idem-ingress/analyze-idem-ingress good-history w {:allow-ctx-run-retries? false}))))
        (is (true? (:valid? (idem-ingress/analyze-idem-ingress good-history w {:allow-ctx-run-retries? true}))))))
    (testing "fails when witness observes two distinct invocation IDs for the same idempotency key"
      (is (false? (:valid? (idem-ingress/analyze-idem-ingress
                            good-history
                            (assoc good-witness :duplicate_invocations_for_op [{:op_id "k1" :invocation_ids ["inv1" "inv2"]}]))))))
    (testing "fails when two ok responses for the same key diverge"
      (is (false? (:valid? (idem-ingress/analyze-idem-ingress
                            [{:type :ok :f :execute :requested-op-id "k1" :value {:opId "k1" :invocationId "inv1" :effectSeq 1}}
                             {:type :ok :f :execute :requested-op-id "k1" :value {:opId "k1" :invocationId "inv2" :effectSeq 2}}]
                            good-witness)))))))

(deftest wave2-fault-coverage-rules-test
  (let [check (fn [history]
                (checker/check (fault/fault-coverage-checker) {} history {}))]
    (testing "network faults require positive packets-affected"
      (is (false? (:valid? (check [{:process :nemesis :type :info :f :start
                                    :value {:fault :zonal-partition :nodes ["n1"] :verified-active? true}}
                                   {:process :nemesis :type :info :f :stop
                                    :value {:healed :zonal-partition :packets-affected 0 :verified-healed? true}}]))))
      (is (true? (:valid? (check [{:process :nemesis :type :info :f :start
                                   :value {:fault :zonal-partition :nodes ["n1"] :verified-active? true}}
                                  {:process :nemesis :type :info :f :stop
                                   :value {:healed :zonal-partition :packets-affected 42 :verified-healed? true}}])))))
    (testing "clock-skew requires positive skewed-calls-delta and verified heal"
      (is (false? (:valid? (check [{:process :nemesis :type :info :f :start :value {:fault :clock-skew-forward :nodes ["n1"]}}
                                   {:process :nemesis :type :info :f :stop :value {:healed :clock-skew-forward :skewed-calls-delta 0 :verified-healed? true}}]))))
      (is (true? (:valid? (check [{:process :nemesis :type :info :f :start :value {:fault :clock-skew-forward :nodes ["n1"]}}
                                  {:process :nemesis :type :info :f :stop :value {:healed :clock-skew-forward :skewed-calls-delta 42 :verified-healed? true}}])))))
    (testing "lazyfs-quorum-powerloss requires positive dropped-at-kill evidence"
      (is (false? (:valid? (check [{:process :nemesis :type :info :f :start :value {:fault :lazyfs-quorum-powerloss :nodes ["n1" "n2"]}}
                                   {:process :nemesis :type :info :f :stop :value {:healed :lazyfs-quorum-powerloss :lazyfs-buffered-delta 15 :lazyfs-dropped-at-kill 0 :verified-healed? true}}]))))
      (is (true? (:valid? (check [{:process :nemesis :type :info :f :start :value {:fault :lazyfs-quorum-powerloss :nodes ["n1" "n2"]}}
                                  {:process :nemesis :type :info :f :stop :value {:healed :lazyfs-quorum-powerloss :lazyfs-buffered-delta 15 :lazyfs-dropped-at-kill 2 :verified-healed? true}}])))))
    (testing "multi-node hyperdisk fault fails when any target has zero blocked ops"
      (is (false? (:valid? (check [{:process :nemesis :type :info :f :start :value {:fault :hyperdisk-staggered-follower :nodes ["n1" "n2"]}}
                                   {:process :nemesis :type :info :f :stop
                                    :value {:healed :hyperdisk-staggered-follower :paused-ops-delta 2 :blocked-ms-delta 5000 :in-flight-paused 0
                                            :per-node-deltas {"n1" {:paused-ops-delta 2 :blocked-ms-delta 5000}
                                                              "n2" {:paused-ops-delta 0 :blocked-ms-delta 0}}}}])))))
    (testing "snapshot-restore-after-trim requires observed snapshot download/restore"
      (is (false? (:valid? (check [{:process :nemesis :type :info :f :start :value {:fault :snapshot-restore-after-trim :nodes ["n1"]}}
                                   {:process :nemesis :type :info :f :stop :value {:healed :snapshot-restore-after-trim :snapshot-restored? false :verified-healed? false}}]))))
      (is (true? (:valid? (check [{:process :nemesis :type :info :f :start :value {:fault :snapshot-restore-after-trim :nodes ["n1"]}}
                                  {:process :nemesis :type :info :f :stop :value {:healed :snapshot-restore-after-trim :snapshot-restored? true :verified-healed? true}}])))))
    (testing "legacy EC2 :network-healed idle stop passes and target mismatch fails"
      (is (true? (:valid? (check [{:process :nemesis :type :info :f :start :value {"n1" :isolated}}
                                  {:process :nemesis :type :info :f :stop :value {"n1" :reconnected}}
                                  {:process :nemesis :type :info :f :stop :value :network-healed}]))))
      (is (false? (:valid? (check [{:process :nemesis :type :info :f :start :value {"n1" :killed}}
                                   {:process :nemesis :type :info :f :stop :value {"n2" :restarted}}])))))
    (testing "tail-ok fails when no :ok :read is invoked after the last acknowledged :add"
      (let [heal {:process :nemesis :type :info :f :stop}
            t {:nodes ["n1" "n2" "n3"] :dedicated-service-nodes 0}]
        (is (false? (:valid? (checker/check (all-nodes-ok-after-final-heal) t
                                            [heal
                                             {:process 0 :type :invoke :f :read :value nil}
                                             {:process 0 :type :ok :f :read :value #{} :node "n1"}
                                             {:process 1 :type :invoke :f :add :value 1}
                                             {:process 1 :type :ok :f :add :value 1 :node "n2"}
                                             {:process 2 :type :invoke :f :add :value 2}
                                             {:process 2 :type :ok :f :add :value 2 :node "n3"}]
                                            {}))))))))

(deftest pr42-hardening-regressions-test
  (testing "Azure SharedKey uses fixed-width two-digit day on single-digit dates"
    (let [dt (java.time.ZonedDateTime/parse "2026-01-05T09:05:03Z")
          hdrs (metadata-backend/azure-shared-key-headers
                {:method :get
                 :account-name "devstoreaccount1"
                 :account-key "Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw=="
                 :resource-path "/devstoreaccount1/restate-jepsen/snapshots-1/0/latest.json"
                 :date-time dt})]
      (is (= "Mon, 05 Jan 2026 09:05:03 GMT" (get hdrs "x-ms-date")))
      (is (clojure.string/starts-with? (get hdrs "authorization") "SharedKey devstoreaccount1:"))))

  (testing "verify-snapshot-manifest-with-ops! verifies SST size, rejects mismatch, and retries on retention rotation"
    (let [calls (atom 0)
          get-fn (fn [k]
                   (cond
                     (= k "p/0/latest.json")
                     (let [n (swap! calls inc)]
                       (if (= n 1)
                         {:found? true :body "{\"path\":\"snap1\",\"snapshot_id\":1}"}
                         {:found? true :body "{\"path\":\"snap2\",\"snapshot_id\":2}"}))

                     (= k "p/0/snap1/metadata.json")
                     {:found? false :status 404 :not-found? true :error "404"}

                     (= k "p/0/snap2/metadata.json")
                     {:found? true :body "{\"snapshot_id\":2,\"files\":[{\"name\":\"00001.sst\",\"size\":128}]}"}

                     :else {:found? false :status 404 :not-found? true}))
          exists-fn (fn [k]
                      (if (= k "p/0/snap2/00001.sst")
                        {:found? true :status 200 :content-length 128}
                        {:found? false :status 404 :not-found? true}))]
      (is (true? (:found? (metadata-backend/verify-snapshot-manifest-with-ops! get-fn exists-fn "p/0/latest.json")))))
    (let [get-fn (fn [k]
                   (case k
                     "p/0/latest.json" {:found? true :body "{\"path\":\"snap1\",\"snapshot_id\":1}"}
                     "p/0/snap1/metadata.json" {:found? true :body "{\"snapshot_id\":1,\"files\":[{\"name\":\"00001.sst\",\"size\":128}]}"}))
          bad-size-exists (fn [_] {:found? true :status 200 :content-length 64})]
      (is (false? (:found? (metadata-backend/verify-snapshot-manifest-with-ops! get-fn bad-size-exists "p/0/latest.json"))))))

  (testing "vo-exclusive rejects early impossible read before increments and excludes definite failed increments"
    (let [impossible-history [{:process 0 :type :invoke :f :read :value nil}
                              {:process 0 :type :ok :f :read :value 2}
                              {:process 1 :type :invoke :f :increment :value "a"}
                              {:process 1 :type :ok :f :increment :value {:before 2 :after 3}}
                              {:process 2 :type :invoke :f :increment :value "b"}
                              {:process 2 :type :fail :f :increment :value :err}
                              {:process 3 :type :invoke :f :increment :value "c"}
                              {:process 3 :type :fail :f :increment :value :err}
                              {:process 0 :type :invoke :f :read :value nil}
                              {:process 0 :type :ok :f :read :value 3}]
          good-witness {:total_enters 2 :total_exits 2 :overlaps []}]
      (is (false? (:valid? (vo-exclusive/analyze-vo-exclusive impossible-history good-witness))))))

  (testing "vo-exclusive allows same_invocation retry overlap diagnostics while failing cross-invocation overlaps"
    (let [h [{:process 0 :type :invoke :f :increment :value "a"}
             {:process 0 :type :ok :f :increment :value {:before 0 :after 1}}
             {:process 1 :type :invoke :f :read :value nil}
             {:process 1 :type :ok :f :read :value 1}]]
      (is (true? (:valid? (vo-exclusive/analyze-vo-exclusive
                           h {:total_enters 2 :total_exits 2
                              :overlaps [{:key "k" :same_invocation true :active_invocation_id "inv1" :incoming_invocation_id "inv1"}]}))))
      (is (false? (:valid? (vo-exclusive/analyze-vo-exclusive
                            h {:total_enters 2 :total_exits 2
                               :overlaps [{:key "k" :same_invocation false :active_invocation_id "inv1" :incoming_invocation_id "inv2"}]}))))))

  (testing "idem-ingress reconciles even when side_effect_records is empty and respects :nemesis-name none"
    (let [h [{:type :ok :f :execute :requested-op-id "k1" :value {:opId "k1" :invocationId "inv1" :effectSeq 1}}]
          empty-recs-witness {:total_side_effects 1
                              :duplicate_invocations_for_op []
                              :multiple_executions_for_op []
                              :side_effect_records {}}]
      (is (false? (:valid? (idem-ingress/analyze-idem-ingress h empty-recs-witness)))))
    (let [h [{:type :ok :f :execute :requested-op-id "k1" :value {:opId "k1" :invocationId "inv1" :effectSeq 1}}]
          retry-witness {:total_side_effects 2
                         :duplicate_invocations_for_op []
                         :multiple_executions_for_op [{:op_id "k1" :invocation_ids ["inv1"] :count 2}]
                         :side_effect_records {:k1 [{:invocation_id "inv1" :effect_seq 1}]}}]
      (with-redefs [vo-exclusive/fetch-witness-report (constantly retry-witness)]
        (is (false? (:valid? (checker/check (idem-ingress/idem-ingress-checker)
                                            {:nemesis (Object.) :nemesis-name "none"}
                                            h {}))))
        (is (true? (:valid? (checker/check (idem-ingress/idem-ingress-checker)
                                           {:nemesis (Object.) :nemesis-name "zonal-partition"}
                                           h {})))))))

  (testing "coverage checker fails closed for unchecked snapshot-latest-commit-drop, failed WAL heal, and missing Hyperdisk per-node deltas"
    (let [check (fn [history] (checker/check (fault/fault-coverage-checker) {} history {}))]
      (is (false? (:valid? (check [{:process :nemesis :type :info :f :start :value {:fault :snapshot-latest-commit-drop :nodes ["n1"]}}
                                   {:process :nemesis :type :info :f :stop :value {:healed :snapshot-latest-commit-drop :committed-and-dropped-delta 1
                                                                                   :manifest-check {:checked? false :valid? true}}}]))))
      (is (false? (:valid? (check [{:process :nemesis :type :info :f :start :value {:fault :snapshot-latest-commit-drop :nodes ["n1"]}}
                                   {:process :nemesis :type :info :f :stop :value {:healed :snapshot-latest-commit-drop :committed-and-dropped-delta 1
                                                                                   :manifest-check {:checked? true}}}]))))
      (is (true? (:valid? (check [{:process :nemesis :type :info :f :start :value {:fault :snapshot-latest-commit-drop :nodes ["n1"]}}
                                  {:process :nemesis :type :info :f :stop :value {:healed :snapshot-latest-commit-drop :committed-and-dropped-delta 1
                                                                                  :manifest-check {:checked? true :valid? true}}}]))))
      (is (false? (:valid? (check [{:process :nemesis :type :info :f :start :value {:fault :wal-bitflip-logstore :nodes ["n1"] :action "BITFLIP"}}
                                   {:process :nemesis :type :info :f :stop :value {:healed :wal-bitflip-logstore :verified-healed? false}}]))))
      (is (false? (:valid? (check [{:process :nemesis :type :info :f :start :value {:fault :hyperdisk-leader-stall :nodes ["n1"]}}
                                   {:process :nemesis :type :info :f :stop :value {:healed :hyperdisk-leader-stall :paused-ops-delta 2 :blocked-ms-delta 5000 :in-flight-paused 0}}]))))
      (testing "clipped trailing hyperdisk-staggered-follower cycle passes after a full cycle, fails if no full cycle ran"
        (let [full-start {:process :nemesis :type :info :f :start
                          :value {:fault :hyperdisk-staggered-follower :nodes ["n1" "n2"] :leader-before "n1" :staggered-follower "n2"}}
              full-stop {:process :nemesis :type :info :f :stop
                         :value {:healed :hyperdisk-staggered-follower :paused-ops-delta 2 :blocked-ms-delta 5000 :in-flight-paused 0
                                 :clipped-before-stagger? false
                                 :per-node-deltas {"n1" {:paused-ops-delta 1 :blocked-ms-delta 3000}
                                                   "n2" {:paused-ops-delta 1 :blocked-ms-delta 2000}}}}
              clipped-stop {:process :nemesis :type :info :f :stop
                            :value {:healed :hyperdisk-staggered-follower :paused-ops-delta 1 :blocked-ms-delta 500 :in-flight-paused 0
                                    :clipped-before-stagger? true
                                    :per-node-deltas {"n1" {:paused-ops-delta 1 :blocked-ms-delta 500}
                                                      "n2" {:paused-ops-delta 0 :blocked-ms-delta 0}}}}]
          (is (true? (:valid? (check [full-start full-stop full-start clipped-stop]))))
          (is (false? (:valid? (check [full-start clipped-stop])))))))

  (testing "trigger-snapshot! retries transient 'Snapshot export in progress' conflicts and respects :already-present?"
    (let [fake-test {:cluster-manifest {:provider "local-docker"
                                        :nodes [{:id "n1" :container_name "c-n1"}]}}
          in-progress-err {:exit 0
                           :out ""
                           :err "ERROR restatectl: Failed to create snapshot: SnapshotCreationFailed(\"Snapshot export in progress for partition 0\")"}]
      (testing "succeeds on retry after transient in-progress conflict"
        (let [calls (atom 0)]
          (with-redefs [clojure.java.shell/sh (fn [& _]
                                                (if (= 1 (swap! calls inc))
                                                  in-progress-err
                                                  {:exit 0 :out "Snapshot created" :err ""}))]
            (is (= "Snapshot created"
                   (metadata-backend/trigger-snapshot! fake-test "n1" {:timeout-ms 2000 :poll-ms 10})))
            (is (= 2 @calls)))))
      (testing "stops early when :already-present? becomes true after in-progress conflict"
        (let [calls (atom 0)]
          (with-redefs [clojure.java.shell/sh (fn [& _]
                                                (swap! calls inc)
                                                in-progress-err)]
            (is (nil? (metadata-backend/trigger-snapshot!
                       fake-test "n1"
                       {:timeout-ms 2000 :poll-ms 10 :already-present? (constantly true)})))
            (is (= 1 @calls)))))
      (testing "fails closed immediately on non-transient errors and on timeout"
        (let [calls (atom 0)]
          (with-redefs [clojure.java.shell/sh (fn [& _]
                                                (swap! calls inc)
                                                {:exit 0 :out "" :err "ERROR Failed to create snapshot: AccessDenied"})]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"AccessDenied"
                                  (metadata-backend/trigger-snapshot! fake-test "n1" {:timeout-ms 2000 :poll-ms 10})))
            (is (= 1 @calls))))
        (with-redefs [clojure.java.shell/sh (fn [& _] in-progress-err)]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Snapshot export in progress"
                                (metadata-backend/trigger-snapshot! fake-test "n1" {:timeout-ms 0 :poll-ms 10})))))))))
