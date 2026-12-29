make-services:
  #!/usr/bin/env bash
  set -e
  cd services
  npm clean-install
  npm run bundle

create-aws-cluster stack-name="" allow-source-cidr="0.0.0.0/0" bucket-name="" table-name="" instance-type="":
  #!/usr/bin/env bash
  set -e
  cd aws
  npm clean-install
  npm run deploy -- \
    --context stack-name={{stack-name}} \
    --context allow-source-cidr={{allow-source-cidr}} \
    --context bucket-name={{bucket-name}} \
    --context table-name={{table-name}} \
    --context instance-type={{instance-type}}
  bash get-node-info.sh

destroy-aws-cluster stack-name="" bucket-name="" table-name="":
  #!/usr/bin/env bash
  set -e
  cd aws
  npm run destroy --\
    --context stack-name={{stack-name}} \
    --context bucket-name={{bucket-name}} \
    --context table-name={{table-name}}

# Must match the defaults in gcp/variables.tf
gcp-project := "restate-runtime-ci"
gcp-service-account := "restate-jepsen-tests@" + gcp-project + ".iam.gserviceaccount.com"

# Creates the GCS bucket, service account and least-privilege role for set-mds-gcs
create-gcs-bucket:
  cd gcp && terraform init -input=false && terraform apply -input=false -auto-approve

destroy-gcs-bucket:
  cd gcp && terraform destroy -input=false -auto-approve

# Mints a service account key directly into restatedev/jepsen's GCP_CREDENTIALS secret, without writing it to disk
gcp-key-to-github:
  #!/usr/bin/env bash
  set -euo pipefail
  key=$(just _mint-gcp-key)
  base64 --decode <<< "${key}" | gh secret set GCP_CREDENTIALS --repo restatedev/jepsen

# Mints a service account key for local test runs into gcp-credentials.json (gitignored)
gcp-key-file:
  #!/usr/bin/env bash
  set -euo pipefail
  key=$(just _mint-gcp-key)
  file=$(mktemp gcp-credentials.XXXXXX)
  trap 'rm -f "${file}"' EXIT
  base64 --decode <<< "${key}" > "${file}"
  mv -f "${file}" gcp-credentials.json

# Lists the service account's keys; delete superseded ones with `gcloud iam service-accounts keys delete`
gcp-keys:
  gcloud iam service-accounts keys list --managed-by=user --iam-account={{gcp-service-account}} --project={{gcp-project}}

_mint-gcp-key:
  #!/usr/bin/env bash
  set -euo pipefail
  token=$(gcloud auth application-default print-access-token)
  curl -sSf -X POST \
    -H @<(printf 'Authorization: Bearer %s' "${token}") \
    -H "x-goog-user-project: {{gcp-project}}" \
    "https://iam.googleapis.com/v1/projects/{{gcp-project}}/serviceAccounts/{{gcp-service-account}}/keys" \
    | jq -er .privateKeyData

run-test workload="set-vo" nemesis="partition-random-node" image="ghcr.io/restatedev/restate:main" gcs-bucket="":
  #!/usr/bin/env bash
  set -e
  GCS_ARGS=()
  if [ -n "{{gcs-bucket}}" ]; then
    GCS_ARGS=(--gcs-bucket "{{gcs-bucket}}" --gcp-credentials-file gcp-credentials.json)
  fi
  # NB: we should use unique prefixes for each test run so that we don't have to wipe the bucket contents
  lein run test --nodes-file aws/nodes.txt --username admin --ssh-private-key aws/private-key.pem \
    --image {{image}} \
    --dynamodb-table "$(jq -r 'keys[0] as $stack_name | .[$stack_name].DynamoDbMetadataTableName' aws/cdk-outputs.json)" \
    --metadata-bucket "$(jq -r 'keys[0] as $stack_name | .[$stack_name].BucketName' aws/cdk-outputs.json)" \
    --snapshot-bucket "$(jq -r 'keys[0] as $stack_name | .[$stack_name].BucketName' aws/cdk-outputs.json)" \
    "${GCS_ARGS[@]}" \
    --leave-db-running true \
    --time-limit 120 --rate 10 --concurrency 5n --test-count 1 \
    --workload {{workload}} --nemesis {{nemesis}}

# Run lein natively if installed, otherwise transparently via a local Linux runner image
# (with Linux docker CLI + gnuplot-nox so it works on both Linux and macOS Docker VMs).
_lein *args:
  #!/usr/bin/env bash
  set -euo pipefail
  if command -v lein >/dev/null 2>&1; then
    exec lein {{args}}
  fi
  RUNNER_IMG="restate-jepsen-runner:local"
  if ! docker image inspect "${RUNNER_IMG}" >/dev/null 2>&1; then
    docker build -q -t "${RUNNER_IMG}" local/runner >/dev/null
  fi
  DOCKER_SOCK="${DOCKER_HOST:-unix:///var/run/docker.sock}"
  DOCKER_SOCK="${DOCKER_SOCK#unix://}"
  mkdir -p "${HOME}/.m2"
  exec docker run --rm \
    --network=host \
    -v "${DOCKER_SOCK}:/var/run/docker.sock" \
    -v "${HOME}/.m2:/root/.m2" \
    -v "${PWD}:${PWD}" \
    -w "${PWD}" \
    "${RUNNER_IMG}" \
    lein {{args}}

