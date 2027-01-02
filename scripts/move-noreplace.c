// Two calls the device-folder engine (SafSyncEngine.kt) needs and nothing a Kotlin
// program can call offers. Built as libmove-noreplace.so, which the app loads and
// calls through storage/ExclusiveMove.kt.
//
// Moving an entry to a name only while that name is free. rename() replaces
// whatever stands at the new name, so an entry made there between the engine's look
// at the name and its move was lost. renameat2() with RENAME_NOREPLACE refuses
// instead, in one step. android.system.Os has rename and link by path only,
// java.nio moves with renameat, and a hard link, which also fails on a taken name,
// is denied to an app by SELinux. RENAME_EXCHANGE would do without a free name, but
// a watch of the directory then hears the name arrive and after that leave, and an
// editor takes the file for deleted.
//
// Whether anything has a file open for writing. The engine takes a copy from its
// name before it deletes it, so nobody opens it any more, but a program that had it
// open goes on writing into it. The kernel grants a read lease only on a file that
// nothing has open for writing or mapped so, in this process or another, which
// answers it without reading what every process has open.
//
// A directory is given by a path with the device and inode of the one the caller
// holds open, since a path can be swapped between the caller's look and the open
// here: nothing is done in a directory with another identity. A name is a single
// one, never a path.
//
// Both answer 0, 1 where the name is taken or something has the file open for
// writing, and a negative errno value where nothing was moved or it cannot be told.

#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdint.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

#ifndef RENAME_NOREPLACE
#define RENAME_NOREPLACE 1
#endif

#define EXPORT __attribute__((visibility("default")))

static int is_one_name(const char *name) {
    return name[0] != '\0' && strchr(name, '/') == NULL && strcmp(name, ".") != 0 && strcmp(name, "..") != 0;
}

static int open_directory(const char *path, uint64_t device, uint64_t inode) {
    int directory = open(path, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (directory < 0) return -errno;
    struct stat held;
    if (fstat(directory, &held) == 0 && held.st_dev == device && held.st_ino == inode) return directory;
    close(directory);
    return -ESTALE;
}

EXPORT int vscodroid_move(const char *from_directory, uint64_t from_device, uint64_t from_inode, const char *from,
                          const char *to_directory, uint64_t to_device, uint64_t to_inode, const char *to) {
    if (!is_one_name(from) || !is_one_name(to)) return -EINVAL;
    int source = open_directory(from_directory, from_device, from_inode);
    if (source < 0) return source;
    int target = open_directory(to_directory, to_device, to_inode);
    int answer = target;
    if (target >= 0) {
        // By number: Bionic gained the renameat2() wrapper in API 30 and this is built for API 29.
        int moved = syscall(__NR_renameat2, source, from, target, to, RENAME_NOREPLACE) == 0;
        answer = moved ? 0 : errno == EEXIST ? 1 : -errno;
        close(target);
    }
    close(source);
    return answer;
}

EXPORT int vscodroid_open_for_writing(const char *directory, uint64_t device, uint64_t inode, const char *name) {
    if (!is_one_name(name)) return -EINVAL;
    int parent = open_directory(directory, device, inode);
    if (parent < 0) return parent;
    int file = openat(parent, name, O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC);
    int answer = -errno;
    if (file >= 0) {
        // The lease goes with the descriptor. A program that opens the file for writing meanwhile is told of by a
        // signal, SIGIO unless another is named, which ends a process that does not handle it; SIGURG is ignored.
        int leased = fcntl(file, F_SETSIG, SIGURG) == 0 && fcntl(file, F_SETLEASE, F_RDLCK) == 0;
        answer = leased ? 0 : errno == EAGAIN ? 1 : -errno;
        close(file);
    }
    close(parent);
    return answer;
}

#ifdef __ANDROID__
#include <jni.h>

// [names] is each path and name in turn, in UTF-8 and ended by a zero byte: a jstring would come as modified UTF-8,
// which spells an emoji in a file's name in other bytes than the name has.
static const char *next(const char *text) { return text + strlen(text) + 1; }

JNIEXPORT jint JNICALL Java_com_vscodroid_storage_ExclusiveMove_moveNoReplace(
        JNIEnv *env, jobject self, jbyteArray names, jlong from_device, jlong from_inode, jlong to_device, jlong to_inode) {
    (void)self;
    jbyte *bytes = (*env)->GetByteArrayElements(env, names, NULL);
    if (bytes == NULL) return -ENOMEM;
    const char *from_directory = (const char *)bytes, *from = next(from_directory);
    const char *to_directory = next(from), *to = next(to_directory);
    int answer = vscodroid_move(from_directory, (uint64_t)from_device, (uint64_t)from_inode, from,
                                to_directory, (uint64_t)to_device, (uint64_t)to_inode, to);
    (*env)->ReleaseByteArrayElements(env, names, bytes, JNI_ABORT);
    return answer;
}

JNIEXPORT jint JNICALL Java_com_vscodroid_storage_ExclusiveMove_hasWriter(
        JNIEnv *env, jobject self, jbyteArray names, jlong device, jlong inode) {
    (void)self;
    jbyte *bytes = (*env)->GetByteArrayElements(env, names, NULL);
    if (bytes == NULL) return -ENOMEM;
    const char *directory = (const char *)bytes;
    int answer = vscodroid_open_for_writing(directory, (uint64_t)device, (uint64_t)inode, next(directory));
    (*env)->ReleaseByteArrayElements(env, names, bytes, JNI_ABORT);
    return answer;
}
#endif
