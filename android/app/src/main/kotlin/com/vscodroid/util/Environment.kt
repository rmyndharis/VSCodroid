package com.vscodroid.util

import android.content.Context
import android.net.Uri
import android.os.Build
import android.system.Os
import com.vscodroid.service.tsServerMemoryCeilingForDevice
import com.vscodroid.setup.ToolchainManager
import java.io.File
import java.security.MessageDigest

object Environment {

    fun buildProcessEnvironment(context: Context, port: Int): Map<String, String> {
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val filesDir = context.filesDir.absolutePath
        val cacheDir = context.cacheDir.absolutePath
        val homeDir = "$filesDir/home"

        // Use bundled bash if available, otherwise fall back to system shell.
        //
        // SHELL names the usr/bin/bash symlink rather than the .so it points at,
        // and that indirection is what makes shell integration possible at all.
        // The ptyHost picks the injection arguments from a table keyed by the
        // executable's *basename*: `bash` maps to
        // ["--init-file", "{0}/shellIntegration-bash.sh"], `libbash.so` matches
        // nothing. The indirection pays twice, because setupToolSymlinks()
        // re-points the link on every launch, so a reinstall that moves
        // nativeLibraryDir cannot leave it dangling.
        //
        // SHELL is what a terminal falls back to when no profile supplies a
        // default, so the basename has to be right on that path too, but it is
        // not the only path. `terminal.integrated.profiles.linux` is read; see
        // createDefaultSettings() in FirstRunSetup for why `linux` is the suffix
        // the workbench looks up on Android.
        val shell = if (File("$nativeLibDir/libbash.so").exists())
            getTerminalShellPath(context)
        else
            "/system/bin/sh"

        // Use xterm-256color for bundled bash (full PTY via node-pty native).
        // Fallback to dumb terminal for system shell (basic compatibility).
        val term = if (File("$nativeLibDir/libbash.so").exists())
            "xterm-256color"
        else
            "dumb"

        // Merge toolchain env vars (JAVA_HOME, RUBYLIB, etc.). Read here once,
        // at server start, and that is all a non-bash child ever inherits from
        // this side. A toolchain installed while the server runs reaches those
        // children through the environment rows
        // ToolchainManager.regenerateExecTableLocked writes into the
        // trampoline's table on every install; bash re-reads toolchain-env.sh
        // on its own.
        val toolchainEnv = getToolchainEnvironment(context)
        val extraPath = toolchainEnv.remove("__TOOLCHAIN_EXTRA_PATH")
        // The trampoline directory sits between the bundled binaries and
        // usr/bin, and both sides of that placement are load-bearing.
        //
        // Ahead of usr/bin, because for a toolchain that installs into usr/bin
        // the two hold the same names: `usr/bin/ruby` IS the Ruby interpreter,
        // an ELF under filesDir that SELinux refuses to execve, and
        // `usr/bin/java` is a symlink onto the JDK's. Whichever comes first is
        // what a bare-name lookup finds, so with usr/bin first the trampoline
        // would never be reached and every programmatic invocation would go on
        // failing with EACCES.
        //
        // Behind nativeLibDir, because that is where bash, node, git and rg
        // live as real executables and no toolchain may shadow them.
        //
        // Present on every device, which it was not until `xdg-open` moved in.
        // The generator used to create this directory only when a toolchain had
        // put something in it, so on a device with none the entry named nothing
        // and cost one failed lookup per command. It now always carries at least
        // the browser opener, which is a command the editor needs whether or not
        // a toolchain was ever installed.
        val basePath = "$nativeLibDir:${getTrampolineBinDir(context)}:$filesDir/usr/bin"
        val path = if (extraPath != null)
            "$basePath:$extraPath:/system/bin"
        else
            "$basePath:/system/bin"

        // Preload that corrects two platform checks on Android, and nothing else.
        // process.platform reads "linux" only when the npm/npx functions or their
        // exec-table launchers opt in with VSCODROID_PLATFORM_FIX=1 or node's entry
        // script is node-gyp, so Rollup/esbuild still see "android". os.platform()
        // reads "linux" only inside the Jupyter extension's bundle, with no opt-in,
        // so its pidtree can signal a kernel's children. VS Code deletes NODE_OPTIONS
        // from the extension host's environment: server.js passes the preload in the
        // editor server's execArgv, which the extension host and the Node children it
        // forks inherit, and BASH_ENV and the npm launchers put NODE_OPTIONS back for
        // a shell or an npm the extension host starts.
        val platformFixPath = "$filesDir/server/platform-fix.js"
        val nodeOptions = "--require=$platformFixPath"

        // The Termux tmux searches "$TMUX_TMPDIR:/data/data/com.termux/files/usr/var/run"
        // for its socket. That second path belongs to Termux's sandbox, not ours, so
        // without the variable every session dies with "no suitable socket path".
        val tmpDir = "$cacheDir/tmp"

        // The kernel's spelling of the data directory, for the exec interceptor's
        // legacy row below. Lint's SdCardPath points at getFilesDir(), which gives
        // the other spelling; no API returns this one, so the literal is the value.
        @Suppress("SdCardPath")
        val legacyDataDir = "/data/data/${context.packageName}"

        val base = mapOf(
            "HOME" to homeDir,
            "TMPDIR" to tmpDir,
            "TMUX_TMPDIR" to tmpDir,
            "PATH" to path,
            "LD_LIBRARY_PATH" to "$nativeLibDir:$filesDir/usr/lib",
            // What the exec interceptor reads to tell the app's own paths from
            // the system's, once something preloads it (see
            // [getExecPreloadPath]): a terminal, or a program under the data
            // directory that the extension host starts through the linker,
            // which platform-fix.js hands the interceptor per call (never a
            // command run in a shell; it finds the library under
            // TERMUX__PREFIX, and copies these rows into a call's own
            // environment that leaves them out). Inert until then: no bundled
            // ELF reads any of these, so they change nothing for the server,
            // the extension host or a language server. They sit here rather
            // than beside LD_PRELOAD in the terminal setting because this map is
            // the base of every terminal, task and extension spawn.
            //
            // Both data-dir spellings are load-bearing. The interceptor decides
            // from these which files are the app's, and the kernel reports the
            // working directory as /data/data/<pkg> while applicationInfo says
            // /data/user/0/<pkg>. With the legacy row unset every relative exec
            // of a filesDir ELF was refused with 126, however the caller spelled
            // it, measured on API 33 and 36 emulators, 2026-09-22/23.
            //
            // LD_PRELOAD itself is deliberately NOT here. It reaches terminals
            // and tasks through terminal.integrated.env.linux, which is where
            // the interception has been measured, and the extension host's
            // routed starts through platform-fix.js, in a copy of each call's
            // environment; from this map it would load under node itself and
            // everything node forks, which has not been measured.
            // ExecPreloadEnvTest pins that absence.
            // The fallback is filesDir's parent, the same directory on a device;
            // JVM fixtures built from a bare ApplicationInfo() may leave dataDir
            // unset.
            "TERMUX_APP__DATA_DIR" to (context.applicationInfo.dataDir ?: File(filesDir).parent),
            "TERMUX_APP__LEGACY_DATA_DIR" to legacyDataDir,
            "TERMUX__PREFIX" to "$filesDir/usr",
            "NODE_PATH" to "$filesDir/server/vscode-reh/node_modules",
            "NODE_OPTIONS" to nodeOptions,
            "SHELL" to shell,
            // What a NON-interactive bash reads at startup, and the only way
            // claude and pip exist for one. npm, npx, claude and every
            // toolchain binary are bash FUNCTIONS: SELinux denies execve under
            // filesDir, so the files themselves cannot run. npm, npx and the
            // toolchain commands also have a trampoline link on PATH for
            // callers that are not bash. Those functions were written into
            // .bashrc alone, which bash reads only when interactive -- so a
            // VS Code task, an npm lifecycle script, or anything an extension
            // runs through `bash -c` got "command not found" for a command the
            // terminal beside it runs fine.
            //
            // Measured against bash 3.2.57, and it is the shape of the rule
            // rather than the version that matters: `bash -c`, `bash script.sh`
            // and `bash -lc` all source this file; an interactive shell does
            // not. `bash -lc` also reads .bashrc, through .bash_profile, so the
            // two files overlap there and everything in this one has to be safe
            // to run twice. What it does NOT reach is written out at
            // [FirstRunSetup.createBashEnvFile].
            "BASH_ENV" to getBashEnvPath(context),
            // Where the execution trampoline finds out which program a command
            // name means. It is a plain table rather than a shell file because
            // its readers are not shells: a direct execve from an extension,
            // mksh running a make recipe, or a "type": "process" task. See
            // [getExecTablePath] for why it is exported rather than compiled in.
            "VSCODROID_EXEC_TABLE" to getExecTablePath(context),
            "TERM" to term,
            "TERMINFO" to "$filesDir/usr/share/terminfo",
            "LANG" to "en_US.UTF-8",
            "PREFIX" to "$filesDir/usr",
            "PYTHONHOME" to "$filesDir/usr",
            // Where Python may write bytecode, instead of the
            // PYTHONDONTWRITEBYTECODE=1 that stood here and taxed every import.
            //
            // The shipped tree carries no `.pyc`: download-python.sh strips
            // `__pycache__` from the stdlib and from pip. With writing refused as
            // well, every import re-parsed source on every run. Measured in the
            // app's terminal on an API 33 emulator, five runs averaged, refused
            // against a warm cache: `python3 -c pass` 20ms to 13ms, a
            // four-module stdlib import 90ms to 27ms, `python3 -m pip --version`
            // 328ms to 97ms. pip, the language server and the Jupyter kernel are
            // all Python and all paid it.
            //
            // A prefix rather than bytecode written in place, which would land in
            // the extracted asset tree and beside the user's own sources. Under
            // cacheDir it is out of both, and Android may reclaim it, which costs
            // one slow run. It does grow: the prefix mirrors every source path and
            // is never pruned by Python, so [StorageManager.pruneTemporaryBytecode]
            // drops what temporary build trees left, and
            // [StorageManager.clearCaches] deletes the whole directory by name.
            // pip records a package's bytecode here too, outside a venv's prefix,
            // so `pip uninstall` in a venv lists those files as ones it will not
            // remove; they go with the cache.
            "PYTHONPYCACHEPREFIX" to "$cacheDir/pycache",
            "GIT_EXEC_PATH" to "$filesDir/usr/lib/git-core",
            "GIT_TEMPLATE_DIR" to "$filesDir/usr/share/git-core/templates",
            "GIT_CONFIG_SYSTEM" to "$filesDir/usr/etc/gitconfig",
            // The config is chosen when ssh runs, not here: this map is built once when the
            // server starts and every terminal and task inherits it, while ~/.ssh/config can
            // be deleted, or be a link into a dotfiles folder that goes away and comes back.
            // ssh refuses a -F it cannot open ("Can't open user config file", exit 255), and
            // naming the file unconditionally failed every clone, fetch and push over ssh
            // for as long as it could not be read. Without it ssh gets that config's own
            // settings ([sshDefaults]); run bare it would find no key. git runs the value
            // with `sh -c` and appends its arguments, so the choice is a substitution that
            // prints the options, and the value only works through a shell. Word splitting
            // keeps the paths whole because this app's data paths hold no blank and no glob
            // character, which the fixed -F path before this relied on as well.
            "GIT_SSH_COMMAND" to "$nativeLibDir/libssh.so \$(if [ -r $homeDir/.ssh/config ]; " +
                "then echo -F $homeDir/.ssh/config; " +
                "else echo ${sshDefaults(homeDir).joinToString(" ") { (key, value) -> "-o $key=$value" }}; fi)",
            // Directory lookup must not restore roots excluded from the bundle.
            "GIT_SSL_CAPATH" to "$filesDir/usr/etc/tls",
            // The bundle file curl actually reads. Its Termux build looks for
            // one at a path that does not exist here, and fails before checking
            // any certificate; CAPATH alone does not satisfy it, measured on
            // device. setupGitCaBundle() writes this on every launch it has
            // changed, from the platform's merged trust store, including owner
            // additions and excluding system roots disabled through Settings.
            "GIT_SSL_CAINFO" to "$filesDir/usr/etc/tls/cert.pem",
            // The same bundle for everything else that links OpenSSL, and this
            // used to say the directory below was enough for them. It is not,
            // and the reason is a hash algorithm.
            //
            // A directory trust store is not scanned, it is looked up: OpenSSL
            // hashes the issuer name and opens `<hash>.0`. Android names its
            // files with the OpenSSL 0.9.8 hash, and everything since 1.0 uses a
            // different one. Measured against a cert out of
            // /system/etc/security/cacerts on the emulator: the file is
            // 01419da9.0, `openssl x509 -subject_hash_old` answers 01419da9, and
            // `-hash` answers 8d89cda1, which is the name OpenSSL 3 goes looking
            // for and which is not there. So SSL_CERT_DIR alone leaves a store
            // that can be listed and never read.
            //
            // What that cost, measured on device before this line existed: the
            // bundled Python loaded zero certificates and `urllib.request` on
            // https://pypi.org failed with CERTIFICATE_VERIFY_FAILED. With the
            // file named here it loads 120 and the same request answers 200.
            // Ruby's OpenSSL reads the same variable and was in the same state.
            //
            // pip is NOT the client this rescues, and saying so was the first
            // wrong version of this comment: its truststore context preloads the
            // certifi bundle vendored inside pip before adding OpenSSL's default
            // paths and REQUESTS_CA_BUNDLE, so public hosts worked throughout and
            // a root present in that vendored bundle stays trusted by pip even if
            // removed from the device store. What was broken without SSL_CERT_FILE
            // is everything that asks OpenSSL alone for the default trust, which
            // is any ordinary script a user writes.
            //
            // Use the managed directory so raw system roots cannot override removals.
            "SSL_CERT_FILE" to "$filesDir/usr/etc/tls/cert.pem",
            "SSL_CERT_DIR" to "$filesDir/usr/etc/tls",
            // The configuration file libcrypto loads at start, named here
            // because the default is Termux's. The bundled libcrypto carries
            // OPENSSLDIR /data/data/com.termux/files/usr/etc/tls compiled in,
            // so with nothing said it opens that directory's openssl.cnf in
            // every process. On a device without Termux that open fails with
            // ENOENT, which OpenSSL ignores, and nobody noticed. On a device
            // where Termux has run, the directory exists and belongs to
            // another app, the open fails with EACCES, and Node treats any
            // error but a missing file as fatal: "OpenSSL configuration
            // error: ... BIO_new_file:Permission denied ... calling
            // fopen(/data/data/com.termux/files/usr/etc/tls/openssl.cnf)"
            // before main(), on all six attempts, and the server-gave-up page
            // is what the user sees (issue #447, the reporter's own
            // server.log). The file this names is written on every launch by
            // FirstRunSetup.setupOpensslConfig, beside the CA bundle above.
            "OPENSSL_CONF" to "$filesDir/usr/etc/tls/openssl.cnf",
            // Where libcrypto looks for a provider module, for the same reason: the
            // directory compiled into it is Termux's. The legacy provider is the one
            // module shipped (download-termux-tools.sh). Nothing loads it unless asked:
            // Python's cryptography asks at import and warns when it is missing, and
            // an old PKCS#12 file needs its RC2.
            "OPENSSL_MODULES" to "$filesDir/usr/lib/ossl-modules",
            "NPM_CONFIG_PREFIX" to "$filesDir/usr",
            "NPM_CONFIG_CACHE" to "$cacheDir/npm-cache",
            // Beside npm's, for the same reason: a cache Clear Caches can empty and
            // Android can reclaim. Unset, pip keeps downloaded wheels in
            // ~/.cache/pip, under files, where neither reaches them.
            "PIP_CACHE_DIR" to "$cacheDir/pip",
            "PROJECTS_DIR" to getProjectsDir(context),
            // The Claude Code CLI otherwise looks for a ripgrep under its own
            // vendor/<arch>-<platform>/, a directory that cannot exist here,
            // since process.platform reports "android" and the builds shipped
            // are for glibc and musl. Unset, it finds nothing and searching
            // fails with no explanation. Falsy sends it to `rg` on PATH, which
            // is the statically linked build already bundled as libripgrep.so.
            "USE_BUILTIN_RIPGREP" to "0",
            // Where the Jupyter extension from Open VSX finds a zeromq addon it
            // can load. Its own prebuilds are for glibc and musl, so without this
            // it cannot talk to a kernel directly and falls back to a Jupyter
            // server that cannot be installed or started here. Its loader
            // (@aminya/node-gyp-build) replaces a package's directory with
            // process.env[<NAME>_PREBUILD] and takes build/Release/*.node from
            // it. Under filesDir rather than in the extension's directory, which
            // an extension update replaces; scripts/build-native-addons.sh
            // builds it. Inherited by every process the server starts, terminals
            // included, where it redirects any zeromq 5.x or 6.0.x a project loads,
            // even one built from source; zeromq 6.1 and later load through
            // cmake-ts and ignore it.
            "ZEROMQ_PREBUILD" to "$filesDir/usr/lib/node-addons/zeromq",
            "VSCODROID_PORT" to port.toString(),
            "VSCODROID_VERSION" to getVersionName(context),
            // server.js pins the sign-in callback intent to it. packageName and
            // not a literal, because a debug build carries the `.debug` suffix.
            "VSCODROID_PACKAGE" to context.packageName,
            // server.js hands it to the page as the place for untitled workspaces.
            "VSCODROID_UNTITLED_WORKSPACES" to getUntitledWorkspacesDir(context),
            // server.js gives it to the page as the default limit of the TypeScript server. Empty: upstream's stands.
            "VSCODROID_TSSERVER_MEMORY_MB" to tsServerMemoryCeilingForDevice(context)?.toString().orEmpty(),
        )

        // The variable requests reads, and what makes a CA the device owner
        // installed count for a user's own `requests` code and for pip (which
        // loads REQUESTS_CA_BUNDLE and SSL_CERT_FILE in addition to its own
        // vendored certifi snapshot).
        //
        // Conditional, and the guard is the whole reason this is not a row in
        // the map above. requests treats a bundle it cannot open as fatal
        // instead of falling back to its vendored certifi: measured on an API 37
        // emulator, pointing it at a missing path stops pip with "Could not find
        // a suitable TLS CA certificate bundle". setupGitCaBundle() gives up on
        // a device with no system CA directory and after a failed write, so
        // naming a file it never wrote would take away the Python HTTPS
        // clients that work without any of this. SSL_CERT_FILE above wants no
        // such guard: with a path that does not exist OpenSSL loads nothing and
        // verification fails, which is where this started rather than worse.
        // Older curl versions prefer SSL_CERT_DIR over SSL_CERT_FILE, so give
        // curl its explicit file override too, only when that file exists.
        val caBundle = File("$filesDir/usr/etc/tls/cert.pem")
        val bundleOverrides =
            if (caBundle.isFile) mapOf(
                "REQUESTS_CA_BUNDLE" to caBundle.absolutePath,
                "CURL_CA_BUNDLE" to caBundle.absolutePath,
            )
            else emptyMap()

        return base + bundleOverrides + toolchainEnv
    }

