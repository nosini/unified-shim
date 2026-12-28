"""Check that the workflows, Gradle and the README agree. Standard library only."""
import re
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
WORKFLOWS = {path.name: path.read_text() for path in (ROOT / ".github/workflows").glob("*.yml")}
SETUP = (ROOT / ".github/actions/setup-android/action.yml").read_text()
GRADLE = (ROOT / "app/build.gradle.kts").read_text()


class WorkflowTest(unittest.TestCase):
    def only(self, pattern, text):
        found = re.findall(pattern, text)
        self.assertEqual(1, len(found), pattern)
        return found[0]

    def test_android_versions_match_gradle(self):
        release = WORKFLOWS["release.yml"]
        tools = self.only(r'buildToolsVersion = "([\d.]+)"', GRADLE)
        self.assertEqual(tools, self.only(r"BUILD_TOOLS: ([\d.]+)", SETUP))
        self.assertEqual(tools, self.only(r"build-tools: '([\d.]+)'", release))
        self.assertEqual(self.only(r"compileSdk = (\d+)", GRADLE), self.only(r"PLATFORM: android-(\d+)", SETUP))
        self.assertEqual(self.only(r"minSdk = (\d+)", GRADLE), self.only(r"min-sdk: (\d+)", release))

    def test_toolchains_are_pinned(self):
        self.assertRegex(self.only(r"java-version: '([^']+)'", SETUP), r"^17\.\d+\.\d+$")
        wrapper = (ROOT / "gradle/wrapper/gradle-wrapper.properties").read_text()
        self.assertRegex(wrapper, r"(?m)^distributionSha256Sum=[0-9a-f]{64}$")
        for text in [SETUP, *WORKFLOWS.values()]:
            for action in re.findall(r"uses: (\S+)", text):
                if not action.startswith("./"):
                    self.assertRegex(action, r"@[0-9a-f]{40}$")
            for runner in re.findall(r"runs-on: (\S+)", text):
                self.assertRegex(runner, r"^ubuntu-\d+\.\d+$")

    def test_gradle_never_runs_next_to_a_signing_key(self):
        for name in ("build.yml", "checks.yml"):
            self.assertNotIn("secrets.", WORKFLOWS[name])
        for name in ("sign.yml", "sign-apk.yml", "release.yml"):
            self.assertNotRegex(WORKFLOWS[name], r"gradlew|setup-android|actions/cache")


if __name__ == "__main__":
    unittest.main()
