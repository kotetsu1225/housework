"""Report actual Gradle JUnit XML counts and reject empty/skipped/failed suites."""
import os
import sys
from pathlib import Path
from xml.etree import ElementTree as ET

directory = Path(sys.argv[1])
files = sorted(directory.glob("TEST-*.xml"))
total = {key: 0 for key in ("tests", "failures", "errors", "skipped")}
for path in files:
    suite = ET.parse(path).getroot()
    for key in total:
        total[key] += int(suite.get(key, 0))

summary = (
    f"{directory.name}: classes={len(files)}, "
    f"tests={total['tests']}, failures={total['failures']}, "
    f"errors={total['errors']}, skipped={total['skipped']}"
)
print(summary)
if os.environ.get("GITHUB_STEP_SUMMARY"):
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as output:
        output.write(summary + "\n")
if not files or total["tests"] == 0 or any(total[key] for key in ("failures", "errors", "skipped")):
    sys.exit("Missing test results or non-passing tests; do not treat baseline as green.")