# Run Clojure unit tests
unit-test:
  just _lein test

# Start the local multi-AZ backing stack (VersityGW S3, DynamoDB Local, SDK services) and write local/cluster.json
local-up:
  node --experimental-strip-types scripts/local-cluster.mts up

# Reset local Restate node containers while keeping backing stores and SDK services warm
local-reset:
  node --experimental-strip-types scripts/local-cluster.mts reset

# Tear down the local backing stack and any local Restate node containers
local-down:
  node --experimental-strip-types scripts/local-cluster.mts down

# Run a single Jepsen workload locally against the warm multi-AZ Docker stack
local-test workload="set-vo" nemesis="partition-random-node" duration="15" image="ghcr.io/restatedev/restate:main" rate="10":
  #!/usr/bin/env bash
  set -euo pipefail
  CLUSTER_ID="${JEPSEN_LOCAL_CLUSTER_ID:-restate-jepsen-local}"
  DEFAULT_MANIFEST="local/cluster.json"
  if [ "${CLUSTER_ID}" != "restate-jepsen-local" ]; then
    DEFAULT_MANIFEST="local/cluster-${CLUSTER_ID}.json"
  fi
  MANIFEST="${JEPSEN_MANIFEST_PATH:-${DEFAULT_MANIFEST}}"
  if [ ! -f "${MANIFEST}" ]; then
    just local-up
  fi
  NODE_ARGS=()
  while IFS= read -r node_id; do
    NODE_ARGS+=(--node "${node_id}")
  done < <(jq -r '.nodes[].id' "${MANIFEST}")
  just _lein run test \
    --cluster-manifest "${MANIFEST}" \
    "${NODE_ARGS[@]}" \
    --image "{{image}}" \
    --workload "{{workload}}" \
    --nemesis "{{nemesis}}" \
    --time-limit "{{duration}}" \
    --rate "{{rate}}" \
    --concurrency 5n \
    --num-partitions 1 \
    --test-count 1

# Run a fast local smoke matrix covering VO, S3 metadata, DDB metadata, and S3 snapshots
local-smoke duration="15" image="ghcr.io/restatedev/restate:main":
  #!/usr/bin/env bash
  set -euo pipefail
  just local-up
  for workload in set-vo set-mds-s3 set-mds-ddb set-vo-s3; do
    echo "=== Local Jepsen smoke: ${workload} (partition-random-node) ==="
    just local-test "${workload}" partition-random-node "{{duration}}" "{{image}}"
    grep -q 'Everything looks good' store/current/jepsen.log
  done

# Run a local FIS-grade fault matrix covering zonal partitions, grey network, S3/DDB brownouts, and EBS pause
local-fis-smoke duration="15" image="ghcr.io/restatedev/restate:main":
  #!/usr/bin/env bash
  set -euo pipefail
  just local-up
  for pair in \
    "set-vo:zonal-partition" \
    "set-vo:network-grey-failure" \
    "set-vo:ebs-pause" \
    "set-mds-s3:s3-brownout" \
    "set-mds-s3:s3-commit-drop" \
    "set-mds-ddb:ddb-brownout"; do
    workload="${pair%%:*}"
    nemesis="${pair##*:}"
    echo "=== Local FIS fault test: ${workload} (${nemesis}) ==="
    just local-test "${workload}" "${nemesis}" "{{duration}}" "{{image}}"
    grep -q 'Everything looks good' store/current/jepsen.log
  done

# Run the 4 GCP Hyperdisk outage repro scenarios (internal#206 / restate#5843)
# Pass extra args like --restate-bin /path/to/restate-server or --restate-env KEY=VAL
local-hyperdisk-repro image="ghcr.io/restatedev/restate:main" duration="25" interval="8" *extra_args:
  #!/usr/bin/env bash
  set -euo pipefail
  CLUSTER_ID="${JEPSEN_LOCAL_CLUSTER_ID:-restate-jepsen-local}"
  DEFAULT_MANIFEST="local/cluster.json"
  if [ "${CLUSTER_ID}" != "restate-jepsen-local" ]; then
    DEFAULT_MANIFEST="local/cluster-${CLUSTER_ID}.json"
  fi
  MANIFEST="${JEPSEN_MANIFEST_PATH:-${DEFAULT_MANIFEST}}"
  just local-up
  NODE_ARGS=()
  while IFS= read -r node_id; do
    NODE_ARGS+=(--node "${node_id}")
  done < <(jq -r '.nodes[].id' "${MANIFEST}")
  for nemesis in \
    hyperdisk-leader-stall \
    hyperdisk-grey-db-stall \
    hyperdisk-zonal-outage \
    hyperdisk-staggered-follower; do
    echo "=== Hyperdisk repro: set-vo (${nemesis}, interval={{interval}}s) ==="
    just _lein run test \
      --cluster-manifest "${MANIFEST}" \
      "${NODE_ARGS[@]}" \
      --image "{{image}}" \
      --workload set-vo \
      --nemesis "${nemesis}" \
      --nemesis-interval "{{interval}}" \
      --time-limit "{{duration}}" \
      --rate 10 \
      --concurrency 5n \
      --num-partitions 1 \
      --test-count 1 \
      {{extra_args}}
    grep -q 'Everything looks good' store/current/jepsen.log
  done
