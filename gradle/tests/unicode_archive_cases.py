"""Canonical Unicode filename collisions used by both ZIP consumers."""

# Include normalization combined with case folding and both ancestor orders.
UNICODE_COLLISIONS = (
    ("scripts/café.txt", "scripts/cafe\u0301.txt", "duplicate ZIP entry"),
    ("scripts/CAFÉ.txt", "scripts/cafe\u0301.txt", "duplicate ZIP entry"),
    ("scripts/café", "scripts/cafe\u0301/nested.txt", "nested under file entry"),
    ("scripts/cafe\u0301/nested.txt", "scripts/café", "conflicts with nested entry"),
)
