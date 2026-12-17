// SPDX-License-Identifier: AGPL-3.0-or-later
// Root transfer primitives missing from Android's shell utilities. No setuid.
#define _GNU_SOURCE
#define _FILE_OFFSET_BITS 64
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

#ifndef RENAME_NOREPLACE
#define RENAME_NOREPLACE 1
#endif

static void require(int ok) {
    if (!ok) {
        fputs("Cannot verify clone data\n", stderr);
        exit(1);
    }
}

static int open_dir(int parent, const char *name) {
    int fd = openat(parent, name, O_RDONLY | O_NOFOLLOW | O_DIRECTORY | O_CLOEXEC);
    require(fd >= 0);
    return fd;
}

// Never emulate this with stat followed by rename. Pin both parents and let
// the kernel reject *any* existing name, including a dangling symlink.
static int move(char *from, char *to, const char *guard, const char *expected) {
    char *a = strrchr(from, '/'), *b = strrchr(to, '/');
    require(a && b && a[1] && b[1]);
    *a++ = *b++ = 0;
    int src = open_dir(AT_FDCWD, from), dst = open_dir(AT_FDCWD, to);
    // A package reset can recreate a directory after the shell's last check.
    // Check the actual fd used for entry moves, including during rollback.
    struct stat st;
    if (!strcmp(guard, "from")) require(fstat(src, &st) == 0);
    else if (!strcmp(guard, "to")) require(fstat(dst, &st) == 0);
    else if (!strcmp(guard, "tree")) {
        require(fstatat(src, a, &st, AT_SYMLINK_NOFOLLOW) == 0 && S_ISDIR(st.st_mode));
    } else return 2;
    char key[64];
    int len = snprintf(key, sizeof(key), "%llu:%llu", (unsigned long long)st.st_dev,
                       (unsigned long long)st.st_ino);
    require(len > 0 && (size_t)len < sizeof(key) && !strcmp(key, expected));
    if (syscall(SYS_renameat2, src, a, dst, b, RENAME_NOREPLACE)) {
        perror("Cannot move clone entry without replacing another file");
        return 1;
    }
    return 0;
}

static void emit(const void *bytes, size_t count) {
    require(fwrite(bytes, 1, count, stdout) == count);
}

static void number(uint64_t value) { emit(&value, sizeof(value)); }

static int compare(const void *a, const void *b) {
    return strcmp(*(char *const *)a, *(char *const *)b);
}

static void check_same(const struct stat *a, const struct stat *b) {
    require(a->st_dev == b->st_dev && a->st_ino == b->st_ino && a->st_size == b->st_size &&
            a->st_ctim.tv_sec == b->st_ctim.tv_sec && a->st_ctim.tv_nsec == b->st_ctim.tv_nsec);
}

// Binary prefix-free encoding: sorted children, byte-counted names and payloads.
// Do not include owners, inode or timestamps in the digest: copies change them.
static void walk(int fd, unsigned depth) {
    require(depth < 512);
    struct stat before, after;
    require(fstat(fd, &before) == 0);
    DIR *dir = fdopendir(fd);
    require(dir != NULL);
    size_t count = 0, capacity = 0;
    char **names = NULL;
    for (;;) {
        errno = 0;
        struct dirent *e = readdir(dir);
        if (!e) { require(errno == 0); break; }
        if (!strcmp(e->d_name, ".") || !strcmp(e->d_name, "..")) continue;
        if (count == capacity) {
            require(capacity < SIZE_MAX / (2 * sizeof(char *)));
            capacity = capacity ? capacity * 2 : 32;
            names = realloc(names, capacity * sizeof(char *));
            require(names != NULL);
        }
        names[count] = strdup(e->d_name);
        require(names[count++] != NULL);
    }
    if (count) qsort(names, count, sizeof(char *), compare);
    number(count);
    for (size_t i = 0; i < count; i++) {
        char *name = names[i];
        struct stat st;
        require(fstatat(fd, name, &st, AT_SYMLINK_NOFOLLOW) == 0);
        number(strlen(name));
        emit(name, strlen(name));
        number(st.st_mode & S_IFMT);
        if (S_ISDIR(st.st_mode)) {
            walk(open_dir(fd, name), depth + 1);
        } else if (S_ISLNK(st.st_mode)) {
            static char link[65536];
            ssize_t n = readlinkat(fd, name, link, sizeof(link));
            require(n > 0 && (size_t)n < sizeof(link));
            number(n);
            emit(link, n);
        } else if (S_ISREG(st.st_mode)) {
            int file = openat(fd, name, O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC);
            require(file >= 0 && fstat(file, &after) == 0 && S_ISREG(after.st_mode));
            check_same(&st, &after);
            number(st.st_size);
            static char buffer[131072];
            off_t left = st.st_size;
            while (left > 0) {
                ssize_t n = read(file, buffer, left < (off_t)sizeof(buffer) ? (size_t)left : sizeof(buffer));
                require(n > 0);
                emit(buffer, n);
                left -= n;
            }
            require(fstat(file, &after) == 0 && close(file) == 0);
            check_same(&st, &after);
        } else {
            require(S_ISSOCK(st.st_mode) || S_ISFIFO(st.st_mode));
        }
        free(name);
    }
    free(names);
    require(fstat(fd, &after) == 0 && closedir(dir) == 0);
    check_same(&before, &after);
}

// Stream directly to Toybox. Both producer and consumer must succeed; a hash
// of a partial walk must never be accepted, even on sh without pipefail.
static int digest(const char *path, const char *box) {
    int pipefd[2];
    require(pipe(pipefd) == 0);
    pid_t child = fork();
    require(child >= 0);
    if (!child) {
        close(pipefd[1]);
        if (dup2(pipefd[0], STDIN_FILENO) < 0) _exit(1);
        if (pipefd[0] != STDIN_FILENO) close(pipefd[0]);
        execlp(box, box, "sha256sum", (char *)NULL);
        _exit(1);
    }
    close(pipefd[0]);
    require(dup2(pipefd[1], STDOUT_FILENO) >= 0);
    close(pipefd[1]);
    walk(open_dir(AT_FDCWD, path), 0);
    require(fclose(stdout) == 0);
    int status;
    require(waitpid(child, &status, 0) == child && WIFEXITED(status) && !WEXITSTATUS(status));
    return 0;
}

static int space(const char *total, const char *used, const char *available) {
    // Shell has already checked canonical decimal syntax and length. Keep
    // 64-bit arithmetic here even on devices with a 32-bit mksh.
    uint64_t t = strtoull(total, NULL, 10), u = strtoull(used, NULL, 10);
    uint64_t free_kib = strtoull(available, NULL, 10);
    return !t || u > t || free_kib > t - u || free_kib > INT64_MAX / 1024;
}

int main(int argc, char **argv) {
    if (argc == 6 && !strcmp(argv[1], "move")) return move(argv[2], argv[3], argv[4], argv[5]);
    if (argc == 4 && !strcmp(argv[1], "digest")) return digest(argv[2], argv[3]);
    if (argc == 5 && !strcmp(argv[1], "space")) return space(argv[2], argv[3], argv[4]);
    return 2;
}
