"""Aggregate metadata only. Supply one JSON object per request on stdin, never payloads."""
import json
import math
import sys

FIELDS = {"screens", "images", "bytes", "elapsedMs", "inputTokens", "interactions", "failed", "modelCalls"}


def summary(lines):
    rows = [json.loads(line) for line in lines]
    if not rows or any(not isinstance(row, dict) or set(row) - FIELDS or
                       not {"elapsedMs", "bytes"} <= row.keys() or
                       row.get("failed", 0) not in (0, 1) or
                       any(type(n) is not int or n < 0 for n in row.values()) for row in rows):
        raise ValueError("numeric measurements only")
    times = [r["elapsedMs"] for r in rows]
    failed = sum(row["failed"] for row in rows) if all("failed" in r for r in rows) else None
    return dict(failureRate=None if failed is None else failed/len(rows),
                requests=len(rows), firstMs=times[0], p95Ms=sorted(times)[math.ceil(.95*len(rows))-1],
                **{key: sum(row[key] for row in rows) if all(key in row for row in rows) else None
                   for key in FIELDS})


if __name__ == "__main__":
    print(json.dumps(summary(sys.stdin), sort_keys=True))
