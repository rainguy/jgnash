"""Portable ZIP fixtures used by both archive consumers."""

WIN32_UNEXTRACTABLE_PATHS = (
    *((f"scripts/budget{char}.txt", "Win32-forbidden character") for char in '<>:"|?*'),
    *((f"scripts/x{chr(code)}y/data.txt", "Win32-forbidden character") for code in range(1, 32)),
    ("scripts/x\x00y.txt", "NUL byte"),
    ("scripts/x\x7fy.txt", "Win32-forbidden character"),
    ("scripts\\budget.txt", "backslash separator"),
    *((f"scripts/{device}/data.txt", "Windows reserved device name") for device in (
        "COM¹.log", "com²", "CoM³.tar.gz", "lpt¹.txt", "LPT²",
        "NUL .txt", "Aux  .tar.gz", "CONIN$", "conout$.log", "COM0", "lpt0.txt",
    )),
    ("scripts/LpT³   .txt", "Windows reserved device name"),
)