    private fun getToolchainEnvironment(context: Context): MutableMap<String, String> {
        return try {
            ToolchainManager(context).getAllToolchainEnv().toMutableMap()
        } catch (e: Exception) {
            // Toolchain state file may not exist yet, not an error
            mutableMapOf()
        }
    }

    fun getNodePath(context: Context): String =
        "${context.applicationInfo.nativeLibraryDir}/libnode.so"

    fun getServerScript(context: Context): String =
        "${context.filesDir}/server/server.js"

    /**
     * The default workspace: internal storage, unless this install already put
     * the user's work on shared storage.
     *
     * It used to be `getExternalFilesDir(null)/projects` for everyone, chosen so
     * that a file manager could reach the code. That reachability is gone from
     * Android 11, which closed `Android/data` to other apps and to the system
     * Files app. A few routes
     * remain (MTP over USB, some OEM managers), which is how the folder gets
     * deleted from outside at all, but nothing a user can rely on. Android 10,
     * the oldest release this installs on, did not close it, and is answered
     * separately in [projectsDirFor].
     *
     * What did not go away is the filesystem. Shared storage is served through
     * FUSE, which does not implement `symlink(2)` at all, so every symlink an
     * ordinary toolchain writes fails with EPERM: measured on an API 37
     * emulator, `ln -s` under `Android/data/<pkg>/files/projects` answers
     * "Permission denied" while the same call under `filesDir` succeeds. That
     * cost `npm install` any package shipping an executable, because npm writes
     * `node_modules/.bin/<name>` as a link and dies on the first one, and it
     * costs pnpm, a Python venv without `--copies` and any build step that links.
     * The npm failure names a `.bin` path and an EPERM, neither of which a user
     * has any reason to connect to where the folder lives.
     *
     * An install that already has a projects directory on shared storage keeps
     * it, and that is not caution for its own sake: `.bashrc` bakes
     * `PROJECTS_DIR` in when it is first written and nothing rewrites it, so an
     * answer that moved under an existing install would leave every terminal
     * starting somewhere the editor is not. Moving the user's own files is not
     * something to do behind their back either. The directory's own existence is
     * the record, because nothing in the app creates it any more: a fresh install
     * never has one and an install that does got it from a release where it was
     * the default, or from something else that can write there while the phone is
     * still on Android 10 (see [projectsDirFor], where the `~/projects` link of an
     * install that works in the internal folder settles that case).
     *
     * Clear Data still wipes whichever of the two is in use, and work that has to
     * stay reachable from outside the app still belongs in a folder opened
     * through the SAF picker. Neither of those changed with the location.
     */
    fun getProjectsDir(context: Context): String =
        projectsDirFor(context, Build.VERSION.SDK_INT)

