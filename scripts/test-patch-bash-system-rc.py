#!/usr/bin/env python3
"""Exercise patch-bash-system-rc.py on bytes shaped like the bundled bash.

    python3 scripts/test-patch-bash-system-rc.py

The cases decide whether a bash leaves the build still naming Termux's startup
files: the rewrite, what it must leave alone, the check, and the refusals when
the binary is not what the script was written against.
"""

import importlib.util
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parent.parent
SCRIPT = ROOT / "scripts/patch-bash-system-rc.py"
spec = importlib.util.spec_from_file_location("patch_bash_system_rc", SCRIPT)
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)

BASHRC, PROFILE = mod.PATHS
# Neighbours a string pool really holds: other paths under the same prefix, which stay.
OTHERS = b"\0/data/data/com.termux/files/usr/bin/bash\0/data/data/com.termux/files/usr/etc/hosts\0"
BINARY = b"\x7fELF" + OTHERS + BASHRC + b"\0~/.bashrc\0" + PROFILE + b"\0~/.bash_profile\0tail"


class PatchBashSystemRc(unittest.TestCase):

    def run_on(self, data: bytes, *flags: str):
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp) / "libbash.so"
            target.write_bytes(data)
            done = subprocess.run([sys.executable, str(SCRIPT), *flags, str(target)], capture_output=True, text=True)
            return done, target.read_bytes()

    def test_both_paths_become_empty_strings_and_nothing_moves(self):
        done, after = self.run_on(BINARY)
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertEqual(len(after), len(BINARY))
        self.assertEqual(mod.named(after), [])
        at = BINARY.index(BASHRC)
        self.assertEqual(after[at:at + len(BASHRC) + 1], b"\0" * (len(BASHRC) + 1))
        # Every byte outside the two paths is as it was, the user's own files and the other paths included.
        for path in mod.PATHS:
            start = BINARY.index(path)
            after = after[:start] + path + after[start + len(path):]
        self.assertEqual(after, BINARY)

    def test_the_check_tells_a_patched_file_from_an_unpatched_one(self):
        self.assertEqual(self.run_on(BINARY, "--check")[0].returncode, 1)
        patched = mod.blank(BINARY)
        done, after = self.run_on(patched, "--check")
        self.assertEqual((done.returncode, after), (0, patched))

    def test_a_binary_that_is_not_the_one_expected_is_refused_and_left_alone(self):
        for what, data in (
            ("a path that is gone", BINARY.replace(PROFILE, b"/etc/profile")),
            ("a path named twice", BINARY + b"\0" + BASHRC + b"\0"),
            ("a path that runs on into more text", BINARY.replace(BASHRC + b"\0", BASHRC + b".d\0")),
            ("a file already patched", mod.blank(BINARY)),
        ):
            with self.subTest(what):
                done, after = self.run_on(data)
                self.assertEqual(done.returncode, 1)
                self.assertIn("exactly one is required", done.stderr)
                self.assertEqual(after, data)


if __name__ == "__main__":
    unittest.main()
