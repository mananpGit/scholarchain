#!/usr/bin/env bash
# scripts/package.sh -- build the EMR job jars and the services image for HEAD, and record their
# checksums and tags outside the repository. Owner: infra-engineer. Run by a human.
# Non-interactive and idempotent (a rerun at the same commit rebuilds and rewrites the same
# record). Bash 3.2 compatible. No cloud call, no push, no credentials.
#
# What it builds (aliases defined in build.sbt):
#   sbt packageJobs   hadoop/assembly and sparkAnalytics/assembly: fat jars
#                     scholarchain-hadoop-<version>.jar and scholarchain-spark-<version>.jar
#                     (Hadoop and Spark are Provided, so they are not inside).
#   sbt dockerLocal   services/dockerBuildLocal: image scholarchain-scholarchain-services tagged
#                     :<version> and, on a clean tree, :<full git SHA>, with the labels
#                     org.opencontainers.image.revision=<SHA> and scholarchain.git.dirty=false.
#                     Skipped with --skip-image.
# The image tag used everywhere downstream is the full git SHA (git rev-parse HEAD). The local
# image ID is recorded; the registry digest exists only after infra/scripts/deploy/deploy.sh
# (or scripts/deploy.sh --stage push) pushes it, and is recorded there.
#
# Prerequisites: a clean git checkout, git, jq, shasum, sbt with a JDK, and docker (unless
#   --skip-image). For the Fargate ARM64 task on an x86 host pass --platform linux/arm64.
#
# Usage: scripts/package.sh [--out DIR | --data-root DIR] [--platform linux/arm64|linux/amd64]
#                           [--skip-image]
#   --out DIR        output directory outside the repository
#                    (default: <data root>/package/<git sha>/)
#   --data-root DIR  default $HOME/scholarchain-data
#
# Output: <out>/jars/*.jar, <out>/SHA256SUMS, <out>/package.json (commit, jar names, sizes,
#   sha256, image name, tags, ID, architecture, labels), <out>/logs/*.log
#
# Exit codes: 0 ok, 2 usage, 3 refused precondition (dirty tree, missing tool, output inside the
#   repository), 4 build failed (including an sbt run that hit its wall-clock limit: the timed
#   call ends with 124, or 137 if KILL was needed, and is reported as 4), 5 verification of the
#   built artefacts failed.

set -Eeuo pipefail

# shellcheck source=scripts/lib/common.sh
. "$(dirname -- "${BASH_SOURCE[0]}")/lib/common.sh"
sc_init package "${BASH_SOURCE[0]}"

readonly SBT_TIMEOUT=5400
readonly IMAGE_NAME="scholarchain-scholarchain-services"
readonly LABEL_REVISION="org.opencontainers.image.revision"
readonly LABEL_DIRTY="scholarchain.git.dirty"

DATA_ROOT="${HOME:?HOME is not set}/scholarchain-data"
OUT=""
PLATFORM=""
SKIP_IMAGE=0

usage() { sed -n '2,/^$/p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; }

while [ $# -gt 0 ]; do
  case "$1" in
    --out) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--out needs a value"; OUT="$2"; shift 2 ;;
    --data-root) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--data-root needs a value"; DATA_ROOT="$2"; shift 2 ;;
    --platform) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--platform needs a value"; PLATFORM="$2"; shift 2 ;;
    --skip-image) SKIP_IMAGE=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) usage >&2; sc_die "$SC_EXIT_USAGE" "unknown argument: $1" ;;
  esac
done
case "$PLATFORM" in ''|linux/arm64|linux/amd64) ;; *) sc_die "$SC_EXIT_USAGE" "--platform must be linux/arm64 or linux/amd64" ;; esac

sc_step preflight
sc_need jq shasum sbt
[ "$SKIP_IMAGE" -eq 1 ] || sc_need docker
sc_require_clean_tree
if [ -n "$OUT" ]; then
  OUT="$(sc_data_root "$OUT")"
else
  ROOT="$(sc_data_root "$DATA_ROOT")"
  OUT="$ROOT/package/$SC_SHA"
fi
sc_mkdir_private "$OUT/jars"
sc_mkdir_private "$OUT/logs"
sc_log "commit=$SC_SHA out=$OUT"
sc_ok preflight

sc_step build-jobs
sc_run_logged "$OUT/logs/sbt-packageJobs.log" "$SBT_TIMEOUT" sbt -Dsbt.server.autostart=false -batch packageJobs
[ "$SC_RC" -eq 0 ] || sc_die "$SC_EXIT_FAILED" "sbt packageJobs failed (exit $SC_RC); see $OUT/logs/sbt-packageJobs.log"
sc_ok build-jobs

