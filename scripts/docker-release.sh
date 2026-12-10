#!/usr/bin/env bash
# Build the Moqui server image from moqui-plus-runtime.war and tag it for the registry:  <registry>/moqui-server:<version>  and  :<version>-<git sha>
#   scripts/docker-release.sh                      build and tag only
#   scripts/docker-release.sh --push               also push both tags (docker login / az acr login first; this script does not log in)
#   scripts/docker-release.sh --dry-run            print what it would run, change nothing
# The version is the first line of the file VERSION (the stack release, as py-calc and the workflow engine carry it); set it in the stack's env file as
# VER_MOQUI=<registry>/moqui-server:<version>. A version is a number, never `latest`: a published version is not replaced.
# The image is built from the WAR, which is a build product (gitignored): build it first (./gradlew moquiAddRuntime, build mode). It carries the runtime and the components
# (moqui-customer: the entities, services and seed data of customer/configs/moqui and customer/seed-data). The script refuses a war that is older than the last commit
# of those customer files or of the framework, or built from a modified framework; ALLOW_STALE_WAR=1 skips that check.
# BUILD THE WAR WITH JDK 11 (JAVA_HOME=<a temurin-11>): the image runs Java 11 and the script refuses a war whose classes are for another Java (ALLOW_OTHER_JAVA=1 skips that).
# Settings, from the environment:  REGISTRY (rovnaniksk.azurecr.io/ips), DOCKER_COMPOSE_WAIT_VERSION (2.12.1), CONTAINER_ENGINE (docker, else podman).
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$here/.."
set -euo pipefail

push=0 dry=0
for a in "$@"; do
  case "$a" in
    --push) push=1 ;;
    --dry-run) dry=1 ;;
    -h|--help) awk 'NR>1 && /^#/ {sub(/^# ?/, ""); print; next} NR>1 {exit}' "${BASH_SOURCE[0]}"; exit 0 ;;
    *) echo "unknown argument: $a (see --help)" >&2; exit 2 ;;
  esac
done

REGISTRY="${REGISTRY:-rovnaniksk.azurecr.io/ips}"
WAIT="${DOCKER_COMPOSE_WAIT_VERSION:-2.12.1}"
version="$(head -1 VERSION | tr -d '[:space:]')"
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "VERSION must hold a number like 0.1.26, not '$version'" >&2; exit 2; }
sha="$(git rev-parse --short HEAD)"
war="moqui-plus-runtime.war"
[[ -f "$war" ]] || { echo "$war is missing: build it first (./gradlew moquiAddRuntime, build mode)" >&2; exit 2; }

if [[ "${ALLOW_STALE_WAR:-0}" != "1" ]]; then
  war_time="$(stat -c %Y "$war")"
  root="$(cd .. && git rev-parse --show-toplevel 2>/dev/null || true)"
  newest="$(git log -1 --format=%ct -- framework 2>/dev/null || echo 0)"
  if [[ -n "$root" && "$root" != "$(pwd)" ]]; then
    for p in customer/configs/moqui customer/seed-data; do
      t="$(git -C "$root" log -1 --format=%ct -- "$p" 2>/dev/null || echo 0)"; [[ "${t:-0}" -gt "$newest" ]] && newest="$t"
    done
  fi
  dirty="$(git status --porcelain -- framework | head -3)"
  if [[ "$newest" -gt "$war_time" || -n "$dirty" ]]; then
    echo "$war ($(date -d @"$war_time" '+%F %H:%M')) is older than the last commit of the framework or the customer's Moqui files ($(date -d @"$newest" '+%F %H:%M'))${dirty:+, or the framework is modified: $dirty}." >&2
    echo "Rebuild it (./gradlew moquiAddRuntime), or ALLOW_STALE_WAR=1 to build from it anyway." >&2
    exit 2
  fi
fi
# the runtime of the image is Java 11 (Dockerfile-from-war): refuse a war whose classes are for another Java. Build it with JDK 11 (JAVA_HOME=<a temurin-11>), not the JDK of the day.
major="$(unzip -p "$war" MoquiStart.class | od -An -j6 -N2 -tu1 | awk '{print $1*256+$2}')"
if [[ "${ALLOW_OTHER_JAVA:-0}" != "1" && "$major" != "55" ]]; then
  echo "$war holds classes of major version $major (55 = Java 11), the image runs Java 11. Rebuild with JDK 11: JAVA_HOME=<temurin-11> ./gradlew moquiAddRuntime" >&2
  exit 2
fi
[[ -z "$(git status --porcelain)" ]] || echo "warning: the working tree has uncommitted changes; the image does not match commit $sha" >&2

image="$REGISTRY/moqui-server"
engine="${CONTAINER_ENGINE:-$(command -v docker || command -v podman)}"
run() { echo "+ $*"; [[ "$dry" == 1 ]] || "$@"; }
run "$engine" build -f docker/simple/Dockerfile-from-war --build-arg "DOCKER_COMPOSE_WAIT_VERSION=$WAIT" -t "$image:$version" .
run "$engine" tag "$image:$version" "$image:$version-$sha"
echo "built $image:$version and $image:$version-$sha"
if [[ "$push" == 1 ]]; then
  run "$engine" push "$image:$version"
  run "$engine" push "$image:$version-$sha"
else
  echo "not pushed (add --push). In the stack's env file:  VER_MOQUI=$image:$version"
fi
