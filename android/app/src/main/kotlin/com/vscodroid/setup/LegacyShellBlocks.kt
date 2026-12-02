package com.vscodroid.setup

// The text of the shell blocks that releases before the one that wrote `function name {` put into a
// person's `.bashrc`, frozen, and the one function that brings them up to date.

/**
 * Brings the function blocks an earlier release appended to `.bashrc` to the spelling the current
 * blocks use, and leaves every other byte of the file alone.
 *
 * A block is matched as a whole, blank lines and comments included, against the texts below, which are
 * what the releases wrote, byte for byte. A block the person changed by one character matches nothing
 * and stays as it is, so does anything between and around the blocks, and a second pass finds nothing
 * left to replace. No pattern is run over the file's own text: only a text that is already known to be
 * the app's is respelled ([modernizeBlock]).
 *
 * Why the old blocks are touched at all: `name() {` is a syntax error in an interactive bash that has an
 * alias of that name, and bash stops reading the file at the error. A new block appended after an old
 * one does not help, the file is not read that far.
 *
 * The file is read as ISO-8859-1 by its callers, where one byte is one character, so a character
 * outside ASCII is the Latin-1 view of its UTF-8 bytes ([latin1Spelling]). Frozen, never to be derived
 * from the current blocks: that would stop matching what is on devices the day a current block changes.
 * `ShellFunctionSpellingTest` pins that the current blocks are these texts respelled, so a change to one is
 * noticed there.
 */
internal fun modernizeLegacyBlocks(content: String): String =
    LEGACY_FUNCTION_BLOCKS.fold(content) { text, block ->
        if (text.contains(block)) text.replace(block, modernizeBlock(block)) else text
    }


/** `name() {` at the start of a line, the spelling every block before the current one used. */
private val OLD_DEFINITION = Regex("""(?m)^([A-Za-z_][A-Za-z0-9_]*)\(\) \{""")


/**
 * [block] with its function definitions spelled `function name {`, and the call of `pip` in `pip3` quoted.
 *
 * Only for a text known to be the app's own ([LEGACY_FUNCTION_BLOCKS]). The quoted `\pip` is not
 * spelling: bash expands an alias inside the body of a function when it defines it, so with `alias pip=pip3`
 * the unquoted call is a call of `pip3` itself.
 */
internal fun modernizeBlock(block: String): String =
    OLD_DEFINITION.replace(block) { "function ${it.groupValues[1]} {" }
        .replace("function pip3 { pip \"\$@\"; }", "function pip3 { \\pip \"\$@\"; }")


/**
 * [text] as the ISO-8859-1 reading of a file shows it: each character outside ASCII is the characters
 * its UTF-8 bytes read as. The two characters below are the only ones in these texts, and are written
 * as a mark in the sources because the em dash is not written in this repository.
 */
private fun latin1Spelling(text: String): String =
    text.replace("@@EM@@", "\u00E2\u0080\u0094").replace("@@ARROW@@", "\u00E2\u0086\u0092")

/** Written by v0.1.0-alpha to v1.0.0. */
internal val LEGACY_NPM_V1_0 = latin1Spelling("""

# npm/npx @@EM@@ shell functions (Android noexec prevents script wrappers)
# VSCODROID_PLATFORM_FIX=1: override process.platform to "linux" for npm only
# (child processes like Rollup/esbuild see real "android" platform)
# --prefer-offline: use local cache first, saves time on slow mobile connections
npm() { VSCODROID_PLATFORM_FIX=1 node "${'$'}PREFIX/lib/node_modules/npm/bin/npm-cli.js" --prefer-offline "${'$'}@"; }
npx() { VSCODROID_PLATFORM_FIX=1 node "${'$'}PREFIX/lib/node_modules/npm/bin/npx-cli.js" "${'$'}@"; }
""")


/** Written by v1.1.0. */
internal val LEGACY_NPM_V1_1 = latin1Spelling("""

# npm/npx @@EM@@ shell functions (SELinux blocks exec of scripts under filesDir)
# VSCODROID_PLATFORM_FIX=1: override process.platform to "linux" for npm only
# (child processes like Rollup/esbuild see real "android" platform)
# --prefer-offline: use local cache first, saves time on slow mobile connections
npm() { VSCODROID_PLATFORM_FIX=1 node "${'$'}PREFIX/lib/node_modules/npm/bin/npm-cli.js" --prefer-offline "${'$'}@"; }
npx() { VSCODROID_PLATFORM_FIX=1 node "${'$'}PREFIX/lib/node_modules/npm/bin/npx-cli.js" "${'$'}@"; }
""")


