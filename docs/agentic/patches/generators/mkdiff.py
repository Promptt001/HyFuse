#!/usr/bin/env python3
"""Diff <base> vs <work> into a patch, with a header read from <header-file>.
Separate from gen_p11.py so the tree can be reset first and every fix applied
afterwards without losing the edits. Usage: mkdiff.py base work out header.txt
"""
import os
import subprocess
import sys

BASE, WORK, OUT, HEADER = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4]

with open(HEADER, encoding="utf-8") as fh:
    header = fh.read().rstrip("\n") + "\n"

parts = []
for dirpath, _, files in os.walk(WORK):
    for f in sorted(files):
        full = os.path.join(dirpath, f)
        rel = os.path.relpath(full, WORK)
        orig = os.path.join(BASE, rel)
        same = os.path.exists(orig) and open(orig, "rb").read() == open(full, "rb").read()
        if same:
            continue
        r = subprocess.run(
            ["diff", "-u", "--label", "a/" + rel, "--label", "b/" + rel,
             orig if os.path.exists(orig) else "/dev/null", full],
            capture_output=True, text=True)
        parts.append(r.stdout)
        print("changed:", rel)

with open(OUT, "w", encoding="utf-8", newline="\n") as fh:
    fh.write(header + "".join(parts))
print("wrote", OUT, os.path.getsize(OUT), "bytes,", len(parts), "file(s)")
