"""Exercise the guest's cgroup exit check against a temporary directory."""
from pathlib import Path
import subprocess
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().parents[2] / "jepsen/resources/kill-postgres-cgroup.sh"


class KillPostgresCgroupTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.group = Path(temp.name) / "jepsen-postgresql.service"
        self.group.mkdir()
        self.kill = self.group / "cgroup.kill"
        self.kill.touch()
        self.events = self.group / "cgroup.events"
        self.events.write_text("populated 1\nfrozen 0\n")

    def run_script(self, mode="required", after_signal=":", budget="2s"):
        # Change the fake kernel state only after the script has written to kill.
        return subprocess.run(
            ["bash", "-ec", '''
if [[ $4 != : ]]; then
    (until [[ -s $3/cgroup.kill ]]; do sleep 0.01; done; eval "$4") &
    trap 'kill "$!" 2>/dev/null || true' EXIT
fi
timeout "$5" bash "$1" "$2" "$3"
''', "bash", str(SCRIPT), mode, str(self.group), after_signal, budget],
            capture_output=True, text=True, timeout=5,
        )

    def test_polls_until_empty(self):
        result = self.run_script(after_signal='printf "populated 0\\nfrozen 0\\n" > "$3/events.new"; mv "$3/events.new" "$3/cgroup.events"')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("populated 0", result.stdout)
        self.assertEqual("1\n", self.kill.read_text())

    def test_accepts_removal_after_identifying_group(self):
        result = self.run_script(after_signal='rm -r -- "$3"')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("removed", result.stdout)

    def test_rejects_replacement_at_same_path(self):
        # Replace a symlink atomically to avoid a gap at the cgroup pathname.
        original = self.group.with_suffix(".original")
        self.group.rename(original)
        self.group.symlink_to(original, target_is_directory=True)
        result = self.run_script(after_signal='mkdir "$3.new"; ln -s "$3.new" "$3.link"; mv -Tf "$3.link" "$3"')
        self.assertNotEqual(0, result.returncode)
        self.assertIn("replaced", result.stderr)

    def test_timeout_does_not_confirm_exit(self):
        result = self.run_script(budget="0.5s")
        self.assertEqual(124, result.returncode, result.stderr)
        self.assertNotIn("populated 0", result.stdout)

    def test_missing_group_is_not_confirmation_for_cache_loss(self):
        self.kill.unlink()
        self.events.unlink()
        self.group.rmdir()
        self.assertNotEqual(0, self.run_script().returncode)
        self.assertEqual(0, self.run_script(mode="optional").returncode)

    def test_missing_events_on_existing_group_fails(self):
        self.events.unlink()
        result = self.run_script()
        self.assertNotEqual(0, result.returncode)
        self.assertNotIn("populated 0", result.stdout)
