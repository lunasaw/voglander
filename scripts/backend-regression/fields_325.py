"""Join the frozen #287 field review with #325 private HTTP tests. Never read response values."""
import argparse
import csv
import hashlib
import json
import re
from pathlib import Path
from xml.etree import ElementTree

PACKAGE = "io.github.lunasaw.voglander.web.api.runtime.fields"
CONTRACT = "e424053234d89b19f8380ee624d28ee005abd2fec24e1bc47dc1001a3e3dadc0"
DIFFERENCES = "40f9d5a1d6f5621ae52a99dbc2764def350e5d485d2efd3a3447aa6991672208"
FIELDS = "8da02049b6c49915a73b680afa71be94c20edd21f611d0a2b00eff9040528d1f"
DEFERRED = {
    "legacy:plugin-vision-integrated-browser:codes", "legacy:plugin-vision-integrated-browser:map",
    "legacy:plugin-vision-integrated-browser:regions", "legacy:vision-tasks-smoke:map",
    "page:VisionTasks:map", "page:TianyanWorkbench:caps",
}
# A single scoped test can observe multiple endpoints in one business transition.
GROUPS = {
    "IdentityFieldsIT": {
        "permissionCodes": [468952856], "departments": [468952848], "roles": [468952829],
        "users": [468952821, 468952822],
    },
    "TaskFieldsIT": {
        "taskPages": [547546957, 547546958], "taskCounts": [547547064],
        "collectionConstraints": [547547059], "imageAssets": [547546924, 547547053],
        "collectionPages": [547546928],
    },
    "RegionFieldsIT": {
        "directoryAndCameras": [547547057, 547547056], "regionRules": [547546929],
        "deviceMap": [547561423], "channelPages": [468952862],
    },
    "MediaFieldsIT": {
        "topology": [547546719, 547546720], "nodeOptions": [468952874, 547547038],
        "pushPages": [468952913], "streamPages": [468952902],
    },
    "SettingsFieldsIT": {
        "startupHealth": [547547018], "startupSamples": [547547017],
        "runtimeAndPlugins": [547547019, 547546746], "networkAndDevices": [547546679, 547546771],
    },
    "PlaybackFieldsIT": {"labConfig": [469366482], "playbackLinks": [468965183], "nodeConfiguration": [468965174]},
    "ManagedLabFieldsIT": {"managedLab": [469366482]},
}


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def selection():
    return ",".join(f"{PACKAGE}.{suite}#{'+'.join(tests)}" for suite, tests in GROUPS.items())


def methods(row):
    if row["key"] in DEFERRED:
        return []
    found = [(suite, name) for suite, tests in GROUPS.items() for name, ids in tests.items()
             if int(row["endpointId"]) in ids]
    require(found, f"Missing endpoint {row['endpointId']}")
    return found


def check_xml(suite, root):
    full_name = f"{PACKAGE}.{suite}"
    expected = GROUPS[suite]
    cases = root.findall("testcase")
    require(root.get("name") == full_name and int(root.get("tests", -1)) == len(cases) == len(expected),
            f"{suite} missing or duplicate tests")
    require(all(root.get(k) == "0" for k in ("failures", "errors", "skipped")), f"{suite} did not pass")
    require({case.get("name") for case in cases} == set(expected), f"{suite} method set changed")
    for case in cases:
        require(case.get("classname") == full_name and not any(case.findall(k) for k in ("failure", "error", "skipped")),
                f"{suite} invalid method result")


def check_reports(xml, traces):
    expected = {f"TEST-{PACKAGE}.{suite}.xml" for suite in GROUPS}
    require({p.name for p in xml.glob("TEST-*.xml")} == expected, "Unexpected Surefire selection")
    requests = {}
    for suite, names in GROUPS.items():
        check_xml(suite, ElementTree.parse(xml / f"TEST-{PACKAGE}.{suite}.xml").getroot())
        for name in names:
            with (traces / f"field-{suite}-{name}.tsv").open() as source:
                requests[suite, name] = list(csv.reader(source, delimiter="\t"))
    expected = {f"field-{suite}-{name}.tsv" for suite, name in requests}
    require({p.name for p in traces.glob("field-*IT-*.tsv")} == expected, "Unexpected HTTP selection")
    with (traces / "field-config-counts.tsv").open() as source:
        counts = [list(map(int, row)) for row in csv.reader(source, delimiter="\t")]
    # The pinned node supplies 133 registered keys. The frozen A, B and A inputs each supply two.
    require([row[0] for row in counts] == [133, 2, 2, 2] and all(errors == 0 for _, _, _, errors in counts),
            "Missing or failing ZLM key classifications")
    return requests


