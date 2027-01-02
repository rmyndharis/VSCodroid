#!/usr/bin/env python3
"""Compile move-noreplace.c with the host compiler and call it on real files.

The library makes Linux system calls, so the cases run on Linux only; elsewhere
they are skipped and the run says so. What the app adds, its Java names, is left
out here and tried on a device by ExclusiveMoveOnDeviceTest.
"""

import ctypes
import errno
import mmap
import os
from pathlib import Path
import signal
import subprocess
import sys
import tempfile
import unittest

SOURCE = Path(__file__).with_name("move-noreplace.c")
DIRECTORY = [ctypes.c_char_p, ctypes.c_uint64, ctypes.c_uint64, ctypes.c_char_p]


@unittest.skipUnless(sys.platform.startswith("linux"), "the calls are Linux system calls")
class MoveNoReplaceTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.temp.cleanup)
        built = Path(cls.temp.name) / "libmove-noreplace.so"
        subprocess.run(["cc", "-shared", "-fPIC", "-Wall", "-Wextra", "-Werror", str(SOURCE), "-o", str(built)], check=True)
        cls.library = ctypes.CDLL(str(built))
        cls.library.vscodroid_move.argtypes = DIRECTORY + DIRECTORY
        cls.library.vscodroid_open_for_writing.argtypes = DIRECTORY

    def setUp(self):
        self.directory = Path(tempfile.mkdtemp(dir=self.temp.name))

    def entry(self, name, directory=None, identity=None):
        """The arguments for [name] in [directory], with the device and inode of [identity], or of the directory."""
        directory = directory or self.directory
        held = os.stat(identity or directory)
        return [os.fsencode(directory), held.st_dev, held.st_ino, os.fsencode(name)]

    def move(self, source, target, **where):
        return self.library.vscodroid_move(*self.entry(source, **where), *self.entry(target, **where))

    def test_a_taken_name_is_refused_and_nothing_is_replaced(self):
        (self.directory / "copy").write_text("the copy")
        (self.directory / "taken").write_text("made meanwhile")
        self.assertEqual(1, self.move("copy", "taken"))
        self.assertEqual("the copy", (self.directory / "copy").read_text())
        self.assertEqual("made meanwhile", (self.directory / "taken").read_text())

    def test_a_dangling_link_takes_its_name_too(self):
        (self.directory / "copy").write_text("the copy")
        (self.directory / "link").symlink_to("nowhere")
        self.assertEqual(1, self.move("copy", "link"))
        self.assertTrue((self.directory / "link").is_symlink())

    def test_a_free_name_takes_the_entry(self):
        (self.directory / "copy").write_text("the copy")
        self.assertEqual(0, self.move("copy", "free name.txt"))
        self.assertFalse((self.directory / "copy").exists())
        self.assertEqual("the copy", (self.directory / "free name.txt").read_text())

    def test_an_entry_moves_to_another_directory_only_while_its_name_is_free_there(self):
        other = Path(tempfile.mkdtemp(dir=self.temp.name))
        (self.directory / "copy").write_text("the copy")
        (other / "taken").write_text("made meanwhile")
        for name, answer in [("taken", 1), ("free", 0)]:
            moved = self.library.vscodroid_move(*self.entry("copy"), *self.entry(name, directory=other))
            self.assertEqual(answer, moved, name)
        self.assertEqual("made meanwhile", (other / "taken").read_text())
        self.assertEqual("the copy", (other / "free").read_text())
        self.assertFalse((self.directory / "copy").exists())

    def test_a_directory_is_moved_and_refused_the_same_way(self):
        (self.directory / "folder").mkdir()
        (self.directory / "folder" / "inside").write_text("kept")
        (self.directory / "other").mkdir()
        self.assertEqual(1, self.move("folder", "other"))
        self.assertEqual(0, self.move("folder", "moved"))
        self.assertEqual("kept", (self.directory / "moved" / "inside").read_text())

    def test_a_missing_entry_is_not_reported_as_a_taken_name(self):
        (self.directory / "taken").write_text("made meanwhile")
        self.assertEqual(-errno.ENOENT, self.move("gone", "taken"))
        self.assertEqual(-errno.ENOENT, self.move("gone", "free"))
        self.assertEqual("made meanwhile", (self.directory / "taken").read_text())

    def test_a_path_swapped_for_another_directory_is_left_alone(self):
        (self.directory / "copy").write_text("the copy")
        other = self.directory / "elsewhere"
        other.mkdir()
        (other / "copy").write_text("another file of that name")
        # The caller holds self.directory; the path it passes leads elsewhere by now.
        swapped = {"directory": other, "identity": self.directory}
        self.assertEqual(-errno.ESTALE, self.move("copy", "free", **swapped))
        self.assertEqual(-errno.ESTALE, self.library.vscodroid_move(*self.entry("copy"), *self.entry("free", **swapped)))
        with open(other / "copy", "a"):
            self.assertEqual(-errno.ESTALE, self.library.vscodroid_open_for_writing(*self.entry("copy", **swapped)))
        self.assertEqual("the copy", (self.directory / "copy").read_text())
        self.assertEqual("another file of that name", (other / "copy").read_text())
        self.assertFalse((other / "free").exists())
        self.assertFalse((self.directory / "free").exists())

    def test_a_link_to_the_held_directory_is_the_held_directory(self):
        (self.directory / "copy").write_text("the copy")
        link = Path(tempfile.mkdtemp(dir=self.temp.name)) / "by-name"
        link.symlink_to(self.directory)
        self.assertEqual(0, self.move("copy", "free", directory=link, identity=self.directory))
        self.assertEqual("the copy", (self.directory / "free").read_text())

    def test_only_single_names_are_taken(self):
        (self.directory / "copy").write_text("the copy")
        (self.directory / "sub").mkdir()
        for source, target in [("copy", "sub/free"), ("copy", "../free"), ("./copy", "free"), ("copy", ".."), ("copy", ""), ("", "free")]:
            with self.subTest(source=source, target=target):
                self.assertEqual(-errno.EINVAL, self.move(source, target))
        self.assertEqual(-errno.EINVAL, self.library.vscodroid_open_for_writing(*self.entry("sub/../copy")))
        self.assertEqual("the copy", (self.directory / "copy").read_text())

    def writers(self, name="file"):
        return self.library.vscodroid_open_for_writing(*self.entry(name))

    def test_a_file_open_for_writing_is_told_from_one_that_is_not(self):
        file = self.directory / "file"
        file.write_text("text")
        self.assertEqual(0, self.writers())
        with open(file):
            self.assertEqual(0, self.writers(), "a reader was taken for a writer")
        with open(file, "a") as writer:
            self.assertEqual(1, self.writers())
            file.rename(self.directory / "renamed")
            self.assertEqual(1, self.writers("renamed"), "a rename hid the writer")
            writer.write(" and more")
        self.assertEqual(0, self.writers("renamed"), "a writer that has closed the file still counted")
        self.assertEqual("text and more", (self.directory / "renamed").read_text())

    def test_a_writer_in_another_process_is_seen(self):
        (self.directory / "file").write_text("text")
        writer = subprocess.Popen(["sh", "-c", "exec 3>>file; echo open; exec sleep 60"], cwd=self.directory, stdout=subprocess.PIPE)
        try:
            self.assertEqual(b"open\n", writer.stdout.readline())
            self.assertEqual(1, self.writers())
        finally:
            writer.kill()
            writer.wait()
            writer.stdout.close()
        self.assertEqual(0, self.writers())

    def test_a_file_mapped_for_writing_counts_though_its_descriptor_is_closed(self):
        # Not on an overlay, the root of a container, which maps a file under the one that is asked about.
        directory = Path(tempfile.mkdtemp(dir="/dev/shm"))
        self.addCleanup(lambda: [entry.unlink() for entry in directory.iterdir()] and directory.rmdir())
        (directory / "file").write_text("text")
        descriptor = os.open(directory / "file", os.O_RDWR)
        mapped = mmap.mmap(descriptor, 4)
        os.close(descriptor)
        ask = lambda: self.library.vscodroid_open_for_writing(*self.entry("file", directory=directory))
        self.assertEqual(1, ask())
        mapped.close()
        self.assertEqual(0, ask())

    def test_what_is_no_file_is_not_said_to_have_no_writer(self):
        (self.directory / "folder").mkdir()
        (self.directory / "link").symlink_to("folder")
        os.mkfifo(self.directory / "pipe")
        for name in ("folder", "link", "pipe", "gone"):
            with self.subTest(name=name):
                self.assertLess(self.writers(name), 0)

    def test_a_program_that_opens_the_file_meanwhile_neither_waits_nor_ends_this_one(self):
        """The question is a lease, and breaking one signals its holder: SIGIO, unless another is named, ends a process."""
        file = self.directory / "file"
        file.write_text("text")
        self.assertIs(signal.SIG_DFL, signal.getsignal(signal.SIGIO))
        opener = subprocess.Popen(["sh", "-c", "echo up; while :; do : >>file; done"], cwd=self.directory, stdout=subprocess.PIPE)
        try:
            opener.stdout.readline()
            answers = {self.writers() for _ in range(20_000)}
        finally:
            opener.kill()
            opener.wait()
            opener.stdout.close()
        self.assertLessEqual(answers, {0, 1})
        self.assertIn(0, answers)


if __name__ == "__main__":
    unittest.main()
