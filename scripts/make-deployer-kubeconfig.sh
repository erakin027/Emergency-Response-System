#!/usr/bin/env bash
# Run with administrator credentials; upload the result to Jenkins as a Secret file.
# Requested token lifetime can be shortened by the Kubernetes API server.
set -euo pipefail
umask 077

DEPLOY_NAMESPACE="${NAMESPACE:-emergency}"
DEPLOY_ACCOUNT="jenkins-deployer"
TOKEN_DURATION="${DURATION:-720h}"
OUTPUT_PATH="${1:-kubeconfig-jenkins-deployer.yaml}"

API_SERVER="$(kubectl config view --raw --minify --flatten -o jsonpath='{.clusters[0].cluster.server}')"
CA_DATA="$(kubectl config view --raw --minify --flatten -o jsonpath='{.clusters[0].cluster.certificate-authority-data}')"
if [[ -z "$API_SERVER" || -z "$CA_DATA" ]]; then
  echo 'The selected context must provide an API server and embedded CA data.' >&2
  exit 1
fi
DEPLOY_TOKEN="$(kubectl -n "$DEPLOY_NAMESPACE" create token "$DEPLOY_ACCOUNT" --duration="$TOKEN_DURATION")"

# Write privately and atomically, so the token is never in a world-readable file.
TEMP_CONFIG="$(mktemp "${OUTPUT_PATH}.tmp.XXXXXX")"
trap 'rm -f -- "$TEMP_CONFIG"' EXIT
cat > "$TEMP_CONFIG" <<YAML
apiVersion: v1
kind: Config
clusters:
  - name: deployment-cluster
    cluster:
      server: ${API_SERVER}
      certificate-authority-data: ${CA_DATA}
users:
  - name: ${DEPLOY_ACCOUNT}
    user:
      token: ${DEPLOY_TOKEN}
contexts:
  - name: jenkins-deployment
    context:
      cluster: deployment-cluster
      user: ${DEPLOY_ACCOUNT}
      namespace: ${DEPLOY_NAMESPACE}
current-context: jenkins-deployment
YAML
mv -- "$TEMP_CONFIG" "$OUTPUT_PATH"
echo "Written $OUTPUT_PATH with private permissions."
echo "Upload it as Jenkins Secret file credential 'kubeconfig-minikube'."
echo "Requested token lifetime: $TOKEN_DURATION; the API server may shorten it. Reissue before expiry."
