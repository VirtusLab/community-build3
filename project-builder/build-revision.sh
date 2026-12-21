#!/usr/bin/env bash
set -e


if [ $# -ne 10 ]; then
  echo "Wrong number of script arguments, got $# expected 10"
  exit 1
fi
project="$1"
repoUrl="$2"            # e.g. 'https://github.com/Stiuil06/deploySbt.git'
rev="$3"                # e.g. '1.0.2'
_scalaVersion="$4"       # e.g. 3.0.0-RC3
targets="$5"            # e.g. com.example%greeter
mvnRepoUrl="$6"         # e.g. https://mvn-repo/maven2/2021-05-23_1
_projectConfig="$7"
_extraScalacOptions="${8}" # e.g '' or "-Wunused:all -Ylightweight-lazy-vals"
_disabledScalacOptions="${9}"
extraLibraryDeps="${10}" # format org:artifact:version, eg. org.scala-lang:scala2-library-tasty_3:3.4.0-RC1

_executeTests=${OPENCB_EXECUTE_TESTS:-false}

# Mutable 
scalaVersion=${_scalaVersion}
projectConfig=${_projectConfig}
extraScalacOptions=${_extraScalacOptions}
disabledScalacOptions=${_disabledScalacOptions}
executeTests=${_executeTests}

scriptDir="$(cd "$(dirname "${BASH_SOURCE[0]}")" &>/dev/null && pwd)"
export OPENCB_SCRIPT_DIR=$scriptDir
source $scriptDir/versions.sh
# shellcheck source=build-status.sh
source "$scriptDir/build-status.sh"
# shellcheck source=retry-utils.sh
source "$scriptDir/retry-utils.sh"
opencb_init_build_status
trap 'opencb_finalize_build_status' EXIT

# Propagate CI env variable to build tools, ensure consistent behavior in local and CI builds
export CI=true

# Use a different revision for selected Scala versions, e.g. an older release that still compiles with them.
# Config: revision-overrides = [{ revision = "...", select-version = { min = "...", max = "..." } }]
for elem in $(echo "${projectConfig}" | jq -r '.revisionOverrides // [] | .[] | @base64'); do
  overrideRev=$(echo "${elem}" | base64 --decode | jq -r '.revision')
  overrideMin=$(echo "${elem}" | base64 --decode | jq -r '.selectVersion.min // "3.0.0"')
  overrideMax=$(echo "${elem}" | base64 --decode | jq -r '.selectVersion.max // "3.99.99"')
  if isVersionInRange "$scalaVersion" "$overrideMin" "$overrideMax"; then
    echo "Scala $scalaVersion matches version range <$overrideMin, $overrideMax>, would use revision $overrideRev instead of '$rev'"
    rev="$overrideRev"
    break
  fi
done

repoDir=$PWD/repo/$project
mkdir -p $repoDir
$scriptDir/checkout.sh "$repoUrl" "$rev" $repoDir
buildToolFile="build-tool.txt"

# Projects that need tags / full history at load time (dynver, JGit tag scans, git describe).
# Config: git.unshallow = true in projects-config.conf
if [[ "$(echo "${projectConfig}" | jq -r '.git.unshallow // false')" == "true" ]]; then
  echo "git.unshallow=true: fetching tags and unshallowing $repoDir"
  (
    cd "$repoDir"
    git fetch --tags --quiet 2>/dev/null || true
    git fetch --unshallow --quiet 2>/dev/null || true
    # Fallback when --unshallow is unavailable (matches checkout.sh / GitOps / dynver retry)
    git fetch --shallow-since=2021-05-13 --quiet 2>/dev/null || true
  )
fi

if [[ ! -z $extraLibraryDeps ]]; then
  echo "Would try to append extra library dependencies (best-effort, sbt/scala-cli only): ${extraLibraryDeps}"
fi

function applySourcePatches() {
  # Base64 is used to mitigate spliting json by whitespaces
  for elem in $(echo "${projectConfig}" | jq -r '.sourcePatches // [] | .[] | @base64'); do
    function field() {
      echo ${elem} | base64 --decode | jq -r "${1}"
    }
    replaceWith=$(echo "$(field '.replaceWith')" | sed "s/<SCALA_VERSION>/${scalaVersion}/")
    path=$(field '.path')
    pattern=$(field '.pattern')
    
    echo ""
    echo "Try apply source patch:"
    echo "Path:        $path"
    echo "Pattern:     $pattern"
    echo "Replacement: $replaceWith"
    if [[ "$(field '.selectVersion')" != "null" ]]; then
      scalaVersionMin=$(field '.selectVersion.min // "3.0.0"'  )
      scalaVersionMax=$(field '.selectVersion.max // "3.99.99"')
      if isVersionInRange $scalaVersion $scalaVersionMin $scalaVersionMax  ; then
        echo "Patch using $scalaVersion matches version range: <$scalaVersionMin, $scalaVersionMax>"
      else
        echo "Skip patch, $scalaVersion not matches version range: <$scalaVersionMin, $scalaVersionMax>"
        continue
      fi
    fi   

    (cd "$repoDir" && scala-cli run $scriptDir/shared/searchAndReplace.scala -- "${path}" "${pattern}" "${replaceWith}")
  done
}


sourceVersionSetting=""
function detectSourceVersion() {
  if [[ $isMigrating == true ]]; then
    return 0 # handled elsewhere
  fi

  local scalaBinaryVersion=`echo $scalaVersion | cut -d . -f 1,2`
  local scalaBinaryVersionMajor=`echo $scalaVersion | cut -d . -f 1`
  local scalaBinaryVersionMinor=`echo $scalaVersion | cut -d . -f 2`
  echo "Scala binary version found: $scalaBinaryVersion"

  sourceVersion=`echo $projectConfig | jq -r '.sourceVersion // ""'`
  sourceVersionSetting=""
  
  # No source version override
  if [[ "$sourceVersion" == "none" ]]; then
    echo "Would use project defined source version"
    return 0
  # Source version override
  elif [[ "$sourceVersion" =~ ^([0-9]+\.[0-9]+)(-migration)?$ ]]; then
    versionPart="${BASH_REMATCH[1]}"
    if isBinVersionGreaterThan "$versionPart" "$scalaBinaryVersion" ; then
      sourceVersionSetting="-source:$scalaBinaryVersion"
      echo "Explicit source version is greater then used Scala version, it would be ignored"
    else 
      echo "Using configured source version: $sourceVersion"
      sourceVersionSetting="REQUIRE:-source:$sourceVersion"
    fi
  elif [[ -z "$sourceVersion" ]]; then 
    echo "No configured source version" > /dev/null
  else
    echo "Configured version `$sourceVersion` is invalid, it would be ignored"
  fi
  
  if [[ -z "$sourceVersionSetting" ]]; then
    sourceVersion="$scalaBinaryVersion"
    if [[ "${scalaBinaryVersion}" == "3.3" ]]; then
      # Allow preconfigured source version for Scala 3.3 LTS, it typically might be either 3.0-migration or future
      sourceVersionSetting="-source:$sourceVersion"
    else
      sourceVersionSetting="REQUIRE:-source:$sourceVersion"
    fi
    echo "Implicitly using source version $sourceVersion"
  fi
}

function setupProjectConfig() {
  local baseConfig="$_projectConfig"
  if [[ -z "$baseConfig" || "$baseConfig" == "null" ]]; then
    baseConfig="{}"
  fi

  # Migration rewrite builds only need compile (+ -rewrite); force compile-only tests.
  # Builders also skip test execution and ignore doc/publish failures via
  # OPENCB_MIGRATING / communitybuild.migrating.
  projectConfig=$(echo "$baseConfig" | jq -c \
    --argjson executeTests $executeTests \
    --argjson isMigrating $isMigrating \
    --arg defaultTests "full" \
    --arg compileOnlyTests "compile-only" \
    '.tests = (
      (.tests // $defaultTests)
      | if ($isMigrating or ($executeTests | not)) then
          if . == "full" then $compileOnlyTests else . end
        else .
        end
    )')
}


isMigrating=false
function setupScalacOptions(){
  detectSourceVersion
  commonAppendScalacOptions="$sourceVersionSetting"
  commonRemoveScalacOptions="-deprecation,-feature,-Xfatal-warnings,-Werror,MATCH:.*-Wconf.*:e(rror)?"

  extraScalacOptions="$commonAppendScalacOptions"
  disabledScalacOptions="$_disabledScalacOption,$commonRemoveScalacOptions"; 
  if [[ $isMigrating == true ]]; then
    extraScalacOptions="-rewrite,$extraScalacOptions"
    disabledScalacOptions="-indent,-no-indent,-new-syntax,$disabledScalacOptions"
  else 
    # Apply extraScalacOptions passed as input only when compiling with target Scala version
    extraScalacOptions="$_extraScalacOptions,$extraScalacOptions"
    # Project-specific scalacOptions from the build config (e.g. -language:implicitConversions)
    local projectScalacOptions
    projectScalacOptions=$(echo "$projectConfig" | jq -r '(.scalacOptions // []) | join(",")')
    if [[ -n "$projectScalacOptions" ]]; then
      echo "Using project scalacOptions: $projectScalacOptions"
      extraScalacOptions="$extraScalacOptions,$projectScalacOptions"
    fi
    disabledScalacOptions="$disabledScalacOptions"
  fi

  echo "Would try to apply common scalacOption (best-effort, sbt/mill only):"
  echo "Append: $extraScalacOptions"
  echo "Remove: $disabledScalacOptions"
}

## Git utils
BuildPatchFile=$PWD/build.patch
function createBuildPatch() {
  (cd "$repoDir" && git diff > $BuildPatchFile) 
}
function revertBuildPatch() {
  # --alow-empty is might be missing in some git versions
  maybeAllowEmpty=""
  if git apply --help | grep 'allow-empty' > /dev/null ; then
    maybeAllowEmpty="--allow-empty"
  fi
  (cd "$repoDir" && git apply --reverse $BuildPatchFile --ignore-space-change --ignore-whitespace --recount -C 1 --reject $maybeAllowEmpty || true) 
}
function commitMigrationRewrite() {
  scalaSourceVersion=$1
  if [[ -z "$(cd "$repoDir" && git status --untracked-files=no --porcelain)" ]]; then
    echo "No migration rewrite changes found, would not commit"
  else 
    echo "Commit migration rewrites"
    (cd "$repoDir" && \
      git checkout -b "opencb/migrate-source-$scalaSourceVersion"
      git add -u . && \
      git commit -m "Apply Scala compiler rewrites using -source:$scalaSourceVersion-migration using Scala $scalaVersion"\
    ) 
  fi
}

function path_depth_from_root() {
  local root="$1" path="$2"
  local rel="${path#$root}"
  rel="${rel#/}"
  if [[ -z "$rel" ]]; then
    echo 0
    return
  fi
  # Count path segments: "sbt-indigo" -> 1, "a/b" -> 2
  local depth=1
  local rest="$rel"
  while [[ "$rest" == */* ]]; do
    depth=$((depth + 1))
    rest="${rest#*/}"
  done
  echo "$depth"
}

function is_mill_build_dir() {
  local dir="$1"
  # A mill launcher alone is not enough (repos may ship one beside an sbt build).
  [[ -f "$dir/build.mill" || -f "$dir/build.mill.scala" || -f "$dir/build.mill.yaml" || -f "$dir/build.sc" ]]
}

function is_sbt_build_dir() {
  local dir="$1"
  ls "$dir"/*.sbt 1>/dev/null 2>&1
}

function consider_build_dir() {
  local tool="$1" dir="$2" root="$3"
  local depth
  depth=$(path_depth_from_root "$root" "$dir")
  if (( depth < bestBuildDepth )); then
    bestBuildTool="$tool"
    bestBuildDir="$dir"
    bestBuildDepth=$depth
  elif (( depth == bestBuildDepth )) && [[ "$tool" == "sbt" && "$bestBuildTool" == "mill" ]]; then
    # Prefer sbt when both tools are present at the same depth.
    bestBuildTool="$tool"
    bestBuildDir="$dir"
  fi
}

function discover_build_layout() {
  local root="$1"
  bestBuildTool=""
  bestBuildDir=""
  bestBuildDepth=999999

  if is_mill_build_dir "$root"; then
    consider_build_dir mill "$root" "$root"
  fi
  if is_sbt_build_dir "$root"; then
    consider_build_dir sbt "$root" "$root"
  fi

  while IFS= read -r buildFile; do
    [[ -n "$buildFile" ]] || continue
    consider_build_dir mill "$(dirname "$buildFile")" "$root"
  done < <(
    find "$root" -mindepth 2 \
      \( -path "$root/.git/*" -o -path "*/target/*" \) -prune -o \
      \( -name 'build.mill' -o -name 'build.mill.scala' -o -name 'build.mill.yaml' -o -name 'build.sc' \) \
      -print 2>/dev/null
  )

  while IFS= read -r millScript; do
    [[ -n "$millScript" ]] || continue
    consider_build_dir mill "$(dirname "$millScript")" "$root"
  done < <(
    find "$root" -mindepth 2 -path "$root/.git/*" -prune -o -name 'mill' -type f -print 2>/dev/null
  )

  while IFS= read -r buildSbt; do
    [[ -n "$buildSbt" ]] || continue
    local dir
    dir=$(dirname "$buildSbt")
    # Require meta-build dir to avoid picking template or snippet build.sbt files.
    [[ -d "$dir/project" ]] || continue
    consider_build_dir sbt "$dir" "$root"
  done < <(
    find "$root" -mindepth 2 -path "$root/.git/*" -prune -o \
      -name 'build.sbt' ! -path '*/project/*' -print 2>/dev/null
  )

  if [[ -n "$bestBuildTool" ]]; then
    echo "$bestBuildTool|$bestBuildDir"
  fi
}

function runProjectPrepareScript() {
  local projectDir="$1"
  local prepareScript="${OPENCB_SCRIPT_DIR:?OPENCB_SCRIPT_DIR not defined}/prepare-scripts/${project}"
  if [[ -f "$prepareScript" ]]; then
    if [[ -x "$prepareScript" ]]; then
      echo "Execute project prepare script: ${prepareScript}"
      cat "$prepareScript"
      (
        export OPENCB_PROJECT_DIR="$projectDir"
        export OPENCB_SCALA_VERSION="$scalaVersion"
        cd "$projectDir"
        "$prepareScript"
      )
    else
      echo "Project prepare script is not executable: $prepareScript"
    fi
  else
    echo "No prepare script found for project $project"
  fi
}

function buildForScalaVersion(){
  scalaVersion=$1
  echo "----"
  echo "Preparing build for $scalaVersion"
  export OPENCB_MIGRATING=$isMigrating
  detectSourceVersion
  setupScalacOptions
  setupProjectConfig
  applySourcePatches
  # Run before build-tool discovery so scripts can disable a stub sbt/mill layout.
  runProjectPrepareScript "$repoDir"
  
  echo "----"
  echo "Starting build for $scalaVersion"
  echo "Execute tests: ${executeTests}"
  echo "Migrating: ${OPENCB_MIGRATING}"
  opencb_mark_build_started
  trap 'opencb_mark_build_failure' ERR

  buildDir="$repoDir"
  configuredBuildDir=$(echo "$projectConfig" | jq -r '.buildDir // ""')
  if [[ -n "$configuredBuildDir" ]]; then
    dir="$repoDir/${configuredBuildDir%/}"
    if is_sbt_build_dir "$dir"; then
      buildLayout="sbt|$dir"
    elif is_mill_build_dir "$dir"; then
      buildLayout="mill|$dir"
    else
      echo "Configured build-dir '$configuredBuildDir' contains no sbt or mill build"
      exit 1
    fi
    echo "Using configured build-dir: $configuredBuildDir"
  else
    buildLayout=$(discover_build_layout "$repoDir" || true)
  fi
  if [[ -n "$buildLayout" ]]; then
    buildTool=$(echo "$buildLayout" | cut -d'|' -f1)
    buildDir=$(echo "$buildLayout" | cut -d'|' -f2)
    if [[ "$buildDir" != "$repoDir" ]]; then
      echo "Build files found in subdirectory: ${buildDir#$repoDir/}"
    fi
  else
    buildTool=""
  fi

  # Mill
  if [[ "$buildTool" == "mill" ]]; then
    echo "Mill project found at $buildDir"
    echo "mill" > $buildToolFile
    $scriptDir/mill/prepare-project.sh "$project" "$buildDir" "$scalaVersion" "$projectConfig"
    createBuildPatch
    $scriptDir/mill/build.sh "$buildDir" "$scalaVersion" "$targets" "$mvnRepoUrl" "$projectConfig" "$extraScalacOptions" "$disabledScalacOptions"
    revertBuildPatch || echo "Failed to fully revery build patch"
  ## Sbt
  ## Apparently built.sbt is a valid build file name. Accept any .sbt file
  elif [[ "$buildTool" == "sbt" ]]; then
    echo "sbt project found at $buildDir"
    echo "sbt" > $buildToolFile
    $scriptDir/sbt/prepare-project.sh "$project" "$buildDir" "$scalaVersion" "$projectConfig"
    createBuildPatch
    $scriptDir/sbt/build.sh "$buildDir" "$scalaVersion" "$targets" "$mvnRepoUrl" "$projectConfig" "$extraScalacOptions" "$disabledScalacOptions" "$extraLibraryDeps"
    revertBuildPatch || echo "Failed to fully revery build patch"
  ## Scala-cli
  else
    echo "Not found sbt or mill build files, assuming scala-cli project"
    ls -l $repoDir/
    echo "scala-cli" > $buildToolFile
    export COURSIER_REPOSITORIES="central|sonatype:releases|$mvnRepoUrl"
    scala-cli config power true
    scala-cli bloop exit
    scala-cli clean $scriptDir/scala-cli/
    scala-cli clean $repoDir/
    opencb_run_retrying_rate_limits "$PWD/build.log" \
      scala-cli $scriptDir/scala-cli/build.scala -- "$repoDir" "$scalaVersion" "$projectConfig" "$mvnRepoUrl" "$extraLibraryDeps" "$extraScalacOptions"
  fi
  trap - ERR

}

# Find original Scala version used by project, it would be used to calculate cross scala versions
export OVERRIDEN_SCALA_VERSION=$(echo "$projectConfig" | jq -r '
  .. | objects |
  select(has("pattern") and has("replaceWith") and (.replaceWith | contains("<SCALA_VERSION>"))) |
  .pattern |
  capture("val .* = \"(?<version>[0-9]+\\.[0-9]+\\.[0-9]+)\"")? |
  .version // empty
')

if [[ -n "$OVERRIDEN_SCALA_VERSION" ]]; then
  echo "Would override fixed Scala version: $OVERRIDEN_SCALA_VERSION"
fi

for configuredMigrationVersion in $(echo "$projectConfig" | jq -r '.migrationVersions // [] | .[]'); do
  scalaBinaryVersion=`echo ${_scalaVersion} | cut -d . -f 1,2`
  migrationScalaVersion="${_scalaVersion}"
  migrationSourceVersion="${scalaBinaryVersion}"
  
  # Migration version can have two formats:
  # only binary version, like 3.7
  # or binary version with explicit Scala version to use, like 3.7+3.7.2 (which means use Scala 3.7.2 for migration)
  if [[ "$configuredMigrationVersion" =~ ^([0-9]+\.[0-9]+)\+([0-9]+\.[0-9]+\.[0-9]+.*)$ ]]; then
    # Format: binaryVersion+explicitScalaVersion (e.g., "3.7+3.7.2")
    migrationSourceVersion="${BASH_REMATCH[1]}"
    migrationScalaVersion="${BASH_REMATCH[2]}"
    echo "Using explicit Scala version for migration: $migrationScalaVersion for source version $migrationBinaryVersion"
  else
    # Format: only binary version (e.g., "3.7")
    migrationSourceVersion="$configuredMigrationVersion"
    migrationScalaVersion="${_scalaVersion}"
    # Scala 3.8 new stdlib and the implicit -> using change would break compilation at any -source version, requires prior migration to 3.7
    if isBinVersionInRange "$migrationSourceVersion" "3.0" "3.7" ; then
      migrationScalaVersion="3.7.4"
    fi
    echo "Using target Scala version for migration: $migrationScalaVersion"
  fi
  
  if isBinVersionGreaterThan "$migrationSourceVersion" "$scalaBinaryVersion" ; then
    echo "Skip migration using $migrationSourceVersion, binary version higher then target Scala version $scalaBinaryVersion"
  else 
    isMigrating=true
    executeTests=false

    sourceVersionSetting="REQUIRE:-source:$migrationSourceVersion-migration"
    echo "Migrating project for -source:$migrationSourceVersion using Scala $migrationScalaVersion"
    buildForScalaVersion "$migrationScalaVersion"
    commitMigrationRewrite $migrationSourceVersion
    executeTests=${_executeTests}
    isMigrating=false
  fi
done

buildForScalaVersion $_scalaVersion