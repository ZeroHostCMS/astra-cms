#!/usr/bin/env bash
# Create (or reuse) the local k3d cluster, build the server and Keycloak images, import, deploy, wait.
#
# ASTRA_PUBLIC_URL is the origin clients use for both the API and the login page (default
# http://localhost:8080). It becomes the token issuer, so set it to your LAN address when a physical
# phone on Wi-Fi must sign in, for example: ASTRA_PUBLIC_URL=http://192.168.1.20:8080 make k3d-up
#
# A second stack next to the usual one needs names of its own; without these variables nothing differs from before:
#   ASTRA_K3D_CLUSTER   name of the cluster (astra)
#   ASTRA_K3D_PORT      port on this machine (8080)
#   ASTRA_IMAGE_TAG     tag of the three images (dev); another cluster needs another tag
#   ASTRA_KUBECONFIG    full path of a new file for the access to the cluster, instead of adding it to your kubeconfig and switching to it.
#                       Another cluster needs it.
# Set the same variables for scripts/demo-reset.sh, scripts/keycloak-sync-realm.sh and `make k3d-down`, and KUBECONFIG to the
# same file for the other scripts, or they work on the usual cluster.
set -euo pipefail
cd "$(dirname "$0")/.."

export PATH="$HOME/.local/bin:$PATH"
# The build targets Java 25; on macOS prefer an installed JDK 25 over an older JAVA_HOME.
if JDK25=$(/usr/libexec/java_home -v 25 2>/dev/null); then export JAVA_HOME="$JDK25"; fi
source scripts/lib/k3d-context.sh
CLUSTER="$K3D_CLUSTER"
PORT="${ASTRA_K3D_PORT:-8080}"
TAG="${ASTRA_IMAGE_TAG:-dev}"
IMAGE="astra/server:${TAG}"
KC_IMAGE="astra/keycloak:${TAG}"
CDC_IMAGE="astra/cdc:${TAG}"
PUBLIC_URL="${ASTRA_PUBLIC_URL:-http://localhost:${PORT}}"
PUBLIC_URL="${PUBLIC_URL%/}"

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
refuse() { echo "$*" >&2; exit 1; }

# Everything that can be refused is refused here, before anything is created or changed.
[[ $CLUSTER =~ ^[a-z][a-z0-9-]*$ ]] || refuse "ASTRA_K3D_CLUSTER '${CLUSTER}' is no name for a cluster: small letters, digits and -"
[[ $PORT =~ ^[0-9]{1,5}$ ]] || refuse "ASTRA_K3D_PORT '${PORT}' is no port"
[[ $TAG =~ ^[A-Za-z0-9_][A-Za-z0-9_.-]*$ ]] || refuse "ASTRA_IMAGE_TAG '${TAG}' is no tag"
if [[ $CLUSTER != astra ]]; then
  [[ -n ${ASTRA_KUBECONFIG:-} ]] || refuse "The cluster '${CLUSTER}' needs ASTRA_KUBECONFIG, a new file for the access to it; your kubeconfig stays with the usual cluster"
  [[ $TAG != dev ]] || refuse "The cluster '${CLUSTER}' needs an ASTRA_IMAGE_TAG other than dev, which are the images of the usual cluster"
fi
require_address "$PUBLIC_URL" "$PORT"   # an address left over from the other stack would lead there
OWN_KUBECONFIG=()
MARK="# Written by scripts/k3d-up.sh for the cluster ${CLUSTER}; it is replaced on every run."
if [[ -n ${ASTRA_KUBECONFIG:-} ]]; then
  [[ -d $(dirname "$KUBECONFIG") ]] || refuse "ASTRA_KUBECONFIG: there is no folder $(dirname "$KUBECONFIG")"
  [[ "$(cd "$(dirname "$KUBECONFIG")" && pwd -P)/$(basename "$KUBECONFIG")" != "$(cd "$HOME/.kube" 2>/dev/null && pwd -P)/config" ]] \
    || refuse "ASTRA_KUBECONFIG must not be ~/.kube/config"
  if [[ -e $KUBECONFIG || -L $KUBECONFIG ]]; then   # whatever it is or leads to, only a file of this script may be replaced
    [[ -f $KUBECONFIG && ! -L $KUBECONFIG && ! $KUBECONFIG -ef $HOME/.kube/config && $(head -1 "$KUBECONFIG") == "$MARK" ]] \
      || refuse "ASTRA_KUBECONFIG ${KUBECONFIG} exists, and this script did not write it for the cluster '${CLUSTER}'. Name a new file"
  fi
  OWN_KUBECONFIG=(--kubeconfig-update-default=false --kubeconfig-switch-context=false)
fi

if [[ -z $(k3d cluster list 2>/dev/null | grep "^${CLUSTER} ") ]]; then
  sed -e "s/^  name: astra\$/  name: ${CLUSTER}/" -e "s/port: 8080:80 /port: ${PORT}:80 /" deploy/k3d/k3d-config.yaml > "$WORK/k3d-config.yaml"
  k3d cluster create --config "$WORK/k3d-config.yaml" ${OWN_KUBECONFIG[@]+"${OWN_KUBECONFIG[@]}"}
