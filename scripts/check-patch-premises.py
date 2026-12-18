#!/usr/bin/env python3
"""Refuse a VS Code source tree where literal patch premises no longer match.

    check-patch-premises.py <source dir> [premises.tsv]

Patches in patches/ rely on upstream entry points that can be renamed, duplicated,
or moved to sibling directories without breaking the hunks that touch only one
caller. Each row of patches/premises.tsv pins the exact literal occurrence count
of one such token in a file or across non-test .ts files under a directory.

Exit codes:
  0  every row in premises.tsv matches the source tree
  1  at least one row count differs from the source tree
  2  invalid arguments, missing source directory, or unreadable/malformed TSV or source
"""

import os
import pathlib
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
DEFAULT_TSV = ROOT / "patches/premises.tsv"


class MissingTargetError(Exception):
    """Raised when a premise row names a path absent from the source tree."""


def _raise_walk_error(err: OSError) -> None:
    raise err


def parse_premises(tsv_path: pathlib.Path) -> list[tuple[str, int, str, str]]:
    if not tsv_path.is_file():
        raise OSError(f"missing premises table: {tsv_path}")
    text = tsv_path.read_text(encoding="utf-8")
    rows: list[tuple[str, int, str, str]] = []
    for lineno, raw_line in enumerate(text.splitlines(), 1):
        stripped = raw_line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        parts = raw_line.split("\t")
        if len(parts) != 4:
            raise ValueError(f"{tsv_path}:{lineno}: expected 4 tab-separated columns (path, count, patch, text)")
        rel_path, count_str, patch, literal = parts
        if not rel_path or not patch or not literal or not count_str.isdigit():
            raise ValueError(f"{tsv_path}:{lineno}: invalid premise row {raw_line!r}")
        if (
            os.path.isabs(rel_path)
            or "\\" in rel_path
            or pathlib.PurePosixPath(rel_path).is_absolute()
            or pathlib.PureWindowsPath(rel_path).is_absolute()
            or ".." in pathlib.PurePosixPath(rel_path).parts
        ):
            raise ValueError(f"{tsv_path}:{lineno}: unsafe relative path {rel_path!r}")
        rows.append((rel_path, int(count_str), patch, literal))
    if not rows:
        raise ValueError(f"{tsv_path}: no premise rows found")
    return rows


def count_literal(source_dir: pathlib.Path, rel_path: str, literal: str) -> int:
    target = source_dir / rel_path
    if target.is_symlink() and not target.exists():
        raise OSError(f"dangling symlink: {target}")
    if not target.exists():
        raise MissingTargetError(f"{rel_path} is missing from {source_dir}")
    if target.is_file():
        return target.read_text(encoding="utf-8").count(literal)
    if target.is_dir():
        total = 0
        for dirpath, dirnames, filenames in os.walk(target, onerror=_raise_walk_error):
            dirnames[:] = sorted(name for name in dirnames if name != "test")
            for name in sorted(filenames):
                if name.endswith(".ts"):
                    total += (pathlib.Path(dirpath) / name).read_text(encoding="utf-8").count(literal)
        return total
    raise OSError(f"unsupported path type: {target}")


def main(argv: list[str] | None = None) -> int:
    args = sys.argv[1:] if argv is None else argv
    if len(args) not in (1, 2) or args[0] in ("-h", "--help"):
        print("Usage: check-patch-premises.py <source dir> [premises.tsv]", file=sys.stderr)
        return 2

    source_dir = pathlib.Path(args[0])
    tsv_path = pathlib.Path(args[1]) if len(args) == 2 else DEFAULT_TSV

    if not source_dir.is_dir():
        print(f"  ERROR   source directory not found: {source_dir}", file=sys.stderr)
        return 2

    try:
        rows = parse_premises(tsv_path)
    except (OSError, UnicodeDecodeError, ValueError) as exc:
        print(f"  ERROR   {exc}", file=sys.stderr)
        return 2

    mismatches = 0
    for rel_path, expected, patch, literal in rows:
        try:
            found = count_literal(source_dir, rel_path, literal)
        except MissingTargetError as exc:
            print(f'  FAILED  {patch}: {exc} (expected {expected} of "{literal}")', file=sys.stderr)
            mismatches += 1
            continue
        except (OSError, UnicodeDecodeError) as exc:
            print(f"  ERROR   {rel_path}: cannot read it: {exc}", file=sys.stderr)
            return 2
        if found != expected:
            print(f'  FAILED  {patch}: {rel_path} holds {found} of "{literal}", expected {expected}', file=sys.stderr)
            mismatches += 1

    if mismatches:
        return 1

    print(f"  ok      {len(rows)} patch premises hold in {source_dir}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
