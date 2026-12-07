#!/usr/bin/env python3
"""Compile the exec interceptor's row reader with the host compiler and ask it about real files."""

import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

SOURCE = Path(__file__).with_name("exec-table-row.c")

# Prints what the interceptor would be handed: the options, and whether their
# storage came back for it to free.
HARNESS = r"""
#include "exec-table-row.c"

static void print_string(const char *text) {
    putchar('"');
    for (; *text; text++) {
        if (*text == '"' || *text == '\\') putchar('\\');
        putchar(*text);
    }
    putchar('"');
}

int main(int argc, char **argv) {
    const char *options[VSCODROID_EXEC_TABLE_ROW_MAX_OPTIONS];
    char *storage = (char *)1;
    size_t count = vscodroid_exec_table_row_options(argc > 1 ? argv[1] : NULL, options, &storage);
    printf("{\"options\": [");
    for (size_t i = 0; i < count; i++) {
        if (i) printf(", ");
        print_string(options[i]);
    }
    printf("], \"storage\": %s}\n", storage ? "true" : "false");
    free(storage);
    return 0;
}
"""

JVM = ["-XX:UseSVE=0", "-Duser.home=/data/user/0/app/files/home", "-Djava.io.tmpdir=/data/user/0/app/cache/tmp"]


class ExecTableRowTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.temp.cleanup)
        # Resolved, so a path built here is spelled as the file system spells it
        # and only the cases that mean to differ in spelling do.
        cls.root = Path(cls.temp.name).resolve()
        harness = cls.root / "harness.c"
        harness.write_text(HARNESS)
        cls.probe = cls.root / "probe"
        subprocess.run(
            ["cc", "-Wall", "-Wextra", "-Werror", "-Wshadow", "-fsanitize=undefined",
             "-fno-sanitize-recover=undefined", "-I", str(SOURCE.parent), str(harness), "-o", str(cls.probe)],
            check=True,
        )
        cls.jdk = cls.root / "usr/lib/jvm/java-25-openjdk/bin"
        cls.jdk.mkdir(parents=True)
        cls.java = cls.jdk / "java"
        cls.java.write_text("the launcher\n")
        cls.javac = cls.jdk / "javac"
        cls.javac.write_text("the compiler\n")
        cls.table = cls.root / "table.tsv"

    def ask(self, executable, table, env=None):
        if isinstance(table, str):
            table = table.encode()
        self.table.write_bytes(table)
        environment = {"PATH": os.environ.get("PATH", "/usr/bin:/bin"),
                       "VSCODROID_EXEC_TABLE": str(self.table), **(env or {})}
        result = subprocess.run([str(self.probe), str(executable)], env=environment, capture_output=True, text=True)
        self.assertEqual(0, result.returncode, result.stderr)
        answer = json.loads(result.stdout)
        # Storage is handed over exactly when there is something in it.
        self.assertEqual(bool(answer["options"]), answer["storage"], result.stdout)
        return answer["options"]

    def row(self, command, target, *options):
        return "\t".join([command, str(target), *options]) + "\n"

    def test_a_launcher_started_by_its_path_gets_its_rows_options(self):
        table = "\tJAVA_HOME\t/somewhere\n" + self.row("javac", self.javac, "-J-XX:UseSVE=0") + self.row("java", self.java, *JVM)
        self.assertEqual(JVM, self.ask(self.java, table))
        self.assertEqual(["-J-XX:UseSVE=0"], self.ask(self.javac, table))

    def test_an_option_keeps_its_spaces_and_an_empty_one_is_kept(self):
        options = ["-Duser.home=/home/a b", "", "last"]
        self.assertEqual(options, self.ask(self.java, self.row("java", self.java, *options)))

    def test_the_file_is_known_through_a_link_and_another_spelling(self):
        table = self.row("java", self.java, *JVM)
        # usr/bin/java is a link to the launcher, and a JVM names its own
        # launcher through /data/data where the table says /data/user/0.
        link = self.root / "usr/bin/java"
        link.parent.mkdir(exist_ok=True)
        link.symlink_to(self.java)
        self.assertEqual(JVM, self.ask(link, table))
        other = self.root / "other-spelling"
        other.symlink_to(self.root / "usr")
        self.assertEqual(JVM, self.ask(other / "lib/jvm/java-25-openjdk/bin/java", table))

    def test_another_file_of_the_same_name_gets_nothing(self):
        mine = self.root / "project/java"
        mine.parent.mkdir()
        mine.write_text("a program of the person's own\n")
        self.assertEqual([], self.ask(mine, self.row("java", self.java, *JVM)))

    def test_a_row_for_a_script_says_nothing_about_its_interpreter(self):
        ruby = self.root / "ruby"
        ruby.write_text("the interpreter\n")
        sh = self.root / "sh"
        sh.write_text("the shell\n")
        table = (self.row("gem", ruby, "/prefix/bin/gem") + self.row("npm", sh, "/home/npm.sh") +
                 self.row("ruby", ruby))
        self.assertEqual([], self.ask(ruby, table))
        self.assertEqual([], self.ask(sh, table))
        # Also when the script's name is a link to the interpreter: the row's
        # argument is the script to run, not an option of ruby's.
        gem = self.root / "gem"
        gem.symlink_to(ruby)
        self.assertEqual([], self.ask(gem, table))

    def test_a_name_that_only_starts_like_the_command_does_not_match(self):
        javac_options = ["-J-XX:UseSVE=0"]
        table = self.row("javac", self.javac, *javac_options) + self.row("java", self.java, *JVM)
        self.assertEqual(JVM, self.ask(self.java, table))
        jav = self.jdk / "jav"
        jav.write_text("shorter\n")
        self.assertEqual([], self.ask(jav, table))

    def test_a_ninth_option_gives_none(self):
        self.assertEqual([str(n) for n in range(8)], self.ask(self.java, self.row("java", self.java, *map(str, range(8)))))
        self.assertEqual([], self.ask(self.java, self.row("java", self.java, *map(str, range(9)))))

    def test_a_record_carrying_a_nul_is_skipped_wherever_it_ends(self):
        damaged = f"java\t{self.java}\0\t-Dfrom=damaged"
        self.assertEqual(JVM, self.ask(self.java, damaged + "\n" + self.row("java", self.java, *JVM)))
        self.assertEqual([], self.ask(self.java, damaged))

    def test_the_last_row_needs_no_newline(self):
        self.assertEqual(JVM, self.ask(self.java, self.row("java", self.java, *JVM).rstrip("\n")))

    def test_a_long_table_is_read_whole(self):
        scripts = "".join(self.row(f"script{n}", "/system/bin/sh", f"/home/bin/script{n}") for n in range(5000))
        self.assertGreater(len(scripts), 150000)
        self.assertEqual(JVM, self.ask(self.java, scripts + self.row("java", self.java, *JVM)))

    def test_no_table_an_empty_one_and_one_too_large_give_none(self):
        self.assertEqual([], self.ask(self.java, ""))
        self.assertEqual([], self.ask(self.java, self.row("java", self.java, *JVM), {"VSCODROID_EXEC_TABLE": str(self.root / "absent")}))
        self.assertEqual([], self.ask(self.java, self.row("java", self.java, *JVM), {"VSCODROID_EXEC_TABLE": str(self.root)}))
        padding = self.row("pad", "/x", "y" * 1024) * 1100
        self.assertGreater(len(padding), 1024 * 1024)
        self.assertEqual([], self.ask(self.java, padding + self.row("java", self.java, *JVM)))

    def test_the_table_is_found_from_prefix_when_its_variable_is_gone(self):
        home = self.root / "prefix-case/home/.vscodroid"
        home.mkdir(parents=True)
        (self.root / "prefix-case/usr").mkdir()
        (home / "toolchain-exec.tsv").write_text(self.row("java", self.java, *JVM))
        prefix = str(self.root / "prefix-case/usr")
        self.assertEqual(JVM, self.ask(self.java, "", {"VSCODROID_EXEC_TABLE": "", "PREFIX": prefix}))
        self.assertEqual([], self.ask(self.java, "", {"VSCODROID_EXEC_TABLE": ""}))


if __name__ == "__main__":
    unittest.main()
