#!/usr/bin/env bash
set -euo pipefail

url=${1:?}
ref=${2:?}
dest=${3:?}

if [[ $ref =~ ^[0-9a-f]{40}$ ]]; then
  refspec=$ref
else
  # PostgreSQL's configure reads the local tag with git describe --exact-match.
  tag="refs/tags/$ref"
  git check-ref-format "$tag"
  refspec="$tag:$tag"
fi

git init "$dest"
git -C "$dest" fetch --depth=1 --no-tags "$url" "$refspec"
git -C "$dest" checkout --detach FETCH_HEAD
