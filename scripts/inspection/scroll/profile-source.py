#!/usr/bin/env python3
"""Check Git inputs and snapshot the regular blobs of the inspection profile."""

from pathlib import Path, PurePosixPath
import re
import subprocess
import sys

PROFILE = "scripts/inspection/scroll"
OBJECT_ID = re.compile(r"[a-f0-9]{40}")


def git(repo, *args):
    return subprocess.check_output(["git", "-C", str(repo), *args])


def check_product_index(checkout):
    # With -v, skip-worktree entries use S and assume-unchanged entries use lowercase tags.
    # Use NUL termination so path bytes cannot be mistaken for a status prefix.
    for entry in git(checkout, "ls-files", "-v", "-z").split(b"\0"):
        tag = entry[:1]
        if tag == b"S" or tag.islower():
            raise ValueError("Product index contains assume-unchanged or skip-worktree entries")


def check_profile(profile):
    root = Path(git(profile, "rev-parse", "--show-toplevel").decode().strip()).resolve()
    if profile != root / PROFILE or profile != profile.resolve():
        raise ValueError("Wrong build profile directory")
    status = git(root, "status", "--porcelain", "-z", "--untracked-files=all",
                 "--ignored=matching", "--", PROFILE)
    if status:
        raise ValueError("Profile contains changed, untracked, or ignored files")
    oid = git(root, "rev-parse", f"HEAD:{PROFILE}").decode().strip()
    if not OBJECT_ID.fullmatch(oid) or git(root, "cat-file", "-t", oid).strip() != b"tree":
        raise ValueError("Profile is not a Git tree")

    files = {}
    for entry in git(root, "ls-tree", "-r", "-z", oid).split(b"\0"):
        if not entry:
            continue
        stat, name = entry.split(b"\t", 1)
        mode, kind, blob = stat.decode("ascii").split()
        relative = PurePosixPath(name.decode("utf-8"))
        if (relative.is_absolute() or not relative.parts or ".." in relative.parts
                or relative.as_posix() != name.decode("utf-8")
                or mode not in {"100644", "100755"} or kind != "blob"):
            raise ValueError("Profile has a symbolic link, gitlink, or invalid tracked path")
        path = profile.joinpath(*relative.parts)
        data = git(root, "cat-file", "blob", blob)
        if (path != path.resolve() or not path.is_file() or path.read_bytes() != data
                or bool(path.stat().st_mode & 0o100) != (mode == "100755")):
            raise ValueError("Profile working file does not match its Git blob")
        files[relative] = (data, mode)

    # Include ignored and assume-unchanged entries, independently of Git status/configuration.
    actual = set()
    for path in profile.rglob("*"):
        if path.is_symlink() or not (path.is_file() or path.is_dir()):
            raise ValueError("Profile contains a link or invalid working path")
        if path.is_file():
            actual.add(PurePosixPath(path.relative_to(profile).as_posix()))
    if not files or actual != files.keys():
        raise ValueError("Profile working files do not match its Git tree")
    return oid, files


def main():
    if len(sys.argv) == 3 and sys.argv[1] == "check-product-index":
        check_product_index(Path(sys.argv[2]))
        return
    operation, profile, argument = sys.argv[1:]
    oid, files = check_profile(Path(profile).absolute())
    if operation == "capture":
        snapshot = Path(argument)
        snapshot.mkdir(mode=0o700)
        for relative, (data, mode) in files.items():
            path = snapshot.joinpath(*relative.parts)
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
            path.chmod(0o700 if mode == "100755" else 0o600)
    elif operation == "verify":
        if oid != argument:
            raise ValueError("Profile Git tree changed during the build")
    else:
        raise ValueError("Expected capture or verify")
    print(oid)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        sys.exit(f"Owned-media preflight profile verification failed: {error}")