# find_jar MODULE_DIR PREFIX: exactly one assembly jar under modules/<dir>/target/scala-*/.
find_jar() {
  local found count
  found="$(find "$SC_REPO/modules/$1/target" -maxdepth 2 -type f -path '*/scala-*/*' -name "$2-*.jar" ! -name '*-tests.jar' ! -name '*-sources.jar' ! -name '*-javadoc.jar' 2>/dev/null || true)"
  count="$(printf '%s' "$found" | grep -c . || true)"
  [ "$count" = "1" ] || sc_die "$SC_EXIT_VERIFY" "expected exactly one $2 assembly jar under modules/$1/target/scala-*/, found $count"
  printf '%s\n' "$found"
}

sc_step record-jars
: >"$OUT/SHA256SUMS"
JARS_JSON="[]"
for spec in hadoop:scholarchain-hadoop spark:scholarchain-spark; do
  mod="${spec%%:*}"
  prefix="${spec#*:}"
  src="$(find_jar "$mod" "$prefix")"
  name="${src##*/}"
  cp -p -- "$src" "$OUT/jars/$name"
  sum="$(sc_sha256 "$OUT/jars/$name")"
  [ "$sum" = "$(sc_sha256 "$src")" ] || sc_die "$SC_EXIT_VERIFY" "copy of $name does not match its source"
  bytes="$(wc -c <"$OUT/jars/$name" | tr -d ' ')"
  printf '%s  jars/%s\n' "$sum" "$name" >>"$OUT/SHA256SUMS"
  JARS_JSON="$(jq -c --arg m "$mod" --arg n "$name" --arg s "$sum" --argjson b "$bytes" '. + [{module: $m, file: ("jars/" + $n), sha256: $s, bytes: $b}]' <<<"$JARS_JSON")"
  sc_log "jar $name sha256=$sum bytes=$bytes"
done
sc_ok record-jars

IMAGE_JSON="null"
if [ "$SKIP_IMAGE" -eq 1 ]; then
  sc_skip build-image "(--skip-image)"
else
  sc_step build-image
  SBT_ARGS=(-Dsbt.server.autostart=false -batch)
  [ -z "$PLATFORM" ] || SBT_ARGS=("-Dscholarchain.docker.platform=$PLATFORM" "${SBT_ARGS[@]}")
  sc_run_logged "$OUT/logs/sbt-dockerLocal.log" "$SBT_TIMEOUT" sbt "${SBT_ARGS[@]}" dockerLocal
  [ "$SC_RC" -eq 0 ] || sc_die "$SC_EXIT_FAILED" "sbt dockerLocal failed (exit $SC_RC); see $OUT/logs/sbt-dockerLocal.log"
  sc_ok build-image

  sc_step verify-image
  docker image inspect "$IMAGE_NAME:$SC_SHA" >"$OUT/logs/image-inspect.json" ||
    sc_die "$SC_EXIT_VERIFY" "image $IMAGE_NAME:$SC_SHA not found after the build (a dirty tree gets no SHA tag)"
  rev="$(jq -r --arg k "$LABEL_REVISION" '.[0].Config.Labels[$k] // empty' "$OUT/logs/image-inspect.json")"
  dirty="$(jq -r --arg k "$LABEL_DIRTY" '.[0].Config.Labels[$k] // empty' "$OUT/logs/image-inspect.json")"
  [ "$rev" = "$SC_SHA" ] || sc_die "$SC_EXIT_VERIFY" "image label $LABEL_REVISION='${rev:-<missing>}' is not HEAD $SC_SHA"
  [ "$dirty" = "false" ] || sc_die "$SC_EXIT_VERIFY" "image label $LABEL_DIRTY='${dirty:-<missing>}' is not 'false'"
  IMAGE_JSON="$(jq -c --arg name "$IMAGE_NAME" --arg tag "$SC_SHA" '.[0] | {name: $name, tag: $tag, image_id: .Id,
    repo_tags: .RepoTags, architecture: .Architecture, os: .Os, labels: .Config.Labels,
    registry_digest: null, note: "registry digest is recorded at push (scripts/deploy.sh --stage push)"}' "$OUT/logs/image-inspect.json")"
  sc_log "image $IMAGE_NAME:$SC_SHA id=$(jq -r '.image_id' <<<"$IMAGE_JSON") arch=$(jq -r '.architecture' <<<"$IMAGE_JSON")"
  sc_ok verify-image
fi

sc_step record
jq -n --arg sha "$SC_SHA" --arg at "$(sc_utc_now)" --argjson jars "$JARS_JSON" --argjson image "$IMAGE_JSON" \
  --arg platform "${PLATFORM:-host-default}" \
  '{schema: "scholarchain-package.v1", commit: $sha, dirty: false, recorded_at_utc: $at,
    image_tag: $sha, platform: $platform, jars: $jars, image: $image, checksums_file: "SHA256SUMS"}' >"$OUT/package.json"
(CDPATH='' cd -P -- "$OUT" && shasum -a 256 -c SHA256SUMS) >/dev/null || sc_die "$SC_EXIT_VERIFY" "SHA256SUMS does not verify"
sc_ok record
sc_log "PACKAGED commit=$SC_SHA record=$OUT/package.json"
