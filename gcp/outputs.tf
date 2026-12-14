output "bucket_name" {
  description = "Pass to the Jepsen runner as --gcs-bucket"
  value       = google_storage_bucket.metadata.name
}

output "service_account_email" {
  value = google_service_account.jepsen.email
}

output "workload_identity_provider" {
  description = "Set as the GCP_WORKLOAD_IDENTITY_PROVIDER repository variable of restatedev/jepsen"
  value       = google_iam_workload_identity_pool_provider.github.name
}
