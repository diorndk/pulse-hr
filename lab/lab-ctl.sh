#!/usr/bin/env bash
# ==============================================================================
# PulseHR Mini-Production Lab Lifecycle Controller
# ==============================================================================
# Usage:
#   ./lab/lab-ctl.sh up              # Build & nyalakan seluruh stack lab
#   ./lab/lab-ctl.sh seed            # Seed 20k karyawan + 200k absensi & evict cache tenant
#   ./lab/lab-ctl.sh rebuild         # Rebuild image Java & recreate app-1, app-2, nginx (data aman)
#   ./lab/lab-ctl.sh recreate [g1|zgc] # Force-recreate app-1 & app-2 (pilih G1GC atau Gen ZGC) + cek VM.flags
#   ./lab/lab-ctl.sh reset           # Clean-slate penuh: down -v + up --build + re-import Keycloak + seed 20k!
#   ./lab/lab-ctl.sh down            # Matikan container lab (data volume Postgres/Redis tetap disimpan)
#   ./lab/lab-ctl.sh down-clean      # Matikan container lab & hapus seluruh volume (down -v)
#   ./lab/lab-ctl.sh status          # Cek health container, readiness (:8090), dan flag GC aktif
# ==============================================================================

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

COMPOSE_FILE="docker-compose.lab.yml"
DB_USER="${DB_USERNAME:-pulsehr}"
DB_NAME_VAL="${DB_NAME:-pulsehr}"

prepare_log_dirs() {
  mkdir -p "$ROOT_DIR/lab/logs/app-1" "$ROOT_DIR/lab/logs/app-2"
  chmod 0777 "$ROOT_DIR/lab/logs/app-1" "$ROOT_DIR/lab/logs/app-2" 2>/dev/null || true
}

wait_for_apps_ready() {
  echo "⏳ Menunggu pulsehr-app-1 & pulsehr-app-2 siap (readiness probe :8090)..."
  for node in pulsehr-app-1 pulsehr-app-2; do
    local attempts=0
    until docker exec "$node" curl -fsS http://localhost:8090/actuator/health/readiness >/dev/null 2>&1; do
      attempts=$((attempts + 1))
      if [ "$attempts" -ge 45 ]; then
        echo "❌ Timeout menunggu $node ready. Cek log: docker logs $node"
        exit 1
      fi
      sleep 2
    done
    echo "✅ $node READY"
  done
}

verify_gc_flags() {
  for node in pulsehr-app-1 pulsehr-app-2; do
    if docker ps --format '{{.Names}}' | grep -qx "$node"; then
      echo -n "🔍 [$node] Active GC flags: "
      docker exec "$node" jcmd 1 VM.flags | tr ' ' '\n' | grep -E 'Use.*GC|ZGenerational|MaxRAMPercentage' | tr '\n' ' '
      echo ""
    fi
  done
}

run_seed() {
  echo "🌱 Menjalankan seed data production (20.000 karyawan + 200.000 histori absensi)..."
  docker exec -i pulsehr-lab-postgres psql -v ON_ERROR_STOP=1 -U "$DB_USER" -d "$DB_NAME_VAL" < "$ROOT_DIR/loadtest/seed-production-data.sql"

  if docker ps --format '{{.Names}}' | grep -qx "pulsehr-lab-redis"; then
    echo "🧹 Mengevict L1/L2 cache konfigurasi Tenant 1 agar kuota 15.000 req/min langsung aktif..."
    docker exec pulsehr-lab-redis redis-cli DEL "pulsehr:tenant:config:1" >/dev/null
    docker exec pulsehr-lab-redis redis-cli PUBLISH "pulsehr:cache:tenant:evict" "1" >/dev/null
  fi
  echo "✅ Seed selesai!"
}

cmd="${1:-help}"

case "$cmd" in
  up)
    prepare_log_dirs
    docker compose -f "$COMPOSE_FILE" up -d --build
    wait_for_apps_ready
    verify_gc_flags
    ;;

  rebuild)
    prepare_log_dirs
    echo "🔨 Rebuild image aplikasi & force-recreate app-1, app-2, dan nginx..."
    docker compose -f "$COMPOSE_FILE" build app-1
    docker compose -f "$COMPOSE_FILE" up -d --force-recreate --no-deps app-1 app-2
    wait_for_apps_ready
    docker compose -f "$COMPOSE_FILE" up -d --force-recreate --no-deps nginx
    verify_gc_flags
    ;;

  recreate)
    prepare_log_dirs
    gc_mode="${2:-g1}"
    if [ "$gc_mode" = "zgc" ]; then
      export JVM_GC_FLAG="-XX:+UseZGC -XX:+ZGenerational"
      echo "♻️  Recreating app-1 & app-2 dengan Generational ZGC ($JVM_GC_FLAG)..."
    else
      export JVM_GC_FLAG="-XX:+UseG1GC"
      echo "♻️  Recreating app-1 & app-2 dengan G1GC ($JVM_GC_FLAG)..."
    fi
    docker compose -f "$COMPOSE_FILE" up -d --force-recreate --no-deps app-1 app-2
    wait_for_apps_ready
    docker compose -f "$COMPOSE_FILE" restart nginx
    verify_gc_flags
    ;;

  seed)
    run_seed
    ;;

  reset)
    prepare_log_dirs
    echo "🧨 Mereset seluruh stack & volume lab (re-import Keycloak realm + migrasi V1..V5 bersih)..."
    docker compose -f "$COMPOSE_FILE" down -v --remove-orphans
    docker compose -f "$COMPOSE_FILE" up -d --build
    wait_for_apps_ready
    run_seed
    verify_gc_flags
    echo "🚀 Lab siap diuji bersih! Nginx LB: http://localhost:8088 | Grafana: http://localhost:3000 | Prometheus: http://localhost:9090"
    ;;

  down)
    echo "🛑 Menghentikan container lab (volume database tetap aman)..."
    docker compose -f "$COMPOSE_FILE" down --remove-orphans
    ;;

  down-clean|nuke)
    echo "🗑️  Menghentikan container lab & menghapus seluruh data volume..."
    docker compose -f "$COMPOSE_FILE" down -v --remove-orphans
    ;;

  status)
    docker compose -f "$COMPOSE_FILE" ps
    echo ""
    verify_gc_flags
    ;;

  *)
    cat <<EOF
Usage: ./lab/lab-ctl.sh <command>

Commands:
  up                  Build & jalankan seluruh stack lab
  seed                Seed 20k karyawan + 200k absensi & evict cache tenant di Redis
  rebuild             Rebuild JAR/Docker image & force-recreate app-1, app-2, nginx (tanpa hapus DB)
  recreate [g1|zgc]   Force-recreate app-1 & app-2 dengan G1GC atau Generational ZGC + cek VM.flags
  reset               Full reset: down -v + up --build + re-import Keycloak + seed 20k data
  down                Matikan semua container lab (volume data tetap tersimpan)
  down-clean          Matikan semua container lab & hapus semua volume (down -v)
  status              Tampilkan status container & verifikasi flag JVM GC aktif
EOF
    exit 1
    ;;
esac
