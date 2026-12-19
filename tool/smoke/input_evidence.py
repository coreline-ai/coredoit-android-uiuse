"""Input and persistence observations. No device access or retained screen data."""
from dataclasses import dataclass


@dataclass(frozen=True)
class Checklist:
    package: str
    card: str
    index_title: str
    editor_title: str
    checkbox: str
    field: str


def verify_checklist(profile, index, reopened, title, expected):
    """Use full, sequential observations from the same grant, not find results."""
    if not isinstance(title, str) or not title.strip() or len(title) >= 256 or not isinstance(
            expected, (list, tuple)) or not expected or not all(
            isinstance(x, str) and x.strip() and len(x) < 256 for x in expected):
        return "invalid_expectation"
    if any(f.get("package") != profile.package or f.get("truncated") is not False
           or not f.get("snapshotId") or not isinstance(f.get("revision"), int)
           or not isinstance(f.get("nodes"), list) for f in (index, reopened)):
        return "incomplete_screen"
    if index["snapshotId"] == reopened["snapshotId"] or reopened["revision"] <= index["revision"]:
        return "stale"

    def rows(frame, key):
        return [n for n in frame["nodes"] if n["resource"] == profile.package + ":id/" + key]

    cards = [n for n in rows(index, profile.index_title) if n["text"] == title]
    if len(cards) != 1 or rows(index, profile.editor_title):
        return "ambiguous_index"
    if not any(cards[0]["id"].rpartition(".")[0] == n["id"] for n in rows(index, profile.card)):
        return "not_checklist"
    editors = rows(reopened, profile.editor_title)
    if len(editors) != 1 or editors[0]["text"] != title:
        return "wrong_editor"
    parent = editors[0]["id"].rpartition(".")[0]

    def siblings(key):
        return [n for n in rows(reopened, key) if n["id"].rpartition(".")[0] == parent]

    fields = siblings(profile.field)
    if len(siblings(profile.checkbox)) != len(expected) or len(fields) != len(expected):
        return "row_count_mismatch"
    if any("type" not in n["actions"] for n in fields):
        return "incomplete_screen"
    return "reopened_match" if [n["text"] for n in fields] == list(expected) else "text_mismatch"
