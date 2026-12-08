import hashlib
import pathlib
import sys
import tempfile
import unittest

here = pathlib.Path(__file__).resolve()
sys.path.insert(0, str(here.parent))
from receipt_projection import IntakeContractError, project_receipt, signing_bytes

# Paired fixture from #151. The test always statically validates the ZIP, not imports from it.
runtime = pathlib.Path(__import__("os").environ.get("VISION_VALIDATOR_ROOT", here.parents[1]))
sys.path.insert(0, str(runtime))
sys.path.insert(0, str(runtime / "tests"))
from artifact_validation import validate_bundle
from test_artifact_validation import fixture, payload

class IntakeProjectionTest(unittest.TestCase):
    def project(self, manifest_change=None, expect_wrong_sha=False):
        files, manifest = fixture()
        if manifest_change:
            manifest_change(manifest)
        data = payload(files, manifest)
        with tempfile.TemporaryDirectory() as home:
            artifact = pathlib.Path(home, "fixture.zip")
            artifact.write_bytes(data)
            verified = validate_bundle(artifact)
            return project_receipt(verified, site="site-a", ticket="f"*32,
                                   expected_zip_sha256="0"*64 if expect_wrong_sha else hashlib.sha256(data).hexdigest(),
                                   validator_sha256="c"*64, valid_until_epoch_ms=1796733600000)

    def test_real_static_validation_projects_exact_raw_manifest_hash(self):
        proof = self.project()
        self.assertEqual(proof["pluginId"],"com.example.test")
        self.assertEqual(proof["profiles"],["cpu"])
        self.assertRegex(proof["manifestSha256"],r"^[0-9a-f]{64}$")
        self.assertEqual(proof["validUntilEpochMs"],1796733600000)

    def test_static_pass_does_not_admit_incompatible_registration(self):
        for patch in ({"id":"counter"}, {"version":"1.2.3-rc.1"}):
            with self.subTest(patch=patch), self.assertRaisesRegex(IntakeContractError, "supported Intake v1"):
                self.project(lambda manifest: manifest.update(patch))
        with self.assertRaisesRegex(IntakeContractError, "supported Intake v1"):
            self.project(lambda manifest: manifest["runtimes"][0].update(id="a"*49))
        with self.assertRaisesRegex(IntakeContractError, "digest"):
            self.project(expect_wrong_sha=True)

    def test_java_signing_vector(self):
        fields = dict(site="site-a",ticket="f"*32,zipSha256="a"*64,manifestSha256="b"*64,pluginId="com.example.counter",
                      version="1.2.3",profiles=["linux-64-cpu","linux-64-cuda"],validatorSha256="c"*64,validUntilEpochMs=1796733600000)
        self.assertEqual(hashlib.sha256(signing_bytes(fields)).hexdigest(),"61a7fc0cdc48af44c68efabe64258639d3ff1bfb64841a9abadca6fbc7211369")

if __name__ == "__main__":
    unittest.main()