/** Written by v1.2.0 to v1.11.0. */
internal val LEGACY_NPM_V1_2 = latin1Spelling("""

# npm/npx: shell functions (SELinux blocks exec of scripts under filesDir)
# VSCODROID_PLATFORM_FIX=1: override process.platform to "linux" for npm only
# (child processes like Rollup/esbuild see real "android" platform)
# --prefer-offline: use local cache first, saves time on slow mobile connections
npm() {
    VSCODROID_PLATFORM_FIX=1 node "${'$'}PREFIX/lib/node_modules/npm/bin/npm-cli.js" --prefer-offline "${'$'}@"
    # Captured before anything else runs, and handed back below, so wrapping the
    # command cannot change what a script or a task sees.
    local __npm_status=${'$'}?
    [ ${'$'}__npm_status -eq 0 ] || __vscodroid_symlink_note
    return ${'$'}__npm_status
}
npx() { VSCODROID_PLATFORM_FIX=1 node "${'$'}PREFIX/lib/node_modules/npm/bin/npx-cli.js" "${'$'}@"; }

# One line of cause when npm fails somewhere that cannot hold a symbolic link.
# npm writes node_modules/.bin/<name> as a link for every package that ships an
# executable, which is most of them, and shared storage is served through FUSE,
# which has no symlink(2) at all: the install dies with EPERM on a .bin path that
# says nothing about where the folder lives. Measured on an API 37 emulator:
# `ln -s` under Android/data answers "Permission denied" where the same call
# under the app's own files directory succeeds.
#
# The directory is ASKED rather than its path matched, so this says nothing about
# a workspace it does not recognise and nothing at all where links do work. Once
# per shell, because it is a property of the folder rather than of the command,
# and on stderr, because BASH_ENV is read by the shell behind every ${'$'}(...) and
# stdout there belongs to whoever wrote the substitution.
__vscodroid_symlink_note() {
    [ -n "${'$'}{__VSCODROID_SYMLINK_NOTED-}" ] && return 0
    # A directory nobody may write refuses the probe for its own reason, and a
    # note blaming symlinks for that would be wrong.
    [ -w . ] || return 0
    local probe=".vscodroid-symlink-probe.${'$'}${'$'}"
    if ln -s . "${'$'}probe" 2>/dev/null; then
        rm -f "${'$'}probe" 2>/dev/null
        return 0
    fi
    __VSCODROID_SYMLINK_NOTED=1
    echo "vscodroid: this folder is on shared storage, which cannot hold symbolic links," >&2
    echo "vscodroid: so npm cannot create node_modules/.bin here. Move the project to" >&2
    echo "vscodroid: internal storage and open it there:  mv \"${'$'}PWD\" ~/" >&2
}
""")


/** Written by v1.3.0. */
internal val LEGACY_PIP_V1_3 = latin1Spelling("""

# pip/pip3: shell functions. pip is installed as a library, not as a program:
# its console script is a #! text file under filesDir, which SELinux refuses to
# execute. The module form is the same pip and always has been.
pip() { python3 -m pip "${'$'}@"; }
pip3() { python3 -m pip "${'$'}@"; }
""")


