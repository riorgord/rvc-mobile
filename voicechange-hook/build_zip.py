#!/usr/bin/env python3
"""Build voicechange_hook_replacer module zip from ./module.

- Forces LF line endings on text files (module.prop / *.sh / *.rule / *.md).
- Keeps exec bit for *.sh, 0644 for everything else.
- Payload .so files are OPTIONAL (skeleton build): missing ones are reported
  but do not fail the build.
- Usage: python build_zip.py [output.zip]
"""
import os
import sys
import zipfile

ROOT = os.path.dirname(os.path.abspath(__file__))
MOD = os.path.join(ROOT, "module")
OUT = sys.argv[1] if len(sys.argv) > 1 else os.path.join(ROOT, "voicechange_hook_replacer.zip")

TEXT_EXT = (".sh", ".prop", ".rule", ".md", ".txt")
EXPECTED = [
    "system/lib64/libvoicechange.so",
    "system/lib64/libXiaoMiMagicVoice.so",
    "system/system_ext/lib64/libvoicechange.so",
    "system/system_ext/lib64/libXiaoMiMagicVoice.so",
    "system/system_ext/lib64/libYouMeMagicVoiceEngine.so",
]


def collect():
    files = []
    for dirpath, dirnames, filenames in os.walk(MOD):
        dirnames[:] = sorted(d for d in dirnames if not d.startswith("."))
        for fn in sorted(filenames):
            if fn.startswith("."):
                continue
            full = os.path.join(dirpath, fn)
            rel = os.path.relpath(full, MOD).replace(os.sep, "/")
            files.append((rel, full))
    return files


def main():
    files = collect()
    names = {rel for rel, _ in files}
    missing = [p for p in EXPECTED if p not in names]
    with zipfile.ZipFile(OUT, "w", zipfile.ZIP_DEFLATED) as z:
        for rel, full in files:
            with open(full, "rb") as f:
                data = f.read()
            if rel.endswith(TEXT_EXT):
                data = data.replace(b"\r\n", b"\n")
            mode = 0o755 if (rel.endswith(".sh") or rel == "rvc_vc_relay") else 0o644
            info = zipfile.ZipInfo(rel)
            info.external_attr = mode << 16
            info.compress_type = zipfile.ZIP_DEFLATED
            z.writestr(info, data)
    print("wrote %s (%d bytes, %d files)" % (OUT, os.path.getsize(OUT), len(files)))
    if missing:
        print("NOTE: payload libs absent (install is a no-op for these paths):")
        for m in missing:
            print("  -", m)


if __name__ == "__main__":
    main()
