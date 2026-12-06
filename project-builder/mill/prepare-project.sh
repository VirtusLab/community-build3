#!/usr/bin/env bash

set -e

if [ $# -ne 4 ]; then
  echo "Wrong number of script arguments, expected 4 $0 <projectName> <repo_dir> <scala_version> <project_config>, got $#: $@"
  exit 1
fi

projectName="$1"
repoDir="$2" # e.g. /tmp/shapeless
scalaVersion="$3" # e.g. 3.1.2-RC1
projectConfig="$4" 

export OPENCB_PROJECT_DIR=$repoDir
export OPENCB_SCALA_VERSION=$scalaVersion

scriptDir="$( cd "$( dirname "${BASH_SOURCE[0]}" )" &> /dev/null && pwd )"
source $scriptDir/../versions.sh

readonly MILL_1_0=1.0.4
readonly MILL_0_12=0.12.15
readonly MILL_0_11=0.11.13
readonly MILL_0_10=0.10.15
readonly MILL_0_9=0.9.12
readonly RESOLVE="resolve _"
readonly MILL_BUILD_SCALA=build.mill.scala
readonly MILL_BUILD=build.mill
readonly MILL_BUILD_YAML=build.mill.yaml
readonly TRIM_VALUE_SED="s/.*://; s/#.*//; s/['\"]//g; s/^[[:space:]]*//; s/[[:space:]]*$//"

cd $repoDir

javaVersion=$( echo "${projectConfig}" | jq -r '.java.version // "17"')
echo "${javaVersion}" > .mill-jvm-version
echo "" >> .mill-jvm-opts
echo "-Xmx7G" >> .mill-jvm-opts
echo "-Xms4G" >> .mill-jvm-opts

millBuildFile=
isMillYamlBuild=false
for rootBuildFile in "$MILL_BUILD" "$MILL_BUILD_SCALA" "./build.sc"; do
  if [[ -f $rootBuildFile ]]; then
    millBuildFile=$rootBuildFile
    if [[ $rootBuildFile == "$MILL_BUILD_SCALA" ]]; then
      echo "Replace $MILL_BUILD_SCALA with $MILL_BUILD"
      mv $MILL_BUILD_SCALA $MILL_BUILD
      millBuildFile="$MILL_BUILD"
    fi
    break 1
  fi
done
if [[ -z "$millBuildFile" && -f "$MILL_BUILD_YAML" ]]; then
  millBuildFile="$MILL_BUILD_YAML"
  isMillYamlBuild=true
  echo "Found declarative mill build file $MILL_BUILD_YAML"
fi
if [[ -z "$millBuildFile" ]]; then
  echo "Not found a valid mill build root file"
  exit 1
fi

millVersion=
if [ -f ".mill-version" ] ; then
  millVersion="$(tr '\r' '\n' < .mill-version | head -n 1 2> /dev/null)"
  echo "Found explicit mill version $millVersion in ./mill-version"
elif [ -f ".config/mill-version" ] ; then
  millVersion="$(tr '\r' '\n' < .config/mill-version | head -n 1 2> /dev/null)"
  echo "Found explicit mill version $millVersion in .config/mill-version"
elif [[ "$isMillYamlBuild" == true ]]; then
  millVersion="$(grep -E "mill-version:" "${millBuildFile}" | head -n 1 | sed -E "$TRIM_VALUE_SED")"
  if [[ -n $millVersion ]]; then
    echo "Found explicit mill version $millVersion in $MILL_BUILD_YAML"
  fi
elif [ -n "${millBuildFile}" ] ; then
  millVersion="$(cat ${millBuildFile} | grep '//[|]  *mill-version:  *' | sed 's;//|  *mill-version:  *;;')"
  if [[ -n $millVersion ]]; then
    echo "Found explicit mill version $millVersion in build directive"
  fi
fi

if [[ -z "$millVersion" ]]; then
  echo "No .mill-version file found, detecting compatible mill version"
  millRunner=""
  if [[ -f ./mill ]];then
    millRunner="./mill"
  elif [[ -f ./millw ]]; then
    millRunner="./millw"
  fi
  if [[ -n "$millRunner" ]]; then 
    echo "Found mill runner script, trying to resolve version"
    millVersion=`$millRunner --no-server -v $RESOLVE | grep -E "Mill.*version" | grep -E -o "([0-9]+\.[0-9]+\.[0-9]+)" || echo ""`
    if [[ -z "$millVersion" ]]; then
      # AI suggested workaround for non-portable grep
      millVersion=`$millRunner --no-server -v $RESOLVE | awk '/Mill Build Tool version/ { for (i=1; i<=NF; i++) if ($i ~ /^[0-9]+\.[0-9]+\.[0-9]+$/) print $i }' || echo ""`
    fi
  fi
  if [[ "$millVersion" == "" ]]; then
    echo "Trying one of predefiend mill versions"
    for v in $MILL_1_0 $MILL_0_12 $MILL_0_11 $MILL_0_10 $MILL_0_9; do
      if `MILL_VERSION=$v ${scriptDir}/millw $RESOLVE > /dev/null 2>/dev/null`; then
        echo "Successfully applied build using mill $v"
        millVersion=$v
        break
      else 
        echo "Failed to apply build using mill $v"
      fi
    done 
  fi
  if [[ -z "$millVersion" ]];then
    echo "Failed to resolve compatible mill version, abort"
    exit 1
  fi
  # Force found version in build
  echo $millVersion > .mill-version
fi # detect version

forceMillVersionUpgrade() {
  local minMillVersion=$1
  echo "Force upgrade of millVersion $millVersion to $minMillVersion"
  millVersion=$minMillVersion
  echo $millVersion > .mill-version
  return 0
}

# Scala 3.8 new stdlib adjustements
scalaBinaryVersion=`echo ${scalaVersion} | cut -d . -f 1,2`
if isBinVersionGreaterOrEqual "$scalaBinaryVersion" "3.8" ; then
  if isBinVersionGreaterOrEqual "$millVersion" "1.1"; then
    echo "No mill version upgrade needed, using $millVersion"
    # no-op
  elif isVersionInRange "$millVersion" "1.0.0" "1.0.5"; then
    forceMillVersionUpgrade 1.0.6
  elif isVersionInRange "$millVersion" 0.12.0 0.12.15; then
    forceMillVersionUpgrade 0.12.16
  elif isVersionInRange "$millVersion" 0.11.0 0.11.12; then
    forceMillVersionUpgrade $MILL_0_11
  elif isVersionInRange "$millVersion" 0.10.0 0.10.14; then
    forceMillVersionUpgrade $MILL_0_10
  elif isVersionInRange "$millVersion" 0.9.0 0.9.11; then
    forceMillVersionUpgrade $MILL_0_9
  fi
fi

millBinaryVersion=`echo $millVersion | cut -d . -f 1,2`
echo "Detected mill version=$millVersion, binary version: $millBinaryVersion"
millBinaryVersionMajor=`echo $millVersion | cut -d . -f 1`
millBinaryVersionMinor=`echo $millVersion | cut -d . -f 2`
# 0.9 is the minimal verified supported version
# 0.13 does not exit yet
if [[ "$millBinaryVersionMajor" -eq "0" && ( "$millBinaryVersionMinor" -lt "9" || "$millBinaryVersionMinor" -gt "12" ) ]]; then 
  echo "Unsupported mill version"
  exit 1
fi

if [[ "$millBinaryVersionMajor" -gt "1" ]]; then 
  echo "Unsupported mill version"
  exit 1
fi

if [[ "$isMillYamlBuild" == true ]]; then
  if ! isVersionGreaterOrEqual "$millBinaryVersion" "1.1"; then
    echo "Declarative $MILL_BUILD_YAML requires Mill 1.1 or later (found $millVersion)"
    exit 1
  fi
fi


# Rename build.sc to build.scala - Scalafix does ignore .sc files
# Use scala 3 dialect to allow for top level defs
adaptedFiles=()
if [[ "$isMillYamlBuild" == true ]]; then
  while IFS= read -r -d '' f; do
    adaptedFiles+=("$f")
  done < <(find . -path "./out" -prune -o -type f -name "*.mill.yaml" -print0)
else
  adaptedFiles=( $millBuildFile )
fi
millBuildDirectory=
if [[ -d "./mill-build/src" ]]; then
  if isVersionGreaterOrEqual "$millBinaryVersion" 1.0 ; then
    millBuildDirectory="./mill-build/src"
  fi
elif [[ -d "./project" ]]; then
   millBuildDirectory="./project"
fi
if [[ -z "$millBuildDirectory" ]]; then
  echo "No mill build directory found"
else
  for file in `find $millBuildDirectory -type f -name "*.mill.scala"`; do
    echo "Strip .scala suffix from $file"
    mv $file "${file%.scala}"
  done
  adaptedFiles+=(`find $millBuildDirectory -type f -name "*.mill"`)
  adaptedFiles+=(`find $millBuildDirectory -type f -name "*.sc"`)
  adaptedFiles+=(`find $millBuildDirectory -type f -name "*.scala"`)
fi
# Mill 1.x multi-file builds define modules in package.mill files of subdirectories. Skip nested
# standalone builds (directories with their own build.mill, eg. examples or test fixtures)
if isVersionGreaterOrEqual "$millBinaryVersion" 1.0 && [[ "$isMillYamlBuild" != true ]]; then
  while IFS= read -r -d '' f; do
    dir=$(dirname "$f")
    nestedBuild=false
    while [[ "$dir" != "." && "$dir" != "/" ]]; do
      if [[ -f "$dir/build.mill" || -f "$dir/build.mill.yaml" ]]; then nestedBuild=true; break; fi
      dir=$(dirname "$dir")
    done
    alreadyAdded=false
    for added in "${adaptedFiles[@]}"; do
      [[ "$(realpath "$added")" == "$(realpath "$f")" ]] && alreadyAdded=true
    done
    if [[ "$nestedBuild" == false && "$alreadyAdded" == false ]]; then
      adaptedFiles+=("$f")
    fi
  done < <(find . \( -path ./out -o -path ./mill-build -o -path ./.git -o -path ./libs \) -prune -o -type f -name "package.mill" -print0)
fi
# Mill itself keeps extra modules under ./libs (outside mill-build/src); adapt those too, but skip
# test fixtures which are not part of the meta-build graph.
if [[ -d "./libs" ]]; then
  while IFS= read -r -d '' f; do
    adaptedFiles+=("$f")
  done < <(find ./libs -type f \( -name "*.mill" -o -name "*.sc" \) ! -path "*/test/*" -print0)
fi
if [[ "$isMillYamlBuild" == true ]]; then
  for buildFile in "${adaptedFiles[@]}"; do
    isRootYamlBuild=false
    if [[ "$(realpath "$buildFile")" == "$(realpath "$millBuildFile")" ]]; then
      isRootYamlBuild=true
    fi
    echo "Adapt declarative mill config $buildFile (root=${isRootYamlBuild})"
    scala-cli "$scriptDir/adaptBuildMillYaml.scala" -- "$buildFile" "$scalaVersion" "$isRootYamlBuild"
  done
fi

for buildFile in "${adaptedFiles[@]}"; do 
  if [[ "$isMillYamlBuild" == true ]]; then
    continue
  fi
  isMainBuildFile=false
  if [[ "$buildFile" == "$millBuildFile" ]]; then
    isMainBuildFile=true
  fi
  
  echo "Apply scalafix rules to $buildFile"
  scalaFile="${buildFile}.scala"
  cp $buildFile $scalaFile
  scalafix \
    --rules file:${scriptDir}/scalafix/rules/src/main/scala/fix/Scala3CommunityBuildMillAdapter.scala \
    --files $scalaFile \
    --stdout \
    --syntactic \
    --settings.Scala3CommunityBuildMillAdapter.targetScalaVersion "$scalaVersion" \
    --settings.Scala3CommunityBuildMillAdapter.millBinaryVersion "$millBinaryVersion" \
    --settings.Scala3CommunityBuildMillAdapter.isMainBuildFile "$isMainBuildFile" \
    --scala-version 3.1.0 > ${buildFile}.adapted \
    && mv ${buildFile}.adapted $buildFile \
    || (echo "Failed to adapt $buildFile, ignoring changes"; cat ${buildFile}.adapted; rm -f ${buildFile}.adapted) 
  rm $scalaFile
done

# For portability between MacOS and Linux
relpath() {
    from=$(cd "$1" && pwd -P)   # -P: follow symlinks, get physical path
    to=$(cd "$2" && pwd -P)

    IFS='/' read -ra fparts <<< "$from"
    IFS='/' read -ra tparts <<< "$to"

    # Find common prefix length
    common_idx=0
    for ((i=0; i<${#fparts[@]} && i<${#tparts[@]}; i++)); do
        [[ "${fparts[i]}" == "${tparts[i]}" ]] || break
        ((common_idx++))
    done

    # How many “..” needed
    up=$(( ${#fparts[@]} - common_idx ))
    for ((i=0; i<up; i++)); do
        rel+=('../')
    done

    # Descend into the remainder of TO
    for ((i=common_idx; i<${#tparts[@]}; i++)); do
        rel+="${tparts[i]}"
        [[ $i -lt $(( ${#tparts[@]} - 1 )) ]] && rel+='/'
    done

    printf '%s\n' "${rel:-.}"
}

if [[ millBinaryVersionMajor -eq 0 ]]; then
  for f in "${adaptedFiles[@]}"; do
    dir="$(dirname $(realpath "$f"))"
    extension="${f##*.}"
    cp $scriptDir/MillCommunityBuild.sc ${dir}/MillCommunityBuild.$extension
    cp $scriptDir/compat/$millBinaryVersion.sc ${dir}/MillVersionCompat.$extension

    if [[ "$extension" == "sc" ]]; then
      # Compat for Mill 0.11+ sources
      cp $scriptDir/../shared/CommunityBuildCore.scala ${dir}/CommunityBuildCore.$extension
      for fileCopy in ${dir}/CommunityBuildCore.$extension ${dir}/MillCommunityBuild.$extension ${dir}/MillVersionCompat.sc; do
        scala-cli $scriptDir/../shared/searchAndReplace.scala -- $fileCopy "package build\n" "" 2> /dev/null
        scala-cli $scriptDir/../shared/searchAndReplace.scala -- $fileCopy "import CommunityBuildCore." "import \$file.CommunityBuildCore, CommunityBuildCore." 2> /dev/null
        scala-cli $scriptDir/../shared/searchAndReplace.scala -- $fileCopy "import MillVersionCompat." "import \$file.MillVersionCompat, MillVersionCompat." 2> /dev/null
      done
    else
      # Compat for Mill 0.12+ sources
      dirPackage="$(relpath "" "$dir")"
      dirPackage="${dirPackage/#\./}"          # drop leading "."  ( -> "" or "project/foo")
      dirPackage="${dirPackage//\//.}"         # "/" → "."         ( -> "" or "project.foo")
      pkg="build"
      if [[ -n "$dirPackage" ]]; then
        pkg+=".${dirPackage}"
      fi
      echo "package $pkg" | cat - $scriptDir/../shared/CommunityBuildCore.scala > ${dir}/CommunityBuildCore.$extension 
      for fileCopy in ${dir}/MillCommunityBuild.$extension ${dir}/MillVersionCompat.$extension; do
        scala-cli $scriptDir/../shared/searchAndReplace.scala -- $fileCopy "package build" "package $pkg" 2> /dev/null
      done
    fi

  done
elif [[ millBinaryVersionMajor -eq 1 ]]; then 
    dir="."
    millBuildDir=$dir/mill-build/src/millbuild
    rootMillBuild=$dir/mill-build/build.mill
    mkdir -p $millBuildDir
    cp $scriptDir/MillCommunityBuild.scala $millBuildDir
    if [[ "$isMillYamlBuild" == true ]]; then
      cp $scriptDir/MillCommunityBuildYamlModule.scala $millBuildDir
    fi
    echo "package millbuild" | cat - $scriptDir/../shared/CommunityBuildCore.scala > ${millBuildDir}/CommunityBuildCore.scala 
    # Count .mill files, but ignore out directory - it might be left from previous build
    if [[ ! -f $rootMillBuild ]] ; then
      millFileCount=$(find "$dir" -path "$dir/out" -prune -o -type f -name "*.mill" -print | wc -l)
      if [[ "$isMillYamlBuild" == true ]] || [[ $millBinaryVersionMinor -eq 0 ]] || [[ $millFileCount -gt 1 ]]; then 
        cat > $rootMillBuild <<'EOF'
package build

object `package` extends mill.meta.MillBuildRootModule {}
EOF
      fi
    fi # root mill build file not found
else
  echo "Unsupport mill binary version $millBinaryVersion"
  exit 1
fi
