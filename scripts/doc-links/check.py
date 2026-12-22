#!/usr/bin/env python3
"""Checks that every link from the documentation to a file of this repository leads somewhere: that the file is
there and, where the link names a heading, that the guide has it. Links to other sites are not asked.

It reads the guides under docs/, the Markdown files at the top of the repository and those under .github/. The
pages and the issue forms link the guides on GitHub, so those links are checked too. Prints every link that leads
nowhere, and fails if there is one. CI runs it on every push and pull request, documentation-only ones included:

    python3 scripts/doc-links/check.py
"""
from pathlib import Path
import re
import sys
from urllib.parse import unquote

ON_GITHUB = "https://github.com/Yukuhu/home-control/blob/main/"
GUIDES = ("*.md", "docs/**/*.md", ".github/**/*.md")
PAGES = (".github/ISSUE_TEMPLATE/*.yml", "src/main/resources/templates/**/*.html")

FENCE = re.compile(r" *(?:[-*] +|\d+\. +)?(`{3,}|~{3,})(.*)")
CODE_MARK = re.compile(r"`+")
LINK = re.compile(r"\]\(<?([^()\s<>]+)|^ {0,3}\[[^\]\n^][^\]\n]*\]: *<?([^\s<>]+)", re.MULTILINE)
GITHUB_LINK = re.compile(re.escape(ON_GITHUB) + r"[^\s\"'()<>]+")
HEADING = re.compile(r"^ {0,3}#{1,6} +(\S.*)$", re.MULTILINE)
LINK_TARGET = re.compile(r"\]\([^()]*\)")
NAMED_ANCHOR = re.compile(r"<a\s+(?:id|name)=\"([^\"]+)\"")
NOT_IN_AN_ANCHOR = re.compile(r"[^\w\- ]")
SCHEME = re.compile(r"[a-zA-Z][a-zA-Z0-9+.-]*:|//")


def without_code_blocks(text):
    """The text with its fenced code blocks emptied; every line keeps its number."""
    lines = []
    fence = None
    for line in text.split("\n"):
        mark = FENCE.fullmatch(line)
        if fence is None and mark:
            fence = mark.group(1)
            line = ""
        elif fence is not None:
            if mark and mark.group(1).startswith(fence) and not mark.group(2).strip():
                fence = None
            line = ""
        lines.append(line)
    return "\n".join(lines)


def closing_mark(text, opening):
    """The backticks that end the code span: as many as opened it, in the same paragraph. None if there are none."""
    paragraph_end = text.find("\n\n", opening.end())
    rest = CODE_MARK.finditer(text, opening.end(), len(text) if paragraph_end < 0 else paragraph_end)
    return next((mark for mark in rest if mark.group() == opening.group()), None)


def without_code_spans(text):
    """The text with its `code spans` emptied; every line keeps its number."""
    kept = []
    position = 0
    while opening := CODE_MARK.search(text, position):
        closing = closing_mark(text, opening)
        kept.append(text[position:opening.start()])
        if closing is None:
            position = opening.end()
        else:
            kept.append("\n" * text.count("\n", opening.start(), closing.end()))
            position = closing.end()
    kept.append(text[position:])
    return "".join(kept)


def anchors(text):
    """The anchors GitHub gives the headings of a guide, and those the guide sets by hand."""
    text = without_code_blocks(text)
    found = set(NAMED_ANCHOR.findall(text))
    seen = {}
    for heading in HEADING.findall(text):
        words = LINK_TARGET.sub("]", heading).rstrip().rstrip("#").strip()
        anchor = NOT_IN_AN_ANCHOR.sub("", words.lower()).replace(" ", "-")
        repeated = seen.get(anchor, 0)
        seen[anchor] = repeated + 1
        found.add(f"{anchor}-{repeated}" if repeated else anchor)
    return found


def guide_links(text):
    """Every link of a guide, with the number of its line."""
    text = without_code_spans(without_code_blocks(text))
    for link in LINK.finditer(text):
        yield text.count("\n", 0, link.start()) + 1, link.group(1) or link.group(2)


def page_links(text):
    """Every link of a page or a form to this repository on GitHub, with the number of its line."""
    for link in GITHUB_LINK.finditer(text):
        yield text.count("\n", 0, link.start()) + 1, link.group()


def problem(root, file, target):
    """Why the link leads nowhere, or None."""
    if target.startswith(ON_GITHUB):
        base, target = root, target[len(ON_GITHUB):]
    elif SCHEME.match(target):
        return None
    else:
        base = file.parent
    path, _, anchor = target.partition("#")
    linked = (base / unquote(path)).resolve() if path else file
    if not linked.is_relative_to(root):
        return f"{path} is outside the repository"
    name = linked.relative_to(root)
    if not linked.exists():
        return f"{name} does not exist"
    if anchor and linked.suffix == ".md" and unquote(anchor) not in anchors(linked.read_text(encoding="utf-8")):
        return f"{name} has no heading for #{anchor}"
    return None


def problems(root):
    root = root.resolve()
    found = []
    for patterns, links in ((GUIDES, guide_links), (PAGES, page_links)):
        for file in {file for pattern in patterns for file in root.glob(pattern)}:
            for line, target in links(file.read_text(encoding="utf-8")):
                if reason := problem(root, file, target):
                    found.append((str(file.relative_to(root)), line, reason))
    return [f"{file}:{line}: {reason}" for file, line, reason in sorted(found)]


def main(root):
    found = problems(root)
    for line in found:
        print(line)
    print(f"{len(found)} link(s) lead nowhere." if found else "Every link in the documentation leads somewhere.")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main(Path(__file__).parents[2]))