/** Written by v1.4.0 and v1.5.0. */
internal val LEGACY_PIP_V1_4 = latin1Spelling("""

# pip/pip3: shell functions. pip is installed as a library, not as a program:
# its console script is a #! text file under filesDir, which SELinux refuses to
# execute. The module form is the same pip and always has been.
#
# Started through a few lines of Python rather than `python3 -m pip`, so that
# what pip reported can be read once it exits. A handler on the "pip" logger
# copies every ERROR record, with the context a pip diagnostic carries, to a
# file for this one run; the note below reads it and the terminal shows exactly
# what it would have. The context matters: a build dependency that failed and
# one that was never found share the same top-level line.
# A write the file cannot take once it is open, as on a full disk, is dropped:
# the file only feeds the note, and logging's default handleError prints a
# traceback per record ahead of pip's own message. Overridden on this handler,
# not through logging.raiseExceptions, which would silence pip's handlers too.
# pip's own --log, or PIP_LOG, is the obvious channel and is not used. It lowers
# pip's root logger to DEBUG, pip then counts a build's output as already shown,
# and the error box that held the build's traceback reads "No available output.".
# -P because -c puts the working directory first on sys.path: a logging.py or a
# runpy.py in the user's folder would replace the module imported here before
# pip's __main__ drops that entry, and pip would not start at all.
# _run_module_as_main is the function -m itself calls, so a venv made without
# pip gets the one line -m prints; run_module raised the same error as a
# traceback through these lines.
pip() {
    local __pip_errors="${'$'}{TMPDIR:-/tmp}/vscodroid-pip.${'$'}{BASHPID:-${'$'}${'$'}}.log"
    # Recorded through ||, which errexit ignores, so under set -e a failed install
    # still removes its file and still returns pip's own status.
    local __pip_status=0
    python3 -P -c 'import logging, runpy, sys
class Errors(logging.StreamHandler):
    def format(self, record):
        return record.getMessage() + "".join(str(getattr(a, "context", "")) for a in record.args or ())
    def handleError(self, record):
        pass
try:
    errors = Errors(open(sys.argv.pop(1), "w"))
    errors.setLevel(logging.ERROR)
    logging.getLogger("pip").addHandler(errors)
except OSError:
    pass
runpy._run_module_as_main("pip")' "${'$'}__pip_errors" "${'$'}@" || __pip_status=${'$'}?
    __vscodroid_pip_explain "${'$'}__pip_status" "${'$'}__pip_errors" "${'$'}@"
    rm -f "${'$'}__pip_errors"
    return ${'$'}__pip_status
}
pip3() { pip "${'$'}@"; }

# A short note on the cause when an install fails for the reason this device
# cannot fix.
# There is no compiler here and none can run: SELinux refuses execve on anything
# under filesDir, which is where a build would put its tools, so `pip install`
# of a package with a compiled part walks to cmake and dies on EACCES with an
# error that names cmake and not the device.
#
# The exit status cannot say which failure it was: pip returns 1 for a typo, a
# network drop and a failed build alike. The records pip() kept can, so the note
# speaks only when they name a build: a wheel, a metadata step (spaced at the top
# level, hyphenated in a build dependency's output) or the requirements hook.
# Not "Failed to build" alone, which pip also says for a failed git clone and
# for a build dependency that was never found. Still hedged, because a build
# can fail for a reason other than C. Once per shell, and spent only when it
# speaks, because it is a property of the device rather than of the command.
#
# tkinter and turtle are keyed on the name instead, and a success hears it too:
# `tkinter` is not on PyPI, and `tk` is an unrelated package that installs.
#
# Narrowed to `install`, so a mistyped `pip list` says nothing. On stderr,
# because BASH_ENV is read by the shell behind every ${'$'}(...) and stdout there
# belongs to the substitution.
#
# "Once per shell" has the ceiling the npm note has: a pipeline runs pip in a
# subshell, so the flag is set where it cannot be seen again and a session that
# only ever pipes pip can be told twice. Measured: two plain `pip install` runs
# print it once, two piped runs print it once each. Not worth a state file.
__vscodroid_pip_explain() {
    local __status=${'$'}1 __errors=${'$'}2 __arg __command= __tk= __value=
    shift 2
    # The subcommand is the first word that is not an option: `pip -q install x`.
    # Nor is the word after an option that takes its value separately, before
    # the subcommand or after it, so neither `pip --cache-dir c install x` nor
    # `pip install -t tk x` is misread. The list is pip 26.2.1's value options,
    # general and install. An abbreviated (`--tar`) or clustered (`-Ut`)
    # spelling is not recognised; at worst a note is lost or shown when it
    # should not be, and pip's own result never changes.
    for __arg in "${'$'}@"; do
        if [ -n "${'$'}__value" ]; then __value=; continue; fi
        case "${'$'}__arg" in
            -[rcetCif]|--python|--log|--log-file|--local-log|--keyring-provider|--proxy|\
            --retries|--timeout|--default-timeout|--exists-action|--trusted-host|--cert|\
            --client-cert|--cache-dir|--use-feature|--use-deprecated|--resume-retries|\
            --requirement|--constraint|--build-constraint|--requirements-from-script|\
            --editable|--target|--platform|--python-version|--implementation|--abi|\
            --root|--prefix|--src|--source|--source-dir|--source-directory|\
            --upgrade-strategy|--config-settings|--progress-bar|--root-user-action|\
            --report|--group|--all-releases|--only-final|--no-binary|--only-binary|\
            --index-url|--pypi-url|--extra-index-url|--refresh-package|--find-links|\
            --uploaded-prior-to) __value=1 ;;
            -*) ;;
            *)  if [ -z "${'$'}__command" ]; then __command=${'$'}__arg
                else case "${'$'}__arg" in [Tt]kinter|[Tt]k|turtle) __tk=1 ;; esac
                fi ;;
        esac
    done
    [ "${'$'}__command" = install ] || return 0
    if [ -n "${'$'}__tk" ]; then
        echo "vscodroid: tkinter and turtle are not included, and pip cannot add them;" >&2
        echo "vscodroid: 'tk' on PyPI is an unrelated package." >&2
        echo "vscodroid: https://rmyndharis.github.io/VSCodroid/guide.html#python-packages-written-in-c" >&2
    fi
    [ "${'$'}__status" -eq 0 ] && return 0
    [ -n "${'$'}{__VSCODROID_PIP_NOTED-}" ] && return 0
    grep -qE 'Failed building |metadata.generation.failed| when getting requirements to build' "${'$'}__errors" 2>/dev/null || return 0
    __VSCODROID_PIP_NOTED=1
    echo "vscodroid: a package failed to build. If it has a part written in C, it cannot" >&2
    echo "vscodroid: be built here: this device has no C compiler and cannot run one." >&2
    echo "vscodroid: Pure Python packages install." >&2
    echo "vscodroid: https://rmyndharis.github.io/VSCodroid/guide.html#python-packages-written-in-c" >&2
}
""")


