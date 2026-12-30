#!/usr/bin/env python3
"""Run the release workflow's actual version extraction against Gradle fixtures."""

import hashlib
import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest

SOURCE = (Path(__file__).resolve().parent.parent / ".github/workflows/release.yml").read_text()
PLAY_UPLOAD_SOURCE = (Path(__file__).resolve().parent.parent / ".github/workflows/play-upload.yml").read_text()
# git reads none of the machine's configuration, and no git variable a hook may have
# exported: a developer's commit.gpgsign or tag.gpgSign otherwise fails every fixture
# commit and tag here, and the workflow's own lines run git too.
ENV = {**{k: v for k, v in os.environ.items() if not k.startswith("GIT_")},
       "GIT_CONFIG_GLOBAL": os.devnull, "GIT_CONFIG_NOSYSTEM": "1"}
LINES = [line.strip() for line in SOURCE.splitlines()
         if line.strip().startswith(("version_name=$(", "version_code=$("))]


class ReleaseVersionsTest(unittest.TestCase):
    def parse(self, text):
        self.assertEqual(2, len(LINES))
        with tempfile.NamedTemporaryFile(mode="w") as file:
            file.write(text)
            file.flush()
            result = subprocess.run(
                ["bash", "-c", "\n".join(LINES) + '\nprintf "%s\\n%s\\n" "$version_name" "$version_code"'],
                env={**os.environ, "gradle_file": file.name}, capture_output=True, text=True, check=True,
            )
        return result.stdout.splitlines()

    def test_literals_ignore_comment_quotes_and_digits(self):
        self.assertEqual(["1.5.0", "16"], self.parse(
            '// versionCode = 999\n  versionName = "1.5.0" // "example"\n  versionCode = 16 // v1.5.0\n',
        ))

    def test_numeric_separators_are_refused_instead_of_truncated(self):
        self.assertEqual(["1.5.0", ""], self.parse('versionName = "1.5.0"\nversionCode = 16_001\n'))

    def test_expressions_are_refused_instead_of_reading_a_prefix(self):
        self.assertEqual(["", ""], self.parse('versionName = "1.5.0" + "-test"\nversionCode = 16 + 1\n'))

    def test_previous_release_uses_the_same_code_parser(self):
        parsers = re.findall(r"sed -n -E '([^']*versionCode[^']*)'", SOURCE)
        self.assertEqual(2, len(parsers))
        self.assertEqual(parsers[0], parsers[1])

    def gate(self, previous_code):
        start = SOURCE.index("          version_name=$(")
        end = SOURCE.index("          # The published release notes", start)
        program = "set -euo pipefail\ngradle_file=android/app/build.gradle.kts\n" + "\n".join(
            line[10:] for line in SOURCE[start:end].splitlines()
        )
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            def git(*args):
                subprocess.run(["git", "-C", directory, *args], capture_output=True, check=True, env=ENV)
            git("init", "-q")
            git("config", "user.name", "Fixture")
            git("config", "user.email", "fixture@example.invalid")
            file = root / "android/app/build.gradle.kts"
            file.parent.mkdir(parents=True)
            for version, code in [("1.5.0", previous_code), ("1.5.1", "17")]:
                file.write_text(f'versionName = "{version}"\nversionCode = {code}\n')
                git("add", "--", "android/app/build.gradle.kts")
                git("commit", "-qm", "Set release version")
                git("tag", f"v{version}")
            result = subprocess.run(
                ["bash", "-c", program], cwd=root, env={**ENV, "TAG": "v1.5.1"},
                capture_output=True, text=True,
            )
        return result

    def test_unreadable_previous_code_refuses_the_release(self):
        allowed = self.gate("16")
        self.assertEqual(0, allowed.returncode, allowed.stdout + allowed.stderr)
        refused = self.gate("16_000")
        self.assertNotEqual(0, refused.returncode, refused.stdout + refused.stderr)

    def on_main(self, head, remote="B"):
        """Run the on-main check with main at A then B, a branch off A holding X, and HEAD at `head`."""
        start = SOURCE.index("          git rev-parse --verify -q refs/remotes/origin/main")
        end = SOURCE.index("          gradle_file=android/app/build.gradle.kts", start)
        program = "set -euo pipefail\n" + "\n".join(line[10:] for line in SOURCE[start:end].splitlines())
        with tempfile.TemporaryDirectory() as directory:
            def git(*args):
                return subprocess.run(
                    ["git", "-C", directory, *args], capture_output=True, text=True, check=True, env=ENV,
                ).stdout.strip()
            git("init", "-q")
            git("config", "user.name", "Fixture")
            git("config", "user.email", "fixture@example.invalid")
            commits = {}
            git("commit", "-q", "--allow-empty", "-m", "A")
            commits["A"] = git("rev-parse", "HEAD")
            git("commit", "-q", "--allow-empty", "-m", "B")
            commits["B"] = git("rev-parse", "HEAD")
            git("checkout", "-q", "-b", "branch", commits["A"])
            git("commit", "-q", "--allow-empty", "-m", "X")
            commits["X"] = git("rev-parse", "HEAD")
            if remote:
                git("update-ref", "refs/remotes/origin/main", commits[remote])
            git("checkout", "-q", "--detach", commits[head])
            return subprocess.run(
                ["bash", "-c", program], cwd=directory, env={**ENV, "TAG": "v1.5.1"},
                capture_output=True, text=True,
            )

    def test_a_tag_on_main_or_behind_it_is_allowed(self):
        for head in ("B", "A"):
            result = self.on_main(head)
            self.assertEqual(0, result.returncode, head + result.stdout + result.stderr)

    def test_a_tag_on_a_branch_commit_is_refused(self):
        result = self.on_main("X")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("is not on main", result.stdout + result.stderr)

    def test_a_checkout_without_origin_main_refuses_instead_of_passing(self):
        result = self.on_main("B", remote=None)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("no origin/main", result.stdout + result.stderr)


