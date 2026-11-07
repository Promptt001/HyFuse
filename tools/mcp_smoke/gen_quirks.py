#!/usr/bin/env python3
"""
Regenerate the "Known quirks in this build" block of the operator system prompt
from the CHE issue records, and refuse to write a line that names a fixed issue.

Why this exists
---------------
The operator prompt told the model to work around defects that had already been
fixed. Each stale line costs the model tokens and makes it do pointless extra
work, and worse, teaches it to distrust tools that now behave correctly. A human
reviewer cannot be relied on to catch that drift, because the prompt and the
records live in different places.

How it works
------------
The prompt's quirk lines are the *output*; a table in this file is the *input*.
Each table row pairs the text of one quirk line with the issue IDs it describes.
For every row the script reads the record's `Status:` line from the CHE memory
tree and:
  - drops the line if any linked issue is `resolved` or `fixed-in-source`, which
    is release criterion R5 of ROADMAP-1.0.4 stated as code;
  - keeps the line otherwise.

`still_broken` exists only for quirks with no issue record at all. Those cannot
be checked against anything, so they stay, and their `[unrecorded; ...]` tag
says so. A line that names an open issue stays until that issue closes.

Usage:
  python3 tools/mcp_smoke/gen_quirks.py --check     # exit 1 if the prompt drifted
  python3 tools/mcp_smoke/gen_quirks.py --write     # rewrite the block in place

Run it from the HyFuse repo root. It reads ../che (the workspace memory root),
which is outside the repo, so it is a development tool, not a build step; the
suite runner calls it only when the memory tree is present.
"""

import argparse
import os
import re
import sys

# Resolved from this file's own location, not the caller's working directory:
# run_suites.sh moves into its work dir before calling this script.
REPO = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
PROMPT = os.path.join(REPO, "docs", "agentic", "openwebui",
                      "hyfuse_operator_system_prompt.txt")
HEADING = "## Known quirks in this build (work around them)"

# One row per quirk line currently in the prompt.
#   text        - the wording, with {ids} appended by the generator
#   issues      - CHE issue IDs this line is about, [] when no record exists
#   still_broken- keep the line even though the linked issue is closed, with why
ROWS = [
    dict(text="find-blocks can return a far match when count is small. Ask for "
              "count 16 to 32 and pick the smallest distance yourself.",
         issues=["I-123"], still_broken=None),
    dict(text="memory-read position filters fail for coordinates beyond plus or "
              "minus 127. Filter by id or kind instead.",
         issues=["I-140"], still_broken=None),
    dict(text="standing-stop: leave out wait (its schema is broken) and poll "
              "standing-status instead.",
         issues=["I-113"], still_broken=None),
    dict(text="sleep-in-bed does not walk. goto-coords to within 4 blocks of the "
              "bed first.",
         issues=[], still_broken="seen in a live run, issue never recorded"),
    dict(text="explore ignores maxChunks and runs maxDurationMs (default 30 s). "
              "guard-area defaults to 30 s. follow-player returns as soon as it "
              "is in range.",
         issues=[], still_broken="seen in a live run, issue never recorded"),
    dict(text="place-block can report success when the cell held grass or another "
              "replaceable block. Verify with get-block-info when it matters.",
         issues=[], still_broken="seen in a live run, issue never recorded"),
    dict(text="eat-food may stop after one bite. Check that food rose in its "
              "result or a fresh snapshot; repeat once if not.",
         issues=[], still_broken="seen in a live run, issue never recorded"),
    dict(text="attack-entity, guard-area and hunt-hostile switch KillAura off when "
              "they finish, even if agent mode had armed it. Re-enable it with "
              "toggle-meteor-module only if the operator wants it on.",
         issues=["I-126"], still_broken=None),
    dict(text="Crafting relies on the player's recipe book. A recipe the player has "
              "never unlocked can report \"Recipe not found\": craft its "
              "ingredients first or tell the operator.",
         issues=["I-135"], still_broken=None),
    dict(text="Only call cancel-current-action when get-current-action shows an "
              "active operation. Cancelling while idle can make the next standing "
              "cycle or reflex abort as CANCELLED.",
         issues=["I-122"], still_broken=None),
]

CLOSED = {"resolved", "fixed-in-source", "superseded", "dropped", "closed",
          "cancelled", "canceled"}


