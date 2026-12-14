#!/usr/bin/env python3
"""Exercise the Copilot compile stage of build-vscode-oss.sh without a VS Code checkout.

    python3 scripts/test-copilot-compile-guard.py

The stage is cut out of the script between its two step banners and run under
bash with pnpm replaced, so what runs is the shipped text and not a copy of it.
The stub simulates compile-copilot-extension-build producing a complete or
incomplete .build/extensions/copilot directory.
"""

import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parent.parent
SCRIPT = (ROOT / "scripts/build-vscode-oss.sh").read_text()

START = 'step "Copilot extension (compile-copilot-extension-build)"'
END = 'step "Package ('

PREAMBLE = r"""
set -euo pipefail
SRC="$1"
step() { :; }
elapsed() { :; }
pnpm() {
    echo "$*" >> "$SRC/pnpm-calls"
    local out="$SRC/.build/extensions/copilot"
    mkdir -p "$out/dist"
    echo '{"name":"copilot-chat","version":"0.78.0"}' > "$out/package.json"
    echo 'module.exports = {};' > "$out/dist/extension.js"
    echo 'MIT License' > "$out/LICENSE.txt"
    case "$SCENARIO" in
        complete) ;;
        missing-bundle) rm -f "$out/dist/extension.js" ;;
        missing-manifest) rm -f "$out/package.json" ;;
        missing-licence) rm -f "$out/LICENSE.txt" ;;
    esac
}
"""


def stage():
    assert START in SCRIPT and END in SCRIPT, "the stage banners moved; update this test"
    return SCRIPT[SCRIPT.index(START):SCRIPT.index(END)]


class CopilotCompileStageTest(unittest.TestCase):
    def run_stage(self, scenario):
        with tempfile.TemporaryDirectory(prefix="vscodroid-copilot-stage-") as temporary:
            source = Path(temporary)
            (source / "pnpm-calls").touch()
            result = subprocess.run(
                ["bash", "-c", PREAMBLE + stage(), "bash", str(source)],
                env=dict(os.environ, SCENARIO=scenario),
                capture_output=True, text=True, timeout=30,
            )
            calls = (source / "pnpm-calls").read_text().splitlines()
        return result, calls

    def test_complete_compile_passes_in_one_call(self):
        result, calls = self.run_stage("complete")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(calls, ["run gulp compile-copilot-extension-build"])

    def test_missing_required_outputs_fail_the_stage(self):
        for scenario, missing in (
            ("missing-bundle", "dist/extension.js"),
            ("missing-manifest", "package.json"),
            ("missing-licence", "LICENSE.txt"),
        ):
            with self.subTest(scenario=scenario):
                result, calls = self.run_stage(scenario)
                self.assertEqual(result.returncode, 1, result.stdout)
                self.assertEqual(calls, ["run gulp compile-copilot-extension-build"])
                self.assertIn(missing, result.stderr)


if __name__ == "__main__":
    unittest.main()
