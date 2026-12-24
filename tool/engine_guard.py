"""Known scope regressions, not a substitute for the design review in AGENTS.md."""
import argparse
from collections import Counter
from pathlib import Path
import re
import subprocess


RULES = {
    "시험 앱 전용 정책": re.compile(
        r"fixture|busan[_-](row|02)|부산|바다 연구소|:id/(search_query|reset_search)"
        r"|KeepPasteScope|Keep test sessions|PREPARE_PRIVATE_KEEP|com\.google\.android\.keep\b|PrivateWorkflow",
        re.I,
    ),
    "기기 내 AI·OCR 확장 보류": re.compile(
        r"\blocalai\b|LocalModel\.|LlmInference|tasks-genai|OcrEngine|Feature\.(AI|OCR)\b"
        r'|register\("(ocr|ai)"', re.I,
    ),
}


def git(*args):
    return subprocess.check_output(["git", *args]).decode("utf-8", errors="replace")


def product(path):
    if path.endswith("_test.go"):
        return False
    if path.startswith("android/app/src/"):
        source_set = path.split("/")[3]
        if source_set in {"debug", "test", "androidTest", "sharedTest", "sharedDeviceTest"}:
            return False
    elif not path.startswith(("lib/", "mac/", "network/", "pigeons/")) and path != "android/app/build.gradle.kts":
        return False
    return path.endswith((".dart", ".kt", ".kts", ".java", ".xml", ".go", ".swift"))


def check(base, staged):
    base = git("rev-parse", "--verify", "--end-of-options", base + "^{commit}").strip()
    before = set(git("ls-tree", "-r", "-z", "--name-only", base).split("\0"))
    mode = ["--cached"] if staged else []
    paths = set(git("diff", "--no-renames", "--name-only", "-z", *mode, base, "--").split("\0"))
    if not staged:
        paths.update(git("ls-files", "--others", "--exclude-standard", "-z").split("\0"))
    index = set(git("ls-files", "-z").split("\0")) if staged else set()

    def current(path):
        if staged:
            return git("show", ":" + path) if path in index else ""
        file = Path(path)
        if not file.is_file() or file.is_symlink():
            return ""
        return file.read_text(encoding="utf-8", errors="replace")

    for doc in ("AGENTS.md", "docs/engine-state.md"):
        if not current(doc).strip():
            yield f"{doc}: 작업 기준 또는 인계 기록 누락"

    for path in sorted(filter(product, paths)):
        # Allow removal or movement within a file, not copies into another product file.
        old = git("show", base + ":" + path) if path in before else ""
        remaining = Counter(line.strip() for line in old.splitlines())
        for number, line in enumerate(current(path).splitlines(), 1):
            line = line.strip()
            if remaining[line]:
                remaining[line] -= 1
                continue
            for reason, pattern in RULES.items():
                if pattern.search(line):
                    yield f"{path}:{number}: {reason}"


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", default="HEAD", help="commit before the proposed changes")
    parser.add_argument("--staged", action="store_true", help="inspect index instead of working tree")
    args = parser.parse_args()
    print("Android는 관찰·실행, 외부는 판단. 앱이나 예시가 바뀌어도 성립하는가?")
    findings = list(check(args.base, args.staged))
    if findings:
        print(*findings, sep="\n")
        raise SystemExit("AGENTS.md 기준으로 범위를 재검토하세요. 기존 제한을 삭제해 통과시키지 마세요.")
    print("변경분에서 알려진 범위 이탈 패턴 없음 (설계 검토는 별도).")
