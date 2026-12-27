#!/usr/bin/env python3
"""Extract a nonempty version section from a Keep a Changelog file."""
import re
import sys
from pathlib import Path


def extract(path, version):
    lines = Path(path).read_text(encoding="utf-8").splitlines()
    header = re.compile(r"^## \[" + re.escape(version) + r"\](?:\s+-\s+.*)?\s*$")
    start = next((i + 1 for i, line in enumerate(lines) if header.fullmatch(line)), None)
    if start is None:
        raise ValueError("版本小节不存在")
    body = []
    for line in lines[start:]:
        if re.match(r"^##\s", line):
            break
        body.append(line)
    notes = "\n".join(body).strip()
    meaningful = []
    for line in body:
        if re.match(r"^\s*#", line):
            continue
        text = re.sub(r"^[\s#>*+\-\d.)]+", "", line).strip().strip("*_` ")
        if text and not re.fullmatch(r"(?i)(?:暂无|待填写|待补充|未提供|无|none|n/?a|tbd|todo|placeholder|\.{2,}|…+)[。.!！ ]*", text):
            meaningful.append(text)
    if not meaningful:
        raise ValueError("版本小节为空或仅含占位文字")
    return notes


if __name__ == "__main__":
    try:
        print(extract(sys.argv[1], sys.argv[2]))
    except (ValueError, OSError, UnicodeError, IndexError) as error:
        print(f"无法生成发布说明：{error}", file=sys.stderr)
        sys.exit(1)
