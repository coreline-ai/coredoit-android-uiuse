import unittest
from keep_evidence import PACKAGE, verify


def node(path, key, text=""):
    return dict(id=path, resource=PACKAGE + ":id/" + key, text=text, actions=["type"])


class KeepEvidenceTests(unittest.TestCase):
    def setUp(self):
        self.index = dict(package=PACKAGE, truncated=False, revision=1, snapshotId="a",
                          nodes=[node("0.1", "browse_list_note"), node("0.1.0", "index_note_title", "test")])
        self.edit = dict(self.index, revision=2, snapshotId="b",
                         nodes=[node("0.2.1", "editable_title", "test"),
                                node("0.2.2", "checkbox"), node("0.2.3", "description", "one"),
                                node("0.2.4", "checkbox"), node("0.2.5", "description", "two")])

    def check(self):
        return verify(self.index, self.edit, "test", ["one", "two"])

    def test_reopened_match(self):
        self.assertEqual(self.check(), "reopened_match")

    def test_blank_after_reopening(self):
        self.edit["nodes"][-1]["text"] = ""
        self.assertEqual(self.check(), "text_mismatch")

    def test_extra_or_missing_rows(self):
        self.edit["nodes"].pop()
        self.assertEqual(self.check(), "row_count_mismatch")

    def test_duplicate_note(self):
        self.index["nodes"].append(node("0.3", "index_note_title", "test"))
        self.assertEqual(self.check(), "ambiguous_index")

    def test_same_title_text_note_is_not_a_checklist(self):
        self.index["nodes"][0] = node("0.1", "browse_text_note")
        self.assertEqual(self.check(), "not_checklist")

    def test_wrong_editor(self):
        self.edit["nodes"][0]["text"] = "another"
        self.assertEqual(self.check(), "wrong_editor")

    def test_duplicate_item(self):
        self.edit["nodes"][-1]["text"] = "one"
        self.assertEqual(self.check(), "text_mismatch")

    def test_stale_or_incomplete(self):
        for kwargs in [dict(package="other"), dict(truncated=True), dict(revision=1), dict(snapshotId="a")]:
            self.assertNotEqual(verify(self.index, dict(self.edit, **kwargs),
                                      "test", ["one", "two"]), "reopened_match")
