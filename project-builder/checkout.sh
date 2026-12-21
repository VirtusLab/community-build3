#!/usr/bin/env bash
set -e

if [ $# -ne 3 ]; then
  echo "Wrong number of script arguments"
  exit 1
fi

repo="$1" # e.g. https://github.com/scala/scala3.git
rev="$2" # e.g. 1.0.2
repoDir="$3" # e.g. repo

echo '##################################'
echo Clonning $repo into $repoDir using revision $rev
echo '##################################'

rm -rf "$repoDir" || (sleep 1 && rm -rf "$repoDir") || true
branch=""
if [ -n "$rev" ]; then
  branch="-b $rev"
fi

depth=""
if [ -n "$OPENCB_GIT_DEPTH" ]; then
  depth="--depth=$OPENCB_GIT_DEPTH"
fi

function updateSubmodules() {
  if ! git submodule update --init --recursive; then
    echo "Submodule update via SSH failed, retrying with HTTPS remap..." >&2

    # Set global git config to rewrite SSH URLs to HTTPS
    git config --global url."https://github.com/".insteadOf "git@github.com:"
    
    # Also directly rewrite .gitmodules file in case insteadOf doesn't apply
    if [ -f .gitmodules ]; then
      # Also handles SSH host aliases from ~/.ssh/config, eg. git@github-myorg-repo:myorg/repo.git
      sed -i -E 's#git@github[A-Za-z0-9_.-]*:#https://github.com/#g' .gitmodules
      git submodule sync --recursive
    fi

    if ! git submodule update --init --recursive; then
      # Eg. private submodules used only for docs or tooling, the build might not need them
      echo "Warning: failed to initialize some of the git submodules, continuing without them" >&2
    fi
  fi
}

# `git clone -b` accepts only branches and tags, commit SHAs need to be fetched explicitly
if [[ "$rev" =~ ^[0-9a-fA-F]{40}$ ]]; then
  git clone --quiet --no-checkout "$repo" "$repoDir" $depth
  cd "$repoDir"
  if ! git fetch --quiet $depth origin "$rev"; then
    # Some servers refuse fetching unadvertised commits, fall back to a fuller history
    git fetch --quiet --shallow-since=2021-05-13 origin || git fetch --quiet --unshallow origin || true
  fi
  git checkout --quiet "$rev"
  updateSubmodules
elif ! git clone --quiet --recurse-submodules "$repo" "$repoDir" $branch $depth; then
  echo "Initial clone with submodules failed, retrying with fallbacks..."

  # Clean up any partial clone from the failed attempt
  rm -rf "$repoDir" || true

  git clone --quiet "$repo" "$repoDir" $branch
  cd $repoDir
  git fetch --shallow-since=2021-05-13 || true
  git fetch --tags || true
  
  if [ -n "$rev" ]; then 
    git checkout "$rev"
  fi
  
  updateSubmodules
fi
