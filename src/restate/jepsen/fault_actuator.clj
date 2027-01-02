; Copyright (c) 2023-2026 - Restate Software, Inc., Restate GmbH
;
; This file is part of the Restate Jepsen test suite,
; which is released under the MIT license.
;
; You can find a copy of the license in file LICENSE in the root
; directory of this repository or package, or at
; https://github.com/restatedev/jepsen/blob/main/LICENSE

(ns restate.jepsen.fault-actuator
  "Unified local FIS-grade fault actuation and strict chronological fault-coverage checking over:
    1. L7 Storage Chaos Proxy (S3/DynamoDB brownouts, blackholes, confirmed 2xx commit-then-drop)
    2. net-agent sidecar (fail-closed iptables + tc netem scoped to the mesh interface)
    3. disk-fault-fs (FUSE3 /restate-data layer with crash-persistent I/O telemetry)"
  (:require
   [cheshire.core :as json]
   [clojure.java.shell :as sh]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.tools.logging :refer [info warn]]
   [hato.client :as hc]
   [jepsen
    [checker :as checker]
    [nemesis :as nemesis]]
   [restate.http :as hu]
   [restate.jepsen.cluster-manifest :as manifest]
   [restate.jepsen.metadata-backend :as metadata-backend]))

(defn- docker! [& args]
  (let [cmd (mapv str (remove nil? args))
        {:keys [exit out err]} (apply sh/sh "docker" cmd)]
    (when-not (zero? exit)
      (throw (ex-info (str "docker " (str/join " " cmd) " failed (exit " exit "): " (str/trim err))
                      {:cmd cmd :exit exit :out out :err err})))
    out))

(defn- docker-try [& args]
  (apply sh/sh "docker" (mapv str (remove nil? args))))

;; --- Layer 1: L7 Storage Chaos Proxy ---

(defn storage-proxy-url [test]
  (get-in test [:cluster-manifest :fault_plane :storage_proxy_url]))

(defn set-storage-rules!
  "Replaces active fault rules on the L7 storage chaos proxy."
  [test rules]
  (let [base-url (storage-proxy-url test)]
    (when-not base-url
      (throw (ex-info "Storage chaos proxy URL is missing from cluster manifest" {})))
    (let [res (hc/put (str base-url "/rules")
                      {:http-client hu/client
                       :content-type :json
                       :body (json/generate-string {:rules rules})
                       :timeout 5000
                       :throw-exceptions? false})]
      (when-not (= 200 (:status res))
        (throw (ex-info (str "Storage proxy PUT /rules failed: HTTP " (:status res)) {:res res})))
      (json/parse-string (:body res) true))))

(defn clear-storage-rules!
  "Removes all fault rules from the L7 storage chaos proxy (and cancels active blackholes).
  When :strict? is true (default), throws on HTTP/transport failure."
  ([test] (clear-storage-rules! test {}))
  ([test {:keys [strict? reset-stats?] :or {strict? true reset-stats? false}}]
   (when-let [base-url (storage-proxy-url test)]
     (let [url (str base-url "/rules" (when reset-stats? "?reset_stats=1"))]
       (try
         (let [res (hc/delete url {:http-client hu/client :timeout 5000 :throw-exceptions? false})]
           (when (and strict? (not= 200 (:status res)))
             (throw (ex-info (str "Storage proxy DELETE /rules failed: HTTP " (:status res)) {:res res})))
           (when (= 200 (:status res))
             (json/parse-string (:body res) true)))
         (catch Exception e
           (if strict?
             (throw e)
             (warn "Failed to clear storage proxy rules:" (.getMessage e)))))))))

(defn storage-proxy-stats [test]
  (let [base-url (storage-proxy-url test)]
    (when base-url
      (let [res (hc/get (str base-url "/rules")
                        {:http-client hu/client :timeout 3000 :throw-exceptions? false})]
        (when-not (= 200 (:status res))
          (throw (ex-info (str "Storage proxy GET /rules failed: HTTP " (:status res)) {:res res})))
        (:stats (json/parse-string (:body res) true))))))

