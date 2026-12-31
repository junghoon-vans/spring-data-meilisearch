#!/usr/bin/env bash
set -euo pipefail

version=$1
expected_sha=${2:-}
jar=$(mktemp)
trap 'rm -f "$jar"' EXIT

base=https://repo.maven.apache.org/maven2/io/vanslog/spring-data-meilisearch
status=$(curl --silent --show-error --retry 3 --max-time 30 --output "$jar" \
  --write-out '%{http_code}' "$base/$version/spring-data-meilisearch-$version.jar")

case "$status" in
  200)
    if [ -z "$expected_sha" ]; then
      echo "::error::Central already contains $version. Refusing to push a new release commit." >&2
      exit 1
    fi
    if ! unzip -p "$jar" META-INF/MANIFEST.MF | tr -d '\r' |
      grep -Fx "Release-Commit: $expected_sha" > /dev/null; then
      echo "::error::Central already contains $version, but its JAR is not marked as built from $expected_sha." >&2
      exit 1
    fi
    echo "Central already published $version from $expected_sha; skipping upload." >&2
    ;;
  404)
    echo 'deploy=true'
    ;;
  *)
    echo "::error::Central returned HTTP $status while checking $version. Retry after Central recovers." >&2
    exit 1
    ;;
esac
