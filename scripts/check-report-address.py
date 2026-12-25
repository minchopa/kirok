#!/usr/bin/env python3
"""Where a built app sends error reports, read from the APK or AAB itself.

check-report-address.py none FILE..      every build of this version, the GitHub release too: not a letter of an address
check-report-address.py staging FILE..   the build for the round trip (perf with -Pkirok.reportStaging=true)

Prints what is in each file; ends with 1 when that is not what it must be."""
import re
import sys
import zipfile

EXPECTED = {"staging": {b"https://kirok-report-staging.minchopa.workers.dev/v1/report"}, "none": set()}
# The end of a text in a dex file is a zero byte; whatever else follows belongs to the address.
ADDRESS = re.compile(rb"https?://[A-Za-z0-9.-]*workers\.dev[^\x00]{0,200}")
# The last one finds a relay under any other name.
TRACES = (b"workers.dev", b"kirok-report", b"/v1/report")


def main() -> int:
    if len(sys.argv) < 3 or sys.argv[1] not in EXPECTED:
        print(__doc__, file=sys.stderr)
        return 2
    want = EXPECTED[sys.argv[1]]
    failed = False
    for path in sys.argv[2:]:
        found, traces, code = set(), 0, 0
        with zipfile.ZipFile(path) as z:
            for name in z.namelist():
                data = z.read(name)
                code += name.endswith(".dex")
                found.update(ADDRESS.findall(data))
                rest = ADDRESS.sub(b"", data)
                traces += sum(rest.count(t) + rest.count(t.decode().encode("utf-16-le")) for t in TRACES)
        ok = code > 0 and found == want and traces == 0
        failed |= not ok
        print(f"{'ok  ' if ok else 'BAD '} {sys.argv[1]:8} {path}: {', '.join(sorted(a.decode('ascii', 'replace') for a in found)) or 'no address'}"
              + (f", {traces} other traces" if traces else "") + ("" if code else ", no code in it"))
    return 1 if failed else 0


sys.exit(main())
