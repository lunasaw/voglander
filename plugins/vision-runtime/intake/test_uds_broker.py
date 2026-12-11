import base64
import hashlib
import io
import json
import os
import pathlib
import struct
import sys
import tempfile
import unittest
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

here=pathlib.Path(__file__).resolve()
runtime=pathlib.Path(os.environ.get("VISION_VALIDATOR_ROOT",here.parents[1]))
sys.path[:0]=[str(here.parent),str(runtime),str(runtime/"tests")]
from broker_wire import MAX_FRAME, PROTOCOL, Rejected
from receipt_projection import signing_bytes
from uds_broker import RootlessPodman, answer, private_key
from validator_child import validate
from test_artifact_validation import fixture, payload

def upload(data,*,sha=None,site="site-a"):
    header=json.dumps({"protocol":PROTOCOL,"site":site,"ticket":"f"*32,"compressedBytes":len(data),
                       "zipSha256":sha or hashlib.sha256(data).hexdigest()}).encode()
    return io.BytesIO(struct.pack(">I",len(header))+header+data)

def parser_only(staged):
    # Exercise exact #151 static validator with synthetic fixture, never an archive entrypoint.
    try:
        report=validate(staged)
    except Rejected as error:
        report={"errorCode":error.code}
    return json.dumps(report).encode()

class BrokerTests(unittest.TestCase):
    def exchange(self,body,worker=parser_only):
        signer=Ed25519PrivateKey.generate()
        with tempfile.TemporaryDirectory() as root:
            result=answer(body,root,"site-a","b"*64,worker,signer,lambda:1000)
        signer.public_key().verify(base64.b64decode(result["signature"],validate=True),signing_bytes(result["receipt"]))
        return result["receipt"]

    def test_exact_static_fixture_signs_hash_bound_receipt(self):
        files,manifest=fixture()
        raw=payload(files,manifest)
        proof=self.exchange(upload(raw))
        self.assertEqual(proof["pluginId"],manifest["id"])
        self.assertEqual(proof["profiles"],["cpu"])
        self.assertEqual(proof["validUntilEpochMs"],121000)
        self.assertEqual(proof["zipSha256"],hashlib.sha256(raw).hexdigest())

    def test_wrong_site_sha_and_invalid_bundle_never_sign(self):
        f,m=fixture()
        raw=payload(f,m)
        with self.assertRaisesRegex(Rejected,"REQUEST_INVALID"): self.exchange(upload(raw,site="other-site"))
        with self.assertRaisesRegex(Rejected,"BUNDLE_DIGEST_MISMATCH"): self.exchange(upload(raw,sha="0"*64))
        with self.assertRaisesRegex(Rejected,"ZIP_STATIC_REJECTED"): self.exchange(upload(payload(f,m,corrupt="models/a.onnx")))
        m["version"]="1.2.3-rc.1"
        with self.assertRaisesRegex(Rejected,"BUNDLE_OUTSIDE_CONTRACT"): self.exchange(upload(payload(f,m)))
        with self.assertRaisesRegex(Rejected,"REQUEST_INVALID"): self.exchange(io.BytesIO(struct.pack(">I",MAX_FRAME+1)))
        with self.assertRaisesRegex(Rejected,"REQUEST_INVALID"): self.exchange(io.BytesIO(upload(raw).getvalue()+b"x"))

    def test_controlled_oci_contract_and_creation_checks(self):
        command=RootlessPodman.command("localhost/voglander-static-validator@sha256:"+"a"*64)
        self.assertIn("--network=none",command)
        self.assertIn("--pull=never",command)
        self.assertIn("--read-only",command)
        self.assertIn("--cap-drop=ALL",command)
        self.assertIn("--user=65534:65534",command)
        self.assertNotIn("--mount",command)
        data={"HostConfig":{"NetworkMode":"none","Privileged":False,"ReadonlyRootfs":True},
              "Config":{"User":"65534:65534"},"Mounts":[]}
        RootlessPodman.verify_created(data)
        for changed in (dict(data,Mounts=[{"Type":"bind","Destination":"/secret"}]),
                        dict(data,HostConfig=dict(data["HostConfig"],NetworkMode="bridge"))):
            with self.assertRaises(Rejected): RootlessPodman.verify_created(changed)

    def test_secret_loader_rejects_public_file_and_symlink(self):
        with tempfile.TemporaryDirectory() as state:
            p=pathlib.Path(state,"key")
            p.write_bytes(b"not a key")
            p.chmod(0o644)
            with self.assertRaises(Rejected): private_key(p)
            link=p.with_name("key-link")
            link.symlink_to(p)
            with self.assertRaises(OSError): private_key(link)

if __name__=="__main__":
    unittest.main()
