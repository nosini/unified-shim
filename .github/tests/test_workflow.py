"""Offline checks for the GitHub Actions workflow. Run with Python and PyYAML."""
import re
import unittest
from pathlib import Path

import yaml


ROOT = Path(__file__).resolve().parents[2]
WORKFLOW = (ROOT / ".github/workflows/build.yml").read_text()
JOBS = yaml.safe_load(WORKFLOW)["jobs"]


class WorkflowTest(unittest.TestCase):
    def test_build_tools_match_gradle(self):
        gradle = (ROOT / "app/build.gradle.kts").read_text()
        version = re.search(r'buildToolsVersion = "(\d+\.\d+\.\d+)"', gradle)
        self.assertIsNotNone(version)
        self.assertIn(f'build-tools/{version[1]}/apksigner', WORKFLOW)
        self.assertNotIn('find "$ANDROID_HOME/build-tools"', WORKFLOW)
        for job in JOBS.values():
            self.assertRegex(job["runs-on"], r"^ubuntu-\d+\.\d+$")
            for step in job["steps"]:
                if step.get("uses", "").startswith("actions/setup-java@"):
                    self.assertRegex(step["with"]["java-version"], r"^17\.\d+\.\d+$")


if __name__ == "__main__":
    unittest.main()