/** Written by v1.6.0 to v1.11.0. */
internal val LEGACY_PIP_V1_6 = latin1Spelling("""

# pip/pip3: shell functions. pip is installed as a library, not as a program:
# its console script is a #! text file under filesDir, which SELinux refuses to
# execute. The module form is the same pip and always has been.
#
# Started through a few lines of Python rather than `python3 -m pip`, so that
# what pip reported can be read once it exits. A handler on the "pip" logger
# copies every ERROR record, with the context a pip diagnostic carries, to a
# file for this one run; the note below reads it and the terminal shows exactly
# what it would have. The context matters: a build dependency that failed and
# one that was never found share the same top-level line.
# A write the file cannot take once it is open, as on a full disk, is dropped:
# the file only feeds the note, and logging's default handleError prints a
# traceback per record ahead of pip's own message. Overridden on this handler,
# not through logging.raiseExceptions, which would silence pip's handlers too.
# pip's own --log, or PIP_LOG, is the obvious channel and is not used. It lowers
# pip's root logger to DEBUG, pip then counts a build's output as already shown,
# and the error box that held the build's traceback reads "No available output.".
# -P because -c puts the working directory first on sys.path: a logging.py or a
# runpy.py in the user's folder would replace the module imported here before
# pip's __main__ drops that entry, and pip would not start at all.
# _run_module_as_main is the function -m itself calls, so a venv made without
# pip gets the one line -m prints; run_module raised the same error as a
# traceback through these lines.
pip() {
    local __pip_errors="${'$'}{TMPDIR:-/tmp}/vscodroid-pip.${'$'}{BASHPID:-${'$'}${'$'}}.log"
    # Recorded through ||, which errexit ignores, so under set -e a failed install
    # still removes its file and still returns pip's own status.
    local __pip_status=0
    python3 -P -c 'import logging, runpy, sys
class Errors(logging.StreamHandler):
    def format(self, record):
        return record.getMessage() + "".join(str(getattr(a, "context", "")) for a in record.args or ())
    def handleError(self, record):
        pass
try:
    errors = Errors(open(sys.argv.pop(1), "w"))
    errors.setLevel(logging.ERROR)
    logging.getLogger("pip").addHandler(errors)
except OSError:
    pass
runpy._run_module_as_main("pip")' "${'$'}__pip_errors" "${'$'}@" || __pip_status=${'$'}?
    __vscodroid_pip_explain "${'$'}__pip_status" "${'$'}__pip_errors" "${'$'}@"
    rm -f "${'$'}__pip_errors"
    return ${'$'}__pip_status
}
pip3() { pip "${'$'}@"; }

# A short note when pip reports a failed build. The optional C/C++ toolchain
# supports native builds, but packages may still need Android-compatible build
# tools, dependencies or a prebuilt wheel. Pip's own error remains the diagnosis.
#
# The exit status cannot say which failure it was: pip returns 1 for a typo, a
# network drop and a failed build alike. The records pip() kept can, so the note
# speaks only when they name a build: a wheel, a metadata step (spaced at the top
# level, hyphenated in a build dependency's output) or the requirements hook.
# Not "Failed to build" alone, which pip also says for a failed git clone and
# for a build dependency that was never found. Still hedged, because a build
# can fail for a reason other than C. Once per shell, and spent only when it
# speaks, because it is a property of the device rather than of the command.
#
# tkinter and turtle are keyed on the name instead, and a success hears it too:
# `tkinter` is not on PyPI, and `tk` is an unrelated package that installs.
#
# Narrowed to `install`, so a mistyped `pip list` says nothing. On stderr,
# because BASH_ENV is read by the shell behind every ${'$'}(...) and stdout there
# belongs to the substitution.
#
# "Once per shell" has the ceiling the npm note has: a pipeline runs pip in a
# subshell, so the flag is set where it cannot be seen again and a session that
# only ever pipes pip can be told twice. Measured: two plain `pip install` runs
# print it once, two piped runs print it once each. Not worth a state file.
__vscodroid_pip_explain() {
    local __status=${'$'}1 __errors=${'$'}2 __arg __command= __tk= __value=
    shift 2
    # The subcommand is the first word that is not an option: `pip -q install x`.
    # Nor is the word after an option that takes its value separately, before
    # the subcommand or after it, so neither `pip --cache-dir c install x` nor
    # `pip install -t tk x` is misread. The list is pip 26.2.1's value options,
    # general and install. An abbreviated (`--tar`) or clustered (`-Ut`)
    # spelling is not recognised; at worst a note is lost or shown when it
    # should not be, and pip's own result never changes.
    for __arg in "${'$'}@"; do
        if [ -n "${'$'}__value" ]; then __value=; continue; fi
        case "${'$'}__arg" in
            -[rcetCif]|--python|--log|--log-file|--local-log|--keyring-provider|--proxy|\
            --retries|--timeout|--default-timeout|--exists-action|--trusted-host|--cert|\
            --client-cert|--cache-dir|--use-feature|--use-deprecated|--resume-retries|\
            --requirement|--constraint|--build-constraint|--requirements-from-script|\
            --editable|--target|--platform|--python-version|--implementation|--abi|\
            --root|--prefix|--src|--source|--source-dir|--source-directory|\
            --upgrade-strategy|--config-settings|--progress-bar|--root-user-action|\
            --report|--group|--all-releases|--only-final|--no-binary|--only-binary|\
            --index-url|--pypi-url|--extra-index-url|--refresh-package|--find-links|\
            --uploaded-prior-to) __value=1 ;;
            -*) ;;
            *)  if [ -z "${'$'}__command" ]; then __command=${'$'}__arg
                else case "${'$'}__arg" in [Tt]kinter|[Tt]k|turtle) __tk=1 ;; esac
                fi ;;
        esac
    done
    [ "${'$'}__command" = install ] || return 0
    if [ -n "${'$'}__tk" ]; then
        echo "vscodroid: tkinter and turtle are not included, and pip cannot add them;" >&2
        echo "vscodroid: 'tk' on PyPI is an unrelated package." >&2
        echo "vscodroid: https://rmyndharis.github.io/VSCodroid/guide.html#python-packages-written-in-c" >&2
    fi
    [ "${'$'}__status" -eq 0 ] && return 0
    [ -n "${'$'}{__VSCODROID_PIP_NOTED-}" ] && return 0
    grep -qE 'Failed building |metadata.generation.failed| when getting requirements to build' "${'$'}__errors" 2>/dev/null || return 0
    __VSCODROID_PIP_NOTED=1
    echo "vscodroid: a package failed to build. Native builds may need the optional C/C++ toolchain" >&2
    echo "vscodroid: and Android-compatible dependencies, or a compatible prebuilt wheel." >&2
    echo "vscodroid: Check pip's error output for the cause." >&2
    echo "vscodroid: https://rmyndharis.github.io/VSCodroid/guide.html#python-packages-written-in-c" >&2
}
""")