(defn- maybe-trigger-snapshot-async!
  "For object-store snapshot workloads (S3/GCS/Azure), triggers a snapshot while a storage
  fault is active so short runs genuinely exercise snapshot uploads under storage chaos."
  [test]
  (when (#{:s3-snapshot :gcs-snapshot :azure-snapshot} (get-in test [:metadata-backend :store]))
    (future
      (try
        (metadata-backend/trigger-snapshot! test (first (:nodes test)) {:timeout-ms 4000})
        (catch Exception e
          (info "Background snapshot during active storage fault failed as expected:" (.getMessage e)))))))

;; --- Layer 2: net-agent sidecar (fail-closed iptables + tc netem) ---

(defn attach-net-agent!
  "Starts (or recreates) a node's net-agent sidecar sharing its current network namespace."
  [test node]
  (let [m (:cluster-manifest test)
        spec (manifest/node-spec test node)
        container (:container_name spec)
        net-agent (:net_agent_container spec)
        net-agent-img (get-in m [:fault_plane :net_agent_image])
        cluster-id (:cluster_id m "restate-jepsen-local")
        mesh-prefix (when-let [ip (:mesh_ip spec)]
                      (str (str/join "." (take 2 (str/split ip #"\."))) "."))]
    (when (and net-agent net-agent-img)
      (docker-try "rm" "-f" net-agent)
      (apply docker!
             (cond-> ["run" "-d"
                      "--name" net-agent
                      "--label" (str "restate.jepsen.cluster=" cluster-id)
                      "--label" "restate.jepsen.role=net-agent"
                      "--label" (str "restate.jepsen.zone=" (:zone spec))
                      "--network" (str "container:" container)
                      "--cap-add" "NET_ADMIN"]
               mesh-prefix (into ["-e" (str "MESH_PREFIX=" mesh-prefix)])
               true (conj net-agent-img))))))

(defn net-fault!
  "Invokes net-fault inside a node's net-agent sidecar."
  [test node & args]
  (let [spec (manifest/node-spec test node)
        agent (:net_agent_container spec)]
    (when-not agent
      (throw (ex-info (str "No net-agent container configured for node " node) {:node node})))
    (apply docker! "exec" agent "/usr/local/bin/net-fault" args)))

(defn net-fault-status [test node]
  (net-fault! test node "status"))

(defn parse-iptables-packet-count
  "Sums packet counters on DROP/REJECT lines in `iptables -L -n -v -x` output."
  [status-text]
  (->> (str/split-lines (or status-text ""))
       (keep (fn [line]
               (when-let [[_ pkts] (re-find #"^\s*(\d+)\s+\d+\s+(?:DROP|REJECT)\b" line)]
                 (parse-long pkts))))
       (reduce + 0)))

(defn parse-netem-packet-count
  "Extracts total packets sent through an active `tc -s qdisc show` netem qdisc."
  [status-text]
  (if-let [[_ pkts] (re-find #"qdisc netem[\s\S]*?Sent \d+ bytes (\d+) pkt" (or status-text ""))]
    (parse-long pkts)
    0))

(defn reset-all-network-faults!
  ([test] (reset-all-network-faults! test {:strict? true}))
  ([test {:keys [strict?] :or {strict? true}}]
   (doseq [node (:nodes test)]
     (when-let [agent (:net_agent_container (manifest/node-spec test node))]
       (if strict?
         (do
           (docker! "exec" agent "/usr/local/bin/net-fault" "reset")
           (let [status (docker! "exec" agent "/usr/local/bin/net-fault" "status")]
             (when-not (re-find #"^mesh_iface=\S+" status)
               (throw (ex-info (str "Network fault status missing mesh_iface on " node)
                               {:node node :status status})))
             (when (or (re-find #"(?m)^\s*\d+\s+\d+\s+(DROP|REJECT)\b" status)
                       (re-find #"qdisc netem" status))
               (throw (ex-info (str "Network fault reset left active rules on " node)
                               {:node node :status status})))))
         (docker-try "exec" agent "/usr/local/bin/net-fault" "reset"))))))

;; --- Layer 3: FUSE3 disk-fault-fs (EBS faults with persistent telemetry) ---

(defn disk-fault-enabled? [test]
  (true? (get-in test [:cluster-manifest :fault_plane :disk_fault_enabled])))

(defn disk-fault!
  "Invokes disk-fault-ctl inside a Restate container."
  [test node & args]
  (when-not (disk-fault-enabled? test)
    (throw (ex-info "disk-fault-fs is not enabled in cluster.json (FUSE unavailable in Docker daemon)" {})))
  (let [container (:container_name (manifest/node-spec test node))]
    (apply docker! "exec" container "/opt/fault-tools/disk-fault-ctl" args)))

(defn disk-fault-stats
  "Reads synchronized live FUSE3 I/O telemetry counters from /restate-data-backing/stats.json."
  [test node]
  (let [raw (disk-fault! test node "stats")]
    (json/parse-string raw true)))

(defn- read-persisted-volume-stats
  "Reads /restate-data-backing/stats.json directly from the node's persistent Docker volume
  when the container has already exited (e.g., after RocksDB aborted on EIO)."
  [test node]
  (let [vol (str (:container_name (manifest/node-spec test node)) "-data")
        raw (docker! "run" "--rm" "--volume" (str vol ":/v:ro") "alpine:3.22" "cat" "/v/stats.json")]
    (json/parse-string raw true)))

(defn- wait-for-fuse-drain! [test node timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (let [st (disk-fault-stats test node)]
        (if (zero? (:in_flight_paused st 0))
          st
          (if (< (System/currentTimeMillis) deadline)
            (do (Thread/sleep 100) (recur))
            (throw (ex-info (str "FUSE paused operations failed to drain on " node)
                            {:node node :stats st}))))))))

(defn reset-all-disk-faults!
  ([test] (reset-all-disk-faults! test {:strict? true}))
  ([test {:keys [strict?] :or {strict? true}}]
   (when (disk-fault-enabled? test)
     (doseq [node (:nodes test)]
       (when-let [container (:container_name (manifest/node-spec test node))]
         (if strict?
           (do
             (docker! "exec" container "/opt/fault-tools/disk-fault-ctl" "reset")
             (wait-for-fuse-drain! test node 5000))
           (docker-try "exec" container "/opt/fault-tools/disk-fault-ctl" "reset")))))))

(defn reset-witness!
  "Resets the external Witness service state between runs. Fails loudly if the active
  workload uses the Witness backend."
  [test]
  (when-let [base (get-in test [:cluster-manifest :fault_plane :witness_url])]
    (let [required? (contains? (or (:uses-backends test) #{}) :witness)]
      (try
        (let [res (hc/post (str base "/reset")
                           {:http-client hu/client
                            :timeout 3000
                            :throw-exceptions? false})]
          (when (and required? (not= 200 (:status res)))
            (throw (ex-info (str "Witness reset failed with HTTP " (:status res))
                            {:url base :status (:status res)}))))
        (catch Exception e
          (if required?
            (throw e)
            (warn "Failed to reset witness:" (.getMessage e))))))))

(defn clock-skew!
  "Applies a wall-clock skew command via /opt/fault-tools/clock-skew-ctl inside a Restate container."
  [test node & args]
  (when-not (disk-fault-enabled? test)
    (throw (ex-info "clock-skew requires fault-tools (disk-fault-fs enabled in cluster.json)" {})))
  (let [container (:container_name (manifest/node-spec test node))]
    (apply docker! "exec" container "/opt/fault-tools/clock-skew-ctl" args)))

(defn clock-skew-stats
  "Reads live CLOCK_REALTIME skew telemetry from /restate-data-backing/clock-stats.json."
  [test node]
  (let [raw (clock-skew! test node "stats")]
    (json/parse-string raw true)))

(defn reset-all-clock-skews!
  ([test] (reset-all-clock-skews! test {:strict? true}))
  ([test {:keys [strict?] :or {strict? true}}]
   (when (disk-fault-enabled? test)
     (doseq [node (:nodes test)]
       (when-let [container (:container_name (manifest/node-spec test node))]
         (if strict?
           (docker! "exec" container "/opt/fault-tools/clock-skew-ctl" "reset")
           (docker-try "exec" container "/opt/fault-tools/clock-skew-ctl" "reset")))))))

(defn heal-all!
  "Heals all network, storage, disk, and clock faults across the local cluster."
  ([test] (heal-all! test {:strict? false}))
  ([test opts]
   (clear-storage-rules! test opts)
   (reset-all-network-faults! test opts)
   (reset-all-disk-faults! test opts)
   (reset-all-clock-skews! test opts)))

;; --- Helpers for building clean start/stop FIS nemeses ---

(defn- stateful-nemesis
  "Constructs a Jepsen nemesis that pairs each :start with verified cleanup on :stop,
  cleaning up partial injections on failed starts and running fault-specific stop cleanup
  on teardown when a fault is still active."
  [start-fn stop-fn]
  (let [active (atom nil)]
    (reify nemesis/Nemesis
      (setup! [this test]
        (clear-storage-rules! test {:strict? false :reset-stats? true})
        (reset-all-network-faults! test {:strict? false})
        (reset-all-disk-faults! test {:strict? false})
        this)
      (invoke! [_this test op]
        (case (:f op)
          :start
          (if @active
            (assoc op :value {:already-active @active})
            (let [state (try
                          (start-fn test)
                          (catch Throwable e
                            ;; Best-effort cleanup of any partial fault injection before failing.
                            (try (heal-all! test {:strict? false}) (catch Throwable _))
                            (throw e)))]
              (reset! active state)
              (info "Fault injected:" state)
              (assoc op :value state)))

          :stop
          (if-let [state @active]
            (let [res (try
                        (stop-fn test state)
                        (catch Throwable e
                          ;; Ensure best-effort cleanup on failed heal before propagating.
                          (try (heal-all! test {:strict? false}) (catch Throwable _))
                          (reset! active nil)
                          (throw e)))]
              (reset! active nil)
              (info "Fault healed:" res)
              (assoc op :value res))
            (do
              (heal-all! test {:strict? false})
              (assoc op :value {:healed :noop})))))
      (teardown! [_this test]
        (when-let [state @active]
          (reset! active nil)
          (try (stop-fn test state) (catch Throwable _)))
        (heal-all! test {:strict? false})))))

(defn zones-map [test]
  (into {} (map (fn [[k v]] [(name k) v])
                (get-in test [:cluster-manifest :fault_plane :zones]))))

(defn nodes-in-zone [test zone]
  (let [z (name zone)]
    (->> (get-in test [:cluster-manifest :nodes])
         (filter #(= z (name (:zone %))))
         (mapv :id))))

;; --- Network Fault Nemeses ---

(defn zonal-partition-nemesis
  "Isolates a random virtual AZ (all nodes in that zone CIDR) from all other AZs via
  iptables DROP on the mesh interface (AWS FIS aws:network:disrupt-connectivity equivalent)."
  []
  (stateful-nemesis
   (fn [test]
     (let [zones (zones-map test)
           target-zone (rand-nth (vec (keys zones)))
           target-cidr (get zones target-zone)
           other-cidrs (vals (dissoc zones target-zone))
           target-nodes (nodes-in-zone test target-zone)]
       (when (empty? target-nodes)
         (throw (ex-info (str "No nodes found in zone " target-zone) {:zone target-zone :zones zones})))
       (doseq [node target-nodes
               cidr other-cidrs]
         (net-fault! test node "drop" cidr "both" "drop"))
       (let [verified? (every? #(boolean (re-find #"(?m)^\s*\d+\s+\d+\s+DROP\b" (net-fault-status test %))) target-nodes)]
         (when-not verified?
           (throw (ex-info "zonal-partition iptables rules were not active after injection"
                           {:zone target-zone :nodes target-nodes})))
         {:fault :zonal-partition :zone target-zone :cidr target-cidr
          :nodes target-nodes :verified-active? verified?})))
   (fn [test state]
     (let [pkts (reduce + 0 (map #(parse-iptables-packet-count (net-fault-status test %))
                                 (:nodes state)))]
       (reset-all-network-faults! test {:strict? true})
       {:healed (:fault state) :zone (:zone state)
        :packets-affected pkts :verified-healed? true}))))

(defn asymmetric-partition-nemesis
  "Creates a one-way grey network partition: a random node drops all egress packets to one
  peer while still receiving inbound packets from that peer."
  []
  (stateful-nemesis
   (fn [test]
     (let [nodes (vec (:nodes test))
           src (rand-nth nodes)
           dst (rand-nth (vec (remove #{src} nodes)))
           dst-ip (:mesh_ip (manifest/node-spec test dst))]
       (net-fault! test src "drop" (str dst-ip "/32") "egress" "drop")
       (let [verified? (boolean (re-find #"(?m)^\s*\d+\s+\d+\s+DROP\b" (net-fault-status test src)))]
         (when-not verified?
           (throw (ex-info "asymmetric-partition rule not active" {:from src :to dst})))
         {:fault :asymmetric-partition :nodes [src] :from src :to dst
          :dst-ip dst-ip :verified-active? verified?})))
   (fn [test state]
     (let [pkts (parse-iptables-packet-count (net-fault-status test (:from state)))]
       (reset-all-network-faults! test {:strict? true})
       {:healed (:fault state) :from (:from state) :to (:to state)
        :packets-affected pkts :verified-healed? true}))))

(defn tcp-reset-partition-nemesis
  "Isolates a random node from all other zones using TCP RST (REJECT --reject-with tcp-reset)
  instead of silent blackhole drops."
  []
  (stateful-nemesis
   (fn [test]
     (let [node (rand-nth (vec (:nodes test)))
           spec (manifest/node-spec test node)
           other-cidrs (vals (dissoc (zones-map test) (name (:zone spec))))]
       (doseq [cidr other-cidrs]
         (net-fault! test node "drop" cidr "both" "reject"))
       (let [verified? (boolean (re-find #"(?m)^\s*\d+\s+\d+\s+REJECT\b" (net-fault-status test node)))]
         (when-not verified?
           (throw (ex-info "tcp-reset-partition REJECT rule not active" {:node node})))
         {:fault :tcp-reset-partition :nodes [node] :node node
          :zone (:zone spec) :verified-active? verified?})))
   (fn [test state]
     (let [pkts (parse-iptables-packet-count (net-fault-status test (:node state)))]
       (reset-all-network-faults! test {:strict? true})
       {:healed (:fault state) :node (:node state)
        :packets-affected pkts :verified-healed? true}))))

(defn network-grey-failure-nemesis
  "Degrades a random node's mesh interface with tc netem latency, jitter, and packet loss."
  []
  (stateful-nemesis
   (fn [test]
     (let [node (rand-nth (vec (:nodes test)))
           spec (manifest/node-spec test node)]
       (net-fault! test node "netem" "150" "75" "10" "0" "0")
       (let [verified? (boolean (re-find #"qdisc netem" (net-fault-status test node)))]
         (when-not verified?
           (throw (ex-info "tc netem qdisc not active" {:node node})))
         {:fault :network-grey-failure :nodes [node] :node node :zone (:zone spec)
          :delay-ms 150 :jitter-ms 75 :loss-pct 10 :verified-active? verified?})))
   (fn [test state]
     (let [pkts (parse-netem-packet-count (net-fault-status test (:node state)))]
       (reset-all-network-faults! test {:strict? true})
       {:healed (:fault state) :node (:node state)
        :packets-affected pkts :verified-healed? true}))))

;; --- Storage / Object-Store / DynamoDB Grey Failure Nemeses ---

(defn- storage-delta [before after]
  {:proxied-delta (- (:proxied after 0) (:proxied before 0))
   :faulted-delta (- (:faulted after 0) (:faulted before 0))
   :committed-and-dropped-delta (- (:committed_and_dropped after 0)
                                   (:committed_and_dropped before 0))})

(defn s3-brownout-nemesis
  "Injects zonal S3 degradation (50% HTTP 503 SlowDown + 400ms latency on remaining calls)
  against one virtual AZ via the L7 storage chaos proxy."
  []
  (stateful-nemesis
   (fn [test]
     (let [zones (zones-map test)
           target-zone (rand-nth (vec (keys zones)))
           cidr (get zones target-zone)
           before (storage-proxy-stats test)]
       (set-storage-rules!
        test
        [{:id "s3-brownout-503"
          :backend "s3"
          :source_ips [cidr]
          :probability 0.5
          :action "error"
          :status 503
          :error_code "SlowDown"}
         {:id "s3-brownout-delay"
          :backend "s3"
          :source_ips [cidr]
          :probability 1.0
          :action "delay"
          :delay_ms 400
          :jitter_ms 150}])
       (maybe-trigger-snapshot-async! test)
       {:fault :s3-brownout :zone target-zone :cidr cidr
        :nodes (nodes-in-zone test target-zone) :before-stats before}))
   (fn [test state]
     (let [after (storage-proxy-stats test)
           delta (storage-delta (:before-stats state) after)]
       (clear-storage-rules! test {:strict? true})
       (merge {:healed (:fault state) :zone (:zone state) :verified-healed? true} delta)))))

(defn s3-commit-drop-nemesis
  "Forwards conditional PUTs to S3 and drops the client socket ONLY when upstream returned 2xx
  (confirmed remote commit) — exercising genuine ambiguous write recovery."
  []
  (stateful-nemesis
   (fn [test]
     (let [zones (zones-map test)
           target-zone (rand-nth (vec (keys zones)))
           cidr (get zones target-zone)
           before (storage-proxy-stats test)]
       (set-storage-rules!
        test
        [{:id "s3-commit-drop"
          :backend "s3"
          :source_ips [cidr]
          :methods ["PUT"]
          :probability 0.5
          :action "commit_then_drop"}])
       (maybe-trigger-snapshot-async! test)
       {:fault :s3-commit-drop :zone target-zone :cidr cidr
        :nodes (nodes-in-zone test target-zone) :before-stats before}))
   (fn [test state]
     (let [after (storage-proxy-stats test)
           delta (storage-delta (:before-stats state) after)]
       (clear-storage-rules! test {:strict? true})
       (merge {:healed (:fault state) :zone (:zone state) :verified-healed? true} delta)))))

(defn ddb-brownout-nemesis
  "Injects zonal DynamoDB throttling (50% ThrottlingException + 300ms delay on remaining calls)."
  []
  (stateful-nemesis
   (fn [test]
     (let [zones (zones-map test)
           target-zone (rand-nth (vec (keys zones)))
           cidr (get zones target-zone)
           before (storage-proxy-stats test)]
       (set-storage-rules!
        test
        [{:id "ddb-throttle"
          :backend "dynamodb"
          :source_ips [cidr]
          :probability 0.5
          :action "error"
          :status 400
          :error_code "ThrottlingException"}
         {:id "ddb-delay"
          :backend "dynamodb"
          :source_ips [cidr]
          :probability 1.0
          :action "delay"
          :delay_ms 300
          :jitter_ms 100}])
       {:fault :ddb-brownout :zone target-zone :cidr cidr
        :nodes (nodes-in-zone test target-zone) :before-stats before}))
   (fn [test state]
     (let [after (storage-proxy-stats test)
           delta (storage-delta (:before-stats state) after)]
       (clear-storage-rules! test {:strict? true})
       (merge {:healed (:fault state) :zone (:zone state) :verified-healed? true} delta)))))

(defn storage-blackhole-nemesis
  "Blackholes all S3 and DynamoDB calls from a random AZ (simulating a zonal storage outage)."
  []
  (stateful-nemesis
   (fn [test]
     (let [zones (zones-map test)
           target-zone (rand-nth (vec (keys zones)))
           cidr (get zones target-zone)
           before (storage-proxy-stats test)]
       (set-storage-rules!
        test
        [{:id "storage-blackhole"
          :backend "*"
          :source_ips [cidr]
          :probability 1.0
          :action "blackhole"
          :hang_ms 8000}])
       (maybe-trigger-snapshot-async! test)
       {:fault :storage-blackhole :zone target-zone :cidr cidr
        :nodes (nodes-in-zone test target-zone) :before-stats before}))
   (fn [test state]
     (let [after (storage-proxy-stats test)
           delta (storage-delta (:before-stats state) after)]
       (clear-storage-rules! test {:strict? true})
       (merge {:healed (:fault state) :zone (:zone state) :verified-healed? true} delta)))))

;; --- EBS / Disk Fault Nemeses (FUSE3 disk-fault-fs with persistent live telemetry) ---

(defn- fuse-delta [before after]
  {:ops-delta (- (+ (:ops_read after 0) (:ops_write after 0) (:ops_fsync after 0) (:ops_meta after 0))
                 (+ (:ops_read before 0) (:ops_write before 0) (:ops_fsync before 0) (:ops_meta before 0)))
   :paused-ops-delta (- (:paused_ops after 0) (:paused_ops before 0))
   :delayed-ops-delta (- (:delayed_ops after 0) (:delayed_ops before 0))
   :errors-injected-delta (- (:errors_injected after 0) (:errors_injected before 0))
   :blocked-ms-delta (- (:blocked_ms after 0) (:blocked_ms before 0))
   :in-flight-paused (:in_flight_paused after 0)
   :lazyfs-buffered-delta (- (:lazyfs_buffered after 0) (:lazyfs_buffered before 0))
   :lazyfs-flushed-delta (- (:lazyfs_flushed after 0) (:lazyfs_flushed before 0))
   :lazyfs-pending (:lazyfs_pending after 0)})

(defn ebs-pause-nemesis
  "Pauses all disk I/O on a random node's /restate-data mount (AWS FIS aws:ebs:pause-volume-io)
  and captures live FUSE counters proving operations were blocked and cleanly drained."
  []
  (stateful-nemesis
   (fn [test]
     (let [node (rand-nth (vec (:nodes test)))
           spec (manifest/node-spec test node)
           before (disk-fault-stats test node)]
       (disk-fault! test node "pause")
       {:fault :ebs-pause :nodes [node] :node node :zone (:zone spec) :before-stats before}))
   (fn [test state]
     (let [node (:node state)]
       (reset-all-disk-faults! test {:strict? true})
       (let [after (disk-fault-stats test node)
             delta (fuse-delta (:before-stats state) after)]
         (merge {:healed (:fault state) :node node :verified-healed? true} delta))))))

(defn ebs-slow-nemesis
  "Injects grey EBS disk slowdown (250ms fsync latency, 25ms I/O latency) on a random node."
  []
  (stateful-nemesis
   (fn [test]
     (let [node (rand-nth (vec (:nodes test)))
           spec (manifest/node-spec test node)
           before (disk-fault-stats test node)]
       (disk-fault! test node "slow" "250" "25")
       {:fault :ebs-slow :nodes [node] :node node :zone (:zone spec)
        :fsync-ms 250 :io-ms 25 :before-stats before}))
   (fn [test state]
     (let [node (:node state)]
       (reset-all-disk-faults! test {:strict? true})
       (let [after (disk-fault-stats test node)
             delta (fuse-delta (:before-stats state) after)]
         (merge {:healed (:fault state) :node node :verified-healed? true} delta))))))

(defn ebs-io-error-nemesis
  "Injects EIO (30%) on a random node's /restate-data mount. Reads persisted FUSE telemetry
  even if the container exited (never fabricates error counts), then restarts and reattaches
  net-agent cleanly if needed."
  []
  (stateful-nemesis
   (fn [test]
     (let [node (rand-nth (vec (:nodes test)))
           spec (manifest/node-spec test node)
           before (disk-fault-stats test node)]
       (disk-fault! test node "eio" "30")
       {:fault :ebs-io-error :nodes [node] :node node :zone (:zone spec)
        :container (:container_name spec) :before-stats before}))
   (fn [test state]
     (let [node (:node state)
           container (:container state)
           running? (= "true" (str/trim (or (:out (docker-try "inspect" "--format" "{{.State.Running}}" container)) "")))
           measured-after (if running?
                            (do
                              (reset-all-disk-faults! test {:strict? true})
                              (disk-fault-stats test node))
                            (read-persisted-volume-stats test node))
           delta (fuse-delta (:before-stats state) measured-after)]
       (when-not running?
         (info "Restarting" container "after EIO heal (measured errors_injected delta="
               (:errors-injected-delta delta) ")")
         (docker! "start" container)
         (attach-net-agent! test node))
       (merge {:healed (:fault state)
               :node node
               :restarted-after-eio? (not running?)
               :verified-healed? true}
              delta)))))

;; --- Partition Topology Inspection (for leader-targeted Hyperdisk repros) ---

(defn parse-partition-processors
  "Parses `restatectl partitions list` rows into [{:partition int :node \"nX\" :mode \"Leader\"|\"Follower\" :status \"Active\"|...}]."
  [output]
  (->> (str/split-lines (or output ""))
       (keep (fn [line]
               (when-let [[_ pid nid mode status]
                          (re-find #"^\s*(\d+)\s+N(\d+):\d+\s+(Leader|Follower)\s+(\S+)" line)]
                 {:partition (parse-long pid)
                  :node (str "n" nid)
                  :mode mode
                  :status status})))
       vec))

(defn query-partition-processors
  "Queries `restatectl partitions list` from a healthy node in the cluster.
  When `strict-nodes?` is true, queries only `preferred-nodes` (never falling back to excluded/stalled nodes)."
  ([test preferred-nodes] (query-partition-processors test preferred-nodes false))
  ([test preferred-nodes strict-nodes?]
   (let [candidates (if strict-nodes? preferred-nodes (concat preferred-nodes (:nodes test)))]
     (some (fn [node]
             (when-let [container (:container_name (manifest/node-spec test node))]
               (let [{:keys [exit out]} (docker-try "exec" container "restatectl" "partitions" "list")]
                 (when (zero? exit)
                   (let [rows (parse-partition-processors out)]
                     (when (seq rows) rows))))))
           candidates))))

(defn- partition-0-roles
  "Returns active partition 0 {:leader \"nX\" :followers [\"nY\" ...]}, failing loudly if
  restatectl does not report an Active leader (never silently substituting arbitrary nodes)."
  [test]
  (let [rows (->> (query-partition-processors test (:nodes test))
                  (filter #(and (= 0 (:partition %))
                                (= "Active" (:status %)))))
        leader (:node (first (filter #(= "Leader" (:mode %)) rows)))
        followers (mapv :node (filter #(= "Follower" (:mode %)) rows))]
    (when-not leader
      (throw (ex-info "No Active partition 0 Leader found via restatectl partitions list"
                      {:rows rows :nodes (:nodes test)})))
    {:leader leader
     :followers followers}))

(defn- current-partition-0-leader [test exclude-nodes]
  (let [healthy (vec (remove (set exclude-nodes) (:nodes test)))
        rows (->> (query-partition-processors test healthy true)
                  (filter #(and (= 0 (:partition %))
                                (= "Active" (:status %)))))]
    (:node (first (filter #(= "Leader" (:mode %)) rows)))))

(defn- sum-fuse-deltas [deltas]
  {:ops-delta (reduce + 0 (map :ops-delta deltas))
   :paused-ops-delta (reduce + 0 (map :paused-ops-delta deltas))
   :delayed-ops-delta (reduce + 0 (map :delayed-ops-delta deltas))
   :errors-injected-delta (reduce + 0 (map :errors-injected-delta deltas))
   :blocked-ms-delta (reduce + 0 (map :blocked-ms-delta deltas))
   :in-flight-paused (reduce + 0 (map :in-flight-paused deltas))})

;; --- GCP Hyperdisk Outage Repro Nemeses (internal#206 / restate#5843) ---

(defn hyperdisk-leader-stall-nemesis
  "Reproduces a single-node GCP Hyperdisk hang (DOSS prod restate-0 / riker restate-1): pauses
  the entire /restate-data block volume mount on partition 0's active leader (matching a real
  Hyperdisk volume hang) while in-memory failure-detector heartbeats stay alive.
  Records whether leadership moved off the stalled node before heal."
  []
  (stateful-nemesis
   (fn [test]
     (let [{:keys [leader]} (partition-0-roles test)
           spec (manifest/node-spec test leader)
           before (disk-fault-stats test leader)]
       (disk-fault! test leader "pause")
       {:fault :hyperdisk-leader-stall :nodes [leader] :leader-before leader
        :zone (:zone spec) :before-stats {leader before}}))
   (fn [test state]
     (let [leader (:leader-before state)
           leader-after-stall (current-partition-0-leader test [leader])]
       (reset-all-disk-faults! test {:strict? true})
       (let [after (disk-fault-stats test leader)
             delta (fuse-delta (get-in state [:before-stats leader]) after)]
         (merge {:healed (:fault state)
                 :leader-before leader
                 :leader-at-end-of-stall leader-after-stall
                 :failover-occurred? (and (some? leader-after-stall) (not= leader leader-after-stall))
                 :per-node-deltas {leader delta}
                 :verified-healed? true}
                delta))))))

(defn hyperdisk-grey-db-stall-nemesis
  "Reproduces degraded GCP Hyperdisk volume latency (reed restate-0 / rp-replit restate-2):
  injects 400ms fsync + 100ms I/O latency across /restate-data on partition 0's active leader."
  []
  (stateful-nemesis
   (fn [test]
     (let [{:keys [leader]} (partition-0-roles test)
           spec (manifest/node-spec test leader)
           before (disk-fault-stats test leader)]
       (disk-fault! test leader "slow" "400" "100")
       {:fault :hyperdisk-grey-db-stall :nodes [leader] :leader-before leader
        :zone (:zone spec) :before-stats {leader before}}))
   (fn [test state]
     (let [leader (:leader-before state)
           leader-after-stall (current-partition-0-leader test [leader])]
       (reset-all-disk-faults! test {:strict? true})
       (let [after (disk-fault-stats test leader)
             delta (fuse-delta (get-in state [:before-stats leader]) after)]
         (merge {:healed (:fault state)
                 :leader-before leader
                 :leader-at-end-of-stall leader-after-stall
                 :failover-occurred? (and (some? leader-after-stall) (not= leader leader-after-stall))
                 :per-node-deltas {leader delta}
                 :verified-healed? true}
                delta))))))

(defn hyperdisk-zonal-outage-nemesis
  "Reproduces a zonal Hyperdisk outage across all nodes in partition 0's leader AZ
  (riker restate-1 + restate-3 in us-central1-a when run with JEPSEN_LOCAL_NODES=6).
  Flags whether leadership failed over onto another stalled node in the same degraded AZ."
  []
  (stateful-nemesis
   (fn [test]
     (let [{:keys [leader]} (partition-0-roles test)
           target-zone (:zone (manifest/node-spec test leader))
           target-nodes (nodes-in-zone test target-zone)
           before-map (into {} (map (fn [n] [n (disk-fault-stats test n)]) target-nodes))]
       (when (empty? target-nodes)
         (throw (ex-info (str "No nodes found in zone " target-zone) {:zone target-zone})))
       (doseq [n target-nodes]
         (disk-fault! test n "pause"))
       {:fault :hyperdisk-zonal-outage :zone target-zone :nodes target-nodes
        :leader-before leader :before-stats before-map}))
   (fn [test state]
     (let [target-nodes (:nodes state)
           leader-before (:leader-before state)
           leader-after-stall (current-partition-0-leader test target-nodes)]
       (reset-all-disk-faults! test {:strict? true})
       (let [per-node (into {} (map (fn [n]
                                      [n (fuse-delta (get-in state [:before-stats n])
                                                     (disk-fault-stats test n))])
                                    target-nodes))
             agg (sum-fuse-deltas (vals per-node))
             failover? (and (some? leader-after-stall) (not= leader-before leader-after-stall))]
         (merge {:healed (:fault state)
                 :zone (:zone state)
                 :nodes target-nodes
                 :leader-before leader-before
                 :leader-at-end-of-stall leader-after-stall
                 :failover-occurred? failover?
                 :failed-over-into-degraded-zone? (and failover? (boolean (some #{leader-after-stall} target-nodes)))
                 :per-node-deltas per-node
                 :verified-healed? true}
                agg))))))

(defn hyperdisk-staggered-follower-nemesis
  "Reproduces the staggered leader + follower Hyperdisk stall scenario (can_take_over review #2):
  pauses /restate-data on partition 0's active leader at t=0 and on an active follower 2s later,
  joining the stagger future before healing and requiring per-target blocked-I/O telemetry.
  Records :clipped-before-stagger? when :stop arrives before the 2s stagger fires so a trailing
  cycle clipped by --time-limit does not fail a run that already completed a full staggered cycle."
  []
  (let [cancelled (atom false)
        stagger-applied (atom false)
        stagger-err (atom nil)
        stagger-fut (atom nil)]
    (stateful-nemesis
     (fn [test]
       (reset! cancelled false)
       (reset! stagger-applied false)
       (reset! stagger-err nil)
       (let [{:keys [leader followers]} (partition-0-roles test)
             follower (first followers)
             _ (when-not follower
                 (throw (ex-info "hyperdisk-staggered-follower requires an Active follower"
                                 {:leader leader :followers followers})))
             targets [leader follower]
             before-map (into {} (map (fn [n] [n (disk-fault-stats test n)]) targets))]
         (disk-fault! test leader "pause")
         (reset! stagger-fut
                 (future
                   (try
                     (loop [remaining 2000]
                       (when (and (pos? remaining) (not @cancelled))
                         (Thread/sleep (min 50 remaining))
                         (recur (- remaining 50))))
                     (when-not @cancelled
                       (disk-fault! test follower "pause")
                       (reset! stagger-applied true)
                       (info "Staggered follower Hyperdisk pause applied on" follower))
                     (catch Throwable e
                       (reset! stagger-err e)
                       (warn "Staggered follower pause failed on" follower ":" (.getMessage e))))))
         {:fault :hyperdisk-staggered-follower :nodes targets
          :leader-before leader :staggered-follower follower
          :before-stats before-map}))
     (fn [test state]
       (reset! cancelled true)
       ;; Join stagger future before resetting faults so cancellation never races with cleanup.
       (when-let [fut @stagger-fut]
         @fut
         (reset! stagger-fut nil))
       (when-let [err @stagger-err]
         (reset-all-disk-faults! test {:strict? false})
         (throw (ex-info (str "Staggered follower pause failed: " (.getMessage err))
                         {:cause err})))
       (let [targets (:nodes state)
             leader-before (:leader-before state)
             follower (:staggered-follower state)
             clipped? (not @stagger-applied)
             leader-after-stall (current-partition-0-leader test targets)]
         (reset-all-disk-faults! test {:strict? true})
         (let [per-node (into {} (map (fn [n]
                                        [n (fuse-delta (get-in state [:before-stats n])
                                                       (disk-fault-stats test n))])
                                      targets))
               agg (sum-fuse-deltas (vals per-node))]
           (merge {:healed (:fault state)
                   :leader-before leader-before
                   :staggered-follower follower
                   :clipped-before-stagger? clipped?
                   :leader-at-end-of-stall leader-after-stall
                   :failover-occurred? (and (some? leader-after-stall) (not= leader-before leader-after-stall))
                   :moved-to-stalled-follower? (= follower leader-after-stall)
                   :per-node-deltas per-node
                   :verified-healed? true}
                  agg)))))))

(defn- ebs-errno-nemesis
  "Generic FUSE3 disk error nemesis (eio / enospc / readonly) with persistent telemetry proof."
  [fault-kw ctl-args]
  (stateful-nemesis
   (fn [test]
     (let [{:keys [leader]} (partition-0-roles test)
           node (or leader (rand-nth (vec (:nodes test))))
           spec (manifest/node-spec test node)
           before (disk-fault-stats test node)]
       (apply disk-fault! test node ctl-args)
       {:fault fault-kw :nodes [node] :node node :zone (:zone spec)
        :container (:container_name spec) :before-stats before}))
   (fn [test state]
     (let [node (:node state)
           container (:container state)
           running? (= "true" (str/trim (or (:out (docker-try "inspect" "--format" "{{.State.Running}}" container)) "")))
           measured-after (if running?
                            (do
                              (reset-all-disk-faults! test {:strict? true})
                              (disk-fault-stats test node))
                            (read-persisted-volume-stats test node))
           delta (fuse-delta (:before-stats state) measured-after)]
       (when-not running?
         (info "Restarting" container "after" fault-kw "heal (measured errors_injected delta="
               (:errors-injected-delta delta) ")")
         (docker! "start" container)
         (attach-net-agent! test node))
       (merge {:healed (:fault state)
               :node node
               :restarted-after-error? (not running?)
               :verified-healed? true}
              delta)))))

(defn ebs-enospc-nemesis
  "Injects 100% ENOSPC (disk full) on partition 0's leader /restate-data mount."
  []
  (ebs-errno-nemesis :ebs-enospc ["enospc" "100"]))

(defn ebs-readonly-nemesis
  "Remounts partition 0's leader /restate-data read-only (EROFS on all mutating ops)."
  []
  (ebs-errno-nemesis :ebs-readonly ["readonly"]))

(defn snapshot-latest-commit-drop-nemesis
  "Kyle Kingsbury attack (Bufstream / NATS #7556): intercepts PUT */latest.json with 100%
  confirmed 2xx commit_then_drop while triggering a snapshot + log trim, testing whether
  Restate's error cleanup deletes snapshot files while latest.json already committed."
  []
  (stateful-nemesis
   (fn [test]
     (let [before (storage-proxy-stats test)]
       (set-storage-rules!
        test
        [{:id "snapshot-latest-commit-drop"
          :backend "s3"
          :methods ["PUT"]
          :path_suffix "/latest.json"
          :probability 1.0
          :action "commit_then_drop"}])
       (let [snap-result (try
                           (metadata-backend/trigger-snapshot! test (first (:nodes test)) {:timeout-ms 4000})
                           {:snapshot-cli :ok}
                           (catch Exception e
                             {:snapshot-cli :failed :error (.getMessage e)}))]
         {:fault :snapshot-latest-commit-drop
          :nodes (vec (:nodes test))
          :snapshot-result snap-result
          :before-stats before})))
   (fn [test state]
     (let [after (storage-proxy-stats test)
           delta (storage-delta (:before-stats state) after)]
       (clear-storage-rules! test {:strict? true})
       ;; Immediately verify any published latest.json before a later periodic snapshot can mask it.
       (let [manifest-check (metadata-backend/verify-snapshot-manifest-if-present! test)]
         (merge {:healed (:fault state)
                 :verified-healed? (:valid? manifest-check true)
                 :manifest-check manifest-check}
                delta))))))

(defn wal-corrupt-minority-nemesis
  "Kyle Kingsbury attack (NATS #7549 / ParticleDB #108 / Capela #10): kills a minority node,
  corrupts the newest *.log WAL file under `subdir` (\"log-store\" or \"replicated-metadata-server\"
  or \"db\") with a bitflip or tail truncation, restarts the node, and observes whether it
  crash-loops, silently loses data, or recovers cleanly."
  [fault-kw subdir mode]
  (stateful-nemesis
   (fn [test]
     (let [{:keys [followers]} (partition-0-roles test)
           node (or (first followers) (last (:nodes test)))
           spec (manifest/node-spec test node)
           container (:container_name spec)
           vol (str container "-data")
           rel-dir (if (disk-fault-enabled? test)
                     (str "/v/data/" node "/" subdir)
                     (str "/v/" node "/" subdir))
           corrupt-cmd (case mode
                         :bitflip
                         (str "f=$(ls -1t " rel-dir "/*.log 2>/dev/null | head -n 1); "
                              "test -n \"$f\"; sz=$(wc -c < \"$f\"); test \"$sz\" -gt 32; "
                              "off=$((sz - 16)); "
                              "dd if=/dev/urandom of=\"$f\" bs=1 count=4 seek=\"$off\" conv=notrunc 2>/dev/null; "
                              "echo \"BITFLIP $f size=$sz offset=$off\"")
                         :truncate
                         (str "f=$(ls -1t " rel-dir "/*.log 2>/dev/null | head -n 1); "
                              "test -n \"$f\"; sz=$(wc -c < \"$f\"); test \"$sz\" -gt 64; "
                              "newsz=$((sz - 32)); truncate -s \"$newsz\" \"$f\"; "
                              "echo \"TRUNCATE $f old=$sz new=$newsz\""))]
       (docker! "kill" "-s" "KILL" container)
       (let [out (try
                   (str/trim (docker! "run" "--rm" "--volume" (str vol ":/v") "alpine:3.22" "sh" "-ec" corrupt-cmd))
                   (catch Throwable e
                     (docker-try "start" container)
                     (throw e)))]
         (docker! "start" container)
         (Thread/sleep 500)
         (let [running? (= "true" (str/trim (or (:out (docker-try "inspect" "--format" "{{.State.Running}}" container)) "")))]
           (when running?
             (try
               (attach-net-agent! test node)
               (catch Exception e
                 (warn "attach-net-agent! skipped after corrupt restart on" node ":" (.getMessage e)))))
           {:fault fault-kw :nodes [node] :node node :subdir subdir :mode mode
            :action out :crashed-on-startup? (not running?)}))))
   (fn [test state]
     (let [node (:node state)
           container (:container_name (manifest/node-spec test node))
           running? (= "true" (str/trim (or (:out (docker-try "inspect" "--format" "{{.State.Running}}" container)) "")))]
       {:healed (:fault state)
        :node node
        :container-running-after-corrupt? running?
        :verified-healed? running?}))))

(defn kill-services-nemesis
  "Kills (SIGKILL) and restarts the SDK services container mid-flight to test durable
  retry convergence, idempotency-key deduplication, and VO exclusivity across handler crashes."
  []
  (stateful-nemesis
   (fn [test]
     (let [svc (or (get-in test [:cluster-manifest :fault_plane :services_container])
                   "restate-jepsen-services")]
       (docker! "kill" "-s" "KILL" svc)
       {:fault :kill-services :nodes [svc] :service-container svc}))
   (fn [_test state]
     (let [svc (:service-container state)]
       (docker! "start" svc)
       (let [running? (= "true" (str/trim (or (:out (docker-try "inspect" "--format" "{{.State.Running}}" svc)) "")))]
         {:healed :kill-services
          :service-container svc
          :verified-healed? running?})))))

(defn- wait-for-clock-offset-zero! [test node timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (let [st (clock-skew-stats test node)]
        (if (zero? (:offset_ms st 1))
          st
          (if (< (System/currentTimeMillis) deadline)
            (do (Thread/sleep 50) (recur))
            st))))))

(defn clock-skew-nemesis
  "Injects a dynamic CLOCK_REALTIME skew (offset-ms, positive or negative) into partition 0's
  leader (or follower) via LD_PRELOAD libclockskew.so without touching CLOCK_MONOTONIC,
  verifies skewed timestamps were actually observed, and verifies zero-offset on heal."
  [fault-kw offset-ms target-role]
  (stateful-nemesis
   (fn [test]
     (let [{:keys [leader followers]} (partition-0-roles test)
           node (if (= target-role :follower)
                  (or (first followers) (throw (ex-info "No Active follower for clock-skew" {})))
                  leader)
           before (clock-skew-stats test node)]
       (clock-skew! test node "set" (str offset-ms))
       {:fault fault-kw :nodes [node] :node node :offset-ms offset-ms :before-stats before}))
   (fn [test state]
     (let [node (:node state)
           before (:before-stats state)
           after (clock-skew-stats test node)
           skewed-delta (- (:skewed_calls after 0) (:skewed_calls before 0))
           realtime-delta (- (:realtime_calls after 0) (:realtime_calls before 0))]
       (reset-all-clock-skews! test {:strict? true})
       (let [healed-st (wait-for-clock-offset-zero! test node 1000)]
         {:healed fault-kw
          :node node
          :offset-ms (:offset-ms state)
          :healed-offset-ms (:offset_ms healed-st)
          :skewed-calls-delta skewed-delta
          :realtime-calls-delta realtime-delta
          :verified-healed? (zero? (:offset_ms healed-st 1))})))))

(defn lazyfs-quorum-powerloss-nemesis
  "Kyle Kingsbury LazyFS attack: enables an un-fsynced RAM writeback cache with a 150ms fsync
  delay on a majority (leader + 1 active follower) so in-flight un-fsynced writes accumulate
  in RAM, then SIGKILLs both simultaneously (dropping every un-fsynced write in FUSE RAM)
  and reads persisted pre-kill telemetry proving un-fsynced writes were dropped."
  []
  (stateful-nemesis
   (fn [test]
     (let [{:keys [leader followers]} (partition-0-roles test)
           follower (first followers)
           _ (when-not follower
               (throw (ex-info "lazyfs-quorum-powerloss requires an Active follower"
                               {:leader leader :followers followers})))
           targets [leader follower]
           before-map (into {} (map (fn [n] [n (disk-fault-stats test n)]) targets))]
       (doseq [n targets]
         (disk-fault! test n "lazyfs" "150"))
       {:fault :lazyfs-quorum-powerloss
        :nodes targets
        :before-stats before-map}))
   (fn [test state]
     (let [targets (:nodes state)
           containers (mapv #(:container_name (manifest/node-spec test %)) targets)
           ;; Widen fsync delay to 2000ms right before power cut so in-flight un-fsynced writes
           ;; stay buffered in FUSE RAM well past the `docker kill` round-trip (~100ms),
           ;; ensuring post-kill volume stats.json proves actual dropped un-fsynced writes.
           _ (doseq [n targets]
               (disk-fault! test n "lazyfs" "2000"))
           deadline (+ (System/currentTimeMillis) 2000)
           pre-crash (loop []
                       (let [snap (into {} (map (fn [n] [n (disk-fault-stats test n)]) targets))
                             pend (reduce + 0 (map #(get-in snap [% :lazyfs_pending] 0) targets))]
                         (if (or (pos? pend) (>= (System/currentTimeMillis) deadline))
                           snap
                           (do (Thread/sleep 30) (recur)))))
           pre-kill-pending (reduce + 0 (map #(get-in pre-crash [% :lazyfs_pending] 0) targets))]
       ;; Power-cut order: SIGKILL disk-fault-fs FIRST so in-flight FUSE fsyncs cannot finish
       ;; flushing their RAM writeback cache while PID 1 waits in kernel FUSE D-state; then
       ;; immediately SIGKILL the containers. Wrap the ENTIRE destructive sequence in try/finally
       ;; so both containers are always restarted and reattached even if kill or telemetry fails.
       (let [post-kill (try
                         (doseq [c containers]
                           (docker-try "exec" c "sh" "-c" "kill -9 $(cat /run/disk-fault/pid) 2>/dev/null || true"))
                         (doseq [c containers]
                           (let [{:keys [exit err]} (docker-try "kill" "-s" "KILL" c)]
                             (when (and (not (zero? exit))
                                        (not (re-find #"(?i)is not running" (or err ""))))
                               (throw (ex-info (str "docker kill failed for " c ": " (str/trim err))
                                               {:container c :exit exit :err err})))))
                         (into {} (map (fn [n] [n (read-persisted-volume-stats test n)]) targets))
                         (finally
                           (doseq [n targets]
                             (let [container (:container_name (manifest/node-spec test n))]
                               (docker-try "start" container)
                               (try (attach-net-agent! test n) (catch Throwable _))))))
             per-node (into {} (map (fn [n]
                                      (let [b (get-in state [:before-stats n])
                                            k (get post-kill n)]
                                        [n {:lazyfs-buffered-delta (- (:lazyfs_buffered k 0)
                                                                      (:lazyfs_buffered b 0))
                                            :lazyfs-flushed-delta (- (:lazyfs_flushed k 0)
                                                                     (:lazyfs_flushed b 0))
                                            :lazyfs-dropped-at-kill (:lazyfs_pending k 0)}]))
                                    targets))
             buffered-delta (reduce + 0 (map :lazyfs-buffered-delta (vals per-node)))
             flushed-delta (reduce + 0 (map :lazyfs-flushed-delta (vals per-node)))
             dropped-at-kill (reduce + 0 (map :lazyfs-dropped-at-kill (vals per-node)))
             all-running? (every? (fn [c]
                                    (= "true" (str/trim (or (:out (docker-try "inspect" "--format" "{{.State.Running}}" c)) ""))))
                                  containers)]
         {:healed :lazyfs-quorum-powerloss
          :nodes targets
          :per-node-deltas per-node
          :pre-kill-pending pre-kill-pending
          :lazyfs-buffered-delta buffered-delta
          :lazyfs-flushed-delta flushed-delta
          :lazyfs-dropped-at-kill dropped-at-kill
          :verified-healed? all-running?})))))

(defn snapshot-restore-after-trim-nemesis
  "Kyle Kingsbury S3 snapshot + log-trim + local-DB-wipe attack: triggers an explicit snapshot
  with log trimming, validates the victim's local /db exists BEFORE killing it, wipes /db,
  restarts the victim, and polls BOTH cycle-scoped `docker logs --since` proving snapshot restore
  AND `restatectl partitions list` proving the victim's partition 0 processor returned to Active."
  []
  (stateful-nemesis
   (fn [test]
     (let [{:keys [leader followers]} (partition-0-roles test)
           victim (or (first followers)
                      (throw (ex-info "snapshot-restore-after-trim requires an Active follower"
                                      {:leader leader :followers followers})))
           spec (manifest/node-spec test victim)
           container (:container_name spec)
           vol (str container "-data")
           db-rel (if (disk-fault-enabled? test)
                    (str "/v/data/" victim "/db")
                    (str "/v/" victim "/db"))]
       (metadata-backend/trigger-snapshot! test leader)
       (Thread/sleep 1500)
       ;; Validate /db exists before killing the container so we never kill on invalid state.
       (docker! "exec" container "test" "-d" (str "/restate-data/" victim "/db"))
       (docker! "kill" "-s" "KILL" container)
       (try
         (docker! "run" "--rm" "--volume" (str vol ":/v") "alpine:3.22" "sh" "-ec"
                  (str "test -d " db-rel " && rm -rf " db-rel))
         (catch Throwable e
           (docker-try "start" container)
           (throw e)))
       (let [restart-ts (str (.minusSeconds (java.time.Instant/now) 1))]
         (docker! "start" container)
         (attach-net-agent! test victim)
         {:fault :snapshot-restore-after-trim
          :nodes [victim]
          :victim victim
          :snapshot-trigger-node leader
          :restart-since restart-ts
          :wiped-db-path db-rel})))
   (fn [test state]
     (let [victim (:victim state)
           container (:container_name (manifest/node-spec test victim))
           since (:restart-since state)
           deadline (+ (System/currentTimeMillis) 20000)
           {:keys [restored? active?]}
           (loop []
             (let [{:keys [out err]} (if since
                                       (docker-try "logs" "--since" since container)
                                       (docker-try "logs" container))
                   logs (str out err)
                   found-log? (boolean (re-find #"Downloaded partition snapshot|Found partition snapshot, restoring it" logs))
                   rows (query-partition-processors test (:nodes test))
                   victim-active? (boolean (some #(and (= 0 (:partition %))
                                                       (= victim (:node %))
                                                       (= "Active" (:status %)))
                                                 rows))]
               (if (or (and found-log? victim-active?) (>= (System/currentTimeMillis) deadline))
                 {:restored? found-log? :active? victim-active?}
                 (do (Thread/sleep 250) (recur)))))
           running? (= "true" (str/trim (or (:out (docker-try "inspect" "--format" "{{.State.Running}}" container)) "")))]
       {:healed :snapshot-restore-after-trim
        :victim victim
        :restart-since since
        :snapshot-restored? restored?
        :partition-active? active?
        :verified-healed? (and running? restored? active?)}))))

;; --- Compound FIS Grey Storm ---

(defn gcs-brownout-nemesis
  "Injects GCS 503 backendError (40%) + latency brownout on GCS traffic (scoped to a random
  AZ for metadata-store workloads, or cluster-wide for snapshot workloads so the snapshot
  leader is guaranteed to hit the fault)."
  []
  (stateful-nemesis
   (fn [test]
     (let [snapshot? (= :gcs-snapshot (get-in test [:metadata-backend :store]))
           zones (zones-map test)
           zone (when-not snapshot? (rand-nth (keys zones)))
           cidr (when zone (get zones zone))
           before (storage-proxy-stats test)
           base-rule (cond-> {:backend "gcs"}
                       cidr (assoc :source_ips [cidr]))]
       (set-storage-rules!
        test
        [(merge base-rule
                {:id "gcs-brownout-err"
                 :probability 0.4
                 :action "error"
                 :status 503
                 :error_code "backendError"})
         (merge base-rule
                {:id "gcs-brownout-delay"
                 :probability 0.6
                 :action "delay"
                 :delay_ms 250
                 :jitter_ms 100})])
       (maybe-trigger-snapshot-async! test)
       {:fault :gcs-brownout
        :zone (or zone "all")
        :cidr cidr
        :nodes (if zone (nodes-in-zone test zone) (vec (:nodes test)))
        :before-stats before}))
   (fn [test state]
     (let [after (storage-proxy-stats test)
           delta (storage-delta (:before-stats state) after)]
       (clear-storage-rules! test {:strict? true})
       (merge {:healed (:fault state) :zone (:zone state) :verified-healed? true} delta)))))

(defn gcs-commit-drop-nemesis
  "Drops TCP connections AFTER GCS commits a 2xx POST/PUT/PATCH write (ambiguous commit)."
  []
  (stateful-nemesis
   (fn [test]
     (let [before (storage-proxy-stats test)]
       (set-storage-rules!
        test
        [{:id "gcs-commit-drop"
          :backend "gcs"
          :methods ["POST" "PUT" "PATCH"]
          :probability 0.5
          :action "commit_then_drop"}])
       (maybe-trigger-snapshot-async! test)
       {:fault :gcs-commit-drop :nodes (vec (:nodes test)) :before-stats before}))
   (fn [test state]
     (let [after (storage-proxy-stats test)
           delta (storage-delta (:before-stats state) after)]
       (clear-storage-rules! test {:strict? true})
       (let [manifest-check (metadata-backend/verify-snapshot-manifest-if-present! test)]
         (merge {:healed (:fault state)
                 :verified-healed? (:valid? manifest-check true)
                 :manifest-check manifest-check}
                delta))))))

(defn azure-brownout-nemesis
  "Injects Azure Blob 503 ServerBusy (40%) + latency brownout on cluster snapshot traffic."
  []
  (stateful-nemesis
   (fn [test]
     (let [before (storage-proxy-stats test)]
       (set-storage-rules!
        test
        [{:id "azure-brownout-err"
          :backend "azure"
          :probability 0.4
          :action "error"
          :status 503
          :error_code "ServerBusy"}
         {:id "azure-brownout-delay"
          :backend "azure"
          :probability 0.5
          :action "delay"
          :delay_ms 250
          :jitter_ms 100}])
       (maybe-trigger-snapshot-async! test)
       {:fault :azure-brownout :nodes (vec (:nodes test)) :before-stats before}))
   (fn [test state]
     (let [after (storage-proxy-stats test)
           delta (storage-delta (:before-stats state) after)]
       (clear-storage-rules! test {:strict? true})
       (merge {:healed (:fault state) :verified-healed? true} delta)))))

(defn azure-commit-drop-nemesis
  "Drops TCP connections AFTER Azurite commits a 2xx PUT write (ambiguous commit)."
  []
  (stateful-nemesis
   (fn [test]
     (let [before (storage-proxy-stats test)]
       (set-storage-rules!
        test
        [{:id "azure-commit-drop"
          :backend "azure"
          :methods ["PUT"]
          :probability 0.6
          :action "commit_then_drop"}])
       (maybe-trigger-snapshot-async! test)
       {:fault :azure-commit-drop :nodes (vec (:nodes test)) :before-stats before}))
   (fn [test state]
     (let [after (storage-proxy-stats test)
           delta (storage-delta (:before-stats state) after)]
       (clear-storage-rules! test {:strict? true})
       (let [manifest-check (metadata-backend/verify-snapshot-manifest-if-present! test)]
         (merge {:healed (:fault state)
                 :verified-healed? (:valid? manifest-check true)
                 :manifest-check manifest-check}
                delta))))))

(defn fis-grey-storm-nemesis
  "Randomly injects a compatible FIS-grade fault class on each nemesis cycle:
  zonal/asymmetric network faults, compatible S3/DDB/GCS/Azure brownouts, and EBS slow/pause."
  []
  (let [candidates-fn (fn [test]
                        (let [backends (or (:uses-backends test) #{})]
                          (cond-> [(zonal-partition-nemesis)
                                   (asymmetric-partition-nemesis)
                                   (network-grey-failure-nemesis)]
                            (contains? backends :s3) (conj (s3-brownout-nemesis))
                            (contains? backends :dynamodb) (conj (ddb-brownout-nemesis))
                            (contains? backends :gcs) (conj (gcs-brownout-nemesis))
                            (contains? backends :azure) (conj (azure-brownout-nemesis))
                            (disk-fault-enabled? test) (into [(ebs-slow-nemesis) (ebs-pause-nemesis)]))))
        active (atom nil)]
    (reify nemesis/Nemesis
      (setup! [this test]
        (clear-storage-rules! test {:strict? false :reset-stats? true})
        (reset-all-network-faults! test {:strict? false})
        (reset-all-disk-faults! test {:strict? false})
        this)
      (invoke! [_this test op]
        (case (:f op)
          :start
          (let [chosen (rand-nth (candidates-fn test))]
            (reset! active chosen)
            (nemesis/invoke! chosen test op))

          :stop
          (if-let [chosen @active]
            (do
              (reset! active nil)
              (nemesis/invoke! chosen test op))
            (do
              (heal-all! test {:strict? false})
              (assoc op :value {:healed :noop})))))
      (teardown! [_this test]
        (reset! active nil)
        (heal-all! test {:strict? false})))))

(def fis-nemeses
  "FIS-grade network, storage, EBS, and Hyperdisk outage repro nemeses backed by the local fault plane."
  {"zonal-partition"              (zonal-partition-nemesis)
   "asymmetric-partition"         (asymmetric-partition-nemesis)
   "tcp-reset-partition"          (tcp-reset-partition-nemesis)
   "network-grey-failure"         (network-grey-failure-nemesis)
   "s3-brownout"                  (s3-brownout-nemesis)
   "s3-commit-drop"               (s3-commit-drop-nemesis)
   "ddb-brownout"                 (ddb-brownout-nemesis)
   "gcs-brownout"                 (gcs-brownout-nemesis)
   "gcs-commit-drop"              (gcs-commit-drop-nemesis)
   "azure-brownout"               (azure-brownout-nemesis)
   "azure-commit-drop"            (azure-commit-drop-nemesis)
   "storage-blackhole"            (storage-blackhole-nemesis)
   "ebs-pause"                    (ebs-pause-nemesis)
   "ebs-slow"                     (ebs-slow-nemesis)
   "ebs-io-error"                 (ebs-io-error-nemesis)
   "ebs-enospc"                   (ebs-enospc-nemesis)
   "ebs-readonly"                 (ebs-readonly-nemesis)
   "snapshot-latest-commit-drop"  (snapshot-latest-commit-drop-nemesis)
   "snapshot-restore-after-trim"  (snapshot-restore-after-trim-nemesis)
   "wal-bitflip-logstore"         (wal-corrupt-minority-nemesis :wal-bitflip-logstore "log-store" :bitflip)
   "wal-bitflip-metadata"         (wal-corrupt-minority-nemesis :wal-bitflip-metadata "replicated-metadata-server" :bitflip)
   "wal-truncate-logstore"        (wal-corrupt-minority-nemesis :wal-truncate-logstore "log-store" :truncate)
   "kill-services"                (kill-services-nemesis)
   "clock-skew-forward"           (clock-skew-nemesis :clock-skew-forward 5000 :leader)
   "clock-skew-backward"          (clock-skew-nemesis :clock-skew-backward -5000 :leader)
   "clock-skew-jump-large"        (clock-skew-nemesis :clock-skew-jump-large 65000 :leader)
   "lazyfs-quorum-powerloss"      (lazyfs-quorum-powerloss-nemesis)
   "hyperdisk-leader-stall"       (hyperdisk-leader-stall-nemesis)
   "hyperdisk-grey-db-stall"      (hyperdisk-grey-db-stall-nemesis)
   "hyperdisk-zonal-outage"       (hyperdisk-zonal-outage-nemesis)
   "hyperdisk-staggered-follower" (hyperdisk-staggered-follower-nemesis)
   "fis-grey-storm"               (fis-grey-storm-nemesis)})

;; --- Up-front Compatibility Validation & Strict Chronological Fault-Coverage Checker ---

(def ^:private ebs-nemesis-names
  #{"ebs-pause" "ebs-slow" "ebs-io-error" "ebs-enospc" "ebs-readonly"
    "lazyfs-quorum-powerloss"
    "clock-skew-forward" "clock-skew-backward" "clock-skew-jump-large"
    "hyperdisk-leader-stall" "hyperdisk-grey-db-stall"
    "hyperdisk-zonal-outage" "hyperdisk-staggered-follower"})
(def ^:private s3-nemesis-names #{"s3-brownout" "s3-commit-drop"})
(def ^:private s3-snapshot-nemesis-names #{"snapshot-latest-commit-drop" "snapshot-restore-after-trim"})
(def ^:private ddb-nemesis-names #{"ddb-brownout"})
(def ^:private gcs-nemesis-names #{"gcs-brownout" "gcs-commit-drop"})
(def ^:private azure-nemesis-names #{"azure-brownout" "azure-commit-drop"})

(defn validate-nemesis-compatibility!
  "Fails fast before starting Jepsen if the requested nemesis cannot meaningfully exercise
  the selected workload or cluster capabilities."
  [opts workload]
  (let [nem (:nemesis opts)
        backends (or (:uses-backends workload) #{})
        store (get-in workload [:metadata-backend :store])]
    (when (and (contains? ebs-nemesis-names nem)
               (not (disk-fault-enabled? opts)))
      (throw (IllegalArgumentException.
              (str "Nemesis " nem " requires disk-fault-fs (FUSE3), which is disabled in cluster manifest"))))
    (when (and (contains? s3-snapshot-nemesis-names nem)
               (not= :s3-snapshot store))
      (throw (IllegalArgumentException.
              (str "Nemesis " nem " requires an S3 snapshot workload (:s3-snapshot), but "
                   (:workload opts) " uses store " store))))
    (when (and (contains? s3-nemesis-names nem)
               (not (contains? backends :s3)))
      (throw (IllegalArgumentException.
              (str "Nemesis " nem " requires a workload using S3, but " (:workload opts) " uses " backends))))
    (when (and (contains? ddb-nemesis-names nem)
               (not (contains? backends :dynamodb)))
      (throw (IllegalArgumentException.
              (str "Nemesis " nem " requires a workload using DynamoDB, but " (:workload opts) " uses " backends))))
    (when (and (contains? gcs-nemesis-names nem)
               (not (contains? backends :gcs)))
      (throw (IllegalArgumentException.
              (str "Nemesis " nem " requires a workload using GCS, but " (:workload opts) " uses " backends))))
    (when (and (contains? azure-nemesis-names nem)
               (not (contains? backends :azure)))
      (throw (IllegalArgumentException.
              (str "Nemesis " nem " requires a workload using Azure Blob, but " (:workload opts) " uses " backends))))
    (when (and (= "storage-blackhole" nem)
               (empty? (set/intersection #{:s3 :dynamodb :gcs :azure} backends)))
      (throw (IllegalArgumentException.
              (str "Nemesis storage-blackhole requires a workload using S3, DynamoDB, GCS, or Azure, but "
                   (:workload opts) " uses " backends))))))

(defn- fis-fault-issues [start-val stop-val]
  (let [fault (:fault start-val)]
    (cond
      (not= fault (:healed stop-val))
      [(str "mismatched heal: started " fault " but healed " (:healed stop-val))]

      (and (contains? start-val :nodes) (empty? (:nodes start-val)))
      [(str "fault " fault " targeted zero nodes")]

      (#{:zonal-partition :asymmetric-partition :tcp-reset-partition :network-grey-failure} fault)
      (cond-> []
        (not (:verified-active? start-val)) (conj (str fault " rules were not verified active"))
        (not (:verified-healed? stop-val)) (conj (str fault " rules were not verified healed"))
        (not (pos? (:packets-affected stop-val 0))) (conj (str fault " affected 0 mesh packets")))

      (#{:s3-brownout :ddb-brownout :gcs-brownout :azure-brownout :storage-blackhole} fault)
      (cond-> []
        (not (pos? (:faulted-delta stop-val 0)))
        (conj (str fault " injected 0 storage faults (proxied-delta=" (:proxied-delta stop-val 0) ")")))

      (#{:s3-commit-drop :gcs-commit-drop :azure-commit-drop :snapshot-latest-commit-drop} fault)
      (let [mc (:manifest-check stop-val)
            dropped (:committed-and-dropped-delta stop-val 0)]
        (cond-> []
          (not (pos? dropped))
          (conj (str fault " confirmed 0 upstream 2xx commits dropped (faulted-delta="
                     (:faulted-delta stop-val 0) ")"))
          (and (= :snapshot-latest-commit-drop fault)
               (pos? dropped)
               (not (and (true? (:checked? mc)) (true? (:valid? mc)))))
          (conj (str fault " dropped a confirmed latest.json commit without passing manifest verification ("
                     (pr-str mc) ")"))
          (and (#{:snapshot-latest-commit-drop :gcs-commit-drop :azure-commit-drop} fault)
               (true? (:checked? mc))
               (not (true? (:valid? mc))))
          (conj (str fault " produced dangling or unverifiable snapshot manifest: "
                     (pr-str (:errors mc))))))

      (#{:ebs-pause :hyperdisk-leader-stall :hyperdisk-zonal-outage :hyperdisk-staggered-follower} fault)
      (let [per-node (:per-node-deltas stop-val)
            targets (:nodes start-val)
            clipped-stagger? (and (= :hyperdisk-staggered-follower fault)
                                  (true? (:clipped-before-stagger? stop-val)))
            required-targets (if clipped-stagger?
                               (filterv some? [(or (:leader-before start-val) (first targets))])
                               targets)
            hyperdisk? (#{:hyperdisk-leader-stall :hyperdisk-zonal-outage :hyperdisk-staggered-follower} fault)]
        (cond-> []
          (not (pos? (:paused-ops-delta stop-val 0)))
          (conj (str fault " blocked 0 FUSE I/O operations (ops-delta=" (:ops-delta stop-val 0) ")"))
          (not (pos? (:blocked-ms-delta stop-val 0)))
          (conj (str fault " measured 0ms blocked time"))
          (pos? (:in-flight-paused stop-val 0))
          (conj (str fault " left " (:in-flight-paused stop-val) " operations stuck after heal"))
          (and hyperdisk? (seq required-targets) (not (map? per-node)))
          (conj (str fault " missing :per-node-deltas for targets " (pr-str required-targets)))
          (and (map? per-node) (seq required-targets))
          (into (for [n required-targets
                      :let [d (get per-node n)]
                      :when (or (nil? d)
                                (not (pos? (:paused-ops-delta d 0)))
                                (not (pos? (:blocked-ms-delta d 0))))]
                  (str fault " target " n " showed 0 blocked ops/ms (" (pr-str d) ")")))))

      (#{:ebs-slow :hyperdisk-grey-db-stall} fault)
      (cond-> []
        (not (pos? (:delayed-ops-delta stop-val 0)))
        (conj (str fault " delayed 0 FUSE I/O operations (ops-delta=" (:ops-delta stop-val 0) ")")))

      (#{:ebs-io-error :ebs-enospc :ebs-readonly} fault)
      (cond-> []
        (not (pos? (:errors-injected-delta stop-val 0)))
        (conj (str fault " injected 0 FUSE errors (persisted telemetry)")))

      (#{:wal-bitflip-logstore :wal-bitflip-metadata :wal-truncate-logstore} fault)
      (cond-> []
        (str/blank? (:action start-val))
        (conj (str fault " did not corrupt any WAL file"))
        (not (:verified-healed? stop-val))
        (conj (str fault " victim node did not remain healthy after WAL corruption/restart")))

      (= :kill-services fault)
      (cond-> []
        (not (:verified-healed? stop-val))
        (conj "kill-services failed to restart services container"))

      (#{:clock-skew-forward :clock-skew-backward :clock-skew-jump-large} fault)
      (cond-> []
        (not (pos? (:skewed-calls-delta stop-val 0)))
        (conj (str fault " observed 0 skewed CLOCK_REALTIME calls (realtime-calls-delta="
                   (:realtime-calls-delta stop-val 0) ")"))
        (not (:verified-healed? stop-val))
        (conj (str fault " was not verified healed back to offset_ms=0")))

      (= :lazyfs-quorum-powerloss fault)
      (cond-> []
        (not (pos? (:lazyfs-buffered-delta stop-val 0)))
        (conj "lazyfs-quorum-powerloss buffered 0 writes in FUSE writeback cache before kill")
        (not (pos? (:lazyfs-dropped-at-kill stop-val 0)))
        (conj (str "lazyfs-quorum-powerloss dropped 0 un-fsynced writes at kill (buffered="
                   (:lazyfs-buffered-delta stop-val 0) ", flushed=" (:lazyfs-flushed-delta stop-val 0) ")"))
        (not (:verified-healed? stop-val))
        (conj "lazyfs-quorum-powerloss did not verify restart/heal"))

      (= :snapshot-restore-after-trim fault)
      (cond-> []
        (not (:snapshot-restored? stop-val))
        (conj "snapshot-restore-after-trim did not observe S3 snapshot download/restore in victim logs")
        (not (:verified-healed? stop-val))
        (conj "snapshot-restore-after-trim victim container did not stay running after restore"))

      :else
      [(str "unrecognized FIS fault type: " fault)])))

(defn- invalid-start-value? [v]
  (or (nil? v)
      (#{:no-target :not-started :already-started :noop} v)
      (and (map? v) (empty? v))
      (and (map? v) (contains? v :already-active))
      (and (sequential? v) (empty? v))))

(defn- idle-stop-value? [v]
  (or (= :not-started v)
      (= :network-healed v)
      (and (map? v) (= :noop (:healed v)))))

(defn- invalid-active-stop-value? [v]
  (or (nil? v)
      (= :not-started v)
      (and (map? v) (= :noop (:healed v)))
      (and (map? v) (empty? v))
      (and (sequential? v) (empty? v))))

(defn fault-coverage-checker
  "Chronologically validates nemesis start/stop cycles:
  - Rejects any :nemesis exception/error
  - Rejects no-op starts (:no-target, empty maps/vectors) and unmatched or mismatched heals
  - Requires positive per-run fault evidence for every FIS fault cycle
  - Requires at least one completed cycle and zero unhealed faults at test end"
  []
  (reify checker/Checker
    (check [_this _test history _opts]
      (let [all-nem-ops (filter #(= :nemesis (:process %)) history)
            exceptions (filter #(or (:exception %) (:error %)) all-nem-ops)
            lifecycle-ops (filter #(and (#{:start :stop} (:f %))
                                        (some? (:value %)))
                                  all-nem-ops)]
        (if (seq exceptions)
          {:valid? false
           :description "Nemesis raised unhandled exception(s) during fault injection or healing"
           :exceptions (mapv #(select-keys % [:f :exception :error :value]) exceptions)}
          (let [{:keys [active cycles issues staggered-cycles full-staggered-cycles]}
                (reduce
                 (fn [{:keys [active cycles issues] :as acc} op]
                   (let [v (:value op)]
                     (case (:f op)
                       :start
                       (cond
                         (some? active)
                         (update acc :issues conj (str "overlapping :start while " active " was still active"))

                         (invalid-start-value? v)
                         (update acc :issues conj (str "no-op or invalid :start value: " (pr-str v)))

                         (and (map? v) (contains? v :fault) (empty? (:nodes v)))
                         (update acc :issues conj (str "fault " (:fault v) " targeted zero nodes"))

                         :else
                         (assoc acc :active v))

                       :stop
                       (cond
                         (nil? active)
                         (if (idle-stop-value? v)
                           acc
                           (update acc :issues conj (str "unmatched :stop with no active fault: " (pr-str v))))

                         (invalid-active-stop-value? v)
                         (-> acc
                             (assoc :active nil)
                             (update :issues conj (str "invalid heal value " (pr-str v) " for active fault " (pr-str active))))

                         (and (map? active) (contains? active :fault))
                         (let [cycle-issues (fis-fault-issues active v)
                               staggered? (= :hyperdisk-staggered-follower (:fault active))
                               full-staggered? (and staggered?
                                                    (not (true? (:clipped-before-stagger? v)))
                                                    (empty? cycle-issues))]
                           (cond-> (-> acc
                                       (assoc :active nil)
                                       (update :cycles inc)
                                       (update :issues into cycle-issues))
                             staggered? (update :staggered-cycles inc)
                             full-staggered? (update :full-staggered-cycles inc)))

                         :else
                         ;; Legacy Jepsen nemeses (node-start-stopper / partition-random-node)
                         (let [legacy-issues
                               (if (and (map? active) (map? v) (not= (set (keys active)) (set (keys v))))
                                 [(str "legacy nemesis target mismatch: started " (pr-str (keys active))
                                       " but stopped " (pr-str (keys v)))]
                                 [])]
                           (-> acc
                               (assoc :active nil)
                               (update :cycles inc)
                               (update :issues into legacy-issues)))))))
                 {:active nil :cycles 0 :issues [] :staggered-cycles 0 :full-staggered-cycles 0}
                 lifecycle-ops)
                final-issues (cond-> issues
                               (some? active) (conj (str "unhealed fault at end of test: " (pr-str active)))
                               (zero? cycles) (conj "zero completed nemesis fault cycles")
                               (and (pos? staggered-cycles) (zero? full-staggered-cycles))
                               (conj "hyperdisk-staggered-follower never completed a full cycle with both leader and follower paused"))]
            (if (seq final-issues)
              {:valid? false
               :description "Fault injection failed chronological coverage verification"
               :cycles cycles
               :issues (vec final-issues)}
              {:valid? true
               :cycles cycles
               :heals cycles})))))))