    /**
     * [getProjectsDir] for a named release, which is what lets a test ask about
     * Android 10.
     *
     * There the shared location is never the answer. Android 10 still lets any
     * app holding the storage permission, and the Files app, create and write
     * under `Android/data/<this package>`, and no install on it can have a
     * shared-storage workspace of its own: the app did not install there while
     * that was the default. So a `projects` directory found there was put there
     * by something else, and answering with it would move the default workspace
     * onto storage that something else reads and writes.
     */
    internal fun projectsDirFor(context: Context, sdkInt: Int): String {
        val filesDir = context.filesDir.absolutePath
        val internal = "$filesDir/projects"
        if (sdkInt == Build.VERSION_CODES.Q) return internal
        // `~/projects`, which is written beside the folder and outlives it, so its target is the
        // record of which folder this install uses; a relative link is read from `~`. Os.readlink
        // throws off a device and on anything that is not a link, and both mean the same thing
        // here: no such record. Read only by the answers below that need it. Only a link to a folder
        // called `projects` is a record: the folder is a root the webview serves as a whole, so a link
        // something re-pointed at `~` or at a folder of keys must not become the answer. The name is
        // read as written and one link deep, so a `projects` inside a folder of keys, or one that is
        // itself a link to one, still passes; `workspaceRootOrNull` leaves such a folder unserved when it is the open one.
        val link by lazy {
            runCatching {
                File("$filesDir/home").toPath().resolve(Os.readlink("$filesDir/home/projects")).normalize().toString()
            }.getOrNull()?.takeIf { File(it).name == "projects" }
        }
        // A launch that cannot see shared storage knows nothing new about where the install works,
        // so the record answers. Answering internal made that folder and pointed the link at it,
        // which is how an Android 10 install is recognised below, so an install working on shared
        // storage was moved onto an empty folder for good.
        val externalDir = context.getExternalFilesDir(null) ?: return link ?: internal
        val legacy = File(externalDir, "projects")
        if (legacy.isDirectory) {
            // Something else can make this folder while the phone is still on Android 10 (see above),
            // and it is there when an update takes the phone to 11 or later. An install that has been
            // working in the internal folder says so in its `~/projects` link and is not moved by it,
            // also while that folder is missing: ensureProjectsDir() makes it again. Read only when the
            // folder on shared storage exists, so an install with none still costs one stat.
            return if (link == internal) internal else legacy.absolutePath
        }
        // Answered before the link is read, so the ordinary case costs one stat
        // and no syscall: once either directory is there, that is the answer.
        if (File(internal).isDirectory) return internal
        // Neither is on disk, which happens twice: on the first launch of a
        // fresh install, and after something outside the app deleted the shared
        // storage directory, which is what ensureProjectsDir() exists to repair.
        // Telling those apart matters, because answering "internal" for the
        // second would move an existing install's workspace on the strength of a
        // deletion, with `.bashrc` still exporting the old path. The link tells
        // them apart.
        return if (link == legacy.absolutePath) legacy.absolutePath else internal
    }

