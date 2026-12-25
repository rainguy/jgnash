"""Require time-bounded, individually reviewed OSV advisory exceptions."""

import re
import sys
import tomllib
from datetime import UTC, date, datetime
from pathlib import Path


def main() -> None:
    config = tomllib.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
    if config.keys() - {"IgnoredVulns"}:
        raise SystemExit("Only individual OSV advisory exceptions are permitted.")

    today = datetime.now(UTC).date()
    seen = set()
    for entry in config.get("IgnoredVulns", []):
        if entry.keys() != {"id", "ignoreUntil", "reason"}:
            raise SystemExit("An OSV exception requires id, ignoreUntil and reason.")
        advisory, expiry, reason = entry["id"], entry["ignoreUntil"], entry["reason"]
        if not isinstance(advisory, str) or not re.fullmatch(r"[A-Za-z0-9-]+", advisory) or advisory in seen:
            raise SystemExit(f"Invalid or duplicate OSV advisory ID: {advisory!r}")
        if type(expiry) is not date or expiry <= today:
            raise SystemExit(f"{advisory} requires a future expiry date (YYYY-MM-DD).")
        if not isinstance(reason, str) or not re.fullmatch(
            r"Owner: [^|\s][^|]* \| Rationale: [^|\s][^|]* \| Evidence: \S.*", reason
        ):
            raise SystemExit(f"{advisory} requires an owner, rationale and evidence.")
        seen.add(advisory)


if __name__ == "__main__":
    main()
