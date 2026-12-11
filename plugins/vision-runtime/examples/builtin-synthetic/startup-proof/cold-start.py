"""Start the inventory reader in a fresh process and emit one canonical snapshot."""
from json import dumps, loads
import os
from pathlib import Path
from catalog import Policy
from startup import snapshot

p=loads(Path("/trusted-catalog/fixture-public.json").read_bytes())
read=os.O_DIRECTORY|os.O_RDONLY|os.O_NOFOLLOW
first=os.open("/trusted-catalog/valid",read)
try:
    second=os.open("/history/valid",read)
    try:
        state=snapshot(first,second,Policy(True,bytes.fromhex(p["public"]),p["pins"]["valid"],p["epoch"]))
        assert state["status"]=="AVAILABLE" and len(state["items"])==4
        print(dumps(state,sort_keys=True,ensure_ascii=False))
    finally:
        os.close(second)
finally:
    os.close(first)