    fun getHomeDir(context: Context): String =
        "${context.filesDir}/home"

    /**
     * Where the SSH identity lives.
     *
     * Named here rather than composed at each call site because callers now
     * include ones that must exclude it rather than reach into it: the key is
     * generated without a passphrase for mobile UX, so any code deciding what
     * may be read has to be able to say "not this directory" without writing
     * the path out and going stale when the layout moves.
     */
    fun getSshDir(context: Context): String =
        "${getHomeDir(context)}/.ssh"

    /**
     * The settings of the `~/.ssh/config` this app writes, as keyword and value, every path absolute.
     *
     * The bundled OpenSSH is Termux's and finds `~` at the home its build compiled in, not at [homeDir], so
     * run without them it looks for the key where none is and cannot save `known_hosts`. One list for the
     * file setup writes and for the options `GIT_SSH_COMMAND` gives ssh when that file cannot be read, so
     * the two say the same.
     */
    fun sshDefaults(homeDir: String): List<Pair<String, String>> = listOf(
        "StrictHostKeyChecking" to "accept-new",
        "IdentityFile" to "$homeDir/.ssh/id_ed25519",
        "ServerAliveInterval" to "60",
        "UserKnownHostsFile" to "$homeDir/.ssh/known_hosts",
    )

    fun getUserDataDir(context: Context): String =
        "${context.filesDir}/home/.vscodroid"

