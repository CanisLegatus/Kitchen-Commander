import importlib.util
import pathlib
import unittest

spec = importlib.util.spec_from_file_location("release_plan", pathlib.Path(__file__).with_name("release-plan.py"))
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


class ReleasePlanTest(unittest.TestCase):
    def run_plan(self, ref="refs/heads/main", event="push", changed=False, manual=False, publish=False):
        return module.plan(ref, event, changed, manual, "0.2.3", 8,
                           dict(version="0.2.3", tag="v0.2.3", android_code=8, publish=publish))

    def test_main_signed_without_publication(self):
        self.assertTrue(self.run_plan()["sign"])
        self.assertFalse(self.run_plan()["publish"])
        self.assertFalse(self.run_plan(publish=True)["publish"])

    def test_explicit_main_request(self):
        self.assertTrue(self.run_plan(changed=True, publish=True)["publish"])
        self.assertFalse(self.run_plan(changed=True, publish=False)["publish"])

    def test_tag_matches_version(self):
        self.assertTrue(self.run_plan(ref="refs/tags/v0.2.3")["publish"])
        with self.assertRaises(ValueError):
            self.run_plan(ref="refs/tags/v0.2.2")

    def test_pr_never_signs_or_publishes(self):
        output = self.run_plan(ref="refs/pull/42/merge", event="pull_request", changed=True, publish=True)
        self.assertFalse(output["sign"])
        self.assertFalse(output["publish"])

    def test_manual_publish_requires_reviewed_request_and_main(self):
        self.assertTrue(self.run_plan(event="workflow_dispatch", manual=True, publish=True)["publish"])
        with self.assertRaises(ValueError):
            self.run_plan(event="workflow_dispatch", manual=True)
        with self.assertRaises(ValueError):
            self.run_plan(ref="refs/heads/other", event="workflow_dispatch", manual=True, publish=True)

    def test_invalid_request_rejected(self):
        with self.assertRaises(ValueError):
            module.plan("refs/heads/main", "push", True, False, "0.2.3", 8,
                        dict(version="0.2.3", tag="v0.2.3", android_code=7, publish=True))


if __name__ == "__main__":
    unittest.main()
