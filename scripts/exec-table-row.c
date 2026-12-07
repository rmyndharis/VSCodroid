// The options a toolchain program carries, for a start by its path.
//
// A toolchain command found on PATH runs through the trampoline
// (exec-trampoline.c), which reads its row of the exec table and puts the
// row's options ahead of the caller's: a JDK launcher is told -XX:UseSVE=0 and
// where the home and temporary directories are, since the JVM Termux builds
// takes both from Termux's own prefix. The shell function of the same name
// does the same in bash.
//
// A program started by its path meets neither. `$JAVA_HOME/bin/java` is how a
// Gradle or Maven wrapper starts Java, and how a JVM starts another, which is
// every Gradle daemon and test worker. That exec only succeeds through the
// exec interceptor, which hands the file to the system linker, so the
// interceptor is the one place that sees every such start. With no options the
// wrapper's JVM looked for ~/.gradle under /data/data/com.termux and stopped
// with "Could not create parent directory for lock file" (measured on API 29
// and 36 emulators, 2026-12-07).
//
// So the interceptor asks here, for a file it is about to start through the
// linker, whether a row is about that very file, and puts the row's options
// between the file and the caller's arguments, as the trampoline does. A
// caller's own option still wins, because the JVM takes the last of two.
//
// A row is about a file when its command is the file's own name and its target
// is that file: `java` for `.../bin/java`. A row whose command names a script
// or an option for its interpreter (`gem` for ruby, `npm` for sh) says nothing
// about the interpreter, so starting the interpreter by path gets no options.
// The file is compared by identity as well as by spelling: a JVM names its own
// launcher as /data/data/<package>/... while the table says /data/user/0/...,
// and usr/bin holds links to the launchers.
//
// Not done here, on purpose:
//
//   * A start through the linker by hand, `/system/bin/linker64 <file>`, is
//     left alone. That is what the trampoline and the shell functions exec
//     after adding the options themselves, so adding them again would double
//     them.
//   * The table's environment rows are not applied. They give a caller that
//     found a command on PATH what the server's environment lacks; a caller
//     that built a path out of JAVA_HOME already has it.
//   * Nothing is printed. A table that is missing, unreadable, too large or
//     malformed means no options, which is how the program started before
//     this file existed.

#include <fcntl.h>
#include <limits.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include "exec-table-row.h"

// A table is a few kilobytes: one row per toolchain command and per installed
// script. Anything past this is not a table the app wrote.
#define EXEC_TABLE_ROW_MAX_BYTES (1024 * 1024)

static const char *exec_table_row_base_name(const char *path) {
    const char *slash = strrchr(path, '/');
    return slash ? slash + 1 : path;
}

// Where the trampoline looks, in the same order: the variable the app exports,
// then the path derived from PREFIX, which every bundled shell exports too.
static const char *exec_table_row_table_path(char *buffer, size_t size) {
    const char *table = getenv("VSCODROID_EXEC_TABLE");
    if (table && *table) return table;
    const char *prefix = getenv("PREFIX");
    if (!prefix || !*prefix) return NULL;
    int written = snprintf(buffer, size, "%s/../home/.vscodroid/toolchain-exec.tsv", prefix);
    if (written < 0 || (size_t)written >= size) return NULL;
    return buffer;
}

// The whole table, NUL-terminated, or NULL. The caller frees it.
static char *exec_table_row_read(const char *path, size_t *length) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return NULL;
    struct stat info;
    if (fstat(fd, &info) != 0 || info.st_size <= 0 || info.st_size > EXEC_TABLE_ROW_MAX_BYTES) {
        close(fd);
        return NULL;
    }
    size_t size = (size_t)info.st_size;
    char *text = malloc(size + 1);
    if (!text) {
        close(fd);
        return NULL;
    }
    size_t got = 0;
    while (got < size) {
        ssize_t n = read(fd, text + got, size - got);
        if (n <= 0) break;
        got += (size_t)n;
    }
    close(fd);
    text[got] = '\0';
    *length = got;
    return text;
}

static bool exec_table_row_same_file(const char *target, const char *executable) {
    if (strcmp(target, executable) == 0) return true;
    struct stat a, b;
    return stat(target, &a) == 0 && stat(executable, &b) == 0 &&
        a.st_dev == b.st_dev && a.st_ino == b.st_ino;
}

size_t vscodroid_exec_table_row_options(const char *executable, const char **options, char **storage) {
    *storage = NULL;
    if (!executable) return 0;
    const char *name = exec_table_row_base_name(executable);
    if (!*name) return 0;

    char derived[PATH_MAX];
    const char *path = exec_table_row_table_path(derived, sizeof(derived));
    if (!path) return 0;

    size_t length = 0;
    char *text = exec_table_row_read(path, &length);
    if (!text) return 0;

    size_t count = 0;
    char *end = text + length;
    for (char *line = text; line < end;) {
        char *newline = memchr(line, '\n', (size_t)(end - line));
        char *stop = newline ? newline : end;
        char *next = newline ? newline + 1 : end;
        *stop = '\0';
        // A NUL inside the record: every string function below would read the
        // record cut at that byte, so it is skipped, as the trampoline does.
        if (strlen(line) != (size_t)(stop - line)) {
            line = next;
            continue;
        }

        // The command field, which is empty in an environment row and so
        // never equals a name.
        char *target = strchr(line, '\t');
        size_t command = target ? (size_t)(target - line) : 0;
        if (!target || strncmp(line, name, command) != 0 || name[command] != '\0') {
            line = next;
            continue;
        }
        *target++ = '\0';

        // A name has one row, and it is the one the trampoline would run. It
        // is about this file or nothing is.
        char *rest = strchr(target, '\t');
        if (rest) *rest++ = '\0';
        if (strcmp(exec_table_row_base_name(target), name) != 0 ||
            !exec_table_row_same_file(target, executable)) {
            break;
        }
        while (rest) {
            char *option = rest;
            rest = strchr(option, '\t');
            if (rest) *rest++ = '\0';
            if (count == VSCODROID_EXEC_TABLE_ROW_MAX_OPTIONS) {
                count = 0;
                break;
            }
            options[count++] = option;
        }
        break;
    }

    if (count == 0) {
        free(text);
        return 0;
    }
    *storage = text;
    return count;
}
