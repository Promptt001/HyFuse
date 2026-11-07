#!/usr/bin/env python3
"""Regenerate P-11 against the true post-P-12 baseline (2026-11-02).

Why this exists: the 2026-10-25 regeneration diffed the post-P-10 tree against
the post-P-12 work tree, so the two files P-12 also touches came out reversed
(EventBuffer's oxygen payload and run_suites.sh's T37 registration appeared as
deletions). Applying that patch silently reverted P-12's payload half.

Usage: mkdiff_p11_fix.py <base-tree> <work-tree> <out.patch> <header.txt>
<base-tree> must be the post-P-12 tree WITHOUT P-11; for the 2026-11-02 run it
was .work/backups/pre-p11-<stamp>.tar.gz unpacked, plus T36FixTest.java absent.
Only the six P-11 files are considered.
"""
import os
import subprocess
import sys

FILES = [
    "src/client/java/com/hyfuse/bridge/dispatch/JsonKit.java",
    "src/client/java/com/hyfuse/bridge/dispatch/QueueLegs.java",
    "src/client/java/com/hyfuse/bridge/sense/EventBuffer.java",
    "src/client/java/com/hyfuse/bridge/sense/DeathMemory.java",
    "tools/mcp_smoke/T36FixTest.java",
    "tools/mcp_smoke/run_suites.sh",
]

BASE, WORK, OUT, HEADER = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4]

with open(HEADER, encoding="utf-8") as fh:
    header = fh.read().rstrip("\n") + "\n"

parts = []
for rel in FILES:
    full = os.path.join(WORK, rel)
    orig = os.path.join(BASE, rel)
    if not os.path.exists(full):
        sys.exit("missing in work tree: " + rel)
    if os.path.exists(orig) and open(orig, "rb").read() == open(full, "rb").read():
        print("unchanged:", rel)
        continue
    r = subprocess.run(
        ["diff", "-u", "--label", "a/" + rel, "--label", "b/" + rel,
         orig if os.path.exists(orig) else "/dev/null", full],
        capture_output=True, text=True)
    if r.returncode not in (0, 1):
        sys.exit("diff failed: " + rel)
    parts.append(r.stdout)
    print("changed:", rel)

with open(OUT, "w", encoding="utf-8", newline="\n") as fh:
    fh.write(header + "".join(parts))
print("wrote", OUT, os.path.getsize(OUT), "bytes,", len(parts), "file(s)")
