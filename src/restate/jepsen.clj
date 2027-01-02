; Copyright (c) 2023-2026 - Restate Software, Inc., Restate GmbH
;
; This file is part of the Restate Jepsen test suite,
; which is released under the MIT license.
;
; You can find a copy of the license in file LICENSE in the root
; directory of this repository or package, or at
; https://github.com/restatedev/jepsen/blob/main/LICENSE

(ns restate.jepsen
  (:require
   [clojure.java.io :as io]
   [clojure.java.shell :as sh]
   [clojure.string :as str]
   [clojure.tools.logging :refer [info]]
   [jepsen
    [checker :as checker]
    [cli :as cli]
    [control :as c]
    [db :as db]
    [generator :as gen]
    [nemesis :as nemesis]
    [tests :as tests]]
   [jepsen.checker.timeline :as timeline]
   [jepsen.control.util :as cu]
   [restate.jepsen.cluster-manifest :as manifest]
   [restate.jepsen.fault-actuator :as fault]
   [restate.jepsen.idem-ingress :as idem-ingress]
   [restate.jepsen.local-docker :as local-docker]
   [restate.jepsen.metadata-backend :as metadata-backend]
   [restate.jepsen.os :as os]
   [restate.jepsen.register-metadata-store :as register-mds]
   [restate.jepsen.register-virtual-object :as register-vo]
   [restate.jepsen.set-metadata-store :as set-mds]
   [restate.jepsen.set-virtual-object :as set-vo]
   [restate.jepsen.vo-exclusive :as vo-exclusive]
   [restate.util :as u])
  (:import
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute PosixFilePermissions)))

(def restate-config (str u/restate-root "config.toml"))
(def restate-logfile (str u/restate-root "restate.log"))
(def services-root "/opt/services/")
(def services-args (str services-root "services.js"))
(def services-pidfile (str services-root "services.pid"))
(def services-logfile (str services-root "services.log"))
(def node-binary "/usr/bin/node")

(defn app-service-url [opts]
  (case (:dedicated-service-nodes opts)
    ;; homogeneous deployment - all nodes run SDK services, talk to localhost
    0 "http://localhost:9080"
    ;; heterogeneous deployment - currently only a single dedicated service node supported
    (str "http://" (last (:nodes opts)) ":9080")))

(defn cluster-setup
  "Cluster setup. Handles homogeneous and heterogeneous Restate/app server clusters."
  [restate-server-setup app-server-setup]
  (reify
    db/DB
    (setup! [_this test node]
      (when (u/app-server-node? node test)
        (db/setup! app-server-setup test node))
      (when (u/restate-server-node? node test)
        (db/setup! restate-server-setup test node)))
    (teardown! [_this test node]
      (db/teardown! app-server-setup test node)
      (db/teardown! restate-server-setup test node))

    db/LogFiles
    (log-files [_this test node]
      (concat (db/log-files app-server-setup test node)
              (db/log-files restate-server-setup test node)))))

