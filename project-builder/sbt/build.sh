#!/usr/bin/env bash
set -e
set -o pipefail

if [ $# -ne 8 ]; then
  echo "Wrong number of script arguments, expected $0 <repo_dir> <scala-version> <targets> <maven_repo> <project_config?> <extraScalacOpts?> <removeScalacOpts?> <extraDeps?>, got $#: $@"
  exit 1
fi

repoDir="$1"                # e.g. /tmp/shapeless
scalaVersion="$2"           # e.g. 3.0.1-RC1-bin-COMMUNITY-SNAPSHOT
targets=($3)                # e.g. "com.example%foo com.example%bar"
export CB_MVN_REPO_URL="$4" # e.g. https://mvn-repo/maven2/2021-05-23_1
projectConfig="$5"
extraScalacOptions="$6"
disabledScalacOption="$7"
extraLibraryDeps="$8"

scriptDir="$(cd "$(dirname "${BASH_SOURCE[0]}")" &>/dev/null && pwd)"
source "$scriptDir/../versions.sh"
# shellcheck source=../build-status.sh
source "$scriptDir/../build-status.sh"
# shellcheck source=../retry-utils.sh
source "$scriptDir/../retry-utils.sh"

if [[ -z "$projectConfig" ]]; then
  projectConfig="{}"
fi

echo '##################################'
echo Scala version: $scalaVersion
echo Targets: ${targets[@]}
echo Project projectConfig: $projectConfig
echo '##################################'

if [[ ! -z $extraScalacOptions ]]; then
  echo "Using extra scalacOptions: ${extraScalacOptions}"
fi

if [[ ! -z $disabledScalacOption ]]; then
  echo "Filtering out scalacOptions: ${disabledScalacOption}"
fi

cd $repoDir

sbtMajor=1
if [[ -f project/build.properties ]]; then
  sbtMajor=$(grep -E 'sbt\.version' project/build.properties | awk -F= '{ print $2 }' | tr -d ' ' | cut -d. -f1)
  sbtMajor=${sbtMajor:-1}
fi

# GithHub actions workers have maximally 7GB of RAM
memorySettings=("-J-Xmx7G" "-J-Xms4G" "-J-Xss8M")

sbtSettings=(
  --batch
  --verbose
  "-Dcommunitybuild.scala=$scalaVersion"
  "-Dcommunitybuild.project.dependencies.add=$extraLibraryDeps"
  "-Dcommunitybuild.migrating=${OPENCB_MIGRATING:-false}"
  ${memorySettings[@]}
  $(echo $projectConfig | jq -r '.sbt.options? // [] | join(" ")' | sed "s/<SCALA_VERSION>/${scalaVersion}/g")
)
customCommandsFilter='.sbt?.commands // []'
if ! isBinVersionGreaterOrEqual "$scalaVersion" "3.8"; then
  customCommandsFilter='(.sbt?.commands // []) | map(select(test("libraryDependencies|scala3-repl") | not))'
fi
customCommands=$(echo "$projectConfig" | jq -r "$customCommandsFilter | join(\"; \")" | sed "s/<SCALA_VERSION>/${scalaVersion}/g")
targetsString="${targets[@]}"
logFile=build.log
case "${CB_STATUS_FILE:-}" in
  /*) statusFile="$CB_STATUS_FILE" ;;
  *)
    statusFile="$(cd "$(dirname "$repoDir")/.." && pwd)/build-status.txt"
    export CB_STATUS_FILE="$statusFile"
    ;;
esac

# Compiler plugins, cannot be cross-published before starting the build
# Allways exclude these from library dependencies
excludedCompilerPlugins=(
  "com.github.ghik:zerowaste_{scalaVersion}"
  "com.olegpy:better-monadic-for_3"
  "org.polyvariant:better-tostring_{scalaVersion}"
  "org.wartremover:wartremover_{scalaVersion}"
)
excludedCompilerPluginOptPrefixes=(
  "-P:wartremover"
)

shouldRetry=false
forceScalaVersion=false
# runBuild evaluates independent modules in parallel, unless disabled
parallelModules="${OPENCB_SBT_PARALLEL:-true}"
unshallowedForDynver=false
appendScalacOptions="${extraScalacOptions},-Wconf:msg=can be rewritten automatically under:s"
removeScalacOptions="${disabledScalacOption}"

function runSbt() {
  setScalaVersionCmd="++$scalaVersion"
  if [[ "$forceScalaVersion" == "true" ]]; then
    echo "Would force Scala version $scalaVersion"
    setScalaVersionCmd="++$scalaVersion!"
  fi
  # timeout is not installed by default on MacOS: brew install coreutils
  tq='"""'
  # csrSameVersions := Nil is set to allow testing Scala 3.8+ (new stdlib) without forcing upgrade to sbt 1.11.5
  # Timeout 110 minutes
  sbtCommands=(
    "setCrossScalaVersions $scalaVersion"
    "$setScalaVersionCmd -v"
    "mapScalacOptions \"$appendScalacOptions\" \"$removeScalacOptions\""
    "clearCredentials"
    "excludeLibraryDependency ${excludedCompilerPlugins[*]}"
    "removeScalacOptionsStartingWith ${excludedCompilerPluginOptPrefixes[*]}"
  )
  if [[ -n "$customCommands" ]]; then
    sbtCommands+=("$customCommands")
  fi
  sbtCommands+=(
    "moduleMappings"
    "runBuild ${scalaVersion} ${tq}${projectConfig}${tq} $targetsString"
  )

  if [[ "$sbtMajor" -ge 2 ]]; then
    # sbt 2 batch client concatenates separate CLI args into one command line,
    # so Command.args-based helpers would swallow the rest of the build script.
    # Joining with ';' also fails when runBuild's JSON config contains escaped
    # quotes inside """...""" (parser error on \"). Use a command file instead:
    # one command per line, loaded with `< file`.
    local cmdFile
    cmdFile="$(mktemp "${TMPDIR:-/tmp}/opencb-sbt-cmds.XXXXXX")"
    printf '%s\n' "${sbtCommands[@]}" >"$cmdFile"
    timeout 6600 \
      sbt ${sbtSettings[@]} "-Dcommunitybuild.parallel=$parallelModules" \
      "< $cmdFile" 2>&1 | tee $logFile
    exit_code=${PIPESTATUS[0]}
    rm -f "$cmdFile"
    # The sbt 2 client runs the build in a detached server that outlives it. Stop it, so a retry or
    # the next build pass (e.g. after a migration rewrite) does not compete with it for memory.
    if [[ -f project/target/active.json ]]; then
      timeout 120 sbt --client shutdown >/dev/null 2>&1 || true
    fi
  else
    timeout 6600 \
      sbt ${sbtSettings[@]} "-Dcommunitybuild.parallel=$parallelModules" \
      "--batch" \
      "${sbtCommands[@]}" 2>&1 | tee $logFile
    exit_code=${PIPESTATUS[0]}
  fi

  if [ $exit_code -eq 124 ]; then
    echo "Build timeout" >> build-logs.txt
  fi
  opencb_record_process_exit "$exit_code"
  return $exit_code
}

buildTimeouts=0
rateLimitRetries=0
retryIsFree=false
silentClientExitRetried=false

function checkLogsForRetry() {
  # Retry only when given modes were not tried yet
  shouldRetry=false

  # Remote repository rate limiting (HTTP 429) is transient and unrelated to the tested
  # compiler, retrying it must not consume the regular retries budget.
  if opencb_log_has_rate_limit "$logFile"; then
    if ((rateLimitRetries < OPENCB_RATE_LIMIT_MAX_RETRIES)); then
      rateLimitRetries=$((rateLimitRetries + 1))
      opencb_wait_for_rate_limit "$rateLimitRetries"
      shouldRetry=true
      retryIsFree=true
      return 0
    fi
    echo "Remote repository rate limiting persists after $rateLimitRetries retries"
  fi

  if grep -q "timeout" "$statusFile"; then
    buildTimeouts=$((buildTimeouts + 1))
    if [ "$buildTimeouts" -le 1 ]; then
      echo "Build timeouts: $buildTimeouts, would retry"
      shouldRetry=true
      return 0
    fi
    echo "Build timeouts: $buildTimeouts, would not try to restart"
  fi

  # The sbt 2 native client can exit with a failure before running any queued command, without
  # reporting an error (seen right after the server loads the project). Nothing was built, so retry
  # once without consuming the regular retries budget.
  if [[ "$sbtMajor" -ge 2 && "$silentClientExitRetried" == false && "$exit_code" -ne 0 && "$exit_code" -ne 124 ]] &&
    ! grep -qF '[error]' -- "$logFile"; then
    echo "sbt client exited with code $exit_code without reporting any error, would retry"
    silentClientExitRetried=true
    shouldRetry=true
    retryIsFree=true
    return 0
  fi

  # Modules built in parallel need more memory than one at a time, retry them sequentially
  if [ "$parallelModules" = true ] && grep -qF 'java.lang.OutOfMemoryError' -- "$logFile"; then
    echo "OutOfMemoryError when building modules in parallel, would retry building modules sequentially"
    parallelModules=false
    shouldRetry=true
    retryIsFree=true
    return 0
  fi

  # Failed to download artifacts
if grep -qF -e 'sbt.librarymanagement.ResolveException' \
            -e 'coursier.error.FetchError$DownloadingArtifacts' \
            -e 'coursier.cache.ArtifactError$DownloadError' \
            -e 'coursier.cache.ArtifactError$NotFound' \
            -e '(Connection timed out) while downloading' -- "$logFile"; then
    TIMEOUT=$(( RANDOM % 241 + 60 ))
    echo "Failed to download artifacts, retry after $TIMEOUT seconds"
    sleep "$TIMEOUT"
    shouldRetry=true
    return 0
  fi

  # sbt-dynver needs git tags / history; shallow clones fail at project load
  if [ "$unshallowedForDynver" = false ] &&
    grep -qF 'No previous version found from dynver' -- "$logFile"; then
    echo "dynver failed on shallow clone; fetching tags and unshallowing repo"
    git fetch --tags --quiet 2>/dev/null || true
    git fetch --unshallow --quiet 2>/dev/null || true
    # Fallback when --unshallow is unavailable (matches checkout.sh / GitOps)
    git fetch --shallow-since=2021-05-13 --quiet 2>/dev/null || true
    unshallowedForDynver=true
    shouldRetry=true
    return 0
  fi

  # Failed to switch version
  if [ "$forceScalaVersion" = false ]; then
    if grep -q 'Switch failed:' "$logFile" || grep -q "bad option: '-source:" "$logFile"; then
      forceScalaVersion=true
      shouldRetry=true
    elif grep -q 'Module mapping missing:' "$logFile" && grep -q -e 'moduleIds: .*_2\.1[1-3]' "$logFile"; then
      # Incorrect mappings using Scala 2.13
      forceScalaVersion=true
      shouldRetry=true
    # elif grep -qF "(using using " "$logFile"; then
    #   scala-cli run $scriptDir/../shared/searchAndReplace.scala -- "${repoDir}/**/*.scala" '(using using ' '(using '
    #   shouldRetry=true
    elif grep -q -E "Your tlBaseVersion (.*) is behind the latest tag (.*)" "$logFile"; then
      # TypelevelVersioningPlugin workaround, might get broken after migration (commiting changes)
      newTag=$(grep 'Your tlBaseVersion [0-9]\+\.[0-9]\+ is behind the latest tag' "$logFile" | sed -E 's/.*latest tag ([0-9]+\.[0-9]+).*/\1/' | head -n 1 )
      for path in $(grep -R . -e 'tlBaseVersion := ' | awk 'BEGIN { FS = "[ :]+" } { print $1 }'); do
        scala-cli run $scriptDir/../shared/searchAndReplace.scala -- "${path}" 'tlBaseVersion := [^,\n]+' "tlBaseVersion := \"$newTag\""
      done
      shouldRetry=true
    fi
  fi
}

retry=0
maxRetries=2 # 1 retry for each: missing mappings (force scala version)

function retryBuild() {
  while [[ $retry -lt $maxRetries ]]; do
    retryIsFree=false
    checkLogsForRetry
    if [[ "$shouldRetry" == "true" ]]; then
      if [[ "$retryIsFree" == "true" ]]; then
        echo "Retrying build (not counted), rate limit retries $rateLimitRetries/$OPENCB_RATE_LIMIT_MAX_RETRIES, parallel modules:$parallelModules"
      else
        retry=$((retry + 1))
        echo "Retrying build, retry $retry/$maxRetries, force Scala version:$forceScalaVersion, unshallowed for dynver:$unshallowedForDynver"
      fi
      runSbt && exit 0
    else
      echo "Build failed, not retrying."
      exit 1
    fi
  done
  echo "Exhausted retries limit"
  exit 1
}

runSbt || retryBuild
