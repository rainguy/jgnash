"""Canonical archive path validation shared by distribution verifiers.

The validators reject paths that are unsafe or ambiguous on any supported host,
including Windows separators, drive prefixes, dot segments, and entries that
collide under case folding and Unicode canonical normalization.
"""

from __future__ import annotations

from pathlib import Path
from typing import Iterable
from unicodedata import normalize
import zipfile


class ArchivePathError(ValueError):
    """Raised when a ZIP entry name is unsafe or ambiguous."""


# Separators are handled before checking components. A colon also covers drive
# prefixes and alternate data streams.
WINDOWS_FORBIDDEN_CHARACTERS = frozenset('<>:"|?*')
WINDOWS_RESERVED_DEVICE_NAMES = frozenset({
    "CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$",
    *(f"{device}{index}" for device in ("COM", "LPT") for index in "0123456789¹²³"),
})


def raw_entry_name(info: zipfile.ZipInfo) -> str:
    """Return the exact stored ZIP entry name.

    Python's :mod:`zipfile` rewrites ``os.sep`` to ``/`` in
    :attr:`ZipInfo.filename` on hosts where the separator is a backslash.  The
    unmodified archive name is preserved in ``orig_filename``, so validation
    must inspect that field to reject unsafe separators on every host.
    """
    original = getattr(info, "orig_filename", None)
    return info.filename if original is None else original


def raw_entry_is_dir(info: zipfile.ZipInfo) -> bool:
    """Return whether the raw stored entry name represents a directory."""
    return raw_entry_name(info).endswith("/")


def parse_entry_name(name: str, *, directory: bool = False) -> tuple[str, ...]:
    """Validate a ZIP entry name and return its original path components."""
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
        if part != part.rstrip(". "):
            raise ArchivePathError(
                f"trailing dot or space in ZIP entry component: {name!r}"
            )
        if any(character in WINDOWS_FORBIDDEN_CHARACTERS or ord(character) < 32
               or character == "\x7f" for character in part):
            raise ArchivePathError(f"Win32-forbidden character in ZIP entry: {name!r}")
        # Win32 recognizes a device alias even with an extension and spaces
        # between the device basename and its first dot (for example NUL .txt).
        if part.partition(".")[0].rstrip(" ").upper() in WINDOWS_RESERVED_DEVICE_NAMES:
            raise ArchivePathError(f"Windows reserved device name in ZIP entry: {name!r}")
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


def portable_component_key(part: str) -> str:
    """Match canonically equivalent spellings on normalization-insensitive APFS."""
    # Unicode canonical caseless matching normalizes on both sides of casefold.
    return normalize("NFD", normalize("NFD", part).casefold())


class ArchivePathTracker:
    """Rejects duplicate and conflicting entries across host filename rules."""

    def __init__(self) -> None:
        self._seen: dict[str, str] = {}
        self._files: dict[str, str] = {}

    def add(self, name: str, *, directory: bool = False) -> tuple[str, ...]:
        parts = parse_entry_name(name, directory=directory)
        # The canonical keys are only for comparison; keep raw names for
        # diagnostics, inventory and extraction.
        key_parts = tuple(map(portable_component_key, parts))
        key = "/".join(key_parts)
        previous = self._seen.get(key)
        if previous is not None:
            raise ArchivePathError(
                f"duplicate ZIP entry (case-insensitive, Unicode-normalized): "
                f"{name!r} conflicts with {previous!r}"
            )
        for index in range(1, len(parts)):
            ancestor_key = "/".join(key_parts[:index])
            ancestor = self._files.get(ancestor_key)
            if ancestor is not None:
                raise ArchivePathError(
                    f"ZIP entry is nested under file entry {ancestor!r}: {name!r}"
                )
        if not directory:
            prefix = key + "/"
            for existing_key, existing_name in self._seen.items():
                if existing_key.startswith(prefix):
                    raise ArchivePathError(
                        f"ZIP file entry conflicts with nested entry "
                        f"{existing_name!r}: {name!r}"
                    )
        self._seen[key] = name
        if not directory:
            self._files[key] = name
        return parts
