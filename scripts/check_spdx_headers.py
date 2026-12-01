#!/usr/bin/env python3
"""Check first-party source files for their SPDX license identifier."""

from __future__ import annotations

import argparse
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
SPDX = "SPDX-License-Identifier: Apache-2.0"
COMMENT_PREFIX = {
    ".java": "//",
    ".sql": "--",
    ".yml": "#",
    ".yaml": "#",
    ".properties": "#",
    ".xml": "<!--",
}
# Flyway checksums include comments, so migration files must remain byte-stable.
MIGRATION_DIR = ROOT / "src" / "main" / "resources" / "db" / "migration"


def source_files() -> list[Path]:
    files = [
        path
        for path in (ROOT / "src").rglob("*")
        if path.is_file()
        and path.suffix in COMMENT_PREFIX
        and MIGRATION_DIR not in path.parents
    ]
    files.extend(
        path
        for path in (ROOT / ".github" / "workflows").glob("*.yml")
        if path.is_file()
    )
    pom = ROOT / "pom.xml"
    if pom.is_file():
        files.append(pom)
    dockerfile = ROOT / "Dockerfile"
    if dockerfile.is_file():
        files.append(dockerfile)
    return sorted(set(files))


def header_for(path: Path) -> str:
    if path.name == "Dockerfile":
        return f"# {SPDX}"
    suffix = " -->" if path.suffix == ".xml" else ""
    return f"{COMMENT_PREFIX[path.suffix]} {SPDX}{suffix}"


def add_header(path: Path, text: str) -> str:
    lines = text.splitlines(keepends=True)
    header = header_for(path) + "\n"
    insert_at = 0
    if lines and lines[0].startswith("#!"):
        insert_at = 1
    elif path.suffix == ".xml" and lines and lines[0].lstrip().startswith("<?xml"):
        insert_at = 1
    lines.insert(insert_at, header)
    return "".join(lines)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--fix",
        action="store_true",
        help="Add the SPDX identifier to files that do not have one",
    )
    args = parser.parse_args()

    missing: list[Path] = []
    conflicts: list[Path] = []
    for path in source_files():
        text = path.read_text(encoding="utf-8")
        lines = text.splitlines()
        expected = header_for(path)
        if any(SPDX in line for line in lines[:3]):
            if not any(expected in line for line in lines[:3]):
                conflicts.append(path)
            continue
        if args.fix:
            with path.open("w", encoding="utf-8", newline="") as source_file:
                source_file.write(add_header(path, text))
        else:
            missing.append(path)

    for path in conflicts:
        print(f"Conflicting SPDX header: {path.relative_to(ROOT)}")
    for path in missing:
        print(f"Missing SPDX header: {path.relative_to(ROOT)}")

    if conflicts or missing:
        return 1
    print(f"SPDX headers verified in {len(source_files())} source files.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