    /**
     * The settings file the workbench actually reads from this side.
     *
     * Not `<server-data-dir>/User/settings.json`, which is what this app wrote for
     * its first year and which nothing has ever read. `server.main.ts` places
     * `USER_DATA_PATH` at `<server-data-dir>/data` (and `ProcessManager` passes
     * `--user-data-dir=<server-data-dir>/data` explicitly because Code - OSS
     * 1.150.0 honours `--user-data-dir`); `environmentService.ts` puts machine
     * settings at `<USER_DATA_PATH>/Machine/settings.json`; and
     * `remoteAgentEnvironmentImpl.ts` hands that to the client as the remote
     * `settingsPath`.
     *
     * Only REMOTE_MACHINE_SCOPES are taken from it: MACHINE, APPLICATION_MACHINE,
     * WINDOW, RESOURCE, LANGUAGE_OVERRIDABLE and MACHINE_OVERRIDABLE, every scope
     * except APPLICATION. An APPLICATION-scoped setting is still ignored by the
     * WEB CLIENT here no matter how correct the path is, which is why Workspace
     * Trust needs the server's CLI flag.
     *
     * There are three readers, not two, and the differences decide what may be
     * written here. The server builds its own ConfigurationService on this same
     * file with an empty options object, so it takes every key whatever the
     * scope: that is why `extensions.verifySignature`, which is APPLICATION
     * scoped and which only the server reads, does take effect. A key that is
     * APPLICATION-scoped AND read only by the workbench cannot be defaulted from
     * here at all, and the file says nothing when one is dropped. The third is
     * `ProcessManager`, which reads `vscodroid.server.heapCeilingMb` out of the
     * same document before the server starts.
     *
     * ⚠️ **This is not a defaults file, and this paragraph said it was.** The
     * workbench parses it as the REMOTE USER settings and merges it ON TOP of the
     * user's own settings: the consolidated order is default < application <
     * user-local < THIS FILE < workspace < memory. The user's own settings are
     * `vscode-userdata:/User/settings.json`, which in a web workbench lives in
     * the WebView's IndexedDB, so neither this app nor the terminal can see or
     * repair them. The Settings editor opens on the User tab and writes there, so
     * a preference written into this file beat whatever the user had just
     * changed, with no error and only a small "also modified in remote" hint to
     * show for it.
     *
     * So a preference does not belong here. It belongs in
     * `contributes.configurationDefaults` in the bundled welcome extension, which
     * lands in the DEFAULT layer below every user file. What belongs here is what
     * the user has no business overriding and no way to express: paths that move
     * on every reinstall, keys only the server reads, and facts about the device.
     */
    fun getMachineSettingsPath(context: Context): String =
        "${getUserDataDir(context)}/data/Machine/settings.json"

