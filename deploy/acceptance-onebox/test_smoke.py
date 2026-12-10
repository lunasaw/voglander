"""Offline resource-safety checks with a fake Docker client (does not run Docker)."""
import json
import unittest
from unittest.mock import patch

import smoke


class FakeDocker:
    def __init__(self):
        self.commands = []
        self.labels = {}
        self.ids = iter("a" * 64 if i % 2 == 0 else "b" * 64 for i in range(8))
        self.port = "127.0.0.1:39218"

    def __call__(self, *args):
        self.commands.append(args)
        if args[:2] == ("network", "create") or args[:2] == ("volume", "create"):
            name = args[-1]
            identity = name if args[0] == "volume" else next(self.ids)
            self.labels[identity] = {smoke.OWN_LABEL: args[3].split("=", 1)[1]}
            return identity
        if args[0] == "run":
            identity = next(self.ids)
            self.labels[identity] = {smoke.OWN_LABEL: args[args.index("--label") + 1].split("=", 1)[1]}
            return identity
        if args[1] == "inspect":
            record = {"Labels": self.labels[args[2]]}
            return json.dumps([{"Config": record} if args[0] == "container" else record])
        if args[0] == "port":
            return self.port
        if args[1] == "rm":
            del self.labels[args[-1]]
            return ""
        raise AssertionError(args)


class IsolationTest(unittest.TestCase):
    def test_context_override_cannot_hide_a_remote_daemon(self):
        with patch.dict(smoke.os.environ, {"DOCKER_CONTEXT": "remote", "DOCKER_HOST": "unix:///var/run/docker.sock"}, clear=True):
            with patch.object(smoke, "docker", side_effect=["remote", "ssh://example.invalid"]):
                with self.assertRaises(RuntimeError):
                    smoke.local_endpoint()


    def test_rejects_nonloopback_reserved_and_multiport_mappings(self):
        for val in ("0.0.0.0:39200", "::1:39200", "127.0.0.1:18949", "127.0.0.1:28181",
                    "127.0.0.1:18080", "127.0.0.1:39201\n127.0.0.1:39202", "127.0.0.1:80"):
            with self.subTest(val=val), self.assertRaises(ValueError):
                smoke.localhost(val)
        self.assertEqual(smoke.localhost("127.0.0.1:39200"), "http://127.0.0.1:39200")

    def test_selected_local_resources_removed_in_reverse_order(self):
        mock = FakeDocker()
        state = smoke.Disposable("scope", mock)
        ctr, address = smoke.provision(state, "a", "sha256:" + "0" * 64)
        self.assertEqual(ctr, "b" * 64)
        self.assertEqual(address, "http://127.0.0.1:39218")
        command = next(a for a in mock.commands if a[0] == "run")
        self.assertIn(("--publish", "127.0.0.1::8080"), tuple(zip(command, command[1:])))
        self.assertIn(("--network", "voglander-onebox-qa-scope-a"), tuple(zip(command, command[1:])))
        state.close()
        self.assertEqual(mock.labels, {})
        self.assertEqual([x[0] for x in mock.commands if x[1] == "rm"], ["container", "volume", "network"])

    def test_refuses_foreign_owner_and_does_not_sweep(self):
        mock = FakeDocker()
        state = smoke.Disposable("mine", mock)
        mock.labels["foreign"] = {smoke.OWN_LABEL: "other"}
        with self.assertRaises(RuntimeError):
            state.remove("container", "foreign")
        state.track("container", "foreign")
        with self.assertRaises(RuntimeError):
            state.close()
        self.assertIn("foreign", mock.labels)
        self.assertFalse(any(c[1] == "rm" for c in mock.commands))

    def test_cleanup_survives_failed_public_port_check(self):
        mock = FakeDocker()
        mock.port = "0.0.0.0:39218"
        state = smoke.Disposable("scope", mock)
        with self.assertRaises(ValueError):
            smoke.provision(state, "a", "sha256:" + "0" * 64)
        state.close()
        self.assertEqual(mock.labels, {})


if __name__ == "__main__":
    unittest.main()
