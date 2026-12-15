# Stage 9: What we changed and why

Stage 9 adds CPU autoscaling, resource defaults and quotas, network policy
definitions, restricted Jenkins deployment credentials, and rollout observation
tools. We developed these changes on `feature/hpa`.

This stage changes Kubernetes and deployment automation. It does not split the
application into microservices or implement login. Stage 8's scanners still run
in Jenkins; Stage 9 controls how workloads run and what Jenkins can do in the
cluster.

## 1. CPU autoscaling: HPA

An HPA (HorizontalPodAutoscaler) adjusts the number of replicas in a Deployment
based on measured load. Scaling horizontally means adding pods rather than
giving one pod more CPU or memory.

| Deployment | Minimum replicas | Maximum replicas | Target average CPU utilization |
|---|---:|---:|---:|
| API | 2 | 5 | 70% of CPU requests |
| Frontend | 2 | 4 | 70% of CPU requests |
| Matching worker, already configured before Stage 9 | 2 | 6 | 70% of CPU requests |

We added `kubernetes/07-hpa-stateless.yaml` for the API and frontend. The worker
HPA remains in `kubernetes/06-autoscaling.yaml`.

We also added the new manifest to
`ansible/roles/app_deploy/defaults/main.yml`, so future Ansible/Jenkins
deployments include it.

### Where the measurements come from

```text
Container CPU usage → metrics-server → HPA → Deployment replica count
```

Enable the metrics provider with:

```bash
minikube addons enable metrics-server
```

These HPAs do not require Prometheus or Grafana. They scale on CPU, not directly
on HTTP request count or RabbitMQ queue length. An idle worker with a growing
queue will not necessarily scale unless its measured CPU rises.

### Why the frontend needed resource settings

CPU utilization is calculated relative to the CPU request. The frontend did not
have a CPU request, so we added resources through the frontend patch in
`ansible/roles/app_deploy/templates/kustomization.yaml.j2`:

```yaml
requests:
  cpu: 50m
  memory: 32Mi
limits:
  cpu: 200m
  memory: 128Mi
```

| Setting | Meaning for each frontend container |
|---|---|
| CPU request `50m` | Scheduler accounts for 0.05 CPU; HPA uses this as its utilization baseline |
| CPU limit `200m` | CPU consumption is capped through throttling at 0.2 CPU |
| Memory request `32Mi` | Scheduler accounts for 32 MiB |
| Memory limit `128Mi` | Exceeding 128 MiB can cause an out-of-memory termination |

For the frontend, 70% of `50m` is `35m` average CPU per pod. It does not mean 70%
of the laptop's CPU or 70% of the `200m` limit.

HPA decisions are periodic and use tolerances and stabilization. A brief spike
does not guarantee a new replica. Scale-down typically takes several minutes.
New replicas still need spare node capacity and quota headroom.

The live frontend was initially updated using `kubectl set resources`. The
Ansible patch makes those resource settings reproducible on future deployments.
Applying only the HPA YAML does not apply the frontend resource patch.

Stage 8's frontend port `8080`, read-only root filesystem, and writable `/tmp`
mount were preserved.

### Inspect and demonstrate HPA

```bash
kubectl -n emergency get hpa
kubectl -n emergency top pods
kubectl -n emergency describe hpa api
kubectl -n emergency describe hpa frontend
```

During a bounded load test, watch in separate terminals:

```bash
kubectl -n emergency get hpa -w
```

```bash
kubectl -n emergency get pods -w
```

Evidence should show CPU utilization rising and replica growth, followed by
scale-down after load stops. A configured HPA at two idle replicas proves
configuration and metrics availability, not scaling under load. An inexpensive
health endpoint may not generate enough CPU to trigger scaling.

## 2. Default resources and namespace quotas

We added `kubernetes/security/00-limits-and-quota.yaml`, containing two resources.

### LimitRange: defaults for new containers

The `emergency-defaults` LimitRange supplies missing values:

| Resource | Default request | Default limit |
|---|---:|---:|
| CPU | `50m` | `1` CPU |
| Memory | `128Mi` | `1Gi` |

Explicit values, such as the frontend's resources, take precedence. These are
defaults, not a configured per-container maximum enforced by a LimitRange
`max` rule. Admission still checks that requests and limits are consistent.

Existing pods are not retroactively updated. The defaults are applied when new
pods are created. CPU and memory limits are enforced by the container runtime
using Linux resource controls.

### ResourceQuota: totals for the emergency namespace

The `emergency-quota` resource caps admission accounting across the namespace:

| Quota | Ceiling |
|---|---:|
| CPU requests | 8 CPUs |
| Memory requests | 10 GiB |
| CPU limits | 20 CPUs |
| Memory limits | 24 GiB |
| Pods | 60 |
| PersistentVolumeClaims | 15 |