    /**
     * The file the server keeps its connection token in.
     *
     * Under `data/`, not directly under `getUserDataDir()`, matching
     * [getMachineSettingsPath]: `ProcessManager` passes
     * `--user-data-dir=<server-data-dir>/data`, and the server's token resolver
     * reads `<user-data-dir>/token`. Keeping both under `data/` preserves
     * continuity with earlier releases where `server.main.ts` unconditionally
     * derived `USER_DATA_PATH = <server-data-dir>/data`.
     *
     * The server creates it with mode 0600 when it is absent.
     * `ProcessManager.startServer` rewrites it before every spawn, so each
     * spawned server has a token of its own, and an adopted server keeps the
     * one it started with.
     */
    fun getConnectionTokenPath(context: Context): String =
        "${getUserDataDir(context)}/data/token"

    /**
     * The file `BASH_ENV` names, written by [FirstRunSetup.createBashEnvFile].
     *
     * Beside `toolchain-env.sh` rather than in `home/`, because it is generated
     * state and not something a user edits: it is rewritten whole whenever its
     * contents change. `.bashrc` stays the interactive shell's file and is
     * appended to, never regenerated.
     */
    fun getBashEnvPath(context: Context): String =
        "${getUserDataDir(context)}/bash-env.sh"

    /**
     * The table the execution trampoline reads, written by
     * [ToolchainManager.regenerateExecTableLocked].
     *
     * Named here rather than spelled out at each end, because the two ends are
     * a Kotlin writer and a C reader that share nothing but this string. A
     * writer that moved the file, or an exported variable that named the old
     * path, would each leave every toolchain command answering exit 127 with
     * every test about the table's CONTENT still green. `EnvironmentPathOrderTest`
     * holds the two together.
     *
     * The path reaches the trampoline through the environment rather than being
     * compiled into it, so a build that moves the user-data directory does not
     * need a new native binary; the trampoline also derives it from `PREFIX`
     * when the variable has been scrubbed, which is the same relationship
     * `toolchain-env.sh` already uses.
     */
    fun getExecTablePath(context: Context): String =
        "${getUserDataDir(context)}/toolchain-exec.tsv"

