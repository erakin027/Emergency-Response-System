#!/usr/bin/env bash
set -euo pipefail
CLUSTER_IP="$(minikube ip)"
cat <<TXT
Application      http://${CLUSTER_IP}:30080
Kibana           http://${CLUSTER_IP}:30601
Vault            http://${CLUSTER_IP}:30820
Jenkins          http://localhost:8080
SonarQube        http://localhost:9000

Each URL requires its service to be installed and running.
Optional Stage 6 services, if installed:
Grafana          http://${CLUSTER_IP}:30300
Prometheus       http://${CLUSTER_IP}:30900
TXT
