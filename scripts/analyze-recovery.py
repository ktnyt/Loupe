#!/usr/bin/env python3
"""Read a local recovery snapshot. Only --candidates writes private identifiers.

A candidate is a metadata match for further investigation. Even an expected_sha
requires checking the current bytes and binding before any recovery decision.
"""

import argparse
from collections import Counter, defaultdict
import hashlib
import json
import os
import re
from urllib.parse import unquote, urlsplit
import zipfile


def digest(key):
    return hashlib.sha256(key.encode("utf-8")).hexdigest()


def rows(snapshot, name):
    member = name + ".jsonl"
    if snapshot.namelist().count(member) != 1:
        raise ValueError("missing or duplicate member")
    with snapshot.open(member) as stream:
        for line in stream:
            yield json.loads(line.decode("utf-8"))


def media_id(uri):
    match = re.fullmatch(r"content://media/([^/]+)/(?:file|images/media)/([0-9]+)", uri or "")
    if not match:
        return None
    volume, number = match.groups()
    return ("external_primary" if volume == "external" else volume, number)


def receipt_evidence(old, photo, by_path, by_target, ledger):
    """Reject conflicting receipts. Legacy pins cannot prove a committed import alone."""
    uri = old.get("move_uri")
    target = media_id(uri)
    path = urlsplit(photo["path"])
    if not target or path.scheme != "storage" or path.netloc != target[0]:
        return None
    relative = unquote(path.path[1:])
    if not relative.startswith("Pictures/CameraSync/"):
        return None
    receipts = by_path.get(path.netloc + ":" + relative, [])
    if len(receipts) != 1:
        return None
    receipt = receipts[0]
    dest = receipt["target_uri"]
    sha = receipt.get("sha")
    if (media_id(dest) != target or len(by_target[target]) != 1
            or receipt.get("bytes") != photo["size"]
            or not re.fullmatch("[0-9a-f]{64}", sha or "")):
        return None
    version = old["media_version"]
    if not version.startswith("staged-birth\n" + dest + "\n"):
        return None
    pin = receipt.get("target_pin")
    if isinstance(pin, str):
        pin = json.loads(pin)
    if not pin or pin.get("volume") != path.netloc or not pin.get("epoch"):
        return None
    if version != f"staged-birth\n{dest}\n{pin['epoch']}\n{pin.get('added')}":
        return None
    entries = ledger.get(target, [])
    if entries and (len(entries) != 1 or entries[0]["dest_uri"] != dest
                    or entries[0]["stored_bytes"] != photo["size"]
                    or entries[0]["stored_sha"] != sha):
        return None
    return sha


def analyze(snapshot):
    selections = {row["digest"] for row in rows(snapshot, "selections")}
    history = {digest(row["archive_key"]) for row in rows(snapshot, "history")}
    photos = defaultdict(list)
    visible = Counter()
    for photo in rows(snapshot, "photos"):
        photos[photo["path"]].append(photo)
        visible[digest(photo["archive_key"])] += 1
    missing = (selections | history) - visible.keys()
    old_rows = defaultdict(list)
    owners = defaultdict(set)
    for row in rows(snapshot, "local"):
        key = digest(row["archive_key"])
        if key in missing:
            old_rows[key].append(row)
            owners[row["location"].partition("\n")[0]].add(key)
    by_path = defaultdict(list)
    by_target = defaultdict(list)
    receipts = set()
    for row in rows(snapshot, "aliases"):
        # A single move may have several source URIs from different SAF grants.
        identity = tuple(row.get(k) for k in ("target_uri", "target_path", "bytes", "sha"))
        identity += (json.dumps(row.get("target_pin"), sort_keys=True),)
        if identity in receipts:
            continue
        receipts.add(identity)
        by_path[row.get("target_path")].append(row)
        by_target[media_id(row["target_uri"])].append(row)
    ledger = defaultdict(list)
    for row in rows(snapshot, "contents"):
        ledger[media_id(row["dest_uri"])].append(row)

    candidates = {}
    outcomes = {}
    for key in sorted(missing):
        possible = []
        for old in old_rows[key]:
            path, _, stamp = old["location"].partition("\n")
            match = re.fullmatch(r"([0-9]+):(-?[0-9]+)", stamp)
            if match and int(match[1]) > 0:
                for photo in photos.get(path, []):
                    if photo["size"] == int(match[1]):
                        possible.append((old, photo, int(match[2])))
        if not possible:
            outcomes[key] = "no_evidence"
            continue
        old, photo, modified = possible[0]
        path = photo["path"]
        current = photo["archive_key"]
        if (len(possible) != 1 or len(old_rows[key]) != 1 or len(owners[path]) != 1
                or len(photos[path]) != 1 or visible[digest(current)] != 1):
            outcomes[key] = "ambiguous"
            continue
        same = modified == photo["modified"]
        outcomes[key] = "same_modified" if same else "changed_modified"
        candidates[key] = dict(
            digest=key, uri=photo["uri"], path=path, current_key=current,
            bytes=photo["size"], old_key=old["archive_key"], selected=key in selections,
            history=key in history, same_modified=same,
            expected_sha=receipt_evidence(old, photo, by_path, by_target, ledger),
        )

    def counts(keys):
        absent = keys - visible.keys()
        categories = Counter(outcomes[key] for key in absent)
        return dict(total=len(keys), matched=len(keys) - len(absent), missing=len(absent),
                    same_modified=categories["same_modified"],
                    changed_modified=categories["changed_modified"],
                    ambiguous=categories["ambiguous"], no_evidence=categories["no_evidence"],
                    with_expected_sha=sum(bool(candidates.get(k, {}).get("expected_sha"))
                                          for k in absent))

    return {"selections": counts(selections), "history": counts(history)}, candidates.values()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("snapshot", help="local ZIP containing six UTF-8 JSONL tables")
    parser.add_argument("--candidates", help="new private JSONL file, local use only")
    args = parser.parse_args()
    try:
        with zipfile.ZipFile(args.snapshot) as snapshot:
            report, candidates = analyze(snapshot)
        if args.candidates:
            fd = os.open(args.candidates, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
            with os.fdopen(fd, "w", encoding="utf-8") as output:
                for candidate in candidates:
                    print(json.dumps(candidate), file=output)
    except (OSError, ValueError, TypeError, KeyError, AttributeError, zipfile.BadZipFile):
        parser.error("cannot read snapshot or exclusively create candidate output")
    print(json.dumps(report, sort_keys=True))


if __name__ == "__main__":
    main()
