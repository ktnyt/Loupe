"""Gate synthetic writes on the disposable API 35 emulator's MediaProvider."""

import re
import subprocess
import sys
import time


def snapshot(shell, disk, previous):
    volumes = ["external_primary"]
    if disk:
        rows = [line.split() for line in shell("sm", "list-volumes", "public").splitlines()]
        ids = [row[2] for row in rows if len(row) == 3 and row[:2] == [disk, "mounted"]]
        if len(ids) != 1 or not re.fullmatch(r"[0-9a-fA-F]{4}-[0-9a-fA-F]{4}", ids[0]):
            return None
        volumes.append(ids[0].lower())

    prepare = previous is None or previous[0] != volumes
    call = ("content", "call", "--uri", "content://media", "--method")
    # wait_for_idle also initiates picker sync. Keep it outside passive sampling.
    if prepare and shell(*call, "wait_for_idle") != "Result: null":
        return None
    generations = []
    for volume in volumes:
        # A null cursor also prints "No result found." Require a real aggregate row.
        if prepare and shell("content", "query", "--uri", f"content://media/{volume}/file",
                 "--projection", "'COUNT(_id)'", "--where", "0") != "Row: 0 COUNT(_id)=0":
            return None
        result = shell(*call, "get_generation", "--extra", "android.intent.extra.TEXT:s:" + volume)
        match = re.fullmatch(r"Result: Bundle\[\{android.intent.extra.INDEX=(\d+)\}\]", result)
        if not match:
            return None
        generations.append(int(match[1]))
    return volumes, generations


def wait_ready(adb, serial, disk, clock=time.monotonic, sleep=time.sleep):
    start = clock()
    deadline = start + 90

    def shell(*args):
        # Never forward provider errors, identifiers or raw device output to CI.
        command = [adb, "-s", serial, "shell", *args]
        return subprocess.run(command, check=True, capture_output=True,
                              timeout=max(0.01, deadline - clock())).stdout.decode(errors="replace").strip()

    stable_since = start
    previous = None
    changes = unavailable = 0
    ready = False
    while clock() < deadline:
        try:
            sample = snapshot(shell, disk, previous)
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
            sample = None
        now = clock()
        if sample is None:
            unavailable += 1
        elif sample != previous:
            changes += int(previous is not None)
            stable_since = now
        elif now - stable_since >= 3 and now < deadline:
            ready = True
            break
        previous = sample
        sleep(max(0, min(1, deadline - now)))
    print(f"loupe_media_ready ready={ready} virtual={bool(disk)} elapsed_ms={int((clock()-start)*1000)} "
          f"changes={changes} unavailable={unavailable}", flush=True)
    return ready


if __name__ == "__main__":
    sys.exit(0 if wait_ready(*sys.argv[1:]) else 1)
