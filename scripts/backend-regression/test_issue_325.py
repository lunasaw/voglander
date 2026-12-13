"""Offline checks for the field-review gate. No private input or network required."""
import re
import unittest
from pathlib import Path
from xml.etree import ElementTree

from fields_325 import DEFERRED, GROUPS, PACKAGE, check_xml, evidence, matches, methods, selection


class FieldScopeTest(unittest.TestCase):
    def test_selection(self):
        root = Path(__file__).resolve().parents[2]
        folder = root / "voglander-web/src/test/java" / PACKAGE.replace(".", "/")
        suites = {p.stem for p in folder.glob("*IT.java")}
        self.assertEqual(set(GROUPS), suites)
        for suite in suites:
            text = (folder / (suite + ".java")).read_text()
            declared = re.findall(r"@Test\s+void (\w+)\(", text)
            self.assertCountEqual(GROUPS[suite], declared)
        self.assertEqual(25, sum(len(names) for names in GROUPS.values()))
        self.assertEqual(32, len({i for names in GROUPS.values() for ids in names.values() for i in ids}))
        self.assertEqual(7, len(selection().split(",")))

    def test_deferred(self):
        self.assertEqual(6, len(DEFERRED))
        for key in DEFERRED:
            self.assertEqual([], methods({"key": key}))
        self.assertEqual([("RegionFieldsIT", "deviceMap")],
                         methods({"key": "page:SyntheticFaceRoute:map", "endpointId": "547561423"}))
        with self.assertRaises(ValueError):
            methods({"key": "unmapped", "endpointId": "0"})

    def test_non_literal_evidence(self):
        field = {"key": "preview:547546928", "endpointId": "547546928", "resolution": "开放未声明"}
        self.assertIn("absent on item", evidence(field))
        field["endpointId"] = "0"
        with self.assertRaises(KeyError):
            evidence(field)
        field["key"] = "page:VisionTasks:map"
        self.assertEqual("deferred", evidence(field))

    def test_missing_or_skipped(self):
        suite = "IdentityFieldsIT"
        full_name = PACKAGE + "." + suite
        report = ElementTree.Element("testsuite", name=full_name, tests="4", skipped="0", failures="0", errors="0")
        with self.assertRaises(ValueError):
            check_xml(suite, report)
        for name in GROUPS[suite]:
            ElementTree.SubElement(report, "testcase", classname=full_name, name=name)
        check_xml(suite, report)
        report[1].set("name", report[0].get("name"))
        with self.assertRaises(ValueError):
            check_xml(suite, report)
        report[1].set("name", list(GROUPS[suite])[1])
        ElementTree.SubElement(report[0], "skipped")
        with self.assertRaises(ValueError):
            check_xml(suite, report)

    def test_trace_matching(self):
        route = "GET /user/{id}"
        self.assertTrue(matches(route, [("GET /user/31", "200", "0")]))
        for path, status, code in [
            ("GET /user/list", "200", "0"), ("POST /user/31", "200", "0"), ("GET /user/31/detail", "200", "0"),
            ("GET /user/31", "403", "403"), ("GET /user/31", "200", "500"),
        ]:
            self.assertFalse(matches(route, [(path, status, code)]))


if __name__ == "__main__":
    unittest.main()
