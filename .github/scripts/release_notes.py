#!/usr/bin/env python3
"""Validate concise, owner-facing release notes before either APK channel publishes."""
from pathlib import Path
import re
import sys

LINE = re.compile(r"- (Added|Fixed|Improved|Changed): (.{1,160})\Z")


def validate_bullets(text: str) -> str:
    if len(text.encode("utf-8")) > 1500:
        raise ValueError("Release notes are too large")
    lines = text.strip("\n").splitlines()
    if not 3 <= len(lines) <= 8:
        raise ValueError("RELEASE_NOTES.md must have 3–8 bullets")
    seen = set()
    for line in lines:
        match = LINE.fullmatch(line)
        if not match or match.group(2).strip() != match.group(2):
            raise ValueError("Use plain '- Added/Fixed/Improved/Changed: ...' bullets")
        message = match.group(2)
        if any(ord(ch) < 32 or ord(ch) == 127 for ch in message) or any(c in message for c in "<>[`"):
            raise ValueError("No controls, markup or links in notes")
        if line in seen:
            raise ValueError("Duplicate release note")
        seen.add(line)
    return "\n".join(lines)


def validate(text: str, channel: str = "experimental") -> str:
    if len(text.encode("utf-8")) > 3200:
        raise ValueError("Release notes file is too large")
    match = re.fullmatch(r"## Experimental\n(.*?)\n+## Stable\n(.*)", text.strip("\n"), re.DOTALL)
    if not match:
        raise ValueError("Use exactly the Experimental then Stable headings")
    experimental = validate_bullets(match.group(1))
    stable = validate_bullets(match.group(2))
    if channel == "experimental":
        return experimental
    if channel == "stable":
        return stable
    raise ValueError("Unknown release channel")


def self_test():
    good = "- Added: A setting.\n- Fixed: A bug.\n- Improved: A screen."
    doc = "## Experimental\n" + good + "\n\n## Stable\n" + good.replace("A bug.", "A different fix.")
    assert validate(doc + "\n", "experimental") == good
    assert validate(doc, "stable") == good.replace("A bug.", "A different fix.")
    for bad in ("", "- Added: Not enough", good + "\n# Extra", good + "\n- Fixed: A bug.",
                good.replace("A bug.", "`commit`"), good.replace("A bug.", "X" * 161),
                good + "\n\n- Changed: Blank gap", good.replace("A bug.", "A\tbug")):
        try:
            validate("## Experimental\n" + bad + "\n\n## Stable\n" + good)
            raise RuntimeError("Invalid release notes accepted")
        except ValueError:
            pass


if __name__ == "__main__":
    if sys.argv[1:] == ["--self-test"]:
        self_test()
    elif len(sys.argv) == 3:
        print(validate(Path(sys.argv[1]).read_text(encoding="utf-8"), sys.argv[2]))
    else:
        raise SystemExit("Usage: release_notes.py RELEASE_NOTES.md experimental|stable or --self-test")
