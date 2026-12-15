# DevOps architecture and Stage 9 validation

```mermaid
flowchart LR
    Dev[Developer] -->|push| GH[GitHub]
    GH -->|webhook| J[Jenkins]
    J --> Tests[Tests and security scans]
    Tests --> Images[Build and scan container images]
    Images --> Hub[Docker Hub]
    Hub -->|pull| Cluster[Minikube]
    J -->|Ansible deploy.yml using restricted kubeconfig| Cluster
    Vault[Vault] -->|credentials with use_vault=true| Setup[Ansible cluster.yml]
    Setup -->|application configuration and Secret| Cluster
    Cluster --> Logs[Filebeat / Logstash / Elasticsearch / Kibana]
    Cluster --> Metrics[metrics-server]
    Metrics --> HPA[CPU-based HPA]
    HPA -->|adjust replicas| Cluster
```

Run `bash scripts/urls.sh` from the repository root for service addresses.
Grafana and Prometheus are optional until Stage 6 is installed; metrics-server
provides the resource metrics used by these HPAs.

## Autoscaling and resource limits

The API scales from 2 to 5 replicas, frontend from 2 to 4, and worker from 2 to 6.
Each HPA targets 70% average utilization of container CPU requests. Frontend
resource requests and limits are supplied by the Ansible Kustomize overlay.

```bash
kubectl -n emergency get hpa
kubectl -n emergency top pods
kubectl -n emergency describe resourcequota emergency-quota
kubectl -n emergency describe limitrange emergency-defaults
```

LimitRange defaults apply when new pods are admitted, not retroactively to
existing pods. ResourceQuota is a namespace admission ceiling; it does not add
CPU or memory capacity to the node. A quota or insufficient node resources can
prevent an HPA-requested pod from starting.

## Jenkins permissions

Jenkins' overlay contains only Deployments and HPAs. Services remain read-only
under the restricted RBAC. Before applying workloads, `deploy.yml` checks that
existing Services match the checked-in selectors, type and port configuration.
A missing or mismatched Service stops deployment before workloads are changed.

Administrators manage Services from the same source manifests using:

```bash
cd ansible
ansible-playbook playbooks/services.yml
```

This playbook changes Services only, not images or Deployments. Run it using
administrator credentials on the target cluster. For an existing environment,
review routing changes first: switching targetPort from 80 to 8080 while the old
frontend still listens on 80 interrupts access. Coordinate the image/workload
and routing migration before replacing Jenkins credentials. Do not run this as
an automatic fix for a preflight failure. The original manifests retain their
Services, so the local setup script can still manage them.

On the laptop running Jenkins, apply the RBAC and generate its kubeconfig for
that laptop's deployment cluster. Keep the existing credential ID; the
Jenkinsfile does not need changing for this separation. Run permission checks
and a Jenkins deployment to verify the integration. Scanner findings from Stage
8 require separate investigation; these changes do not suppress scanners.

Run `ansible-playbook playbooks/hardening.yml` from `ansible/` with administrator
credentials. Run `bash scripts/make-deployer-kubeconfig.sh` from the repository
root and upload the generated file to Jenkins' existing Secret file credential
`kubeconfig-minikube`. Keep the file private and outside version control. Its
token expires; reissue and replace it before expiry.

Check the generated credentials, rather than your administrator context:

```bash
kubectl --kubeconfig=kubeconfig-jenkins-deployer.yaml auth can-i patch deployments -n emergency
kubectl --kubeconfig=kubeconfig-jenkins-deployer.yaml auth can-i get secrets -n emergency
kubectl --kubeconfig=kubeconfig-jenkins-deployer.yaml auth can-i create rolebindings -n emergency
kubectl --kubeconfig=kubeconfig-jenkins-deployer.yaml auth can-i delete namespaces
```

Expect `yes`, `no`, `no`, `no`. Then run Jenkins and verify deployment and smoke
tests succeed. Deployment-edit permission remains powerful: Jenkins can change
pods that consume application Secrets even though direct Secret reads are denied.

## Observe availability during rollout

In terminal 1, start before the deployment:

```bash
bash scripts/zero-downtime-check.sh
```

In terminal 2, trigger a Jenkins build that deploys a changed application image.
Wait for deployment and smoke tests to finish, then stop terminal 1 with Ctrl-C.
Capture the final `OK` and `FAILED` totals. The helper exits nonzero if any sample
failed. For a bounded check, use `SAMPLES=20 bash scripts/zero-downtime-check.sh`.

The deployment overlay sets `maxUnavailable: 0` and `maxSurge: 1`.
`FAILED=0` demonstrates successful health requests during the observed rollout;
it does not prove uninterrupted behavior for every endpoint or workload.

## NetworkPolicy enforcement is pending

The current cluster uses kindnet, which does not enforce these policies. Creating
NetworkPolicy resources is not evidence that traffic is blocked. The frontend
allow rule uses its actual container port 8080, not Service port 80.

Plan and validate a migration to a policy-capable CNI separately, preserving data
and restoring workloads as necessary. Do not delete the existing cluster just to
enable this feature. After migration, demonstrate both permitted application
connections and denied MongoDB connections from an unrelated pod; also verify
the application, monitoring, and Jenkins pipeline still work.

## Evidence checklist

- HPA metrics and observed replica growth under load, followed by scale-down.
- LimitRange and ResourceQuota output.
- Restricted Jenkins permission checks and a successful deployment.
- Health sampling across an actual rollout, with observed success/failure totals.
- Blocked and allowed network traffic only after policy enforcement is enabled.

Attach evidence to the Stage 9 pull request. Do not commit generated kubeconfigs,
Vault tokens, or screenshots containing credentials.