/** Written by v1.2.0 and v1.3.0. */
internal val LEGACY_CLAUDE_V1_2 = latin1Spelling("""

# claude: the CLI the Claude Code extension brings with it. Started through
# libclaude-launch.so, which puts the seccomp shim into LD_PRELOAD and then execs
# musl's loader: the CLI is a musl binary under filesDir, which SELinux will not
# execve but will let a loader map, and its runtime calls a syscall Android does
# not allow before android15 (see the message below). Both are found on PATH,
# which already includes nativeLibraryDir.
claude() {
    local cli="" c
    # An update can leave two versioned directories side by side, which made the
    # old echo-glob expand to two space-joined paths and fail the -f test. Take
    # the most recently installed candidate; -nt is a bash builtin, so this
    # leans on nothing external. [Aa] covers a gallery serving the publisher
    # name lowercased.
    for c in "${'$'}HOME"/.vscodroid/extensions/[Aa]nthropic.claude-code-*/resources/native-binary/claude; do
        [ -f "${'$'}c" ] || continue
        if [ -z "${'$'}cli" ] || [ "${'$'}c" -nt "${'$'}cli" ]; then cli="${'$'}c"; fi
    done
    if [ ! -f "${'$'}cli" ]; then
        echo "claude: install the Claude Code extension first" >&2
        return 127
    fi
    libclaude-launch.so "${'$'}cli" "${'$'}@"
    # 159 is 128+31, the shell's way of saying the process was killed by SIGSYS,
    # which is what an app gets for a syscall bionic does not expose. The CLI's
    # runtime calls epoll_pwait2, absent from SYSCALLS.TXT until android15, and
    # libseccomp-shim.so answers exactly that call so the CLI runs on the older
    # releases too. Reaching here therefore means the shim did not do its work --
    # it failed to load, or the runtime found a second call nobody has emulated --
    # and a bare "Bad system call" would say neither.
    local status=${'$'}?
    if [ "${'$'}status" -eq 159 ]; then
        echo "claude: the CLI was killed for a system call this Android does not" >&2
        echo "        allow, which libseccomp-shim.so is supposed to answer. Check" >&2
        echo "        that it sits beside libclaude-launch.so in the app's native" >&2
        echo "        library directory; if it does, the runtime is asking for a" >&2
        echo "        call the shim does not cover yet." >&2
    fi
    return ${'$'}status
}
""")


