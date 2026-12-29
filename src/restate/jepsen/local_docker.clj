; Copyright (c) 2023-2026 - Restate Software, Inc., Restate GmbH
;
; This file is part of the Restate Jepsen test suite,
; which is released under the MIT license.
;
; You can find a copy of the license in file LICENSE in the root
; directory of this repository or package, or at
; https://github.com/restatedev/jepsen/blob/main/LICENSE

(ns restate.jepsen.local-docker
  "Local Docker DB and Nemesis adapter driven by a local-docker TopologyManifest.
  Runs multi-node Restate clusters on a single Mac or Linux machine without SSH,
  host networking, or EC2 IMDS."
  (:require
   [clojure.java.shell :as sh]
   [clojure.string :as str]
   [clojure.tools.logging :refer [info]]
   [hato.client :as hc]
   [jepsen
    [db :as db]
    [nemesis :as nemesis]
    [store :as store]]
   [jepsen-patched.util :refer [await-fn]]
   [restate.http :as hu]
   [restate.jepsen.cluster-manifest :as manifest]
   [restate.jepsen.fault-actuator :as fault]
   [clj-commons.slingshot :refer [throw+]])
  (:import
   (java.io File)
   (java.util.concurrent TimeUnit)))

(defn redact-cmd
  "Redacts credential-bearing KEY=VAL arguments before logging or throwing Docker diagnostics."
  [cmd]
  (mapv (fn [arg]
          (if (re-find #"(?i)(SECRET|PASSWORD|TOKEN|ACCESS_KEY|ACCOUNT_KEY|API_KEY|PRIVATE_KEY|SERVICE_ACCOUNT_KEY|_KEY)=" arg)
            (str (first (str/split arg #"=" 2)) "=<redacted>")
            arg))
        cmd))

(defn- docker!
  "Executes a docker CLI command and throws on non-zero exit (redacting secret env args)."
  [& args]
  (let [cmd (mapv str (remove nil? args))
        {:keys [exit out err]} (apply sh/sh "docker" cmd)]
    (when-not (zero? exit)
      (let [safe-cmd (redact-cmd cmd)]
        (throw (ex-info (str "docker " (str/join " " safe-cmd) " failed (exit " exit "): " (str/trim err))
                        {:cmd safe-cmd :exit exit :out out :err err}))))
    out))

(defn- docker-try
  "Executes a docker CLI command, returning the sh result map without throwing."
  [& args]
  (let [cmd (mapv str (remove nil? args))]
    (apply sh/sh "docker" cmd)))

(defn- volume-name [node-spec]
  (str (:container_name node-spec) "-data"))

(defn- env-args [env-map]
  (mapcat (fn [[k v]]
            (when (some? v)
              ["--env" (str (name k) "=" v)]))
          env-map))

(defn- count-matching-lines [text regex]
  (->> (str/split-lines (or text ""))
       (filter #(re-find regex %))
       count))

(defn- restatectl-out [container & args]
  (let [{:keys [exit out]} (apply docker-try "exec" container "restatectl" args)]
    (when (zero? exit) out)))

(defn- wait-for-http-ok [url timeout-ms status-fn]
  (await-fn
   (fn []
     (let [res (hc/get url {:http-client hu/client
                            :timeout 2000
                            :throw-exceptions? false})]
       (if (= 200 (:status res))
         true
         (throw+ {:type :http-not-ready :url url :status (:status res)}))))
   {:log-message (str "Waiting for " url " to return HTTP 200")
    :log-interval 5000
    :retry-interval 500
    :timeout timeout-ms
    :status-fn (or status-fn (fn [_]))}))

(defn- wait-for-node-health [container timeout-ms]
  (await-fn
   (fn []
     (let [{:keys [exit out err]} (docker-try "exec" container "curl" "--fail" "--silent" "--show-error"
                                              "http://localhost:5122/health")]
       (if (zero? exit)
         out
         (throw+ {:type :node-not-healthy :container container :exit exit :err err}))))
   {:log-message (str "Waiting for " container " http://localhost:5122/health")
    :status-fn (fn [_] (info "Restate status on" container ":\n"
                             (or (restatectl-out container "status" "--extra") "<starting>")))
    :log-interval 5000
    :retry-interval 500
    :timeout timeout-ms}))

(defn- wait-for-partitions [container expected-count regex label]
  (let [timeout-ms (max 120000 (* 1000 expected-count))]
    (await-fn
     (fn []
       (let [out (restatectl-out container "partitions" "list")
             n (count-matching-lines out regex)]
         (if (= n expected-count)
           n
           (throw+ {:type :restate-pp-not-ready :found n :expected expected-count}))))
     {:log-message (str "Waiting for " expected-count " " label " partition processor(s) on " container)
      :status-fn (fn [_]
                   (info "Partitions on" container ":\n"
                         (or (restatectl-out container "partitions" "list") "<unavailable>")))
      :log-interval 5000
      :retry-interval 500
      :timeout timeout-ms})))

(defn- wait-for-deployment [container ingress-url]
  (await-fn
   (fn []
     (let [{:keys [exit out]} (docker-try "exec" container "restate" "sql" "-q" "--jsonl"
                                          "select count(*) as count from sys_deployment")]
       (if (and (zero? exit)
                (re-find #"\"count\"\s*:\s*[1-9]" out))
         true
         (throw+ {:type :service-deployments-not-ready :out out}))))
   {:log-message (str "Waiting for service deployment metadata on " container)
    :log-interval 5000
    :retry-interval 500
    :timeout 60000})
  (wait-for-http-ok (str ingress-url "/restate/call/Set/0/get") 60000 nil))

(defn db
  "A local-docker jepsen.db/DB managing multi-node Restate containers via the local Docker daemon."
  [opts]
  (reify
    db/DB
    (setup! [_db test node]
      (let [m (:cluster-manifest test)
            spec (manifest/node-spec test node)
            container (:container_name spec)
            net-agent (:net_agent_container spec)
            cluster-id (:cluster_id m "restate-jepsen-local")
            vol (volume-name spec)
            mesh-net (get-in m [:networks :mesh])
            mgmt-net (get-in m [:networks :mgmt])
            mesh-ip (:mesh_ip spec)
            node-id (:node_id spec)
            location (str "local." (:zone spec))
            fp (:fault_plane m)
            disk-fault? (true? (:disk_fault_enabled fp))
            tools-vol (:disk_fault_tools_volume fp)
            config-path (str "resources/" (:restate-config-toml test))
            metadata-addresses (str "["
                                    (str/join "," (map :internal_addr (:nodes m)))
                                    "]")
            pull-policy (or (:image-pull opts) "missing")
            mounted-file-args (mapcat (fn [[local-path container-path]]
                                        ["--volume" (str (.getAbsolutePath (File. local-path)) ":" container-path ":ro")])
                                      (:mounted-files test))
            bin-mount (when-let [bin (:restate-bin opts)]
                        ["--volume" (str (.getAbsolutePath (File. bin)) ":/usr/local/bin/restate-server:ro")])
            disk-fault-args (if disk-fault?
                              ["--device" "/dev/fuse"
                               "--cap-add" "SYS_ADMIN"
                               "--security-opt" "apparmor=unconfined"
                               "--volume" (str vol ":/restate-data-backing")
                               "--volume" (str tools-vol ":/opt/fault-tools:ro")
                               "--entrypoint" "/opt/fault-tools/disk-fault-entrypoint"]
                              ["--volume" (str vol ":/restate-data")])
            metadata-creds (cond
                             (contains? (:additional-env test) :RESTATE_METADATA_CLIENT__AWS_ENDPOINT_URL)
                             (let [store (if (= "dynamo-db" (get-in test [:additional-env :RESTATE_METADATA_CLIENT__TYPE]))
                                           :dynamodb
                                           :s3)
                                   {:keys [access-key-id secret-access-key]} (manifest/backend-creds test store)]
                               (cond-> {}
                                 access-key-id (assoc :RESTATE_METADATA_CLIENT__AWS_ACCESS_KEY_ID access-key-id)
                                 secret-access-key (assoc :RESTATE_METADATA_CLIENT__AWS_SECRET_ACCESS_KEY secret-access-key)))
                             :else {})
            snapshot-creds (when (contains? (:additional-env test) :RESTATE_WORKER__SNAPSHOTS__AWS_ENDPOINT_URL)
                             (let [{:keys [access-key-id secret-access-key]} (manifest/backend-creds test :s3)]
                               (cond-> {}
                                 access-key-id (assoc :RESTATE_WORKER__SNAPSHOTS__AWS_ACCESS_KEY_ID access-key-id)
                                 secret-access-key (assoc :RESTATE_WORKER__SNAPSHOTS__AWS_SECRET_ACCESS_KEY secret-access-key))))
            azure-creds (when (contains? (:additional-env test) :AZURE_STORAGE_ENDPOINT)
                          (let [{:keys [account-name account-key]} (manifest/backend-creds test :azure)]
                            (cond-> {}
                              account-name (assoc :AZURE_STORAGE_ACCOUNT_NAME account-name)
                              account-key (assoc :AZURE_STORAGE_ACCOUNT_KEY account-key))))
            env-map (merge {:RESTATE_DEFAULT_NUM_PARTITIONS (:num-partitions opts)
                            :RESTATE_METADATA_CLIENT__ADDRESSES metadata-addresses
                            :RESTATE_ADVERTISED_ADDRESS (:internal_addr spec)
                            :DO_NOT_TRACK "true"}
                           metadata-creds
                           snapshot-creds
                           azure-creds
                           (:additional-env test))]
        (info node "Preparing local Docker Restate node" container "in" location "(" mesh-ip ")"
              (if disk-fault? "[disk-fault-fs=on]" "[disk-fault-fs=off]"))
        (when (= node-id 1)
          (fault/clear-storage-rules! test {:strict? false :reset-stats? true})
          (fault/reset-witness! test))
        (when net-agent
          (docker-try "rm" "-f" net-agent))
        (docker-try "rm" "-f" container)
        (docker-try "volume" "rm" "-f" vol)
        (docker! "volume" "create"
                 "--label" (str "restate.jepsen.cluster=" cluster-id)
                 "--label" "restate.jepsen.role=restate-data"
                 vol)

        (apply docker!
               (concat
                ["create"
                 (str "--pull=" pull-policy)
                 "--name" container
                 "--hostname" node
                 "--label" (str "restate.jepsen.cluster=" cluster-id)
                 "--label" "restate.jepsen.role=restate-node"
                 "--label" (str "restate.jepsen.zone=" (:zone spec))
                 "--network" mgmt-net
                 "-p" (str "127.0.0.1:" (:ingress_port spec) ":8080")
                 "-p" (str "127.0.0.1:" (:admin_port spec) ":9070")]
                disk-fault-args
                mounted-file-args
                bin-mount
                (env-args env-map)
                [(:image test)
                 "--cluster-name" (:cluster-name test)
                 "--node-name" node
                 "--location" location
                 "--force-node-id" (str node-id)
                 "--auto-provision" (if (= node-id 1) "true" "false")
                 "--config-file" "/config.toml"]))

        (docker! "network" "connect" "--ip" mesh-ip mesh-net container)
        (docker! "cp" config-path (str container ":/config.toml"))

        (info node "Synchronizing local nodes before start...")
        (.await (:barrier test) 60 TimeUnit/SECONDS)

        (docker! "start" container)
        (fault/attach-net-agent! test node)
        (wait-for-node-health container (* 3 60 1000))

        (wait-for-partitions container (:num-partitions opts) #"Leader.*Active" "leader")
        (wait-for-partitions container (:num-partitions opts) #"Follower.*Active" "follower")

        (when (= node-id 1)
          (let [service-url (:service_url m)]
            (info "Registering SDK services at" service-url "via" container)
            (docker! "exec" container "restate" "deployments" "register" service-url "--yes")
            (info "Restate cluster status:\n" (or (restatectl-out container "status" "--extra") ""))))

        (wait-for-deployment container (:ingress_url spec))
        (info node "Local Docker setup complete on" container)))

    (teardown! [_db test node]
      (let [spec (manifest/node-spec test node)
            container (:container_name spec)
            net-agent (:net_agent_container spec)
            vol (volume-name spec)]
        (info node "Tearing down local Docker Restate node" container)
        (when (= 1 (:node_id spec))
          (fault/clear-storage-rules! test {:strict? false}))
        (when net-agent
          (docker-try "rm" "-f" net-agent))
        (docker-try "rm" "-f" container)
        (docker-try "volume" "rm" "-f" vol)))

    db/LogFiles
    (log-files [_db test node]
      ;; With dummy SSH, Jepsen does not SCP log files, so write container logs directly into
      ;; the run's store directory for post-run inspection.
      (let [spec (manifest/node-spec test node)
            container (:container_name spec)
            {:keys [out err]} (docker-try "logs" "--timestamps" container)
            dest (store/path! test node "restate.log")]
        (spit dest (str out err))
        []))))

(defn- local-partition-nemesis
  "Partitions a random node from the mesh network while keeping its mgmt port reachable
  so Jepsen clients can still probe the isolated node for split-brain behavior."
  []
  (nemesis/node-start-stopper
   rand-nth
   (fn start [test node]
     (let [spec (manifest/node-spec test node)
           mesh-net (get-in test [:cluster-manifest :networks :mesh])]
       (docker! "network" "disconnect" mesh-net (:container_name spec))
       [:isolated node (:zone spec)]))
   (fn stop [test node]
     (let [spec (manifest/node-spec test node)
           mesh-net (get-in test [:cluster-manifest :networks :mesh])
           {:keys [exit err]} (docker-try "network" "connect" "--ip" (:mesh_ip spec) mesh-net (:container_name spec))]
       (when (and (not (zero? exit))
                  (not (str/includes? (or err "") "already exists")))
         (throw (ex-info (str "Failed to reconnect " (:container_name spec) " to " mesh-net ": " err)
                         {:node node :err err})))
       [:reconnected node (:zone spec)]))))

(defn- local-kill-nemesis []
  (nemesis/node-start-stopper
   rand-nth
   (fn start [test node]
     (let [spec (manifest/node-spec test node)]
       (docker! "kill" "-s" "KILL" (:container_name spec))
       [:killed node]))
   (fn stop [test node]
     (let [spec (manifest/node-spec test node)
           container (:container_name spec)]
       (docker! "start" container)
       (fault/attach-net-agent! test node)
       (wait-for-node-health container 30000)
       [:restarted node]))))

(defn- local-pause-nemesis []
  ;; Send SIGSTOP/SIGCONT to PID 1 (restate-server) instead of `docker pause`, which
  ;; deadlocks the Linux cgroup freezer when disk-fault-fs (FUSE) shares the same cgroup.
  (nemesis/node-start-stopper
   rand-nth
   (fn start [test node]
     (let [spec (manifest/node-spec test node)]
       (docker! "kill" "-s" "STOP" (:container_name spec))
       [:paused node]))
   (fn stop [test node]
     (let [spec (manifest/node-spec test node)]
       (docker! "kill" "-s" "CONT" (:container_name spec))
       [:resumed node]))))

(defn- local-nuke-state-nemesis []
  (nemesis/node-start-stopper
   rand-nth
   (fn start [test node]
     (let [spec (manifest/node-spec test node)
           container (:container_name spec)
           vol (volume-name spec)
           ts (System/currentTimeMillis)]
       (docker! "kill" "-s" "KILL" container)
       (let [db-rel (if (fault/disk-fault-enabled? test)
                      (str "data/" node "/db")
                      (str node "/db"))]
         (docker! "run" "--rm"
                  "--volume" (str vol ":/restate-data")
                  "alpine:3.22"
                  "sh" "-ec"
                  (str "test -d /restate-data/" db-rel " && "
                       "mv /restate-data/" db-rel " /restate-data/" db-rel "." ts)))
       (docker! "start" container)
       (fault/attach-net-agent! test node)
       (wait-for-node-health container 30000)
       [:nuked-partition-state node]))
   (fn stop [_test _node] [:no-op])))

(def nemeses
  "Local Docker implementations of the Restate Jepsen nemesis suite, including FIS-grade
  network, L7 storage/S3/DynamoDB, and FUSE3 EBS/disk fault injection."
  (merge
   {"none"                  nemesis/noop
    "kill-random-node"      (local-kill-nemesis)
    "pause-random-node"     (local-pause-nemesis)
    "nuke-partition-state"  (local-nuke-state-nemesis)
    "partition-random-node" (local-partition-nemesis)}
   fault/fis-nemeses))