These ceilings do not reserve or create that much capacity on the laptop.
ResourceQuota can reject new pods if adding them would exceed a ceiling.
It does not evict existing pods just because the quota is introduced. Include
temporary rollout pods and init-container requirements when planning capacity.

Inspect both resources:

```bash
kubectl -n emergency describe limitrange emergency-defaults
kubectl -n emergency describe resourcequota emergency-quota
```

The quota output shows usage and configured ceilings. If scaling or rollout is
blocked, inspect Deployment/ReplicaSet events for quota errors and pod events
for scheduling failures.

## 3. Network policy definitions

We added `kubernetes/security/10-network-policies.yaml`. The policies specify
which incoming connections are permitted in the `emergency` namespace.

| Policy | Intended behavior when enforcement is enabled |
|---|---|
| `default-deny-ingress` | Deny incoming connections to namespace pods unless another policy permits them |
| `allow-frontend` | Allow incoming traffic to frontend container port `8080` |
| `allow-api-from-frontend` | Allow API port `8000` from frontend pods and the monitoring namespace |
| `allow-worker-from-monitoring` | Allow worker port `8000` from the monitoring namespace |
| `allow-mongo-from-apps` | Allow MongoDB port `27017` from API, worker, and MongoDB pods in the namespace |
| `allow-rabbitmq-from-apps` | Allow AMQP port `5672` from API/worker and metrics port `15692` from monitoring |

The RabbitMQ management port `15672` is not opened by these rules. Allowing
metrics traffic does not itself install or enable a metrics exporter.

NetworkPolicy rules are additive: default-deny selects pods, and matching allow
policies permit specific traffic. These policies restrict ingress only. Outgoing
traffic, including DNS and connections to Vault, remains unrestricted by this
set. Pod selectors without a namespace selector select pods in the policy's own
namespace; the monitoring namespace is explicitly selected separately.

We corrected the supplied frontend rule from port `80` to `8080`. Network policy
must allow the destination pod's port; the frontend Service maps port `80` to
container port `8080`.

### Important: enforcement remains incomplete

We inspected the cluster and found **kindnet**. It does not enforce these
NetworkPolicies. Kubernetes accepting and listing policy objects does not prove
that unauthorized traffic is blocked.

```bash
kubectl -n emergency get networkpolicy
kubectl -n kube-system get daemonsets
```

Actual isolation requires a planned migration to policy-capable networking such
as Calico or Cilium, then both allowed and blocked connection tests. Merely
detecting one of those plugins is not a substitute for testing enforcement.
Do not delete the existing data-bearing cluster as a quick fix.

## 4. Restricted Jenkins deployment credentials

Previously Jenkins could use an administrator kubeconfig. We added
`kubernetes/security/20-jenkins-deployer-rbac.yaml` to define a narrower identity:

| Kubernetes resource | Purpose |
|---|---|
| ServiceAccount `jenkins-deployer` | Identity Jenkins authenticates as |
| Role `jenkins-deployer` | Deployment-related permissions inside `emergency` |
| RoleBinding `jenkins-deployer` | Grants the namespace Role to the ServiceAccount |
| ClusterRole `jenkins-node-reader` | Allows reading/listing nodes to obtain the application address |
| ClusterRoleBinding `jenkins-node-reader` | Grants that node-reading permission to the ServiceAccount |

The Role permits getting, listing, watching, creating, updating and patching
Deployments, ReplicaSets, Services and HPAs. It permits reading pods and events.
It does not grant deleting those resources, direct Secret reads, RBAC changes,
or namespace deletion.

This is a restricted deployment identity, not a complete barrier against all
credential exposure: someone who can modify Deployments can change pods that
consume application Secrets. Namespace deployment access remains powerful.

### Kubeconfig helper

We added `scripts/make-deployer-kubeconfig.sh`. Run it with administrator access:

```bash
bash scripts/make-deployer-kubeconfig.sh
```

It reads the selected cluster's API address and CA, requests a ServiceAccount
token, and writes `kubeconfig-jenkins-deployer.yaml`. It creates the temporary
file privately and replaces the output atomically; file permissions are `0600`.
It does not print the token.

The default requested token lifetime is `720h` (30 days), but the API server may
shorten it. Reissue and replace credentials before they expire. Do not commit
the generated kubeconfig; it is covered by the repository's ignore rules for
the default filename.

Upload it in Jenkins as the existing **Secret file** credential
`kubeconfig-minikube`. That preserves the credential ID used by the Jenkinsfile.
Do not replace your personal administrator kubeconfig with it.

### Permission tests

