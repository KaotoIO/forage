#!/usr/bin/env python3
"""Merges the archives written by maven-repository-delta.sh into a local Maven repository.

Usage: merge-maven-repository-deltas.py <directory with m2-delta.tgz archives> <repository>

Artifacts are copied as they are. The two files that several jobs can write for the same
directory are merged instead of replaced, so that no job loses what another one recorded:
_remote.repositories (which remote repository each artifact file came from) and
resolver-status.properties (when metadata was last checked: the newest check of each file,
without the failed ones).
"""

import sys
import tarfile
from pathlib import Path, PurePosixPath

MERGED = {"_remote.repositories", "resolver-status.properties"}


def entries(text):
    """Splits a properties-like file into its comment lines and its key=value entries."""
    comments, values = [], {}
    for line in text.splitlines():
        if not line.strip():
            continue
        if line.startswith("#"):
            comments.append(line)
        else:
            key, _, value = line.partition("=")
            values[key] = value
    return comments, values


def checks(values):
    """Groups resolver-status.properties entries by transfer: {"<file>": {"lastUpdated": .., "error": ..}}."""
    groups = {}
    for key, value in values.items():
        transfer, _, field = key.rpartition(".")
        groups.setdefault(transfer, {})[field] = value
    return groups


def last_updated(check):
    try:
        return int(check.get("lastUpdated", "0"))
    except ValueError:
        return 0


def merge_resolver_status(values, new_values):
    """Keeps the newest check of each transfer, without the failed ones."""
    merged = checks(values)
    for transfer, check in checks(new_values).items():
        if transfer not in merged or last_updated(check) >= last_updated(merged[transfer]):
            merged[transfer] = check
    return {
        f"{transfer}.{field}": value
        for transfer, check in merged.items()
        for field, value in check.items()
        # A failed check would make Maven skip the metadata until the update interval elapses
        if not (field == "error" and value)
    }


def merge(target, data):
    old_comments, values = entries(target.read_text()) if target.exists() else ([], {})
    new_comments, new_values = entries(data.decode())
    if target.name == "resolver-status.properties":
        values = merge_resolver_status(values, new_values)
    else:
        values.update(new_values)
    comments = old_comments or new_comments
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text("".join(f"{line}\n" for line in comments) + "".join(f"{k}={v}\n" for k, v in values.items()))


def main(deltas, repository):
    archives = sorted(Path(deltas).rglob("m2-delta.tgz"))
    print(f"Merging {len(archives)} archives into {repository}")
    for archive in archives:
        with tarfile.open(archive) as tar:
            for member in tar.getmembers():
                name = PurePosixPath(member.name)
                if not member.isfile() or name.is_absolute() or ".." in name.parts:
                    continue
                target = Path(repository, *name.parts)
                data = tar.extractfile(member).read()
                if name.name in MERGED:
                    merge(target, data)
                else:
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_bytes(data)


if __name__ == "__main__":
    main(*sys.argv[1:3])
