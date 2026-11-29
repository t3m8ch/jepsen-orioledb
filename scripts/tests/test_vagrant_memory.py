"""Check per-VM RAM configuration without changing the shared lab."""
import json
import os
import shutil
import subprocess
import unittest
from pathlib import Path

PROBE = Path(__file__).with_name("vagrant_memory.rb")
DEFAULTS = {f"n{i}": 1536 for i in range(1, 6)}


@unittest.skipUnless(shutil.which("ruby"), "Ruby is needed to evaluate the Vagrantfile")
class VagrantMemoryTests(unittest.TestCase):
    def configure(self, **overrides):
        env = dict(os.environ)
        for i in range(1, 6):
            env.pop(f"LAB_N{i}_MEMORY_MIB", None)
        env.update(LAB_DEBIAN_RELEASE="bookworm", LAB_DEBIAN_VERSION="12",
                   LAB_APT_SNAPSHOT="unused", LAB_RUNTIME_PACKAGES="unused", **overrides)
        return subprocess.run(["ruby", str(PROBE)], env=env, capture_output=True, text=True)

    def assert_memory(self, expected, **overrides):
        result = self.configure(**overrides)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(json.loads(result.stdout), expected)

    def test_default_for_all_nodes(self):
        self.assert_memory(DEFAULTS)

    def test_independent_overrides(self):
        self.assert_memory(dict(DEFAULTS, n2=3072, n5=4096),
                           LAB_N2_MEMORY_MIB="3072", LAB_N5_MEMORY_MIB="4096")

    def test_invalid_values(self):
        for value in ("", "0", "-1", "3.5", "3GiB", " 3072", "3072\n"):
            with self.subTest(value=value):
                result = self.configure(LAB_N5_MEMORY_MIB=value)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("LAB_N5_MEMORY_MIB must be a positive integer in MiB", result.stderr)
