# Which k3d cluster a script works on. Sourced by the scripts that change one, so that a second stack and the usual one
# cannot be mistaken for each other. Works with the Bash 3.2 of macOS, like scripts/k3d-up.sh.
#   ASTRA_K3D_CLUSTER   name of the cluster (astra)
#   ASTRA_KUBECONFIG    file for the access to it (the usual kubeconfig)
K3D_CLUSTER="${ASTRA_K3D_CLUSTER:-astra}"
K3D_CONTEXT="k3d-${K3D_CLUSTER}"
if [[ -n ${ASTRA_KUBECONFIG:-} ]]; then export KUBECONFIG="$ASTRA_KUBECONFIG"; fi

# Whether somebody asked for a stack other than the usual one.
second_stack() { [[ $K3D_CLUSTER != astra || -n ${ASTRA_KUBECONFIG:-} ]]; }

# Stops unless kubectl talks to the cluster that is meant.
require_k3d_context() {
  local context; context="$(kubectl config current-context 2>/dev/null || true)"
  if [[ $context != "$K3D_CONTEXT" ]]; then
    echo "kubectl talks to '${context:-nothing}', but '${K3D_CONTEXT}' is meant. Nothing was changed." >&2
    echo "For a second stack set ASTRA_K3D_CLUSTER and ASTRA_KUBECONFIG as for scripts/k3d-up.sh; for the usual one: kubectl config use-context k3d-astra" >&2
    exit 1
  fi
}

# kubectl on that cluster and no other, whatever the current context becomes meanwhile.
kube() { kubectl --context "$K3D_CONTEXT" "$@"; }

# The port of this machine that leads to the cluster; empty when it cannot be told.
k3d_port() {
  k3d cluster list "$K3D_CLUSTER" -o json 2>/dev/null \
    | jq -r '[.[0].nodes[]? | select(.role == "loadbalancer") | .portMappings["80/tcp"][]?.HostPort][0] // empty' 2>/dev/null || true
}
