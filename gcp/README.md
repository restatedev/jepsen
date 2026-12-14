# GCP resources for the Jepsen suite

This module manages the GCP side of the `set-mds-gcs` workload, which runs Restate's object-store metadata backend against a GCS bucket using a `gs://` path. The worker nodes themselves are EC2 instances created by the CDK stack in [aws](../aws).

Everything lives in the `restate-runtime-ci` project, which is reserved for generic runtime validation and kept apart from the cloud dev and prod projects.

| Resource | Managed by | Purpose |
| --- | --- | --- |
| `restate-jepsen-tests-us-east4` bucket | this module | Metadata written by test runs, under a unique prefix per run, expired after 7 days |
| `jepsen-github` workload identity pool and `github` provider | this module | Lets the Jepsen `main` workflow exchange its GitHub OIDC token for a one-hour Google access token |
| `jepsenMetadataObjectStore` custom role | this module | Object get, create and delete, bound on the test bucket only, for the pool's principal |
| `restate-jepsen-tests` service account | this module | Used by the old key-based runs. To be removed, with its key and the `GCP_CREDENTIALS` secret, once a federated run passes |
| `restate-runtime-ci-tfstate` bucket | by hand | Terraform state, under one prefix per stack (`jepsen` here) |

The bucket is in `us-east4` because it is in the same metro as the `us-east-1` cluster.

## Applying changes

The recipes and the Terraform Google provider authenticate with your Application Default Credentials:

```shell
gcloud auth application-default login
just create-gcs-bucket
```

`create-gcs-bucket` runs `terraform init` and `apply`, and the state is shared through the state bucket, so anyone with access to the project can pick up where the last person left off.

## Access without keys

There is no key. The workflow proves its identity to Google with the OIDC token GitHub issues
to every run, and gets a one-hour access token in return:

1. [gcs-token.mts](../scripts/gcs-token.mts) requests a GitHub OIDC token for the pool's
   provider and exchanges it at Google STS (the token exchange service). The provider's
   attribute condition accepts only `restatedev/jepsen` (by immutable ID), branch `main`, the
   `jepsen.yml` workflow and the `push`, `schedule` and `workflow_dispatch` events.
2. The script writes the token to a Docker env file (`GOOGLE_BEARER_TOKEN=...`) that only the
   runner user can read, outside the uploaded `store` directory.
3. The runner passes the file with `--gcp-token-env-file`. Setup uploads it to each node as a
   root-only file and gives it to the Restate container with `--env-file`; see
   `upload-env-files` in [jepsen.clj](../src/restate/jepsen.clj). Restate's GCS client (the
   `object_store` crate) reads `GOOGLE_BEARER_TOKEN` as a static token.

Only the file's path ends up in the Jepsen test map, which Jepsen logs and stores with the
results. The token cannot be refreshed, so the workflow mints a new one before every
`set-mds-gcs` test, and a single test must finish within the hour.

After `terraform apply`, set the provider name as a repository variable (not a secret):

```shell
gh variable set GCP_WORKLOAD_IDENTITY_PROVIDER --repo restatedev/jepsen \
  --body "$(cd gcp && terraform output -raw workload_identity_provider)"
```

For a run from your machine, `just gcp-token-file` writes a token for your own Google account
into `gcp-token.env` (gitignored); your account needs object access to the bucket.

## State bucket

The state bucket cannot hold its own state, so it was created once by hand. It is versioned and keeps the ten most recent old versions of each object:

```shell
gcloud storage buckets create gs://restate-runtime-ci-tfstate --project restate-runtime-ci \
  --location us-east4 --uniform-bucket-level-access --public-access-prevention
gcloud storage buckets update gs://restate-runtime-ci-tfstate --versioning
```

New stacks in the project should use the same bucket with their own `prefix` in the `gcs` backend block.