/** Written by v1.4.0 to v1.11.0. */
internal val LEGACY_CLAUDE_V1_4 = latin1Spelling("""

# claude: the CLI the Claude Code extension brings with it. Started through
# libclaude-launch.so, which execs musl's loader with the seccomp shim as its
# --preload option: the CLI is a musl binary under filesDir, which SELinux will not
# execve but will let a loader map, and its runtime calls a syscall Android does
# not allow before android15 (see the message below). Both are found on PATH,
# which already includes nativeLibraryDir.
claude() {
    local cli="" c
    # An update can leave two versioned directories side by side, which made the
    # old echo-glob expand to two space-joined paths and fail the -f test. Take
    # the most recently installed candidate; -nt is a bash builtin, so this
    # leans on nothing external. [Aa] covers a gallery serving the publisher
    # name lowercased.
    for c in "${'$'}HOME"/.vscodroid/extensions/[Aa]nthropic.claude-code-*/resources/native-binary/claude; do
        [ -f "${'$'}c" ] || continue
        if [ -z "${'$'}cli" ] || [ "${'$'}c" -nt "${'$'}cli" ]; then cli="${'$'}c"; fi
    done
    if [ ! -f "${'$'}cli" ]; then
        echo "claude: install the Claude Code extension first" >&2
        return 127
    fi
    libclaude-launch.so "${'$'}cli" "${'$'}@"
    # 159 is 128+31, the shell's way of saying the process was killed by SIGSYS,
    # which is what an app gets for a syscall bionic does not expose. The CLI's
    # runtime calls epoll_pwait2, absent from SYSCALLS.TXT until android15, and
    # libseccomp-shim.so answers exactly that call so the CLI runs on the older
    # releases too. Its handler answers every other refused call with -ENOSYS
    # rather than letting the signal through, so reaching here means the shim
    # never loaded, and a bare "Bad system call" would not say so.
    local status=${'$'}?
    if [ "${'$'}status" -eq 159 ]; then
        echo "claude: the CLI was killed for a system call this Android does not" >&2
        echo "        allow, which libseccomp-shim.so is supposed to answer. It" >&2
        echo "        answers every refused call once it is loaded, so check that" >&2
        echo "        it sits beside libclaude-launch.so in the app's native" >&2
        echo "        library directory." >&2
    fi
    return ${'$'}status
}
""")


/** Written by v1.7.0 to v1.11.0. */
internal val LEGACY_SSH_V1_7 = latin1Spelling("""

# ssh: shell function. The bundled OpenSSH finds ~ at the prefix Termux compiled in, not at this
# app's home, so run bare it never reads ~/.ssh/config, looks for the key in a path
# that is not there and cannot save known_hosts. The app's config names every path
# absolutely, so read it explicitly. A -F typed after this one wins; with no config
# the bare command runs, because -F on a missing file is an error.
ssh() {
    if [ -r "${'$'}HOME/.ssh/config" ]; then
        command ssh -F "${'$'}HOME/.ssh/config" "${'$'}@"
    else
        command ssh "${'$'}@"
    fi
}
""")


/** Every function block a release before the `function name {` spelling appended to `.bashrc`. */
internal val LEGACY_FUNCTION_BLOCKS: List<String> = listOf(
    LEGACY_NPM_V1_0, LEGACY_NPM_V1_1, LEGACY_NPM_V1_2,
    LEGACY_PIP_V1_3, LEGACY_PIP_V1_4, LEGACY_PIP_V1_6,
    LEGACY_CLAUDE_V1_2, LEGACY_CLAUDE_V1_4,
    LEGACY_SSH_V1_7,
)