class TestedReleaseTest(unittest.TestCase):
    """The step that finds the build a tag publishes, run against a repository and a `gh` of its own."""

    APK = "android/app/build/outputs/apk/release/app-release.apk"
    GH = """#!/bin/bash
case "$1 $2" in
    "run list") cat "$FIXTURE/runs" ;;
    "run download") cp -R "$FIXTURE/$3" "$7" ;;
    *) echo "Unexpected call: $*" >&2; exit 97 ;;
esac
"""

    def publish(self, *runs, after_the_record=False):
        """Runs newest first: the commit each was built from ("old", "tested" or a commit id) and its APK, or None for
        a run whose artifact is gone. HEAD holds the record of a device run of the APK b"tested". Answers the step's
        result and the APK it leaves for the publishing jobs."""
        start = SOURCE.index("        run: |\n", SOURCE.index("      - name: Fetch the release a device ran\n"))
        script = SOURCE[start:SOURCE.index("\n      - name: ", start)].splitlines()[1:]
        with tempfile.TemporaryDirectory() as directory:
            root, fixture = Path(directory) / "repo", Path(directory) / "fixture"
            root.mkdir()
            fixture.mkdir()

            def git(*args):
                return subprocess.run(["git", "-C", str(root), *args], capture_output=True, text=True, check=True,
                                      env=ENV).stdout.strip()

            git("init", "-q")
            git("config", "user.name", "Fixture")
            git("config", "user.email", "fixture@example.invalid")
            commits = {}

            def commit(name, file, text):
                (root / file).write_text(text)
                git("add", "--", file)
                git("commit", "-qm", name)
                commits[name] = git("rev-parse", "HEAD")

            commit("old", "app", "1")
            commit("tested", "app", "2")
            commit("record", "DEVICE_RUN_RECORD", f"[minified]\napk-sha256 {hashlib.sha256(b'tested').hexdigest()}\n")
            if after_the_record:
                commit("later", "app", "3")
            for number, (_, apk) in enumerate(runs):
                if apk is not None:
                    (fixture / str(number) / self.APK).parent.mkdir(parents=True)
                    (fixture / str(number) / self.APK).write_bytes(apk)
            (fixture / "runs").write_text("".join(f"{number}:{commits.get(built_from, built_from)}\n"
                                                  for number, (built_from, _) in enumerate(runs)))
            (fixture / "gh").write_text(self.GH)
            (fixture / "gh").chmod(0o755)
            result = subprocess.run(
                ["bash", "-e", "-c", "\n".join(line[10:] for line in script)], cwd=root, capture_output=True, text=True,
                env={**ENV, "PATH": f"{fixture}{os.pathsep}{os.environ['PATH']}", "FIXTURE": str(fixture)},
            )
            apk = root / "artifacts" / self.APK
            return result, apk.read_bytes() if apk.exists() else None

    def test_a_tag_publishes_the_build_the_device_ran(self):
        for runs in (
            [("tested", b"tested")],
            # A newer run of another tree, of a commit this clone has never seen, a second build of the tested tree
            # and one that is no longer kept: each is passed over.
            [("old", b"tested"), ("tested", b"tested")],
            [("0" * 40, b"tested"), ("tested", b"tested")],
            [("tested", b"built again"), ("tested", b"tested")],
            [("tested", None), ("tested", b"tested")],
        ):
            result, apk = self.publish(*runs)
            self.assertEqual(0, result.returncode, (runs, result.stdout + result.stderr))
            self.assertEqual(b"tested", apk, runs)
            self.assertIn(f"Run {len(runs) - 1} built ", result.stdout, runs)

    def test_a_tag_no_device_run_stands_behind_publishes_nothing(self):
        for runs in ([], [("old", b"tested")], [("tested", b"built again")], [("tested", None)]):
            result, _ = self.publish(*runs)
            self.assertNotEqual(0, result.returncode, runs)
            self.assertIn("No finished dry run of this tree", result.stdout, runs)
        result, _ = self.publish(("tested", b"tested"), after_the_record=True)
        self.assertNotEqual(0, result.returncode, "a change made after the device run was published with its build")