def memory_root(start):
    """Walk up from start looking for a directory holding the memory root.

    Accepts CHE.md (the older single-file tracker) and NUDGE.md (the current
    one), because the workspace moved to Nudge on 2026-11-07 and the gate must
    keep running there instead of silently skipping.
    """
    cur = os.path.abspath(start)
    while True:
        if os.path.isfile(os.path.join(cur, "CHE.md")):
            return cur
        if os.path.isfile(os.path.join(cur, "NUDGE.md")):
            return cur
        parent = os.path.dirname(cur)
        if parent == cur:
            return None
        cur = parent


def read_statuses(root):
    """Map issue ID -> Status, over the whole che tree."""
    statuses = {}
    che = os.path.join(root, "che")
    if not os.path.isdir(che):
        # Nudge layout: issues live in nudge/issues.md and nudge/issues/*.md.
        # history/ and recovery/ hold superseded copies of the same IDs and would
        # otherwise win the first-wins setdefault below, so both are skipped.
        che = os.path.join(root, "nudge")
        skip = {"history", "recovery", "tools", "reference"}
    else:
        skip = set()
    for dirpath, dirnames, filenames in os.walk(che):
        dirnames[:] = [d for d in dirnames if d not in skip]
        for name in filenames:
            if not name.endswith(".md"):
                continue
            path = os.path.join(dirpath, name)
            try:
                with open(path, encoding="utf-8", errors="replace") as fh:
                    text = fh.read()
            except OSError:
                continue
            for m in re.finditer(r"^## (I-\d+)\s*$(.*?)(?=^## |\Z)",
                                 text, re.M | re.S):
                sm = re.search(r"Status:\s*([A-Za-z-]+)", m.group(2))
                if sm:
                    statuses.setdefault(m.group(1), sm.group(1).lower())
    return statuses


def build_lines(statuses):
    """Return (kept lines, dropped rows)."""
    kept, dropped = [], []
    for row in ROWS:
        closed = [i for i in row["issues"]
                  if statuses.get(i) in CLOSED]
        if closed and not row["still_broken"]:
            dropped.append((row["text"][:70], closed))
            continue
        text = row["text"]
        tag = ", ".join(row["issues"]) if row["issues"] else "unrecorded"
        if row["still_broken"]:
            tag += "; " + row["still_broken"]
        kept.append("- %s [%s]" % (text, tag))
    return kept, dropped


def main(argv):
    ap = argparse.ArgumentParser()
    ap.add_argument("--write", action="store_true")
    ap.add_argument("--check", action="store_true")
    ap.add_argument("--root", default=REPO)
    args = ap.parse_args(argv)

    if not os.path.isfile(PROMPT):
        print("gen_quirks: %s not found; run from the HyFuse repo root" % PROMPT)
        return 2
    root = memory_root(args.root)
    if not root:
        print("gen_quirks: no CHE.md above %s; nothing to check against"
              % os.path.abspath(args.root))
        return 2
    statuses = read_statuses(root)
    if not statuses:
        print("gen_quirks: no issue records found under %s" % root)
        return 2

    kept, dropped = build_lines(statuses)
    block = HEADING + "\n\n" + "\n".join(kept) + "\n"

    with open(PROMPT, encoding="utf-8", errors="replace") as fh:
        current = fh.read()
    m = re.search(r"^" + re.escape(HEADING) + r"\s*$(.*?)(?=^## |\Z)",
                  current, re.M | re.S)
    if not m:
        print("gen_quirks: heading %r not found in %s" % (HEADING, PROMPT))
        return 2
    have = (HEADING + "\n" + m.group(1)).rstrip()
    want = block.rstrip()

    for text, ids in dropped:
        print("dropped (fixed): %s ... [%s]" % (text, ", ".join(ids)))

    if have == want:
        print("gen_quirks: up to date (%d lines)" % len(kept))
        return 0
    if args.check and not args.write:
        print("gen_quirks: DRIFT — the prompt's quirk block differs from the records.")
        print("  run: python3 tools/mcp_smoke/gen_quirks.py --write")
        return 1
    if args.write:
        new = current[:m.start(1)] + "\n" + "\n".join(kept) + "\n\n" + current[m.end():]
        with open(PROMPT, "w", encoding="utf-8", newline="\n") as fh:
            fh.write(new)
        print("gen_quirks: rewrote %d quirk lines in %s" % (len(kept), PROMPT))
        return 0
    print("gen_quirks: would rewrite the block; pass --write to apply")
    return 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
