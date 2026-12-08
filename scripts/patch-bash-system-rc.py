#!/usr/bin/env python3
"""Takes the system startup files of another application out of the bundled bash.

    patch-bash-system-rc.py <libbash.so>
    patch-bash-system-rc.py --check <libbash.so>

The bash this app ships is Termux's build, and it carries two startup files as
compiled-in paths under Termux's own prefix:

    /data/data/com.termux/files/usr/etc/bash.bashrc   read by every interactive shell
    /data/data/com.termux/files/usr/etc/profile       read by every login shell

Both are inside another application's data directory. Where that application is
not installed they do not exist, and bash passes over a startup file that does
not exist without a word. Where it is installed, Android 10 lets this app see
that the path is there and not read it, so open() fails with EACCES instead of
ENOENT, and bash reports it:

    bash: /data/data/com.termux/files/usr/etc/bash.bashrc: Permission denied

above the first prompt of every terminal, and of every shell started from one.
Measured on an API 29 emulator with Termux 0.118.3 installed. From Android 11
the system hides other applications' data directories, the path reads as
absent, and nothing shows. No argument or variable switches the two files off
without switching the user's own ~/.bashrc and ~/.bash_profile off with them.

Neither file could ever be this app's: its own shell setup is written to the
home directory (FirstRunSetup). So each path becomes the empty string, which
bash passes over as a file that does not exist: the bytes of the path turn into
NULs, and the length of the file and every offset in it stay as they were.

Exactly one occurrence of each path is required, ended by a NUL, and anything
else stops the build, the way patch-default-shell.py refuses: none means the
package changed how it names its startup files, and what the shell would then
read is unknown; more than one means the path is spelled somewhere this does
not reach.

--check passes for a file that names neither path, and only reads.
"""

import pathlib
import sys

PATHS = (
    b"/data/data/com.termux/files/usr/etc/bash.bashrc",
    b"/data/data/com.termux/files/usr/etc/profile",
)


def blank(data: bytes) -> bytes:
    """`data` with each path turned into NULs, or a ValueError saying why not."""
    for path in PATHS:
        count = data.count(path + b"\0")
        if count != 1 or data.count(path) != 1:
            raise ValueError(
                f"{path.decode()} is named {data.count(path)} time(s), {count} of them ended by a NUL; "
                "exactly one is required"
            )
        data = data.replace(path, b"\0" * len(path))
    return data


def named(data: bytes) -> list[str]:
    """The paths `data` still names."""
    return [path.decode() for path in PATHS if path in data]


def main(argv: list[str]) -> int:
    check = argv[1:2] == ["--check"]
    files = argv[2:] if check else argv[1:]
    if len(files) != 1:
        print(__doc__.split("\n\n")[1], file=sys.stderr)
        return 2
    target = pathlib.Path(files[0])
    data = target.read_bytes()
    if check:
        left = named(data)
        if left:
            print(f"  ERROR: {target.name} still names {', '.join(left)}", file=sys.stderr)
            return 1
        print(f"  ok     {target.name} names no startup file of another application")
        return 0
    try:
        patched = blank(data)
    except ValueError as refusal:
        print(f"  ERROR: {target.name}: {refusal}", file=sys.stderr)
        return 1
    assert len(patched) == len(data)
    target.write_bytes(patched)
    print(f"  {target.name}: took out {len(PATHS)} startup files under Termux's prefix")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
