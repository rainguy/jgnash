"""Canonical archive path validation shared by distribution verifiers.

The validators reject paths that are unsafe or ambiguous on any supported host,
including Windows separators, drive prefixes, dot segments, and entries that
collide when compared case-insensitively.
"""

from __future__ import annotations

from pathlib import Path
from typing import Iterable


class ArchivePathError(ValueError):
    """Raised when a ZIP entry name is unsafe or ambiguous."""


def parse_entry_name(name: str, *, directory: bool = False) -> tuple[str, ...]:
    """Return the normalized path components for a ZIP entry name."""
    if not name:
        raise ArchivePathError("empty ZIP entry name")
    if "\x00" in name:
        raise ArchivePathError(f"NUL byte in ZIP entry name: {name!r}")
    if "\\" in name:
        raise ArchivePathError(f"backslash separator in ZIP entry name: {name!r}")
    if directory:
        if not name.endswith("/"):
            raise ArchivePathError(f"directory entry does not end with '/': {name!r}")
        name = name[:-1]
    elif name.endswith("/"):
        raise ArchivePathError(f"file entry ends with '/': {name!r}")
    if not name:
        raise ArchivePathError("empty ZIP entry path")
    if name.startswith("/"):
        raise ArchivePathError(f"absolute ZIP entry path: {name!r}")
    parts = tuple(name.split("/"))
    for part in parts:
        if part == "":
            raise ArchivePathError(f"empty path component in ZIP entry: {name!r}")
        if part in (".", ".."):
            raise ArchivePathError(f"relative path component in ZIP entry: {name!r}")
        if ":" in part:
            raise ArchivePathError(f"drive or stream prefix in ZIP entry: {name!r}")
    return parts


def safe_extraction_target(destination: Path, parts: Iterable[str]) -> Path:
    """Return a host path confined beneath destination for validated parts."""
    components = tuple(parts)
    if not components:
        raise ArchivePathError("empty extraction path")
    root = destination.resolve()
    target = destination.joinpath(*components)
    resolved = target.resolve()
    try:
        relative = resolved.relative_to(root)
    except ValueError as error:
        raise ArchivePathError(
            f"ZIP entry escapes the extraction directory: {'/'.join(components)}"
        ) from error
    if not relative.parts:
        raise ArchivePathError("ZIP entry resolves to the extraction directory")
    return target


class ArchivePathTracker:
    """Tracks entry names while rejecting duplicates across host case rules."""

    def __init__(self) -> None:
        self._seen: dict[str, str] = {}

    def add(self, name: str, *, directory: bool = False) -> tuple[str, ...]:
        parts = parse_entry_name(name, directory=directory)
        key = "/".join(parts).casefold()
        previous = self._seen.get(key)
        if previous is not None:
            raise ArchivePathError(
                f"duplicate ZIP entry (case-insensitive): {name!r} conflicts with {previous!r}"
            )
        self._seen[key] = name
        return parts