```bash
# Expected: yes
kubectl --kubeconfig=kubeconfig-jenkins-deployer.yaml auth can-i patch deployments -n emergency

# Expected: yes
kubectl --kubeconfig=kubeconfig-jenkins-deployer.yaml auth can-i list nodes

# Expected: no
kubectl --kubeconfig=kubeconfig-jenkins-deployer.yaml auth can-i get secrets -n emergency

# Expected: no
kubectl --kubeconfig=kubeconfig-jenkins-deployer.yaml auth can-i create rolebindings -n emergency

# Expected: no
kubectl --kubeconfig=kubeconfig-jenkins-deployer.yaml auth can-i patch deployments -n kube-system

# Expected: no
kubectl --kubeconfig=kubeconfig-jenkins-deployer.yaml auth can-i delete namespaces
```

Then run the real Jenkins pipeline and confirm deployment and smoke tests pass.
Always test using the generated kubeconfig; tests with an administrator context
do not demonstrate the Jenkins restrictions.

## 5. Repeatable hardening through Ansible

We added:

- `ansible/playbooks/hardening.yml`
- `ansible/roles/k8s_hardening/tasks/main.yml`

Run from `ansible/` using administrator credentials, without sudo:

```bash
ansible-playbook playbooks/hardening.yml
```

The role applies resource defaults/quotas, network policies and Jenkins RBAC.
It inspects networking DaemonSets and reports whether Calico/Cilium was detected,
warning about unverified enforcement otherwise.

Jenkins' restricted identity is intentionally unable to administer these RBAC
resources. Humans perform platform hardening; Jenkins deploys the application.

## 6. Rollout availability and URL helpers

### URL helper

`scripts/urls.sh` prints application, Kibana, Vault, Jenkins and SonarQube URLs.
It also lists Grafana/Prometheus as optional Stage 6 services. Printing a URL
does not install a service or prove it is healthy.

```bash
bash scripts/urls.sh
```

### Availability observation

`scripts/zero-downtime-check.sh` samples `/api/health`, waits 0.5 seconds between
requests, and counts HTTP `200` responses as successful. Other responses and
connection failures count as failures. Each request has a two-second timeout.

Start it before triggering a deployment:

```bash
bash scripts/zero-downtime-check.sh
```

Trigger a Jenkins build that deploys a changed image. After rollout and smoke
tests finish, press Ctrl-C in the monitoring terminal. It prints totals:

```text
Result: OK=... FAILED=...
```

The script exits with status 1 if it observed failures, otherwise 0. For a short,
bounded check instead:

```bash
SAMPLES=20 bash scripts/zero-downtime-check.sh
```

The existing Ansible rollout strategy was preserved:

```yaml
type: RollingUpdate
rollingUpdate:
  maxUnavailable: 0
  maxSurge: 1
```

This allows one extra pod while keeping the desired number available during a
rollout, provided readiness checks and capacity allow it. It does not guarantee
availability against every kind of failure. `FAILED=0` proves only that sampled
health requests succeeded during the observation period, not that every
endpoint or business operation experienced no interruption.

We also added `docs/devops-architecture.md` with the deployment flow and a shorter
validation runbook.

## 7. What has been checked, and what still needs evidence

During implementation we checked YAML parsing, Kustomize rendering, frontend
port/security settings, Kubernetes server dry-run acceptance, Ansible syntax,
shell syntax, private kubeconfig generation with fake credentials, and the
availability helper's success/failure handling with fake HTTP responses.

We also observed three working HPAs with CPU metrics and two ready replicas per
application Deployment at the time of inspection. The live frontend resource
settings matched the new overlay.

Those checks do not establish all runtime demonstrations. Capture these results
from your own runs before claiming them in the report:

| Demonstration | Evidence |
|---|---|
| Scaling under load | HPA target/replica changes and additional pods becoming ready |
| Scale-down | Replicas returning toward the minimum after load ends |
| Resource configuration | LimitRange and ResourceQuota descriptions |
| Restricted Jenkins permissions | Expected yes/no permission checks using its kubeconfig |
| Deployment using the new identity | Successful Jenkins deployment and smoke stages |
| Availability during rollout | Health sampling totals spanning a real deployment |
| Network isolation | Still pending: policy-capable networking and permitted/denied traffic tests |

Do not put `.env`, generated kubeconfigs, tokens, or visible passwords in evidence.

## 8. Commit structure

The four Stage 9 implementation groups are:

1. `feat(k8s): HPAs for api and frontend, resource patch for frontend`
2. `feat(security): LimitRange, ResourceQuota and NetworkPolicies`
3. `feat(security): least-privilege jenkins-deployer RBAC, hardening role`
4. `docs: URL helper, zero-downtime check and architecture notes`

Include this explanation in the documentation commit if it is not committed yet.
Open the Stage 9 PR from `feature/hpa` into `main`, describing network enforcement
as pending rather than claiming isolation is complete.
