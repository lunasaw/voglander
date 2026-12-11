"""Read-only historical synthetic examples, no plugin installation, no startup task writing."""
from hashlib import sha256
import json
import os
import stat

from catalog import inspect, Policy

SOURCE = "STARTUP_SAMPLE"
REPORT_PIN = "ca08db26290c399dd1d378a27f1f3cb2a15908e31c478ef3720bf9e69ac5515f"
PINNED = {
    "face": {
        "offline": "9166f48153e923f09f0bea0ee62575c3fbf4b5667a21ef65080b2156067877da",
        "online": "52bc99d765873139bfcf7499bad1b4f1c5b09310150cbfc8e0f6384c4cce11e5",
    },
    "person": {
        "offline": "79fbbef1c119a97422b2c50ded1679478ac0a8098e8eceb6fdae454710af07f0",
        "online": "22881059987a632266a3500458521beca61e7d056a258f847f083593e634ae7d",
    },
}
LABEL = {"face":"虚构面部类别", "person":"虚构人形类别"}
SUFFIX = {"offline":".mp4", "online":".ts"}
ARCHIVE = {"offline":"离线录像样例", "online":"模拟流历史样例"}

def _dir_ro(fd):
    mode = os.fstat(fd).st_mode
    if not (stat.S_ISDIR(mode) and not mode & 0o022 and os.fstatvfs(fd).f_flag & os.ST_RDONLY):
        raise ValueError("untrusted media directory")

def _fixed_bytes(fd, name, digest, cap):
    flags = os.O_RDONLY|os.O_NOFOLLOW|os.O_CLOEXEC|os.O_NONBLOCK
    with os.fdopen(os.open(name,flags,dir_fd=fd),"rb") as f:
        meta = os.fstat(f.fileno())
        if not (stat.S_ISREG(meta.st_mode) and 0 < meta.st_size <= cap and not meta.st_mode & 0o022):
            raise ValueError("untrusted artifact")
        data = f.read(cap+1)
        if len(data)!=meta.st_size or sha256(data).hexdigest()!=digest:
            raise ValueError("material digest mismatch")
        return data

def _item(kind, mode, state, reason=None, anchors=None):
    data = {
        "id":f"startup-historical-vision-{kind}-{mode}",
        "category":"VISION",
        "title":LABEL[kind],
        "type":ARCHIVE[mode],
        "exampleValue":("已核验历史素材" if state=="AVAILABLE" else "缺少历史素材" if state=="ABSENT" else "历史素材核验失败"),
        "note":"历史合成示例，不是当前在线任务，不计入业务事件或统计，没有真实人物身份。",
        "artifactStatus":state,
        "synthetic":True,
    }
    if reason:
        data["reason"] = reason
    if anchors:
        data["archiveAnchorsMs"] = anchors
    return data

def _all_items(state, reason):
    return [_item(k,m,state,reason) for k,modes in PINNED.items() for m in modes]

def _anchors(report, kind, mode):
    channel = report["channels"][kind][mode]
    events, seeks = channel["events"], channel["seekChecks"]
    if (report["failures"] or channel["decoded"]!=44 or channel["negativeCount"]!=21 or len(events)!=23
            or [x["frame"] for x in seeks]!=[6,19,25] or not all(x["matchesDetectionInput"] for x in seeks)
            or [x["detections"] for x in seeks]!=[1,0,1]):
        raise ValueError("fixture report no longer agrees with reviewed acceptance")
    return {"firstHit":600,"unobserved":1900,"nextConfirmedHit":2500}

def snapshot(catalog_fd=None, media_fd=None, policy=Policy()):
    """Accept known descriptors from trusted startup only, return deterministic data projection."""
    verified = inspect(catalog_fd,policy)
    out = {"schemaVersion":1,"source":SOURCE,"scope":"HISTORICAL_SYNTHETIC_ONLY","publication":"NOT_EVALUATED",
           "status":verified["status"],"items":[]}
    if verified["status"]=="REJECTED":
        return dict(out,reason="CATALOG_REJECTED")
    if not policy.enabled:
        return dict(out,reason="DISABLED")
    if not verified.get("entries"):
        return dict(out,items=_all_items("ABSENT","CATALOG_NOT_PROVISIONED"))
    if media_fd is None:
        return dict(out,status="ABSENT",items=_all_items("ABSENT","HISTORICAL_MEDIA_NOT_PROVISIONED"))
    try:
        _dir_ro(media_fd)
        report = json.loads(_fixed_bytes(media_fd,"video-result.json",REPORT_PIN,128*1024))
    except FileNotFoundError:
        return dict(out,status="ABSENT",items=_all_items("ABSENT","HISTORICAL_REPORT_NOT_PROVISIONED"))
    except (OSError,ValueError):
        return dict(out,status="REJECTED",reason="HISTORICAL_REPORT_UNTRUSTED")
    by_model = {x["id"]:x["status"] for x in verified["entries"]}
    for k,modes in PINNED.items():
        for m,digest in modes.items():
            if by_model.get("voglander.synthetic-"+k)!="AVAILABLE":
                out["items"].append(_item(k,m,"ABSENT","CATALOG_ARTIFACT_NOT_PROVISIONED"))
                continue
            try:
                _fixed_bytes(media_fd,k+SUFFIX[m],digest,256*1024)
                out["items"].append(_item(k,m,"AVAILABLE",anchors=_anchors(report,k,m)))
            except FileNotFoundError:
                out["items"].append(_item(k,m,"ABSENT","HISTORICAL_MEDIA_NOT_PROVISIONED"))
            except (OSError,ValueError,TypeError,KeyError):
                # Withhold the complete gallery on tampered signed/provenance inputs.
                return dict(out,status="REJECTED",reason="HISTORICAL_MEDIA_UNTRUSTED",items=[])
    out["status"] = "AVAILABLE" if all(x["artifactStatus"]=="AVAILABLE" for x in out["items"]) else "ABSENT"
    return out
