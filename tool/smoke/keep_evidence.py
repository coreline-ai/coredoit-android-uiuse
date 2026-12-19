"""Keep resource mapping for the full-list -> reopened editor check."""
from input_evidence import Checklist, verify_checklist

PACKAGE = "com.google.android.keep"
KEEP = Checklist(PACKAGE, "browse_list_note", "index_note_title", "editable_title",
                 "checkbox", "description")


def verify(index, reopened, title, expected):
    return verify_checklist(KEEP, index, reopened, title, expected)