    /**
     * The directory of trampoline symlinks that puts toolchain commands on PATH.
     *
     * Deliberately NOT `usr/bin`. For a toolchain that installs into `usr/bin`
     * the interpreter itself is there under the command's own name, so a
     * trampoline link written into that directory would overwrite the very
     * binary the table points at. `usr/bin` is also written by three other
     * passes (`setupToolSymlinks`, `installFromDirectory` and
     * `createNpmWrappers`), and this directory belongs to one generator that
     * sweeps whatever it does not recognise.
     */
    fun getTrampolineBinDir(context: Context): String =
        "${context.filesDir}/usr/libexec/tcbin"

    /**
     * The trampoline binary itself, in the one directory this app may execve.
     *
     * Built by `scripts/build-exec-trampoline.sh` into `jniLibs/arm64-v8a`, so
     * the package manager extracts it here with the execute bit. Every link in
     * [getTrampolineBinDir] resolves to this one file; the command it should
     * start is decided from `argv[0]` and the table, because a program reached
     * through a symlink cannot learn which link invoked it (measured on
     * emulator-5554, API 33: `argv[0]` is the bare name asked for and
     * `/proc/self/exe` resolves all the way through to the shared binary).
     */
    fun getTrampolinePath(context: Context): String =
        "${context.applicationInfo.nativeLibraryDir}/libexec-trampoline.so"

    /**
     * The program that moves an entry to a name only while that name is free, built by
     * `scripts/build-move-noreplace.sh` into `jniLibs/arm64-v8a`; `storage/ExclusiveMove.kt`
     * runs it and says why it has to be a program.
     */
    fun getMoveHelperPath(context: Context): String =
        "${context.applicationInfo.nativeLibraryDir}/libmove-noreplace.so"

    fun getExtensionsDir(context: Context): String =
        "${context.filesDir}/home/.vscodroid/extensions"

    fun getLogsDir(context: Context): String =
        "${context.filesDir}/home/.vscodroid/data/logs"

    fun getServerDir(context: Context): String =
        "${context.filesDir}/server"

    /**
     * The bash binary itself, under `nativeLibraryDir`.
     *
     * ⚠️ Has no production caller, and that is the point rather than an oversight,
     * so a sweep for unused code should leave it here. It is the wrong answer for
     * the terminal profile and [getTerminalShellPath] below is the right one; the
     * two exist side by side so the difference is visible at the place someone
     * would reach for either. `TerminalShellPathTest` is built on that contrast.
     *
     * Production that genuinely wants the binary spells it out at the point of use
     * (`FirstRunSetup.createNpmWrappers`), because it wants the `.so` knowingly.
     */
    fun getBashPath(context: Context): String =
        "${context.applicationInfo.nativeLibraryDir}/libbash.so"

    /**
     * The shell to name in the terminal profile: the maintained symlink, never
     * the `nativeLibraryDir` binary it points at.
     *
     * VS Code decides whether it can inject shell integration by switching on the
     * *basename* of the profile's executable. `libbash.so` matches no case and the
     * injection is skipped in silence; `bash` matches. The indirection pays twice,
     * because `setupToolSymlinks()` re-points this link on every launch, so the
     * profile no longer goes stale when a reinstall moves `nativeLibraryDir`.
     */
    fun getTerminalShellPath(context: Context): String =
        "${context.filesDir}/usr/bin/bash"

    /**
     * The exec interceptor's place under `usr/lib`, the same string relative to
     * `assets/` and to filesDir, so the extraction and [getExecPreloadPath] name
     * one file.
     */
    const val EXEC_PRELOAD_ASSET = "usr/lib/libtermux-exec.so"

    /** [EXEC_PRELOAD_ASSET]'s neighbour: the same string in the asset tree and in filesDir. */
    const val SELF_EXE_PRELOAD_ASSET = "usr/lib/libselfexe.so"

