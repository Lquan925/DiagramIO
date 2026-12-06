"""Fast checks for the verifier itself; do not claim Nginx runtime coverage."""
import unittest
from unittest.mock import patch
import subprocess
import verify

class VerifierTests(unittest.TestCase):
    def test_detected_prelocation_leak_fails_requirement(self):
        self.assertEqual(verify.runtime_result(True), "FAIL_PRELOCATION_LEAK")

    def test_absent_marker_is_only_scoped_pass(self):
        self.assertEqual(verify.runtime_result(False), "PASS_SCOPED")

    @patch("verify.shutil.which", return_value=None)
    def test_missing_docker_is_not_pass(self, docker):
        self.assertEqual(verify.runtime(None)["result"], "NOT_RUN")

    @patch("verify.shutil.which", return_value="docker")
    @patch("verify.subprocess.run", side_effect=subprocess.TimeoutExpired("docker info", 20))
    def test_daemon_timeout_is_not_pass(self, run, docker):
        self.assertEqual(verify.runtime(None)["result"], "NOT_RUN")
        self.assertEqual(run.call_args.kwargs["timeout"], 20)

    def test_static_invariants(self):
        self.assertEqual(verify.static_checks()["result"], "PASS")

if __name__ == "__main__": unittest.main()
