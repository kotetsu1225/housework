"""Every documented E2E scenario must execute; reject skipped/failed tests."""
import re
import sys
from pathlib import Path
from xml.etree import ElementTree as ET

ranges = {
    "N-AUTH": 6, "N-HOME": 7, "N-TASK": 6, "N-LIST": 5, "N-MEM": 4, "N-NAV": 2,
    "A-AUTH": 10, "A-VAL": 9, "A-PERM": 3, "A-STATE": 5, "A-NET": 4, "A-TENANT": 2,
}
expected = {f"{prefix}-{i}" for prefix, maximum in ranges.items() for i in range(1, maximum + 1)}
root = ET.parse(Path(sys.argv[1])).getroot()
cases = root.findall(".//testcase")
observed = []
nonpassing = []
for case in cases:
    name = case.attrib.get("name", "")
    match = re.search(r"\b[AN]-(?:AUTH|HOME|TASK|LIST|MEM|NAV|VAL|PERM|STATE|NET|TENANT)-\d+\b", name)
    if match:
        observed.append(match.group())
    if any(case.find(tag) is not None for tag in ("failure", "error", "skipped")):
        nonpassing.append(name)
print(f"Playwright: expected={len(expected)}, executed={len(cases)}, nonpassing={len(nonpassing)}")
if missing := expected - set(observed):
    print("Missing scenario IDs:", sorted(missing))
    sys.exit(1)
if len(cases) != len(observed) or len(observed) != len(set(observed)) or set(observed) != expected or nonpassing or not cases:
    print("Duplicate IDs or non-passing cases:", nonpassing)
    sys.exit(1)