/** The prompt block of v1.1.0 (version v2) as it is on disk, whose function is `__vscodroid_prompt() {`. */
internal val LEGACY_PROMPT_BLOCK_V2_1_1 = latin1Spelling(
    """# >>> vscodroid prompt v2 >>>
# PROMPT_COMMAND computes the directory, PS1 renders it. The \[ \] markers tell
# readline which bytes take no width; without them Ctrl+L and any wrapped line
# redraw over the prompt. An earlier build printed the prompt straight out of
# PROMPT_COMMAND with an empty PS1, dating from when the terminal was a pipe
# rather than a PTY @@EM@@ readline could not measure that at all, and VS Code's
# shell integration ended up wrapping an empty string.
__vscodroid_prompt() {
    local dir="${'$'}PWD"
    # The tilde must be escaped. bash expands tildes in a substitution's
    # replacement text, so a bare one turns back into the home path and the
    # whole substitution collapses into a no-op. bash 3.2 does not do this,
    # so a macOS shell cannot reproduce it @@EM@@ only a device can.
    dir="${'$'}{dir/#${'$'}HOME/\~}"
    [[ "${'$'}dir" == /* ]] && dir="${'$'}{dir/#${'$'}PROJECTS_DIR/projects}"
    # Abbreviate SAF mirror paths: /data/.../saf-mirrors/<hash>/... @@ARROW@@ [saf]/...
    # At the mirror root there is nothing after the hash, so stripping has to be
    # conditional @@EM@@ stripping unconditionally leaves the hash itself standing,
    # which is the one thing this abbreviation exists to hide.
    if [[ "${'$'}dir" == *saf-mirrors/* ]]; then
        dir="${'$'}{dir#*saf-mirrors/}"
        case "${'$'}dir" in
            */*) dir="[saf]/${'$'}{dir#*/}" ;;
            *)   dir="[saf]" ;;
        esac
    fi
    __vscodroid_dir="${'$'}dir"
}
PROMPT_COMMAND=__vscodroid_prompt
PS1='\[\033[32m\]${'$'}{__vscodroid_dir}\[\033[0m\] \${'$'} '
# <<< vscodroid prompt v2 <<<"""
)


/** The prompt block of v1.2.0 to v1.4.0 (version v2) as it is on disk. */
internal val LEGACY_PROMPT_BLOCK_V2_1_2 = latin1Spelling(
    """# >>> vscodroid prompt v2 >>>
# PROMPT_COMMAND computes the directory, PS1 renders it. The \[ \] markers tell
# readline which bytes take no width; without them Ctrl+L and any wrapped line
# redraw over the prompt. An earlier build printed the prompt straight out of
# PROMPT_COMMAND with an empty PS1, dating from when the terminal was a pipe
# rather than a PTY: readline could not measure that at all, and VS Code's
# shell integration ended up wrapping an empty string.
__vscodroid_prompt() {
    local dir="${'$'}PWD"
    # The tilde must be escaped. bash expands tildes in a substitution's
    # replacement text, so a bare one turns back into the home path and the
    # whole substitution collapses into a no-op. bash 3.2 does not do this,
    # so a macOS shell cannot reproduce it; only a device can.
    dir="${'$'}{dir/#${'$'}HOME/\~}"
    [[ "${'$'}dir" == /* ]] && dir="${'$'}{dir/#${'$'}PROJECTS_DIR/projects}"
    # Abbreviate SAF mirror paths: /data/.../saf-mirrors/<hash>/... @@ARROW@@ [saf]/...
    # At the mirror root there is nothing after the hash, so stripping has to be
    # conditional: stripping unconditionally leaves the hash itself standing,
    # which is the one thing this abbreviation exists to hide.
    if [[ "${'$'}dir" == *saf-mirrors/* ]]; then
        dir="${'$'}{dir#*saf-mirrors/}"
        case "${'$'}dir" in
            */*) dir="[saf]/${'$'}{dir#*/}" ;;
            *)   dir="[saf]" ;;
        esac
    fi
    __vscodroid_dir="${'$'}dir"
}
PROMPT_COMMAND=__vscodroid_prompt
PS1='\[\033[32m\]${'$'}{__vscodroid_dir}\[\033[0m\] \${'$'} '
# <<< vscodroid prompt v2 <<<"""
)


