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

# Creates the GCS bucket, least-privilege role and workload identity federation for set-mds-gcs
create-gcs-bucket:
  cd gcp && terraform init -input=false && terraform apply -input=false -auto-approve

destroy-gcs-bucket:
  cd gcp && terraform destroy -input=false -auto-approve

# Writes a one-hour access token for your own Google account into gcp-token.env (gitignored), for
# local set-mds-gcs runs. Your account needs object access to the test bucket.
gcp-token-file:
  #!/usr/bin/env bash
  set -euo pipefail
  umask 077
  printf 'GOOGLE_BEARER_TOKEN=%s\n' "$(gcloud auth print-access-token)" > gcp-token.env

run-test workload="set-vo" nemesis="partition-random-node" image="ghcr.io/restatedev/restate:main" gcs-bucket="":
  #!/usr/bin/env bash
  set -e
  GCS_ARGS=()
  if [ -n "{{gcs-bucket}}" ]; then
    GCS_ARGS=(--gcs-bucket "{{gcs-bucket}}" --gcp-token-env-file gcp-token.env)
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
