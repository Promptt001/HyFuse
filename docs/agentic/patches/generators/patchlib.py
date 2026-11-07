"""Count-checked text replacement helpers for building HyFuse proposal patches.

Each patch script copies the pristine tree, applies replacements that must
match exactly `count` times, and writes a unified diff. LF line endings only.
"""
import os
import shutil
import subprocess
import sys

SCRATCH = os.environ.get("HYFUSE_PATCH_SCRATCH", os.path.join(os.path.dirname(os.path.abspath(__file__)), "_scratch"))
# PRISTINE must be an UNMODIFIED upstream tree (the patches are diffs against it).
PRISTINE = os.environ.get("HYFUSE_PRISTINE", "/home/claude/src/HyFuse-main")
OUT_DIR = os.environ.get("HYFUSE_PATCH_OUT", os.path.dirname(os.path.dirname(os.path.abspath(__file__))))


class Tree:
    def __init__(self, name):
        self.name = name
        self.root = os.path.join(SCRATCH, "work", name)
        if os.path.exists(self.root):
            shutil.rmtree(self.root)
        shutil.copytree(PRISTINE, self.root)

    def path(self, rel):
        return os.path.join(self.root, rel)

    def rep(self, rel, old, new, count=1):
        p = self.path(rel)
        with open(p, encoding="utf-8", newline="") as fh:
            text = fh.read()
        if "\r" in text:
            sys.exit("CR found in %s" % rel)
        n = text.count(old)
        if n != count:
            sys.exit("%s: expected %d match(es), found %d for:\n%s" % (rel, count, n, old[:300]))
        text = text.replace(old, new)
        with open(p, "w", encoding="utf-8", newline="\n") as fh:
            fh.write(text)

    def diff(self, header):
        os.makedirs(OUT_DIR, exist_ok=True)
        out = os.path.join(OUT_DIR, self.name + ".patch")
        lines = [header.rstrip("\n") + "\n"]
        for dirpath, _, files in os.walk(self.root):
            for f in sorted(files):
                full = os.path.join(dirpath, f)
                rel = os.path.relpath(full, self.root)
                orig = os.path.join(PRISTINE, rel)
                if os.path.exists(orig) and open(orig, "rb").read() == open(full, "rb").read():
                    continue
                r = subprocess.run(
                    ["diff", "-u", "--label", "a/" + rel, "--label", "b/" + rel,
                     orig if os.path.exists(orig) else "/dev/null", full],
                    capture_output=True, text=True)
                lines.append(r.stdout)
        with open(out, "w", encoding="utf-8", newline="\n") as fh:
            fh.write("".join(lines))
        print("wrote", out, os.path.getsize(out), "bytes")
        return out
