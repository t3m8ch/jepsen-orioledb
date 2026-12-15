"""Check source selection and export cleanup without invoking Podman."""
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parents[1] / "build.sh"


class BuildTests(unittest.TestCase):
    def test_exports_are_cleaned_and_previous_artifact_survives_failure(self):
        for outcome in ("build-error", "checksum-error", "plain", "trace", "forced", "both",
                        "sanitize", "valgrind"):
            with self.subTest(outcome=outcome), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                (root / "scripts").mkdir()
                shutil.copyfile(SCRIPT, root / "scripts/build.sh")
                current = root / ".cache/artifacts/current"
                current.mkdir(parents=True)
                (current / "previous").write_text("keep on failure")
                binary = root / "bin"
                binary.mkdir()
                podman = binary / "podman"
                podman.write_text('''#!/usr/bin/env bash
set -eu
for arg in "$@"; do
  case "$arg" in type=local,dest=*) output=${arg#type=local,dest=} ;; esac
done
echo "stub build log"
echo "$LAB_CFLAGS / $LAB_RUNTIME_PACKAGES"
printf '%s\n' "$@"
printf new > "$output/pgsql.tar.gz"
if [[ $OUTCOME == build-error ]]; then exit 7; fi
(cd "$output" && sha256sum pgsql.tar.gz > SHA256SUMS)
if [[ $OUTCOME == checksum-error ]]; then printf corrupt >> "$output/pgsql.tar.gz"; fi
''')
                podman.chmod(0o755)
                flags = {
                    "trace": ["--trace-evictions"],
                    "forced": ["--force-undo-eviction"],
                    "both": ["--force-undo-eviction", "--trace-evictions"],
                    "sanitize": ["--instrumentation=sanitize"],
                    "valgrind": ["--instrumentation", "valgrind"],
                }.get(outcome, [])
                result = subprocess.run(
                    ["bash", "scripts/build.sh", *flags],
                    cwd=root, capture_output=True, text=True,
                    env=dict(os.environ, PATH=str(binary) + os.pathsep + os.environ["PATH"],
                             LAB_CFLAGS="-O2", LAB_RUNTIME_PACKAGES="libc6", OUTCOME=outcome),
                )
                self.assertEqual(list(current.parent.glob(".export-*")), [])
                log = (root / ".cache/build.log").read_text()
                self.assertIn("stub build log", log)
                self.assertIn("--build-arg\nLAB_POSTGRES_REF\n", log)
                self.assertIn("--build-arg\nLAB_ORIOLEDB_REF\n", log)
                mode = outcome if outcome in ("sanitize", "valgrind") else "none"
                self.assertIn(f"LAB_INSTRUMENTATION={mode}\n", log)
                self.assertEqual("-DUSE_VALGRIND / libc6 valgrind" in log, mode == "valgrind")
                trace = outcome in ("trace", "forced", "both")
                self.assertIn(f"LAB_TRACE_EVICTIONS={int(trace)}\n", log)
                self.assertIn(f"LAB_FORCE_UNDO_EVICTION={int('--force-undo-eviction' in flags)}\n", log)
                if not outcome.endswith("-error"):
                    self.assertEqual(result.returncode, 0, result.stderr)
                    self.assertEqual((current / "pgsql.tar.gz").read_text(), "new")
                    self.assertFalse((current / "previous").exists())
                else:
                    self.assertNotEqual(result.returncode, 0)
                    self.assertEqual((current / "previous").read_text(), "keep on failure")


class FetchSourceTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.source = Path(tmp.name) / "source"
        self.dest = Path(tmp.name) / "checkout"
        self.source.mkdir()
        self.git(self.source, "init", "-b", "main")
        self.git(self.source, "config", "user.name", "Test")
        self.git(self.source, "config", "user.email", "test@example.org")
        self.git(self.source, "commit", "--allow-empty", "-m", "Release")
        self.sha = self.git(self.source, "rev-parse", "HEAD")
        self.git(self.source, "tag", "patches17_23")
        self.git(self.source, "tag", "-a", "v1.10.3", "-m", "Release")
        self.git(self.source, "commit", "--allow-empty", "-m", "Later commit")

    def git(self, repo, *args):
        return subprocess.check_output(["git", "-C", repo, *args], text=True).strip()

    def fetch(self, ref):
        script = SCRIPT.parents[1] / "build/fetch-source.sh"
        return subprocess.run(["bash", script, self.source.as_uri(), ref, self.dest],
                              capture_output=True, text=True)

    def test_tag_is_visible_to_configure_even_with_a_matching_branch(self):
        self.git(self.source, "branch", "patches17_23")
        result = self.fetch("patches17_23")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.git(self.dest, "describe", "--tags", "--exact-match"), "patches17_23")
        self.assertEqual(self.git(self.dest, "rev-parse", "HEAD"), self.sha)

    def test_annotated_tag_checks_out_the_commit(self):
        result = self.fetch("v1.10.3")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.git(self.dest, "rev-parse", "HEAD"), self.sha)
        self.assertEqual(self.git(self.dest, "tag"), "v1.10.3")

    def test_sha_checkout_omits_tags_on_the_same_commit(self):
        result = self.fetch(self.sha)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.git(self.dest, "rev-parse", "HEAD"), self.sha)
        self.assertEqual(self.git(self.dest, "tag"), "")

    def test_branch_without_a_matching_tag_is_rejected(self):
        self.assertNotEqual(self.fetch("main").returncode, 0)
