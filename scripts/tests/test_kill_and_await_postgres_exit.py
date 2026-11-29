"""Exercise the VM's PostgreSQL termination script with controllable ps and pkill."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().parents[2] / "jepsen/resources/kill-and-await-postgres-exit.sh"


class KillAndAwaitPostgresExitTest(unittest.TestCase):
    def run_with_ps(self, body, budget="4s", pkill_body="exit 0"):
        with tempfile.TemporaryDirectory() as tmp:
            ps = Path(tmp) / "ps"
            ps.write_text("#!/bin/bash\n" + body + "\n")
            ps.chmod(0o755)
            pkill = Path(tmp) / "pkill"
            pkill.write_text("#!/bin/bash\n" + pkill_body + "\n")
            pkill.chmod(0o755)
            env = {**os.environ, "PATH": f"{tmp}{os.pathsep}{os.environ['PATH']}",
                   "PS_STATE": str(Path(tmp) / "state")}
            return subprocess.run(["timeout", budget, "bash", str(SCRIPT)],
                                  env=env, capture_output=True, text=True, timeout=6)

    def test_polls_until_only_zombies_and_other_commands_remain(self):
        result = self.run_with_ps('''
if [[ ! -e $PS_STATE ]]; then
    touch "$PS_STATE"
    echo '42 D io_wait postgres'
else
    printf '42 Z - postgres\\n43 S - other\\n'
fi
''')
        self.assertEqual(0, result.returncode)
        self.assertIn("42 D io_wait postgres", result.stderr)
        self.assertNotIn("42 Z", result.stderr)

    def test_no_matching_user_processes(self):
        self.assertEqual(0, self.run_with_ps("exit 1").returncode)

    def test_other_ps_failure_is_propagated(self):
        self.assertEqual(2, self.run_with_ps("exit 2").returncode)

    def test_individual_probe_timeout_is_distinct(self):
        result = self.run_with_ps("exec sleep 60")
        self.assertEqual(70, result.returncode)
        self.assertIn("ps timed out", result.stderr)

    def test_overall_timeout_retains_last_process_diagnostics(self):
        result = self.run_with_ps("echo '42 D io_wait postgres'", budget="2s")
        self.assertEqual(124, result.returncode)
        self.assertIn("42 D io_wait postgres", result.stderr)
        self.assertNotIn("ps timed out", result.stderr)

    def test_signals_live_postgres_and_waits_for_exit(self):
        result = self.run_with_ps('''
if [[ ! -e $PS_STATE ]]; then
    echo '42 S futex_wait_queue postgres'
else
    echo '42 Z - postgres'
fi
''', budget="2s", pkill_body='''
[[ "$*" == '-KILL -u postgres -x postgres' ]] || exit 2
touch "$PS_STATE"
''')
        self.assertEqual(0, result.returncode, result.stderr)

    def test_no_match_during_retry_is_harmless(self):
        result = self.run_with_ps('''
if [[ -e $PS_STATE ]]; then exit 1; fi
touch "$PS_STATE"
echo '42 S futex_wait_queue postgres'
''', pkill_body="exit 1")
        self.assertEqual(0, result.returncode, result.stderr)

    def test_signal_error_is_propagated(self):
        result = self.run_with_ps("echo '42 S futex_wait_queue postgres'",
                                  pkill_body="exit 2")
        self.assertEqual(2, result.returncode, result.stderr)

    def test_signal_retry_timeout_is_distinct(self):
        result = self.run_with_ps("echo '42 D request_wait_answer postgres'",
                                  pkill_body="exec sleep 60")
        self.assertEqual(71, result.returncode)
        self.assertIn("pkill timed out", result.stderr)