class ReleaseAssetNamingTest(unittest.TestCase):
    def _extract_release_rename_and_checksums(self):
        rename_start = SOURCE.index("      - name: Name release downloads with tag\n")
        rename_run = SOURCE.index("        run: |\n", rename_start) + len("        run: |\n")
        rename_end = SOURCE.index("\n      # Nothing is fetched or built here.", rename_run)
        rename_script = "\n".join(line[10:] for line in SOURCE[rename_run:rename_end].splitlines())

        cs_start = SOURCE.index("      - name: Generate checksums\n")
        cs_run = SOURCE.index("        run: |\n", cs_start) + len("        run: |\n")
        cs_end = SOURCE.index("          # The manifest is attached by exact path", cs_run)
        cs_script = "\n".join(line[10:] for line in SOURCE[cs_run:cs_end].splitlines())
        return rename_script, cs_script

    def _extract_play_upload_resolver(self):
        start = PLAY_UPLOAD_SOURCE.index("          match_pair() {\n")
        end = PLAY_UPLOAD_SOURCE.index("          download_args=(", start)
        return "set -euo pipefail\n" + "\n".join(
            line[10:] for line in PLAY_UPLOAD_SOURCE[start:end].splitlines()
        ) + '\nprintf "%s\\n%s\\n%s\\n" "$aab_name" "$symbols_name" "$mapping_name"\n'

    def _stage_artifacts(self, root: Path, include_apk: bool = True, include_mapping: bool = True):
        files = {
            "artifacts/android/app/build/outputs/bundle/release/app-release.aab": b"fake-aab",
            "artifacts/android/app/build/outputs/bundle/release/app-release-symbols.zip": b"fake-symbols",
            "artifacts/toolchain-zips/toolchain_ruby.zip": b"fake-ruby",
        }
        if include_apk:
            files["artifacts/android/app/build/outputs/apk/release/app-release.apk"] = b"fake-apk"
        if include_mapping:
            files["artifacts/android/app/build/outputs/mapping/release/mapping.txt"] = b"# compiler: R8\n"
        for rel, data in files.items():
            path = root / rel
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)

    def test_release_renames_and_checksums_versioned_assets(self):
        rename_script, cs_script = self._extract_release_rename_and_checksums()
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self._stage_artifacts(root)
            result = subprocess.run(
                ["bash", "-c", rename_script + "\n" + cs_script],
                cwd=root,
                env={**ENV, "TAG": "v1.14.2"},
                capture_output=True,
                text=True,
            )
            self.assertEqual(0, result.returncode, result.stdout + result.stderr)
            self.assertTrue((root / "artifacts/android/app/build/outputs/apk/release/VSCodroid-v1.14.2-arm64.apk").is_file())
            self.assertTrue((root / "artifacts/android/app/build/outputs/bundle/release/VSCodroid-v1.14.2.aab").is_file())
            self.assertTrue((root / "artifacts/android/app/build/outputs/bundle/release/VSCodroid-v1.14.2-symbols.zip").is_file())
            self.assertFalse((root / "artifacts/android/app/build/outputs/apk/release/app-release.apk").exists())
            checksums = (root / "artifacts/checksums.sha256").read_text()
            names = {line.split("  ", 1)[1] for line in checksums.splitlines()}
            self.assertEqual(
                {
                    "VSCodroid-v1.14.2-arm64.apk",
                    "VSCodroid-v1.14.2.aab",
                    "VSCodroid-v1.14.2-symbols.zip",
                    "mapping.txt",
                    "toolchain_ruby.zip",
                },
                names,
            )

    def test_release_checksums_refuses_missing_mapping_txt(self):
        rename_script, cs_script = self._extract_release_rename_and_checksums()
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self._stage_artifacts(root, include_mapping=False)
            result = subprocess.run(
                ["bash", "-c", rename_script + "\n" + cs_script],
                cwd=root,
                env={**ENV, "TAG": "v1.14.2"},
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(0, result.returncode)
            self.assertIn("mapping.txt", result.stdout + result.stderr)

    def test_release_rejects_malformed_or_traversal_tags(self):
        rename_script, _ = self._extract_release_rename_and_checksums()
        for bad_tag in ("1.14.2", "v1.14..2", "../v1.14.2", "v1.14.2/bad", "v1.14.2 bad"):
            with tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                self._stage_artifacts(root)
                result = subprocess.run(
                    ["bash", "-c", rename_script],
                    cwd=root,
                    env={**ENV, "TAG": bad_tag},
                    capture_output=True,
                    text=True,
                )
                self.assertNotEqual(0, result.returncode, f"tag {bad_tag!r} should be refused")

    def test_release_refuses_missing_apk(self):
        rename_script, _ = self._extract_release_rename_and_checksums()
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self._stage_artifacts(root, include_apk=False)
            result = subprocess.run(
                ["bash", "-c", rename_script],
                cwd=root,
                env={**ENV, "TAG": "v1.14.2"},
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(0, result.returncode)

    def test_github_release_files_list_names_versioned_assets_without_legacy_duplicates(self):
        files_start = SOURCE.index("          files: |\n")
        files_end = SOURCE.index("\n  play-release:\n", files_start)
        files_block = SOURCE[files_start:files_end]
        self.assertIn("VSCodroid-${{ github.ref_name }}-arm64.apk", files_block)
        self.assertIn("VSCodroid-${{ github.ref_name }}.aab", files_block)
        self.assertIn("VSCodroid-${{ github.ref_name }}-symbols.zip", files_block)
        self.assertNotIn("app-release-symbols.zip", files_block)
        self.assertNotIn("artifacts/**/*.apk", files_block)
        self.assertNotIn("artifacts/**/*.aab", files_block)

    def _run_play_resolver(self, tag: str, checksums_text: str):
        program = self._extract_play_upload_resolver()
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "release-assets").mkdir()
            (root / "release-assets/checksums.sha256").write_text(checksums_text)
            return subprocess.run(
                ["bash", "-c", program],
                cwd=root,
                env={**ENV, "TAG": tag},
                capture_output=True,
                text=True,
            )

    def test_play_upload_resolves_versioned_and_legacy_pairs(self):
        digest = "a" * 64
        versioned = self._run_play_resolver(
            "v1.14.3",
            f"{digest}  VSCodroid-v1.14.3-arm64.apk\n"
            f"{digest}  VSCodroid-v1.14.3.aab\n"
            f"{digest}  VSCodroid-v1.14.3-symbols.zip\n"
            f"{digest}  mapping.txt\n",
        )
        self.assertEqual(0, versioned.returncode, versioned.stdout + versioned.stderr)
        self.assertEqual(
            ["VSCodroid-v1.14.3.aab", "VSCodroid-v1.14.3-symbols.zip", "mapping.txt"],
            versioned.stdout.splitlines(),
        )

        legacy = self._run_play_resolver(
            "v1.14.1",
            f"{digest}  app-release.apk\n"
            f"{digest}  app-release.aab\n"
            f"{digest}  app-release-symbols.zip\n",
        )
        self.assertEqual(0, legacy.returncode, legacy.stdout + legacy.stderr)
        lines = legacy.stdout.splitlines()
        self.assertEqual(["app-release.aab", "app-release-symbols.zip", ""], lines[-3:])

        duplicate_mapping = self._run_play_resolver(
            "v1.14.3",
            f"{digest}  VSCodroid-v1.14.3.aab\n"
            f"{digest}  VSCodroid-v1.14.3-symbols.zip\n"
            f"{digest}  mapping.txt\n"
            f"{digest}  mapping.txt\n",
        )
        self.assertNotEqual(0, duplicate_mapping.returncode)
        self.assertIn("duplicate mapping.txt", duplicate_mapping.stdout + duplicate_mapping.stderr)

    def test_play_upload_rejects_spoofed_dots_duplicates_and_ambiguous_pairs(self):
        digest = "b" * 64
        spoofed = self._run_play_resolver(
            "v1.14.2",
            f"{digest}  VSCodroid-v1X14X2.aab\n"
            f"{digest}  VSCodroid-v1X14X2-symbols.zip\n",
        )
        self.assertNotEqual(0, spoofed.returncode)

        ambiguous = self._run_play_resolver(
            "v1.14.2",
            f"{digest}  VSCodroid-v1.14.2.aab\n"
            f"{digest}  VSCodroid-v1.14.2-symbols.zip\n"
            f"{digest}  app-release.aab\n"
            f"{digest}  app-release-symbols.zip\n",
        )
        self.assertNotEqual(0, ambiguous.returncode)
        self.assertIn("ambiguous", ambiguous.stdout + ambiguous.stderr)

        duplicate = self._run_play_resolver(
            "v1.14.2",
            f"{digest}  VSCodroid-v1.14.2.aab\n"
            f"{digest}  VSCodroid-v1.14.2.aab\n"
            f"{digest}  VSCodroid-v1.14.2-symbols.zip\n",
        )
        self.assertNotEqual(0, duplicate.returncode)

        missing_sym = self._run_play_resolver(
            "v1.14.2",
            f"{digest}  VSCodroid-v1.14.2.aab\n",
        )
        self.assertNotEqual(0, missing_sym.returncode)

        short_digest = self._run_play_resolver(
            "v1.14.2",
            f"{'c' * 63}  VSCodroid-v1.14.2.aab\n"
            f"{digest}  VSCodroid-v1.14.2-symbols.zip\n",
        )
        self.assertNotEqual(0, short_digest.returncode)

        single_space = self._run_play_resolver(
            "v1.14.2",
            f"{digest} VSCodroid-v1.14.2.aab\n"
            f"{digest}  VSCodroid-v1.14.2-symbols.zip\n",
        )
        self.assertNotEqual(0, single_space.returncode)


if __name__ == "__main__":
    unittest.main()
