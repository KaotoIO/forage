#!/usr/bin/env bash
# Deletes the Maven repository caches of this branch and OS that are older than the one this
# run saved, so the branch keeps one cache within the repository's 10 GB cache budget.
# Does nothing unless the new cache is listed. Needs a token that can delete caches
# (actions: write); without one, GitHub evicts the old caches instead.
#
# Usage: delete-older-maven-caches.sh <key of the cache this run saved>
set -euo pipefail

current=$1
list=(gh cache list --repo "${GITHUB_REPOSITORY}" --ref "${GITHUB_REF}" --key "maven-${RUNNER_OS}-" --limit 100 --json "id,key,createdAt")

created=$("${list[@]}" --jq ".[] | select(.key == \"${current}\") | .createdAt")
if [ -z "${created}" ]; then
  echo "The cache ${current} is not listed: keeping the older caches"
  exit 0
fi
"${list[@]}" --jq ".[] | select(.createdAt < \"${created}\") | .id" | while read -r id; do
  echo "Deleting cache ${id}"
  gh cache delete "${id}" --repo "${GITHUB_REPOSITORY}"
done
