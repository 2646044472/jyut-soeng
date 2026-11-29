"""Host compile/replay of the production Java guard; no Android, device or network."""
import json
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
GUARD = ROOT / "app/src/main/java/dev/local/yuecal/data/RemotePackGuard.java"
CHECK = ROOT / "tools/tests/java/RemotePackGuardHostCheck.java"
BUILTIN = "app/src/main/assets/builtin/content.json"


class RemotePackGuardHostTest(unittest.TestCase):
    @unittest.skipUnless(shutil.which("java"), "JDK not available")
    def test_production_guard_with_actual_release_manifest_rows(self):
        current = json.loads((ROOT / BUILTIN).read_text(encoding="utf-8"))
        old = json.loads(subprocess.check_output(
            ["git", "show", f"v0.37.0:{BUILTIN}"], cwd=ROOT,
        ))
        retagged = {
            **old,
            "version": "2030.11.29.1300",
            "generatedAt": "2030-11-29T13:00:00Z",
            "entries": [
                {**e, "qualityPriority": 1} if e["id"].startswith("sentence-bank-") else e
                for e in old["entries"]
            ],
        }

        def to_fixture(path, content):
            with path.open("w", encoding="utf-8") as stream:
                print(content["version"], content["generatedAt"], sep="\n", file=stream)
                for row in content["entries"]:
                    print(row["id"], json.dumps(row, sort_keys=True, ensure_ascii=True),
                          sep="\t", file=stream)

        with tempfile.TemporaryDirectory(prefix="jyut-guard-host-") as tmp:
            dest = Path(tmp)
            fixtures = [dest / name for name in ("current.txt", "old.txt", "retagged.txt")]
            for fixture, pack in zip(fixtures, (current, old, retagged)):
                to_fixture(fixture, pack)
            subprocess.run(
                ["java", "-m", "jdk.compiler/com.sun.tools.javac.Main", "-source", "17", "-target", "17",
                 "-encoding", "UTF-8", "-d", str(dest), str(GUARD), str(CHECK)],
                check=True, cwd=ROOT,
            )
            subprocess.run(
                ["java", "-cp", str(dest), "dev.local.yuecal.data.RemotePackGuardHostCheck",
                 *(str(fixture) for fixture in fixtures)],
                check=True, cwd=ROOT,
            )
