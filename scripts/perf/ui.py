#!/usr/bin/env python3
"""Reads a uiautomator dump. `ui.py find <file> <regex>` prints the centre of the first node whose text or
content description matches, as `x y`, and exits 1 when none does."""

import re
import sys
import xml.etree.ElementTree as ET


def main():
    if len(sys.argv) != 4 or sys.argv[1] != "find":
        sys.exit("usage: ui.py find <dump file> <regex>")
    raw = open(sys.argv[2], encoding="utf-8", errors="replace").read()
    start, end = raw.find("<?xml"), raw.rfind("</hierarchy>")
    if start < 0 or end < 0:
        sys.exit(1)
    pattern = re.compile(sys.argv[3])
    for node in ET.fromstring(raw[start : end + len("</hierarchy>")]).iter("node"):
        label = node.get("text", "") + " " + node.get("content-desc", "")
        bounds = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
        if bounds and pattern.search(label):
            x1, y1, x2, y2 = map(int, bounds.groups())
            print((x1 + x2) // 2, (y1 + y2) // 2)
            return
    sys.exit(1)


if __name__ == "__main__":
    main()
