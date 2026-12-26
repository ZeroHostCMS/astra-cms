# Which k3d cluster a script works on. Sourced by the scripts that change one, so that a second stack and the usual one
# cannot be mistaken for each other. Works with the Bash 3.2 of macOS, like scripts/k3d-up.sh.
#   ASTRA_K3D_CLUSTER   name of the cluster (astra)
#   ASTRA_KUBECONFIG    file for the access to it, from the root folder on (the usual kubeconfig)
export PATH="$HOME/.local/bin:$PATH"   # where k3d is often installed
K3D_CLUSTER="${ASTRA_K3D_CLUSTER:-astra}"
K3D_CONTEXT="k3d-${K3D_CLUSTER}"
# The file holds the admin key of the cluster. Every script works in the folder of the repository, where a relative path would lead.
if [[ -n ${ASTRA_KUBECONFIG:-} && $ASTRA_KUBECONFIG != /* ]]; then
  echo "ASTRA_KUBECONFIG '${ASTRA_KUBECONFIG}' must be a full path, which starts with /" >&2; exit 1
fi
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

# address_port URL: the port in a plain http address; nothing for https, where a tunnel can lead anywhere.
address_port() {
  local rest; [[ $1 == http://* ]] || return 0
  rest="${1#http://}"; rest="${rest%%/*}"
  if [[ $rest =~ :([0-9]+)$ ]]; then echo "${BASH_REMATCH[1]}"; else echo 80; fi
}

# require_address URL PORT: stops when a plain http address leads to another port, and so to another stack.
require_address() {
  local port; port="$(address_port "$1")"
  if [[ -n $port && $port != "$2" ]]; then
    echo "${1} is not the address of the cluster ${K3D_CONTEXT}, which has port ${2:-unknown}. Nothing was changed." >&2; exit 1
  fi
}

# require_stack URL: kubectl talks to the cluster that is meant, and URL leads to the same one.
require_stack() { require_k3d_context; require_address "$1" "$(k3d_port)"; }

# choose_target [k3d|compose]: sets TARGET, by default k3d when its PostgreSQL pod exists and else Docker Compose. A second
# stack is always a cluster, so it never falls back to the Compose database when it does not answer.
choose_target() {
  if second_stack; then
    TARGET="${1:-k3d}"
    if [[ $TARGET != k3d ]]; then echo "ASTRA_K3D_CLUSTER and ASTRA_KUBECONFIG name a cluster, not ${TARGET}" >&2; exit 2; fi
  else
    TARGET="${1:-$(kubectl -n astra get pod postgres-0 >/dev/null 2>&1 && echo k3d || echo compose)}"
  fi
  if [[ $TARGET == k3d ]]; then require_k3d_context; fi
}

# find_keycloak_password URL: sets KC_ADMIN_PASSWORD for the Keycloak at URL when it is not set. It is that of the cluster,
# which must then be the one behind URL. Where no cluster answers it is the password of a local Keycloak.
find_keycloak_password() {
  if second_stack; then require_stack "$1"; fi
  if [[ -n ${KC_ADMIN_PASSWORD:-} ]]; then return; fi
  KC_ADMIN_PASSWORD="$(kubectl -n astra get secret astra-keycloak -o jsonpath='{.data.admin-password}' 2>/dev/null | base64 -d || true)"
  if [[ -n $KC_ADMIN_PASSWORD ]]; then require_stack "$1"; echo "Keycloak of the cluster ${K3D_CONTEXT} at ${1}"
  elif second_stack; then echo "The cluster ${K3D_CONTEXT} does not tell the password of its Keycloak" >&2; exit 1
  else KC_ADMIN_PASSWORD=astra-local-admin; fi
}
