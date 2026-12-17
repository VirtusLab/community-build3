#!/usr/bin/env bash
set -euo pipefail

# Build the builder images for the architecture of this machine, tagged jdk<N>-local (never pushed).
# Published images are amd64 only - on Apple Silicon scripts/run-in-container.sh would run them under emulation,
# with native local images it runs builds natively (several times faster).
#
# Usage: scripts/build-local-images.sh [jdk-version...]   (default: 17 21 25)
# Rebuild after the builder images change (builder-base/ or project-builder/Dockerfile).

scriptDir="$(cd "$(dirname "${BASH_SOURCE[0]}")" &>/dev/null && pwd)"
export PREV_CB_VERSION="${PREV_CB_VERSION:-0.4.0}"

jdkVersions=("$@")
if [[ ${#jdkVersions[@]} -eq 0 ]]; then
  jdkVersions=(17 21 25)
fi

for jdk in "${jdkVersions[@]}"; do
  echo "=== Building native builder images for JDK $jdk ($(uname -m))"
  "$scriptDir/build-builder-base.sh" local "$jdk"
  "$scriptDir/build-project-builder.sh" local "$jdk"
done

echo "Built: $(printf 'ghcr.io/virtuslab/scala-community-build-project-builder:jdk%s-local ' "${jdkVersions[@]}")"
echo "scripts/run-in-container.sh uses them automatically."
