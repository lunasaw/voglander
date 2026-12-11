"""Receipt projection for the trusted offline ZIP validator.

This module has no signing key, socket listener or execution entry point. The
deployment broker must run the existing static validator inside an independently
configured network-disabled, read-only container before projecting or signing a
result.
"""
import re

_SITE = re.compile(r"[a-z0-9_-]{1,96}\Z")
_TICKET = re.compile(r"[a-f0-9]{32}\Z")
_SHA = re.compile(r"[a-f0-9]{64}\Z")
_MANIFEST_ID = re.compile(r"[a-z][a-z0-9-]*(?:\.[a-z][a-z0-9-]*)*\Z")
_REGISTRY_ID = re.compile(r"[a-z0-9]+(?:[.-][a-z0-9]+){1,9}\Z")
_VERSION = re.compile(r"(?:0|[1-9][0-9]{0,7})(?:\.(?:0|[1-9][0-9]{0,7})){2}\Z")
_PROFILE = re.compile(r"[a-z0-9][a-z0-9.-]{0,47}\Z")

class IntakeContractError(ValueError):
    """A statically valid archive is outside the common v1 Intake contract."""

def _has(pattern, item):
    return isinstance(item,str) and bool(pattern.fullmatch(item))

def project_receipt(verified, *, site, ticket, expected_zip_sha256, validator_sha256, valid_until_epoch_ms):
    """Project a #151 VerifiedBundle to an unsigned #153 ValidationReceipt."""
    if not (_has(_SITE,site) and _has(_TICKET,ticket) and _has(_SHA,expected_zip_sha256)
            and _has(_SHA,validator_sha256) and type(valid_until_epoch_ms) is int and valid_until_epoch_ms>0):
        raise IntakeContractError("invalid receipt envelope")
    if verified.sha256 != expected_zip_sha256:
        raise IntakeContractError("staged ZIP digest does not match static validator output")
    plugin_id = verified.manifest.get("id")
    version = verified.manifest.get("version")
    profiles = sorted(verified.profile_artifacts)
    expected_profiles = [profile["id"] for profile in verified.manifest.get("runtimes", [])]
    manifest_sha = verified.files.get("plugin.yaml")
    if not (_has(_MANIFEST_ID,plugin_id) and len(plugin_id)<=96 and _has(_REGISTRY_ID,plugin_id)
            and _has(_VERSION,version) and _has(_SHA,manifest_sha) and 0<len(profiles)<=8
            and profiles==sorted(expected_profiles) and all(_has(_MANIFEST_ID,p) and _has(_PROFILE,p) for p in profiles)):
        raise IntakeContractError("manifest is statically valid but outside the supported Intake v1 registration subset")
    return dict(site=site,ticket=ticket,zipSha256=expected_zip_sha256,manifestSha256=manifest_sha,pluginId=plugin_id,
                version=version,profiles=profiles,validatorSha256=validator_sha256,validUntilEpochMs=valid_until_epoch_ms)

def signing_bytes(receipt):
    """The broker independently validates the returned projection before signing."""
    return ("\n".join(("voglander.vision.intake.v1",receipt["site"],receipt["ticket"],receipt["zipSha256"],
            receipt["manifestSha256"],receipt["pluginId"],receipt["version"],",".join(receipt["profiles"]),
            receipt["validatorSha256"],str(receipt["validUntilEpochMs"])))+"\n").encode("ascii")