def matches(route, calls):
    pattern = re.escape(route).replace(re.escape("{id}"), r"[0-9]+").replace(re.escape("{regionCode}"), r"[0-9]{6}")
    return any(re.fullmatch(pattern, path) and status == "200" and code == "0" for path, status, code in calls)


def checked(path, digest):
    data = path.read_bytes()
    require(hashlib.sha256(data).hexdigest() == digest, f"Input changed: {path.name}")
    return data


def evidence(field):
    if field["key"] in DEFERRED:
        return "deferred"
    if field["resolution"] == "开放未声明":
        return {
            "547546928": "absent on item; taskMode carries ONCE",
            "547546957": "absent on list item; capabilities checked on detail",
            "547546929": "absent on snapshot; hasChildren checked on directory",
            "547547056": "absent on camera; version checked on parent",
        }[field["endpointId"]]
    if field["resolution"] == "同型说明推断":
        return "recursive department child"
    if field["resolution"] == "折叠键":
        return "registered and extra keys checked before redaction"
    if field["endpointId"] in {"547546719", "547546720"}:
        return "dynamic keys from scenario 9148038, including unbound state"
    return "business state assertions"


def verify(contract, review, xml, traces, output):
    source = json.loads(checked(contract, CONTRACT))
    differences = checked(review / "differences-165.csv", DIFFERENCES)
    fields = checked(review / "fields-1929.csv", FIELDS)
    rows = [r for r in csv.DictReader(differences.decode("utf-8-sig").splitlines()) if r["owner"] == "后端验收"]
    selected = {r["key"]: r for r in rows}
    require(len(selected) == len(rows) == 119 and DEFERRED <= selected.keys(), "Unexpected scope")
    require({int(row["endpointId"]) for row in rows if methods(row)} ==
            {i for group in GROUPS.values() for ids in group.values() for i in ids}, "Incomplete selection")
    requests = check_reports(xml, traces)
    linked = {m["id"]: m["apiDetailId"] for m in source["mocks"]}
    for key, row in selected.items():
        require(linked[int(row["targetId"])] == int(row["endpointId"]), "Endpoint mismatch")
        require(source["bindings"][source["promotions"][key]] == int(row["targetId"]), "Mock mismatch")
        require(source["promotionSources"][key]["basis"] == row["reference"], "Reference mismatch")
        for method in methods(row):
            require(matches(row["route"], requests[method]), f"Missing successful request for {key}")
    paths = [f for f in csv.DictReader(fields.decode("utf-8-sig").splitlines()) if f["key"] in selected]
    require({f["key"] for f in paths} == selected.keys() and len(paths) == 843, "Incomplete field index")
    with output.open("x", newline="") as report:
        writer = csv.writer(report)
        writer.writerow(["key", "endpointId", "targetId", "reference", "path", "resolution", "method", "retest", "evidence"])
        for field in paths:
            row = selected[field["key"]]
            tests = " ".join(f"{suite}#{name}" for suite, name in methods(row))
            writer.writerow([field[k] for k in ("key", "endpointId", "targetId", "reference", "path", "resolution")]
                            + [tests or "DEFERRED", row["retest"], evidence(field)])
    print(f"{len(requests)} methods, {sum(map(len, requests.values()))} requests, "
          f"{len(rows) - len(DEFERRED)} mappings, {len(DEFERRED)} deferred")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--selection", action="store_true")
    parser.add_argument("paths", type=Path, nargs="*", metavar="PATH",
                        help="contract, review directory, fresh Surefire reports, fresh traces, output CSV")
    options = parser.parse_args()
    if options.selection and not options.paths:
        print(selection())
    elif not options.selection and len(options.paths) == 5:
        verify(*options.paths)
    else:
        parser.error("use --selection or supply five paths")
