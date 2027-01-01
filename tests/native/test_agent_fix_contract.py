"""本地纯样例关联检查；不启动 CLI，不宣称关系约束来自 schema。"""

import copy
import json
import unittest
from pathlib import Path

from agent_fix_contract import validate_samples


FIXTURE = (Path(__file__).resolve().parents[2]
           / "android/app/src/test/resources/agent-fix-0.180.0.json")


class AgentFixFixtureTest(unittest.TestCase):
    def setUp(self):
        self.samples = json.loads(FIXTURE.read_text())

    def validate(self, samples):
        validate_samples(samples, lambda _name, _frame: None)

    def test_constructed_relationships(self):
        self.validate(self.samples)

    def test_wrong_thread(self):
        for group, key, path in (
            ("events", "collabCompleted", ("params", "threadId")),
            ("requests", "goalSet", ("params", "threadId")),
            ("responses", "goalSet", ("result", "goal", "threadId")),
            ("notifications", "goalUpdated", ("params", "goal", "threadId")),
        ):
            with self.subTest(group=group, key=key):
                samples = copy.deepcopy(self.samples)
                value = samples[group][key]
                for part in path[:-1]:
                    value = value[part]
                value[path[-1]] = "unrelated-thread"
                with self.assertRaises(ValueError):
                    self.validate(samples)

    def test_wrong_item_type(self):
        self.samples["events"]["collabStarted"]["params"]["item"]["type"] = "agentMessage"
        with self.assertRaises(ValueError):
            self.validate(self.samples)

    def test_missing_collab_target(self):
        del self.samples["events"]["collabStarted"]["params"]["item"]["receiverThreadIds"]
        with self.assertRaises(ValueError):
            self.validate(self.samples)

    def test_missing_subagent_target(self):
        del self.samples["events"]["subAgentStarted"]["params"]["item"]["agentThreadId"]
        with self.assertRaises(ValueError):
            self.validate(self.samples)

    def test_response_id_type_must_match(self):
        self.samples["responses"]["goalGet"]["id"] = "101"
        with self.assertRaises(ValueError):
            self.validate(self.samples)

    def test_no_silent_automatic_origin(self):
        del self.samples["requests"]["goalSet"]["params"]["origin"]
        with self.assertRaises(ValueError):
            self.validate(self.samples)

    def test_wrong_version(self):
        self.samples["version"] = "codex-cli 0.178.0"
        with self.assertRaises(ValueError):
            self.validate(self.samples)


if __name__ == "__main__":
    unittest.main()
