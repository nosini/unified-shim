"""Offline checks for the GitHub Actions workflow. Run with Python and PyYAML."""
import re
import unittest
from pathlib import Path

import yaml


ROOT = Path(__file__).resolve().parents[2]
WORKFLOW = (ROOT / ".github/workflows/build.yml").read_text()
JOBS = yaml.safe_load(WORKFLOW)["jobs"]


class WorkflowTest(unittest.TestCase):
    def test_unique_keys(self):
        def check(node):
            if isinstance(node, yaml.MappingNode):
                keys = [key.value for key, _ in node.value]
                self.assertEqual(len(keys), len(set(keys)), keys)
                for _, value in node.value:
                    check(value)
            elif isinstance(node, yaml.SequenceNode):
                for value in node.value:
                    check(value)

        check(yaml.compose(WORKFLOW))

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


    def test_build_cannot_read_the_signing_key(self):
        for name, job in JOBS.items():
            if "secrets.SIGNING_" in str(job):
                self.assertEqual(name, "sign")
        signer = JOBS["sign"]
        self.assertIn("secrets.SIGNING_KEYSTORE_BASE64", str(signer))
        self.assertNotRegex(str(signer), r"gradle|actions/checkout|actions/cache")
        self.assertIn("umask 077", str(signer))
        self.assertIn("github.ref == 'refs/heads/main'", signer["if"])
        self.assertIn("refs/tags/v", signer["if"])
        wrapper = (ROOT / "gradle/wrapper/gradle-wrapper.properties").read_text()
        self.assertRegex(wrapper, r"(?m)^distributionSha256Sum=[0-9a-f]{64}$")


if __name__ == "__main__":
    unittest.main()
