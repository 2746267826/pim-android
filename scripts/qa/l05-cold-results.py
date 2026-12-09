"""Convert the AndroidJUnitRunner status records for separate cold processes to JUnit XML."""
from pathlib import Path
import re
import sys
from xml.etree import ElementTree as ET

root = Path(sys.argv[1])
suite = ET.Element("testsuite", name="L05CalendarColdStartTest", tests="4")
failures = 0
pids = set()
for method in ("firstOpenTodayAndSelectMonth", "newProcessRestoresMonth",
               "unknownModeFallsBackToDay", "wrongTypeFallsBackToDay"):
    raw = (root / f"{method}.txt").read_text()
    case = ET.SubElement(suite, "testcase", classname="com.pim.app.nativework.L05CalendarColdStartTest", name=method)
    codes = re.findall(r"^INSTRUMENTATION_STATUS_CODE: (-?\d+)$", raw, re.M)
    pid = re.search(r"^INSTRUMENTATION_RESULT: calendarPid=(\d+)$", raw, re.M)
    if (codes != ["1", "0"] or f"INSTRUMENTATION_STATUS: test={method}" not in raw
            or not pid or pid[1] in pids or "INSTRUMENTATION_CODE: -1" not in raw):
        failures += 1
        ET.SubElement(case, "failure").text = raw
    else:
        pids.add(pid[1])
        ET.SubElement(case, "system-out").text = f"Android process {pid[1]}"
suite.set("failures", str(failures))
ET.ElementTree(suite).write(root / "calendar-cold.xml", encoding="utf-8", xml_declaration=True)
sys.exit(bool(failures))