else
  HAS_PORT="$(k3d_port)"
  [[ $HAS_PORT == "$PORT" ]] || refuse "The cluster '${CLUSTER}' is there already, on port ${HAS_PORT:-unknown} and not ${PORT}. The port of a cluster cannot be changed: set ASTRA_K3D_PORT to it, or take another name"
  echo "k3d cluster '${CLUSTER}' already exists; reusing"
fi
if [[ -n ${ASTRA_KUBECONFIG:-} ]]; then
  (umask 077; { echo "$MARK"; k3d kubeconfig get "$CLUSTER"; } > "$WORK/kubeconfig")
  (umask 077; cat "$WORK/kubeconfig" > "$KUBECONFIG")
fi
require_k3d_context
echo "Deploying to ${K3D_CONTEXT}"
# The scripts called below see this cluster only, even when somebody switches the context while they run.
[[ -s $WORK/kubeconfig ]] || (umask 077; k3d kubeconfig get "$CLUSTER" > "$WORK/kubeconfig")
export KUBECONFIG="$WORK/kubeconfig"

# The realm allows signing in to the Desk and the till at port 8080 only, so another port gets its own copy of it.
KC_DIR=deploy/keycloak
if [[ $PORT != 8080 ]]; then
  KC_DIR="$WORK/keycloak"
  cp -R deploy/keycloak "$KC_DIR"
  sed -E "s#http://localhost:8080/(desk|pos)/#http://localhost:${PORT}/\1/#g" deploy/keycloak/realm/astra-realm.json > "$KC_DIR/realm/astra-realm.json"
fi

./mvnw -q -DskipTests package
docker build -q -f astra-server/src/main/docker/Dockerfile.jvm -t "${IMAGE}" .
docker build -q -t "${KC_IMAGE}" "$KC_DIR"
docker build -q -t "${CDC_IMAGE}" astra-cdc-rust
k3d image import "${IMAGE}" "${KC_IMAGE}" "${CDC_IMAGE}" -c "${CLUSTER}"

kubectl kustomize deploy/k8s/base | sed -E "s#image: astra/(server|keycloak|cdc):dev\$#image: astra/\1:${TAG}#" | kube apply -f -
kube -n astra create configmap astra-public \
  --from-literal=public-url="${PUBLIC_URL}" \
  --from-literal=oidc-issuer="${PUBLIC_URL}/auth/realms/astra" \
  --dry-run=client -o yaml | kube apply -f -
kube -n astra create configmap partner-sandbox --from-file=tools/partner-sandbox/partner_sandbox.py \
  --dry-run=client -o yaml | kube apply -f -
# The café's access to the invoice service that partner-sandbox imitates: invented, and of no use anywhere else. What an
# operator has entered in this Secret stays (docs/retail-invoices.md).
CAFE=demo-cafe.retail-einvoice-sepay
kube -n astra create secret generic astra-partners --from-literal="$CAFE.environment=sandbox" \
  --from-literal="$CAFE.sandbox-client-id=demo-cafe" --from-literal="$CAFE.sandbox-client-secret=sandbox-demo-cafe" \
  --dry-run=client -o yaml | kube apply --server-side --field-manager=astra-demo -f - \
  || echo "The access of the café to the invoice service was not entered (see above); the café demo leaves the invoices out" >&2
kube -n astra rollout status statefulset/postgres --timeout=180s
# A new database is ready for a moment while its first scripts run, on the socket only, and then starts again.
for _ in $(seq 60); do kube -n astra exec postgres-0 -- pg_isready -q -h 127.0.0.1 && break; sleep 1; done
scripts/db-setup.sh k3d                                    # BMS schema and CDC role (publication after migration)
kube -n astra rollout status deployment/seata-server --timeout=180s
kube -n astra rollout status deployment/redis --timeout=120s
kube -n astra rollout restart deployment/partner-sandbox   # it reads its script only when it starts
kube -n astra rollout status deployment/partner-sandbox --timeout=180s
kube -n astra rollout restart deployment/keycloak       # pick up a re-imported image or a new public URL
kube -n astra rollout status deployment/keycloak --timeout=420s
# The realm persists; add what the realm file gained since. The password is that of this cluster, not one left over in the shell.
env -u KC_ADMIN_PASSWORD ASTRA_REALM_FILE="$KC_DIR/realm/astra-realm.json" scripts/keycloak-sync-realm.sh --demo "${PUBLIC_URL}"
kube -n astra rollout restart deployment/astra-server   # pick up a re-imported image with the same tag
kube -n astra rollout status deployment/astra-server --timeout=300s
scripts/db-setup.sh k3d                                    # now the CDC publication, on the migrated schema
kube -n astra rollout restart deployment/astra-cdc
kube -n astra rollout status deployment/astra-cdc --timeout=120s

echo
echo "Astra API:       ${PUBLIC_URL}/api   (try: scripts/demo-iam.sh ${PUBLIC_URL})"
echo "Login page:      ${PUBLIC_URL}/auth/realms/astra/account   (Astra theme; ${PUBLIC_URL}/auth itself is the master-realm admin console)"
echo "OIDC discovery:  ${PUBLIC_URL}/auth/realms/astra/.well-known/openid-configuration"
echo "Keycloak admin:  ${PUBLIC_URL}/auth/admin   (admin / see secret astra-keycloak)"
