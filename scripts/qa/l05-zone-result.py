"""Preserve the raw AndroidJUnitRunner result for the independent New York process."""
import re
import sys
from pathlib import Path
from xml.etree import ElementTree as ET

directory = Path(sys.argv[1])
raw = (directory / "new-york.txt").read_text()
method = "selectedBeijingDayReadsAndOpensTheMidnightOccurrence"
passed = (re.findall(r"^INSTRUMENTATION_STATUS_CODE: (-?\d+)$", raw, re.M) == ["1", "0"]
          and f"INSTRUMENTATION_STATUS: test={method}" in raw and "INSTRUMENTATION_CODE: -1" in raw)
suite = ET.Element("testsuite", name="L05CalendarRepairAcceptanceTest.America_New_York",
                   tests="1", failures=str(int(not passed)), skipped="0")
case = ET.SubElement(suite, "testcase", classname="com.pim.app.nativework.L05CalendarRepairAcceptanceTest", name=method)
if not passed:
    ET.SubElement(case, "failure").text = raw
ET.ElementTree(suite).write(directory / "new-york.xml", encoding="utf-8", xml_declaration=True)
sys.exit(int(not passed))
