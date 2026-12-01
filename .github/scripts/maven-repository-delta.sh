#!/usr/bin/env bash
# Packs the files that a job wrote to the local Maven repository since the marker file was
# created, right after the repository was restored. The save-maven-cache job of
# integration-tests.yml merges the archives of every job into the next cache.
#
# Usage: maven-repository-delta.sh <marker file> <archive>
set -euo pipefail

marker=$1
archive=$2
list=$(mktemp)

cd "${HOME}/.m2/repository"
# Compare the inode change time: Maven Resolver gives downloaded files the Last-Modified time of
# the remote repository, which is usually older than the marker.
# Leave out Forage's own SNAPSHOTs, which every run builds, and the markers of failed downloads,
# which would make Maven skip those artifacts until the update interval elapses.
find . -type f -cnewer "${marker}" \
  ! -path './io/kaoto/*' \
  ! -name '*.lastUpdated' > "${list}"
echo "$(wc -l < "${list}") new or changed files in the local Maven repository"
tar -czf "${archive}" -T "${list}"