/** The prompt block of v1.5.0 to v1.11.0 (version v3) as it is on disk. */
internal val LEGACY_PROMPT_BLOCK_V3 = latin1Spelling(
    """# >>> vscodroid prompt v3 >>>
# PROMPT_COMMAND computes the directory, PS1 renders it. The \[ \] markers tell
# readline which bytes take no width; without them Ctrl+L and any wrapped line
# redraw over the prompt. An earlier build printed the prompt straight out of
# PROMPT_COMMAND with an empty PS1, dating from when the terminal was a pipe
# rather than a PTY: readline could not measure that at all, and VS Code's
# shell integration ended up wrapping an empty string.
__vscodroid_prompt() {
    local dir="${'$'}PWD"
    # The tilde must be escaped. bash expands tildes in a substitution's
    # replacement text, so a bare one turns back into the home path and the
    # whole substitution collapses into a no-op. bash 3.2 does not do this,
    # so a macOS shell cannot reproduce it; only a device can.
    dir="${'$'}{dir/#${'$'}HOME/\~}"
    [[ "${'$'}dir" == /* ]] && dir="${'$'}{dir/#${'$'}PROJECTS_DIR/projects}"
    # Abbreviate SAF mirror paths: /data/.../saf-mirrors/<hash>/... @@ARROW@@ [saf]/...
    # At the mirror root there is nothing after the hash, so stripping has to be
    # conditional: stripping unconditionally leaves the hash itself standing,
    # which is the one thing this abbreviation exists to hide.
    if [[ "${'$'}dir" == *saf-mirrors/* ]]; then
        dir="${'$'}{dir#*saf-mirrors/}"
        # A folder opened by its name is the link by-name/<hash>/<name>, and a
        # terminal there keeps that spelling: node-pty exports PWD as the
        # directory it starts the shell in, and bash keeps an inherited PWD that
        # names its directory. Dropping by-name/<hash>/ leaves <name>/..., which
        # the case below reads as it reads <hash>/..., so both paths prompt alike.
        dir="${'$'}{dir#by-name/*/}"
        case "${'$'}dir" in
            */*) dir="[saf]/${'$'}{dir#*/}" ;;
            *)   dir="[saf]" ;;
        esac
    fi
    __vscodroid_dir="${'$'}dir"
}
PROMPT_COMMAND=__vscodroid_prompt
PS1='\[\033[32m\]${'$'}{__vscodroid_dir}\[\033[0m\] \${'$'} '
# <<< vscodroid prompt v3 <<<"""
)


/**
 * Every prompt block a release before the current one wrote with a version marker, as it is on disk. One of
 * them found whole in a file is replaced by the current block; one whose marker is there and whose text is
 * not one of these is a block the person changed, and stays.
 */
internal val LEGACY_PROMPT_BLOCKS: List<String> =
    listOf(LEGACY_PROMPT_BLOCK_V2_1_1, LEGACY_PROMPT_BLOCK_V2_1_2, LEGACY_PROMPT_BLOCK_V3)


/** The first line of each of [LEGACY_PROMPT_BLOCKS]: the version marker. */
internal val LEGACY_PROMPT_MARKERS: List<String> = LEGACY_PROMPT_BLOCKS.map { it.substringBefore('\n') }.distinct()


/**
 * What follows the first line of a `.bashrc` this app wrote, up to the line before its `export PROJECTS_DIR`,
 * for each shape of it that a release before the current one wrote: the unfenced prompt of v1.0.0 (the one
 * release whose file writes were not atomic) and the fenced ones of v1.1.0 to v1.11.0. The caller adds the
 * current one. Used to tell a cut-short copy of ours from a file a person wrote.
 */
internal val LEGACY_STOCK_BASHRC_REGIONS: List<String> = listOf(
    latin1Spelling(
        """
# Prompt via PROMPT_COMMAND (readline can't show PS1 on pipe stdin)
__vscodroid_prompt() {
    local dir="${'$'}PWD"
    dir="${'$'}{dir/#${'$'}HOME/~}"
    [[ "${'$'}dir" == /* ]] && dir="${'$'}{dir/#${'$'}PROJECTS_DIR/projects}"
    # Abbreviate SAF mirror paths: /data/.../saf-mirrors/<hash>/... @@ARROW@@ [folder]/...
    if [[ "${'$'}dir" == *saf-mirrors/* ]]; then
        dir="${'$'}{dir#*saf-mirrors/}"
        dir="${'$'}{dir#*/}"  # strip hash dir
        [ -z "${'$'}dir" ] && dir="[saf]"
        dir="[saf]/${'$'}dir"
    fi
    printf '\033[32m%s\033[0m ${'$'} ' "${'$'}dir"
}
PROMPT_COMMAND=__vscodroid_prompt
PS1=''

"""
    ),
) + LEGACY_PROMPT_BLOCKS.map { "\n" + it + "\n\n" }
