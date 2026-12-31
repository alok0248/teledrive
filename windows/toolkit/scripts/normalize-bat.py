"""Normalise the toolkit's .bat files to CRLF and strip any BOM.

cmd.exe mis-parses labels/goto when a batch file has LF-only line endings, and
write_file writes LF. Run this after editing any .bat in this toolkit.
"""
import sys
from pathlib import Path

BIN = Path(__file__).resolve().parent.parent / "bin"
targets = sorted(BIN.glob("*.bat"))

if not targets:
    print("no .bat files found in", BIN)
    sys.exit(1)

rc = 0
for p in targets:
    raw = p.read_bytes()
    had_bom = raw.startswith(b"\xef\xbb\xbf")
    if had_bom:
        raw = raw[3:]
    # collapse any CRLF/LF/CR mix down to LF, then rebuild as CRLF
    text = raw.replace(b"\r\n", b"\n").replace(b"\r", b"\n")
    normalised = text.replace(b"\n", b"\r\n")
    changed = (normalised != raw) or had_bom
    if changed:
        p.write_bytes(normalised)
    lf = normalised.count(b"\n")
    bare_lf = normalised.count(b"\n") - normalised.count(b"\r\n")
    print(f"{p.name:24} {'fixed' if changed else 'ok':6} lines={lf:4} bare_LF={bare_lf} bom={had_bom}")
    if bare_lf:
        rc = 1
print("RESULT:", "OK - all CRLF, no BOM" if rc == 0 else "FAIL")
sys.exit(rc)
