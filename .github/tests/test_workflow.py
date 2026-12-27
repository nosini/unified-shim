"""Offline checks for the GitHub Actions workflow. Run with Python and PyYAML."""
import os
import re
import subprocess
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


class ReleaseTest(unittest.TestCase):
    def publish(self, tag, releases="", moved=False, success=True):
        step = next(s for s in JOBS["release"]["steps"] if s.get("name") == "Publish release")
        fake = r"""
gh() {
    case "$1 $2" in
        api*/git/ref/tags/*) printf 'tag\t%s\n' "$TAG_OBJECT" ;;
        api*/git/tags/*) printf 'commit\t%s\n' "$TARGET" ;;
        api*/releases) printf '%s\n' "$RELEASES" ;;
        'release view') return 1 ;;
        'release '*) echo "$@" ;;
        *) echo "Unexpected command: $*" >&2; return 2 ;;
    esac
}
"""
        result = subprocess.run(
            ["bash", "-c", fake + step["run"]], capture_output=True, text=True,
            env=dict(PATH=os.environ["PATH"], TAG=tag, APK=f"unified-shim-{tag[1:]}.apk",
                     GITHUB_REPOSITORY="example/app", GITHUB_SHA="a" * 40, TAG_OBJECT="b" * 40,
                     TARGET=("c" if moved else "a") * 40, RELEASES=releases),
        )
        self.assertEqual(result.returncode == 0, success, result.stdout + result.stderr)
        if not success:
            self.assertNotRegex(result.stdout, r"release (create|upload|edit)")
        return result.stdout

    def test_release_verifies_the_signed_artifact_again(self):
        verify = next(s for s in JOBS["sign"]["steps"] if s.get("name") == "Check signature")
        release = next(s for s in JOBS["release"]["steps"] if s.get("name") == "Recheck release signature")
        self.assertEqual(verify["run"], release["run"])
        self.assertIn("verify --print-certs", release["run"])
        self.assertEqual(verify["env"]["EXPECTED_SHA256"], release["env"]["EXPECTED_SHA256"])
        self.assertEqual("sign", JOBS["release"]["needs"])

    def test_published_release_and_moved_tag_are_rejected(self):
        self.publish("v1.0.0", "v1.0.0\tfalse\tfalse\t1", success=False)
        self.publish("v1.0.0", moved=True, success=False)

    def test_only_empty_drafts_can_be_completed(self):
        self.publish("v1.0.0", "v1.0.0\ttrue\tfalse\t1", success=False)
        result = self.publish("v1.0.0", "v1.0.0\ttrue\tfalse\t0")
        self.assertIn("release upload", result)
        self.assertIn("--draft=false", result)
        self.assertNotIn("--clobber", result)

    def test_only_newest_stable_version_becomes_latest(self):
        stable = "v1.9.0\tfalse\tfalse\t1"
        self.assertIn("--latest=true", self.publish("v1.10.0", stable))
        self.assertIn("--latest=false", self.publish("v1.8.1", stable))
        preview = self.publish("v2.0.0-rc1", stable)
        self.assertIn("--prerelease=true", preview)
        self.assertIn("--latest=false", preview)


if __name__ == "__main__":
    unittest.main()
