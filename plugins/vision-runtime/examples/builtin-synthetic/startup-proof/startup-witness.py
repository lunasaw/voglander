"""Startup-equivalent invocation; no sockets, DB or runtime configuration."""
import json
import os
from pathlib import Path
from catalog import Policy
from startup import snapshot

base = Path("/trusted-catalog")
p = json.loads((base/"fixture-public.json").read_bytes())

def call(index, history, enable=True):
    policy = Policy(enable,bytes.fromhex(p["public"]),p["pins"][index or "valid"],p["epoch"])
    closers = []
    try:
        def open_fd(path):
            if path is None: return None
            fd = os.open(path,os.O_DIRECTORY|os.O_RDONLY|os.O_NOFOLLOW)
            closers.append(fd)
            return fd
        return snapshot(open_fd(base/index if index else None),
                        open_fd(Path("/history")/history if history else None),policy)
    finally:
        for fd in closers: os.close(fd)

first = call("valid","valid")
assert first == call("valid","valid")
assert first["status"]=="AVAILABLE" and len(first["items"])==4 and first["publication"]=="NOT_EVALUATED"
assert {v["id"] for v in first["items"]} == {
    "startup-historical-vision-person-online","startup-historical-vision-person-offline",
    "startup-historical-vision-face-online","startup-historical-vision-face-offline"}
for item in first["items"]:
    assert item["synthetic"] and item["archiveAnchorsMs"] == {"firstHit":600,"unobserved":1900,"nextConfirmedHit":2500}
    assert "历史合成示例" in item["note"] and "计入业务事件" in item["note"]
assert not any(x in json.dumps(first) for x in (".mp4",".ts","http://","https://"))
print(json.dumps({"case":"cold-start-repeat","snapshot":first},sort_keys=True,ensure_ascii=False))

for case,idx,mnt,en,status,items,reasons in [
    ("disabled",None,None,False,"ABSENT",0,[]),
    ("catalog-not-mounted",None,"valid",True,"ABSENT",4,["CATALOG_NOT_PROVISIONED"]*4),
    ("catalog-tamper","bad-sig","valid",True,"REJECTED",0,[]),
    ("catalog-zip-missing","missing-zip","valid",True,"ABSENT",4,["CATALOG_ARTIFACT_NOT_PROVISIONED"]*2),
    ("media-not-mounted","valid",None,True,"ABSENT",4,["HISTORICAL_MEDIA_NOT_PROVISIONED"]*4),
    ("evidence-not-present","valid","no-report",True,"ABSENT",4,["HISTORICAL_REPORT_NOT_PROVISIONED"]*4),
    ("one-missing","valid","one-missing",True,"ABSENT",4,["HISTORICAL_MEDIA_NOT_PROVISIONED"]),
    ("same-size-media-tamper","valid","bad-media",True,"REJECTED",0,[]),
    ("evidence-tamper","valid","bad-report",True,"REJECTED",0,[]),
]:
    data = call(idx,mnt,en)
    assert data["status"]==status and len(data["items"])==items and data["publication"]=="NOT_EVALUATED",(case,data)
    assert sorted(i["reason"] for i in data["items"] if "reason" in i)==sorted(reasons)
    print(json.dumps({"case":case,"status":data["status"],"items":len(data["items"]),"reasons":reasons,"pass":True}))
