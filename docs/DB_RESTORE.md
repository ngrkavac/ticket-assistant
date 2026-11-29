# Database backups and restore drill

Two databases hold state: `tickets` (Java ticket server) and `requestlog` (request-log server).
The assistant, Ollama and the UI hold nothing that cannot be rebuilt (the KB is in the chart, the
model is pulled again).

## Two ways to run Postgres

| `postgres.mode` | Who backs up | Use |
|---|---|---|
| `external` (default, preferred for production) | The managed service: automated backups, point-in-time recovery (PITR), failover, patching. | `values-prod.yaml` |
| `cloudnativepg` | The release: one CloudNativePG `Cluster` per database, daily base backup (`ScheduledBackup`) and continuous WAL archiving to S3-compatible storage (barman). | `values-staging.yaml` |

For `external`, enable PITR at the provider (retention at least 14 days), keep the restore drill
below as a yearly exercise in the provider's own console, and update this page with its steps.

## What `cloudnativepg` gives you

- Prerequisites: the CloudNativePG operator (namespace `cnpg-system`), a bucket, and the secret
  store entry `<remotePrefix>/postgres-backup` with `ACCESS_KEY_ID` and `ACCESS_SECRET_KEY`.
  Entries `tickets-db` and `request-log-db` hold `username` and `password` (the application's
  login role, `postgres.cloudnativepg.appUsers`) and `migration-username` and `migration-password`
  (the database owner, `postgres.cloudnativepg.owners`, which Flyway runs as).
- RPO: the WAL is archived continuously, so a restore can reach any moment inside the retention
  window (`postgres.cloudnativepg.backup.retentionPolicy`, default 30d), usually losing under a
  minute of writes.
- RTO: the time to download the base backup and replay the WAL (minutes for these small databases).
- Check backups: `kubectl get backup,scheduledbackup -n <ns>` (phase `completed`) and
  `kubectl get cluster -n <ns>` (condition `ContinuousArchiving` true). Alert on a failed or
  missing backup (A19/C14).
- The pods are covered by NetworkPolicies: they may reach each other, the Kubernetes API server
  (`networkPolicy.kubeApi.to`, set per cluster) and the object store (`networkPolicy.postgres.backup.to`).

## Restore drill (do it in staging at least once per quarter)

Goal: prove that a lost database comes back from the object store, to a chosen moment.

1. Note the time just before the "disaster" and a row you can look for, for example create a ticket
   through the UI and write down its id.
2. Simulate the loss: `kubectl delete cluster helpdesk-tickets-db -n <ns>` (for release `helpdesk`) (this deletes the
   volumes; the backups in the bucket stay).
3. Redeploy the chart with the restore settings (new archive name, so the new cluster does not
   write into the archive it is read from):

   ```sh
   helm upgrade helpdesk deploy/helm/helpdesk -n <ns> -f deploy/helm/helpdesk/values-staging.yaml \
     --set postgres.cloudnativepg.recovery.enabled=true \
     --set postgres.cloudnativepg.backup.serverNameSuffix=-r1 \
     --set postgres.cloudnativepg.recovery.targetTime="2026-12-01 08:15:00+00"   # optional PITR
   ```

   Without `targetTime` the cluster recovers to the end of the archived WAL. If the lost cluster
   already used a suffix, also set `recovery.sourceServerNameSuffix` to it.
4. Wait for the cluster (`kubectl get cluster -w`): it reads the base backup, replays the WAL and
   starts. The ticket server reconnects by itself.
5. Verify: the ticket from step 1 exists (if before `targetTime`), `/actuator/health` is UP, and a
   new backup completes (`kubectl get backup`).
6. Keep the new settings. The next upgrades must keep `serverNameSuffix=-r1`; set
   `recovery.enabled=false` again once the cluster is up (the recovery source is only used when a
   cluster is created, so this does not touch the running one). Record the date and the measured
   restore time in the runbook (C14).

The same steps restore `request-log-db`; nothing depends on the other database.