(defn load-and-tag-docker-image [path image-tag]
  (let [output   (c/exec :docker :load :--input path)
        image-id (second (re-find #"Loaded image: (.+)" output))]
    (c/exec :docker :tag image-id image-tag)
    (c/exec :docker :image :ls :-a)))

(defn docker-env
  "Turns a map into a sequence of Docker command line --env arguments"
  [env]
  (mapcat (fn [[k v]] ["--env" (str (name k) "=" v)]) env))

(defn- get-node-name [nodes-list node]
  (str "n" (inc (.indexOf nodes-list node))))

(defn- upload-private!
  "Uploads a local file so that only root can read it on the node. Jepsen's scp preserves
  the source file's mode, so the upload goes through a local copy that only we can read."
  [local-path node-path]
  (let [owner-only (PosixFilePermissions/asFileAttribute (PosixFilePermissions/fromString "rw-------"))
        copy (Files/createTempFile "mounted-file" "" (into-array FileAttribute [owner-only]))]
    (try
      (io/copy (io/file local-path) (.toFile copy))
      (c/upload (str copy) node-path)
      (c/exec :chown "root:root" node-path)
      (c/exec :chmod "600" node-path)
      (finally
        (Files/deleteIfExists copy)))))

(defn- upload-mounted-files
  "Uploads each local file in a {local-path container-path} map to the node and returns
  the Docker --volume arguments that expose them read-only inside the container. Used for
  credentials that must not appear in the container environment or the test map."
  [mounted-files]
  (when (seq mounted-files)
    (c/exec :install :-d :-m "700" :-o "root" :-g "root" u/mounted-files-root))
  (into []
        (mapcat (fn [[local-path container-path]]
                  (let [node-path (u/mounted-file-node-path local-path)]
                    (upload-private! local-path node-path)
                    ["--volume" (str node-path ":" container-path ":ro")])))
        mounted-files))

(defn restate
  "A deployment of Restate server."
  [opts]
  (reify
    db/DB
    (setup! [_db test node]
      (when (not (:dummy? (:ssh test)))
        (info node "Setting up Restate on" (c/exec :hostname))

        (c/su
         (c/exec :mkdir :-p (str u/restate-root "restate-data"))
         (c/exec :chmod 777 u/restate-root)
         (c/exec :ls :-l u/restate-root)

         (when (:image-tarball test)
           (info node "Uploading Docker image" (:image-tarball test) "to" node)
           (c/upload (:image-tarball test) "/opt/restate/restate.tar")
           (load-and-tag-docker-image "/opt/restate/restate.tar" (:image test))
           (c/exec :docker :tag (:image test) "restate"))

         (c/upload (str "resources/" (:restate-config-toml test)) restate-config)

         (info "Synchronizing with other nodes...")
         (.await (:barrier test) 60 java.util.concurrent.TimeUnit/SECONDS)

         (info node "Starting Restate server container")
         (let [node-name (get-node-name (:nodes test) node)
               node-id (inc (.indexOf (:nodes test) node))
               metadata-addresses (str "["
                                       (->> (u/restate-server-nodes opts)
                                            (map (fn [n] (str "http://" n ":5122")))
                                            (str/join ","))
                                       "]")
               mounted-file-volumes (upload-mounted-files (:mounted-files test))]
           (c/exec
            :docker
            :run
            (str "--pull=" (if (:image-tarball test)
                             "never"
                             (or (:image-pull opts) "always")))

            :--name=restate
            :--restart "unless-stopped"
            :--network=host ;; we need this to access AWS IMDS credentials on EC2
            ;; :--add-host :host.docker.internal:host-gateway ;; podman doesn't support this
            :--detach
            :--log-driver=k8s-file :--log-opt=max-size=10m :--log-opt=max-file=5
            :--volume (str restate-config ":/config.toml")
            :--volume "/opt/restate/restate-data:/restate-data"
            mounted-file-volumes
            (docker-env (merge {:RESTATE_DEFAULT_NUM_PARTITIONS (:num-partitions opts)
                                :RESTATE_METADATA_CLIENT__ADDRESSES metadata-addresses
                                :RESTATE_ADVERTISED_ADDRESS (str "http://" node ":5122")
                                :DO_NOT_TRACK "true"}
                               (:additional-env test)))
            (:image test)
            :--cluster-name (:cluster-name test)
            :--node-name node-name
            :--force-node-id node-id
            :--auto-provision (if (= node-id 1) "true" "false")
            :--config-file "/config.toml")

           (u/wait-for-container "restate")
           (u/await-url "http://localhost:5122/health"
                        {:timeout (* 3 60 1000)
                         :status-fn (fn [_] (info "Restate cluster status:\n" (u/restatectl :status :--extra :|| :true)))})

           (info (c/exec* "docker logs restate | head -50 | grep -o 'Starting Restate Server .*$'"))

           (info "Waiting for partition processors to become active (expecting"
                 (:num-partitions opts) "leader(s) and" (:num-partitions opts) "follower(s))")
           (u/wait-for-partition-leaders (:num-partitions opts))
           (u/wait-for-partition-followers (:num-partitions opts)))

         (when (= node (first (:nodes test)))
           (info "Performing once-off setup")
           (when (> (:dedicated-service-nodes opts) 0) (cu/await-tcp-port (last (:nodes opts)) 9080 {}))
           (u/restate :deployments :register (app-service-url opts) :--yes)
           (info "Restate cluster status:\n" (u/restatectl :status :--extra)))

         (u/await-service-deployment)
         (info "Setup complete on" (c/exec :hostname)))))

    (teardown! [_this test node]
      (when (not (:dummy? (:ssh test)))
        (info node "Tearing down Restate on" (c/exec :hostname))
        (c/su
         (c/exec :rm :-rf u/restate-root)
         (c/exec :docker :rm :-f "restate" :|| :true))))

    db/LogFiles
    (log-files [_this test _node]
      (when (not (:dummy? (:ssh test)))
        (c/su (c/exec* "docker logs restate" "&>" restate-logfile "|| true")
              (c/exec* :chmod :644 restate-logfile "|| true"))
        [restate-logfile]))))

(defn app-server
  "A deployment of a Restate application (= set of Restate SDK services)."
  [_opts]
  (reify db/DB
    (setup! [_db test node]
      (when (not (:dummy? (:ssh test)))
        (info node "Setting up services")
        (c/su
         (c/exec :mkdir :-p "/opt/services")
         (c/exec :chmod :777 "/opt/services")

         (c/upload "services/dist/services.zip" "/opt/services.zip")
         (cu/install-archive! "file:///opt/services.zip" "/opt/services")
         (c/exec :rm "/opt/services.zip")

         (cu/start-daemon!
          {:logfile services-logfile
           :pidfile services-pidfile
           :chdir   "/opt/services"}
          node-binary services-args)
         (cu/await-tcp-port 9080))))

    (teardown! [_this test node]
      (when (not (:dummy? (:ssh test)))
        (info node "Tearing down services")
        (c/su
         (cu/stop-daemon! node-binary services-pidfile)
         (c/exec :rm :-rf services-root))))

    db/LogFiles
    (log-files [_this test _node]
      (when (not (:dummy? (:ssh test)))
        [services-logfile]))))

(def workloads
  "A map of workloads."
  {"set-mds"       set-mds/workload
   "set-mds-s3"    set-mds/workload-s3
   "set-mds-gcs"   set-mds/workload-gcs
   "set-mds-minio" set-mds/workload-minio
   "set-mds-ddb"   set-mds/workload-ddb
   "set-vo"        set-vo/workload
   "set-vo-s3"     set-vo/workload-s3
   "set-vo-gcs"    set-vo/workload-gcs
   "set-vo-az"     set-vo/workload-az
   "vo-exclusive"  vo-exclusive/workload
   "idem-ingress"  idem-ingress/workload
   "register-mds"  register-mds/workload
   "register-vo"   register-vo/workload})

(def nemeses
  "A map of nemeses."
  {"none"                  nemesis/noop
   "kill-random-node"      (nemesis/node-start-stopper
                            rand-nth
                            (fn start [_t _n]
                              (c/su (c/exec :docker :kill :-s :KILL "restate"))
                              [:killed "restate-server"])
                            (fn stop [_t _n]
                              (c/su (c/exec :docker :start "restate"))
                              [:restarted "restate-server"]))
   "pause-random-node"      (nemesis/node-start-stopper
                             rand-nth
                             (fn start [_t _n]
                               (c/su (c/exec :docker :kill :-s :STOP "restate"))
                               [:paused "restate-server"])
                             (fn stop [_t _n]
                               (c/su (c/exec :docker :kill :-s :CONT "restate"))
                               [:resumed "restate-server"]))
   "nuke-partition-state"  (nemesis/node-start-stopper
                            rand-nth
                            (fn start [test node]
                              (info "Starting nemesis on node:" node (str "n" (inc (.indexOf (:nodes test) node))))
                              (c/su (c/exec :docker :kill :-s :KILL "restate")
                                    (c/exec :mv (str "/opt/restate/restate-data/" "n" (inc (.indexOf (:nodes test) node)) "/db/")
                                            (str "/opt/restate/restate-data/" "n" (inc (.indexOf (:nodes test) node)) "/db." (inst-ms (java.util.Date.))))
                                    (c/su (c/exec :docker :start "restate")))
                              [:nuked-partition-state "restate-server"])
                            (fn stop [_t _n] [:no-op]))
   "partition-random-node" (nemesis/partition-random-node)})

(defn- gnuplot-available?
  "Returns true when the gnuplot binary is available on PATH for jepsen.checker/perf."
  []
  (try
    (zero? (:exit (sh/sh "which" "gnuplot")))
    (catch Exception _ false)))

(defn restate-test
  "Given an options map from the command line runner (e.g. :nodes, :ssh,
  :concurrency ...), constructs a test map. Special options:

      :rate         Approximate number of requests per second, across all clients;
                    a workload's :max-rate caps it
      :ops-per-key  Maximum number of operations allowed on any given key.
      :workload     Type of workload.
      :nemesis      Nemesis to apply."
  [raw-opts]
  (let [opts (if-let [manifest-path (:cluster-manifest-file raw-opts)]
               (manifest/apply-manifest raw-opts (manifest/load-manifest manifest-path))
               raw-opts)
        local-docker? (manifest/local-docker? opts)
        ;; Runs share external buckets and tables, so the id must not collide across runs
        ;; that start in the same second.
        unique-id (str (.format (java.text.SimpleDateFormat. "yyyyMMdd'T'HHmmss") (java.util.Date.))
                       "-" (format "%06x" (rand-int 0x1000000)))
        workload ((get workloads (:workload opts)) (merge opts {:unique-id unique-id}))
        rate (min (:rate opts) (:max-rate workload ##Inf))
        _ (when (< rate (:rate opts))
            (info "Workload" (:workload opts) "caps --rate" (:rate opts) "at" rate))
        backend (:metadata-backend workload)
        base-nemesis (let [pool (if local-docker? local-docker/nemeses nemeses)
                           n (get pool (:nemesis opts))]
                       (when (nil? n)
                         (throw (IllegalArgumentException.
                                 (str "Nemesis " (:nemesis opts)
                                      " requires --cluster-manifest with the local fault plane"))))
                       n)
        _ (when local-docker?
            (fault/validate-nemesis-compatibility! opts workload))
        nemesis-active? (not= (:nemesis opts) "none")
        nemesis-interval (or (:nemesis-interval opts) 5)
        post-heal-gen (or (:post-heal-generator workload) (:generator workload))
        final-read-gen (:final-read-generator workload)
        extra-env (:restate-env opts)
        workload-opts (if (seq extra-env)
                        (update (:workload-opts workload) :additional-env merge extra-env)
                        (:workload-opts workload))
        workload-generator (if (or
                                (not nemesis-active?)
                                (nil? (:heal-time workload)))
                             (cond-> (->> (:generator workload)
                                          (gen/stagger (/ rate))
                                          (gen/time-limit (:time-limit opts))
                                          (gen/clients))
                               final-read-gen
                               (as-> g (gen/phases g
                                                   (gen/log "Running final read-only verification")
                                                   (->> final-read-gen
                                                        (gen/stagger (/ rate))
                                                        (gen/time-limit 3)
                                                        (gen/clients)))))
                             (apply gen/phases
                                    (cond-> [(->> (:generator workload)
                                                  (gen/stagger (/ rate))
                                                  (gen/nemesis (cycle [(gen/sleep nemesis-interval) {:type :info, :f :start}
                                                                       (gen/sleep nemesis-interval) {:type :info, :f :stop}]))
                                                  (gen/time-limit (:time-limit opts)))
                                             (gen/log "Healing cluster")
                                             (gen/once (gen/nemesis [{:type :info, :f :stop}]))
                                             (gen/log "Running post-heal workload")
                                             (->> post-heal-gen
                                                  (gen/stagger (/ rate))
                                                  (gen/time-limit (:heal-time workload))
                                                  (gen/clients))]
                                      final-read-gen
                                      (into [(gen/log "Running final read-only verification")
                                             (->> final-read-gen
                                                  (gen/stagger (/ rate))
                                                  (gen/time-limit 3)
                                                  (gen/clients))]))))]
    (merge tests/noop-test
           opts
           {:restate-config-toml "restate-server.toml"}
           workload-opts
           (if (and (not local-docker?) (not (:dummy? (:ssh opts)))) {:os os/os} nil)
           {:pure-generators true
            :rate            rate
            :name            (str "restate-" (name (:workload opts)))
            :nemesis-name    (:nemesis opts)
            :cluster-name    (str "jepsen-" unique-id)
            :uses-backends   (or (:uses-backends workload) #{})
            :metadata-backend backend
            :db              (if local-docker?
                               (local-docker/db opts)
                               (cluster-setup (restate opts) (app-server opts)))
            :barrier         (java.util.concurrent.CyclicBarrier. (u/restate-server-node-count opts))
            :client          (:client workload)
            :nemesis         (if backend
                               (metadata-backend/verifying-nemesis base-nemesis backend)
                               base-nemesis)
            :generator       (if backend
                               (gen/phases workload-generator
                                           (gen/log "Verifying the metadata backend")
                                           metadata-backend/final-phase)
                               workload-generator)
            :checker         (checker/compose
                              (cond-> {:stats      (checker/stats)
                                       :exceptions (checker/unhandled-exceptions)
                                       :timeline   (timeline/html)
                                       :workload   (:checker workload)}
                                (gnuplot-available?) (assoc :perf (checker/perf))
                                nemesis-active? (assoc :fault-coverage (fault/fault-coverage-checker))
                                backend (assoc :metadata-backend (metadata-backend/checker backend))))
            :logging {:console false}})))

(def cli-opts
  "Additional command line options."
  [["-i" "--image STRING" "Restate container version"
    :default "ghcr.io/restatedev/restate:main"]
   [nil "--image-tarball STRING" "Restate container local path"]
   [nil "--image-pull STRING" "Docker pull policy (missing | always | never); defaults to missing for local-docker, always for SSH"]
   ["-w" "--workload NAME" "Workload to run"
    :missing  (str "--workload " (cli/one-of workloads))
    :validate (workloads (cli/one-of workloads))]
   ["-N" "--nemesis NAME" "Nemesis to apply"
    :default "none"
    :validate ((merge nemeses local-docker/nemeses)
               (cli/one-of (merge nemeses local-docker/nemeses)))]
   [nil "--cluster-manifest PATH" "[Optional] Path to a TopologyManifest (cluster.json) from an infra provider"
    :id :cluster-manifest-file]
   [nil "--restate-bin PATH" "[Optional] Local restate-server binary to bind-mount into local-docker containers"]
   [nil "--restate-env KEY=VAL" "[Optional, repeatable] Extra environment variable override passed to restate-server"
    :default {}
    :assoc-fn (fn [m k v]
                (let [[ek ev] (str/split v #"=" 2)]
                  (when (or (str/blank? ek) (nil? ev))
                    (throw (IllegalArgumentException. (str "Expected KEY=VAL for --restate-env, got: " v))))
                  (assoc-in m [k (keyword ek)] ev)))]
   [nil "--nemesis-interval SECONDS" "Duration in seconds between nemesis start and stop transitions"
    :default 5
    :parse-fn read-string
    :validate [#(and (number? %) (pos? %)) "Must be a positive number"]]
   [nil "--dynamodb-table NAME" "[Optional] DynamoDB table to use for dynamo-db metadata backend"]
   [nil "--dynamodb-endpoint-url URL" "[Optional] Overrides the DynamoDB endpoint for local or alternative stores"]
   [nil "--aws-region REGION" "[Optional] Explicit AWS region for S3/DynamoDB backends"]
   [nil "--metadata-bucket NAME" "[Optional] S3 bucket to use for object-store metadata backend"]
   [nil "--gcs-bucket NAME" "[Optional] GCS bucket to use for object-store metadata backend"]
   [nil "--gcp-credentials-file PATH" "[Optional] GCP service account key (JSON) granting access to the GCS bucket"]
   [nil "--snapshot-bucket NAME" "[Optional] Bucket to use for partition snapshots"]
   [nil "--access-key-id ID" "[Optional] Explicit access key for object store access"]
   [nil "--secret-access-key SECRET" "[Optional] Explicit secret key for object store access"]
   [nil "--s3-endpoint-url URL" "[Optional] Overrides the S3 endpoint for use with alternative stores"]
   ;; By default the cluster is homogeneous - all nodes run restate-server as well as the SDK services.
   ;; This option allows us to separate the SDK services to only run on dedicated nodes.
   [nil "--dedicated-service-nodes N" "Number of dedicated service hosting nodes."
    :default  0
    :parse-fn read-string
    :validate [#(and (number? %) (>= % 0) (<= % 1))
               "Must be a number between 0 and 1."]] ;; TODO: add load balancer support so we can go > 1
   [nil "--num-partitions N" "Number of partitions in the Restate cluster."
    :default  1
    :parse-fn read-string
    :validate [#(and (number? %) (pos? %)) "Must be a positive number"]]
   ["-r" "--rate HZ" "Approximate number of requests per second, across all clients."
    :default  10
    :parse-fn read-string
    :validate [#(and (number? %) (pos? %)) "Must be a positive number"]]
   [nil "--ops-per-key NUM" "Maximum number of operations on any given key."
    :default  100
    :parse-fn parse-long
    :validate [pos? "Must be a positive integer."]]])

(defn -main
  "CLI entry point. Start test or web server for viewing results."
  [& args]
  (cli/run!
   (merge
    (cli/single-test-cmd {:test-fn restate-test :opt-spec cli-opts})
    (cli/serve-cmd))
   args))
