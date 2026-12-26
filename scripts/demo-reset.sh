#!/usr/bin/env bash
# Deletes the demo tenants (Astra Express and the café) so scripts/demo-seed.sh can run again.
#   scripts/demo-reset.sh [compose|k3d]   (default: k3d when its PostgreSQL pod exists, else Docker Compose)
# For a second cluster set ASTRA_K3D_CLUSTER and ASTRA_KUBECONFIG as for scripts/k3d-up.sh. It stops when kubectl talks to
# another cluster than the one that is meant.
# Uses the bootstrap superuser of the local database; never point this at real data.
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/lib/k3d-context.sh
# A second stack is always a cluster, so it never falls back to the Compose database when it does not answer.
if second_stack && [[ ${1:-k3d} != k3d ]]; then echo "ASTRA_K3D_CLUSTER and ASTRA_KUBECONFIG name a cluster, not ${1}" >&2; exit 2; fi
TARGET="${1:-$(second_stack || kubectl -n astra get pod postgres-0 >/dev/null 2>&1 && echo k3d || echo compose)}"
TENANTS="'saigon-express','hanoi-express','angkor-express','demo-cafe'"
# The ledgers refuse DELETE for every role; a local reset lifts that guard inside one transaction only.
# The naming counters (astra_series) are deliberately kept: each kernel pod reserves blocks of numbers from them
# (gapless: false) and caches the block in memory, so wiping the table while the pods run resets the counter under
# their feet and the next documents collide with names already issued. Keeping it lets numbers climb monotonically
# across resets (gaps are allowed), which needs no pod restart.
SQL="BEGIN;
DELETE FROM astra_doc WHERE tenant_id IN (${TENANTS});
DELETE FROM astra_idempotency WHERE tenant_id IN (${TENANTS});   -- a key without its document would refuse its next use
DELETE FROM astra_overlay WHERE tenant_id IN (${TENANTS});
DO \$\$ BEGIN
  IF to_regclass('public.replica_waybill') IS NOT NULL THEN   -- CDC replicas: the worker never sees deletes
    DELETE FROM replica_waybill WHERE tenant_id IN (${TENANTS});
    DELETE FROM replica_order WHERE tenant_id IN (${TENANTS});
  END IF;
END \$\$;
ALTER TABLE astra_ledger DISABLE TRIGGER astra_ledger_no_update_delete;
DELETE FROM astra_ledger WHERE tenant_id IN (${TENANTS});
ALTER TABLE astra_ledger ENABLE TRIGGER astra_ledger_no_update_delete;
DO \$\$ BEGIN
  IF to_regclass('public.astra_stock_ledger') IS NOT NULL THEN   -- a database last migrated before the stock ledger
    ALTER TABLE astra_stock_ledger DISABLE TRIGGER astra_stock_ledger_no_update_delete;
    ALTER TABLE astra_stock_voucher_row DISABLE TRIGGER astra_stock_voucher_row_no_update_delete;
    DELETE FROM astra_stock_ledger WHERE tenant_id IN (${TENANTS});
    DELETE FROM astra_stock_voucher_row WHERE tenant_id IN (${TENANTS});
    DELETE FROM astra_stock_balance WHERE tenant_id IN (${TENANTS});
    ALTER TABLE astra_stock_voucher_row ENABLE TRIGGER astra_stock_voucher_row_no_update_delete;
    ALTER TABLE astra_stock_ledger ENABLE TRIGGER astra_stock_ledger_no_update_delete;
  END IF;
END \$\$;
DO \$\$ BEGIN
  IF to_regclass('bms.customer_credit') IS NOT NULL THEN
    DELETE FROM bms.customer_credit WHERE tenant_id IN (${TENANTS});
    DELETE FROM bms.undo_log;   -- local demo only: undo images of interrupted runs
  END IF;
END \$\$;
COMMIT;"

case "$TARGET" in
  k3d)
    require_k3d_context
    echo "Deleting the demo tenants in the cluster ${K3D_CONTEXT}"
    SUPERUSER="$(kube -n astra get secret astra-db -o jsonpath='{.data.superuser}' | base64 -d)"
    kube -n astra exec -i postgres-0 -- psql -U "$SUPERUSER" -d astra -v ON_ERROR_STOP=1 -c "$SQL" ;;
  compose)
    echo "Deleting the demo tenants in Docker Compose, $(docker compose -f deploy/docker/docker-compose.yml ps --format '{{.Name}}' postgres)"
    docker compose -f deploy/docker/docker-compose.yml exec -T postgres psql -U astra -d astra -v ON_ERROR_STOP=1 -c "$SQL" ;;
  *) echo "usage: $0 [compose|k3d]" >&2; exit 2 ;;
esac
# Redis holds the demo's TCC pickup slots, per-waybill idempotency markers and Counters. This instance is dedicated to
# Astra, and the markers accumulate across runs (thousands of tcc-done keys), so clear the whole database in one call
# rather than scanning and deleting key by key (which grew slow enough to look like a hang).
redis() {
  if [[ $TARGET == k3d ]]; then kube -n astra exec -i deploy/redis -- redis-cli "$@"
  else docker compose -f deploy/docker/docker-compose.yml exec -T redis redis-cli "$@"; fi
}
redis FLUSHALL >/dev/null
echo "Demo tenants cleared (${TARGET})."