    /**
     * The exec interceptor a terminal preloads, and the one LD_PRELOAD value
     * that can be written into a setting. `platform-fix.js` finds the same file
     * as `TERMUX__PREFIX/lib/libtermux-exec.so` for the starts of the extension
     * host it hands the interceptor (`ExecPreloadEnvTest` runs it against this
     * path).
     *
     * It is a Bionic library that catches every exec a shell makes and starts a
     * file under filesDir, which SELinux refuses to execve, through
     * `/system/bin/linker64` instead. That is what lets `./a.out`, a `#!/bin/sh`
     * git hook and a venv's console script run from the terminal. Built by
     * `scripts/build-termux-exec.sh` into `assets/usr/lib`, extracted with the
     * rest of `usr/` on every version bump, and re-extracted on any launch that
     * finds it missing, the wrong length or older than the package's last
     * install or update (`FirstRunSetup.ensureExecPreload`).
     *
     * A real file under filesDir, and nothing else will do, because Bionic
     * treats a preload name like a DT_NEEDED: one it cannot find aborts the
     * exec of every program in that environment, bash and `/system/bin/sh`
     * included, with `CANNOT LINK EXECUTABLE ... library not found` and no
     * warning mode. Measured on API 33 and 36 emulators, 2026-09-22/23, for a
     * missing file and for a dangling link alike: no terminal reaches a prompt
     * until the file is back. So the path must be one that never moves and
     * never dangles. Never `nativeLibraryDir`, which Android renames on every
     * reinstall and which a same-version reinstall reached without Splash
     * leaves stale with no repair; never a symlink into it, which dangles the
     * same way; and never a bare name, which resolves through LD_LIBRARY_PATH
     * and dies the moment a child clears that. What goes stale in a value
     * here is fatal rather than degraded, unlike every other path in the
     * settings file. filesDir stays put within one Android user; the one way
     * this value goes stale is a backup of the settings restored into another
     * user, and `ensureTerminalPreload` re-points that.
     */
    fun getExecPreloadPath(context: Context): String =
        "${context.filesDir}/$EXEC_PRELOAD_ASSET"

    /**
     * The library the Codex launcher preloads beside the exec interceptor, so the
     * engine is told the real path of its own file (`scripts/selfexe-shim.c`).
     * Extracted with the rest of `usr/` at setup; the launcher checks it is there,
     * because Bionic aborts every exec whose preload names a file that is not.
     */
    fun getSelfExePreloadPath(context: Context): String =
        "${context.filesDir}/$SELF_EXE_PRELOAD_ASSET"

    fun getGitPath(context: Context): String =
        "${context.applicationInfo.nativeLibraryDir}/libgit.so"

    /**
     * What `claudeCode.claudeProcessWrapper` names, and what starts the CLI.
     *
     * The CLI is a musl binary the user's extension brings with it, sitting
     * under filesDir where SELinux refuses execve() for targetSdk >= 29. It does
     * allow map and execute, which is all a loader needs, so musl's loader
     * (`libldmusl.so`, beside this) is execve'd from nativeLibraryDir -- the one
     * directory an app may execute from -- and mmaps the CLI out of filesDir
     * itself. The glibc build the marketplace would otherwise serve cannot be
     * loaded at all: its startup calls set_robust_list and rseq, and Android's
     * app seccomp filter kills the process for either. Patch 0009 is what makes
     * the marketplace hand over the musl build instead.
     *
     * The extension hands the wrapper the CLI as its first argument, which is
     * that loader's own calling convention, so the loader used to be named here
     * directly. It cannot be any more: the CLI's runtime calls `epoll_pwait2`,
     * which bionic exposes only from android15, and on android13 and android14
     * the call is refused with SIGSYS rather than an error return, which kills
     * the process unless a handler answers it. The shim that answers that call
     * has to be loaded before the binary runs, and a setting holds a path
     * rather than a loader option, so a launcher sits in between and passes it
     * as the loader's `--preload=`. See `scripts/claude-launch.c`.
     *
     * On that option and deliberately never in LD_PRELOAD. The shim interposes
     * `sigaction` against musl's structure layout, which is not Bionic's, and
     * every child inherits an environment variable: the CLI's own bash, node and
     * git would load it and abort with stack corruption, which was measured.
     * `--preload=` loads it into the one process and nothing below it.
     */
    fun getClaudeLauncherPath(context: Context): String =
        "${context.applicationInfo.nativeLibraryDir}/libclaude-launch.so"

    private fun getVersionName(context: Context): String =
        try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"
        } catch (e: Exception) {
            "unknown"
        }

    /**
     * Where the workbench keeps a workspace it has no file for (Add Folder to Workspace in a folder
     * window makes one). Upstream keeps it in the page's IndexedDB, out of the app's reach, and the app
     * reads a workspace's folders from its file before the page that opens them loads. The server is
     * told through `VSCODROID_UNTITLED_WORKSPACES`, and `WorkspaceTrust` trusts a workspace file directly
     * in it by its place: the workbench wrote it, and its folders are still asked about.
     */
    fun getUntitledWorkspacesDir(context: Context): String =
        "${context.filesDir}/untitled-workspaces"

    // -- SAF (Storage Access Framework) --

    fun getSafMirrorsDir(context: Context): String =
        "${context.filesDir}/saf-mirrors"

    fun getSafMirrorDir(context: Context, safUri: Uri): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val hash = digest.digest(safUri.toString().toByteArray())
            .take(6) // 6 bytes = 12 hex chars, collision probability ~1 in 281 trillion
            .joinToString("") { "%02x".format(it) }
        return "${getSafMirrorsDir(context)}/$hash"
    }
}
