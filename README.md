# Restate Jepsen test suite

This repository contains a set of Jepsen tests for validating [Restate](https://github.com/restatedev/restate) distributed operation.

The complete system-under-test includes both the Restate Server and the SDK services. Some of the workloads included in this test suite only target the Restate embedded Metadata Store, while others also involve specially crafted SDK services. Deploying the Restate cluster and the required services is handled by the test setup phase automatically.

## Building

Running Jepsen requires a recent JVM and Leiningen installed. On Mac, you can:

```shell
brew install leiningen
```

To build Restate services or to create an AWS cluster, you will also need npm:

```shell
just make-services
```

### GitHub broker smoke run

Run the manual workflow from `main`:

```shell
gh workflow run jepsen.yml -R restatedev/jepsen --ref main
```

It provisions three workers through the bounded Service Catalog broker, runs short
`set-vo`, `set-mds-s3`, and `set-mds-ddb` workloads, then waits for cluster deletion.
Only one cluster can be active. The broker expires leases after two hours if the
runner disappears. Scheduled runs remain disabled. This workflow does not use the
legacy CDK provisioning commands below or the GCP service-account key.

### Test infrastructure

Jepsen assumes that you have a set of nodes accessible over SSH. These nodes are expected to run Debian Linux. If you already have root-level access to suitable nodes, you can specify them directly via the `--node` parameter below.

The repository includes an AWS CDK stack which you can use to provision a cluster of worker nodes. There is currently no provision to create a control node. The host on which you start the Jepsen tests drives requests to Restate cluster, and ultimately performs the execution history analysis. By default the cluster is open to the world - you can configure basic settings such as the control node address, instance type, and cluster size in [cluster.ts](aws/cluster.ts). You can spin up a cluster as follows:

```shell
just create-aws-cluster
```

This stack only creates a cluster of worker nodes. When running the tests, consider where the control node - a development machine, a CI worker, another EC2 instance in the same region - is located relative to the worker nodes as this will influence client latency.

You can SSH to specific nodes using:

```shell
ssh -l admin -i aws/private-key.pem ${node}
```

To tear down the cluster after you're done, use:

```shell
just destroy-aws-cluster
```

#### GCS bucket for the object-store metadata workload

The `set-mds-gcs` workload needs a GCS bucket and a service account key. They live in the `restate-runtime-ci` GCP project and are managed by the Terraform module in [gcp](gcp), whose README covers setup and key rotation. To run the workload locally, mint a key into `gcp-credentials.json` and pass the bucket name:

```shell
just gcp-key-file
just run-test set-mds-gcs partition-random-node ghcr.io/restatedev/restate:main restate-jepsen-tests-us-east4
```

### Running tests

To run a specific test against the AWS cluster:

```shell
lein run test --nodes-file aws/nodes.txt --username admin --ssh-private-key aws/private-key.pem \
  --image ghcr.io/restatedev/restate:main \
  --workload set-vo --nemesis partition-random-node \
  --time-limit 60 --rate 10 --concurrency 5n --leave-db-running true
```

Results will be available in `store/latest`, including collected logs from the worker nodes.

#### Custom Restate builds

The cluster workers are set up to start Restate from a Docker image. If the image you need to test is not available from a public repository, you can test a custom one. Build and export a suitable `restate` image for the target platform from your [restate](https://github.com/restatedev/restate) workspace using:

```shell
just --set arch x86_64 --set features metadata-api docker
docker save localhost/restatedev/restate:${revision} -o ../restate-${revision}.tar
```

**Note:** debug images will work but are an order of magnitude larger than release images! Consider that the Jepsen test driver will need to upload the exported image to each of the cluster nodes.

Then specify the image to the test runner as follows:

```shell
lein run test ... \
  --image localhost/restatedev/restate:${revision} \
  --image-tarball ../restate-${revision}.tar \
  ...
```

After the initial run, you can omit the `--image-tarball` argument as the image will be cached on the workers.

#### Workloads and fault injection

You can select the mode of operation via the `--workload` and `--nemesis` command line arguments.

Two principal workloads are currently available, each with variants that exercise a different metadata store backend:

- `set-mds` (requires `restate-server` compiled with `metadata-api` feature) against the embedded replicated metadata store; `set-mds-s3`, `set-mds-gcs` and `set-mds-minio` use the object-store backend with the respective store, and `set-mds-ddb` uses DynamoDB
- `set-vo` (requires the `Set` virtual object provided in this repository); `set-vo-s3` additionally enables partition snapshots to S3

These all validate linearizability based on the included Jepsen set-append checker. Fault injection strategies currently supported include:

- `none` (default)
- `kill-random-node` (self-explanatory)
- `pause-random-node` (suspends a single node at a time using SIGSTOP)
- `partition-random-node` (isolates a single node at a time)

To see the full list of supported workloads and nemesis options, refer to [restate.jepsen](src/restate/jepsen.clj).

**Note:** Jepsen's checks are focused on correctness and finding consistency violations; it's possible that a test run trivially passes because all nodes returned a service error because of a misconfiguration.

### Local testing

#### Multi-AZ local Docker mode (recommended)

You can run the full 3-node multi-AZ test suite locally on a single Mac or Linux machine without AWS/GCP/Azure credentials, SSH, or EC2 provisioning. The local stack ([local/docker-compose.yml](local/docker-compose.yml) and [scripts/local-cluster.mts](scripts/local-cluster.mts)) runs VersityGW (S3-compatible with conditional PUT locking), DynamoDB Local, a local GCS XML+JSON emulator (`x-goog-if-generation-match` CAS), Azurite (Azure Blob), an external Witness service, an L7 `storage-proxy`, and the bundled Restate SDK services on a dual-network (`mesh` + `mgmt`) topology and emits a `TopologyManifest` at `local/cluster.json`.

Start the warm backing stack:

```shell
just local-up
```

Run any workload and nemesis against the local 3-node cluster (~45-50s per run):

```shell
just local-test set-vo partition-random-node 15
just local-test set-mds-s3 s3-commit-drop 15
just local-test set-mds-gcs gcs-commit-drop 15
just local-test set-mds-ddb ddb-brownout 15
just local-test set-vo-s3 snapshot-restore-after-trim 15
just local-test set-vo-gcs gcs-brownout 15
just local-test set-vo-az azure-commit-drop 15
just local-test vo-exclusive clock-skew-forward 15
just local-test idem-ingress kill-services 15
```

Or run the local smoke matrix, FIS-grade fault matrix, or GCP Hyperdisk outage repros (`internal#206` / `restate#5843`):

```shell
just local-smoke
just local-fis-smoke
just local-hyperdisk-repro
```

Available local FIS-grade fault nemeses (backed by [local/fault-plane](local/fault-plane)):

- **Network (`net-agent` sidecar on mesh interface)**: `zonal-partition`, `asymmetric-partition`, `tcp-reset-partition`, `network-grey-failure` (`tc netem` delay/jitter/loss), plus `partition-random-node`
- **Storage / S3 / DynamoDB / GCS / Azure Blob (L7 `storage-proxy`)**: `s3-brownout`, `s3-commit-drop`, `ddb-brownout`, `gcs-brownout`, `gcs-commit-drop`, `azure-brownout`, `azure-commit-drop`, `snapshot-latest-commit-drop`, `snapshot-restore-after-trim`, `storage-blackhole`
- **EBS / Hyperdisk / Disk / LazyFS (FUSE3 `disk-fault-fs` on `/restate-data`)**: `ebs-pause`, `ebs-slow`, `ebs-io-error`, `ebs-enospc`, `ebs-readonly`, `lazyfs-quorum-powerloss`, `wal-bitflip-logstore`, `wal-bitflip-metadata`, `wal-truncate-logstore`, `hyperdisk-leader-stall`, `hyperdisk-grey-db-stall`, `hyperdisk-zonal-outage`, `hyperdisk-staggered-follower`
- **Wall-Clock Skew (`LD_PRELOAD` `libclockskew.so`)**: `clock-skew-forward` (`+5s`), `clock-skew-backward` (`-5s`), `clock-skew-jump-large` (`+65s`)
- **Process & Compound**: `kill-random-node`, `pause-random-node`, `nuke-partition-state`, `kill-services`, `fis-grey-storm`

To test a locally compiled `restate-server` Linux binary without building or uploading a Docker tarball, pass `--restate-bin /path/to/restate-server` alongside `--cluster-manifest local/cluster.json`. When finished, tear down the local backing stack with `just local-down`.

If `lein` is not installed on the host, `just` automatically builds and runs a Linux runner container ([local/runner/Dockerfile](local/runner/Dockerfile)) with your Docker socket and `~/.m2` cache mounted. On macOS, installing `lein` natively (`brew install leiningen`) is fastest; using the containerized fallback on Docker Desktop requires version 4.34+ with host networking enabled.

#### Single-node manual mode (`--no-ssh`)

For targeting an already-running manual `localhost` Restate instance, disabling SSH skips setup, teardown, and nemeses:

```shell
lein run test --node localhost --no-ssh true --time-limit 10 --rate 10 --concurrency 10 --workload set-mds
```
