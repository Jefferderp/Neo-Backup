// SPDX-License-Identifier: AGPL-3.0-or-later
// Root transfer primitives missing from Android's shell utilities. No setuid.
#define _GNU_SOURCE
#define _FILE_OFFSET_BITS 64
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <linux/fs.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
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

static void check_key(struct stat st, const char *expected) {
    char key[64];
    int len = snprintf(key, sizeof(key), "%llu:%llu", (unsigned long long)st.st_dev,
                       (unsigned long long)st.st_ino);
    require(len > 0 && (size_t)len < sizeof(key) && !strcmp(key, expected));
}

static int inherit_project(int parent, const char *name, uint32_t project) {
    int fd = open_dir(parent, name);
    struct fsxattr stage = {0};
    require(ioctl(fd, FS_IOC_FSGETXATTR, &stage) == 0);
    stage.fsx_projid = project;
    stage.fsx_xflags |= FS_XFLAG_PROJINHERIT;
    if (ioctl(fd, FS_IOC_FSSETXATTR, &stage)) {
        perror("Cannot set temporary storage project");
        return 1;
    }
    require(ioctl(fd, FS_IOC_FSGETXATTR, &stage) == 0 &&
            stage.fsx_projid == project && (stage.fsx_xflags & FS_XFLAG_PROJINHERIT));
    return 0;
}

// Android assigns quota projects to app directories. On ext4 and F2FS even
// same-mount renames into a PROJINHERIT directory fail with EXDEV if the
// incoming inode belongs to another project. Set up only the private copy,
// before cp creates any children (including symlinks and nested directories).
static int prepare_stage(const char *work, const char *work_key, const char *dst, const char *dst_key) {
    int parent = open_dir(AT_FDCWD, work), live = open_dir(AT_FDCWD, dst);
    struct stat st;
    require(fstat(parent, &st) == 0);
    check_key(st, work_key);
    require(fstat(live, &st) == 0);
    check_key(st, dst_key);

    struct fsxattr target = {0};
    if (ioctl(live, FS_IOC_FSGETXATTR, &target)) {
        if (errno == ENOTTY || errno == EOPNOTSUPP) return 0;
        perror("Cannot read destination storage project");
        return 1;
    }
    if (!(target.fsx_xflags & FS_XFLAG_PROJINHERIT)) return 0;
    require(mkdirat(parent, "new", 0700) == 0);
    // Apply the same admission rule to displaced entries. A separately
    // charged cache must not move out if the kernel won't let it move back.
    return inherit_project(parent, "new", target.fsx_projid) ||
           inherit_project(parent, "old", target.fsx_projid);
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
    check_key(st, expected);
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

// Cleanup keeps only names and stat records in memory, never a second file copy.
// Delete exactly the entries walked, not a recursive sweep after verification.
struct entry {
    char *name;
    struct stat st;
    size_t count;
    struct entry *children;
};

// Binary prefix-free encoding: sorted children, byte-counted names and payloads.
// Do not include owners, inode or timestamps in the digest: copies change them.
static void walk(int fd, unsigned depth, struct entry *plan) {
    require(depth < 512);
    struct stat before, after;
    require(fstat(fd, &before) == 0);
    if (plan) check_same(&plan->st, &before);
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
    if (plan && count) {
        plan->children = calloc(count, sizeof(struct entry));
        require(plan->children != NULL);
        plan->count = count;
    }
    number(count);
    for (size_t i = 0; i < count; i++) {
        char *name = names[i];
        struct stat st;
        require(fstatat(fd, name, &st, AT_SYMLINK_NOFOLLOW) == 0);
        struct entry *child = plan ? &plan->children[i] : NULL;
        if (child) {
            require(st.st_dev == before.st_dev);
            child->name = name;
            child->st = st;
        }
        number(strlen(name));
        emit(name, strlen(name));
        number(st.st_mode & S_IFMT);
        if (S_ISDIR(st.st_mode)) {
            walk(open_dir(fd, name), depth + 1, child);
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
        if (!child) free(name);
    }
    free(names);
    require(fstat(fd, &after) == 0 && closedir(dir) == 0);
    check_same(&before, &after);
}

// Removing one hard link advances ctime on all its siblings. Track the actual
// post-unlink stat, rather than ignoring ctime on multi-link files.
struct link_state {
    struct stat st;
    struct link_state *next;
};

static struct stat *expected_stat(struct entry *entry) {
    struct stat *st = &entry->st;
    if (S_ISDIR(st->st_mode) || st->st_nlink < 2) return st;
    static struct link_state *links[1024];
    struct link_state **bucket = &links[st->st_ino % 1024];
    for (struct link_state *p = *bucket; p; p = p->next) {
        if (p->st.st_ino == st->st_ino && p->st.st_dev == st->st_dev) return &p->st;
    }
    struct link_state *state = malloc(sizeof(*state));
    require(state != NULL);
    *state = (struct link_state){*st, *bucket};
    *bucket = state;
    return &state->st;
}

// Rename and unlink advance ctime; only unlink should change the link count.
static void check_file(const struct stat *a, const struct stat *b) {
    require(a->st_dev == b->st_dev && a->st_ino == b->st_ino &&
            a->st_size == b->st_size && a->st_mode == b->st_mode &&
            a->st_mtim.tv_sec == b->st_mtim.tv_sec && a->st_mtim.tv_nsec == b->st_mtim.tv_nsec);
}

// A directory fd can receive writes even after its parent was renamed. Never
// enumerate new names here: rmdir refuses to discard any late additions.
static void prune(int work, int parent, struct entry *entry) {
    struct stat now;
    require(fstatat(parent, entry->name, &now, AT_SYMLINK_NOFOLLOW) == 0);
    struct stat *expected = expected_stat(entry);
    check_same(expected, &now);
    if (S_ISDIR(now.st_mode)) {
        int fd = open_dir(parent, entry->name);
        require(fstat(fd, &now) == 0);
        check_same(&entry->st, &now);
        for (size_t i = 0; i < entry->count; i++) prune(work, fd, &entry->children[i]);
        require(fstatat(parent, entry->name, &now, AT_SYMLINK_NOFOLLOW) == 0 &&
                now.st_dev == entry->st.st_dev && now.st_ino == entry->st.st_ino);
        require(unlinkat(parent, entry->name, AT_REMOVEDIR) == 0 && close(fd) == 0);
        free(entry->children);
    } else {
        int fd = openat(parent, entry->name, O_PATH | O_NOFOLLOW | O_CLOEXEC);
        require(fd >= 0 && fstat(fd, &now) == 0);
        check_same(expected, &now);
        check_file(&entry->st, &now);
        require(now.st_nlink == expected->st_nlink);

        // The exposed parent can still be modified through a saved fd. Only
        // unlink from private work, leaving any swapped entry there for recovery.
        const char *slot = "quarantine";
        struct stat moved;
        require(syscall(SYS_renameat2, parent, entry->name, work, slot, RENAME_NOREPLACE) == 0);
        require(fstatat(work, slot, &moved, AT_SYMLINK_NOFOLLOW) == 0);
        check_file(&now, &moved);
        require(moved.st_nlink == now.st_nlink);
        require(unlinkat(work, slot, 0) == 0);
        if (now.st_nlink > 1) {
            require(fstat(fd, expected) == 0 && expected->st_nlink + 1 == now.st_nlink);
            check_file(&now, expected);
        }
        require(close(fd) == 0);
    }
    free(entry->name);
}

// Stream directly to Toybox. Both producer and consumer must succeed; a hash
// of a partial walk must never be accepted, even on sh without pipefail.
static int digest(int fd, const char *box, struct entry *plan, const char *expected) {
    int pipefd[2], result[2];
    if (plan) require(pipe(result) == 0);
    require(pipe(pipefd) == 0);
    pid_t child = fork();
    require(child >= 0);
    if (!child) {
        close(pipefd[1]);
        if (dup2(pipefd[0], STDIN_FILENO) < 0) _exit(1);
        if (pipefd[0] != STDIN_FILENO) close(pipefd[0]);
        if (plan) {
            close(result[0]);
            if (dup2(result[1], STDOUT_FILENO) < 0) _exit(1);
            close(result[1]);
        }
        execlp(box, box, "sha256sum", (char *)NULL);
        _exit(1);
    }
    close(pipefd[0]);
    require(dup2(pipefd[1], STDOUT_FILENO) >= 0);
    close(pipefd[1]);
    walk(fd, 0, plan);
    require(fclose(stdout) == 0);
    if (plan) {
        close(result[1]);
        FILE *input = fdopen(result[0], "r");
        char line[256];
        require(input && fgets(line, sizeof(line), input) && strlen(line) > 64 &&
                line[64] == ' ' && !strncmp(expected, line, 64) &&
                fgetc(input) == EOF && feof(input) && fclose(input) == 0);
    }
    int status;
    require(waitpid(child, &status, 0) == child && WIFEXITED(status) && !WEXITSTATUS(status));
    return 0;
}

// Last resort for a selected peer whose entire shared UID was selected. Pin
// before checking /proc: a recycled numeric PID must never receive the signal.
// The process label is an additional restriction, NOT proof of package identity.
static int stop_peer(const char *pid_text, const char *uid_text, const char *peer) {
#if defined(__NR_pidfd_open) && defined(__NR_pidfd_send_signal)
    char *end;
    errno = 0;
    long pid = strtol(pid_text, &end, 10);
    if (errno || *end || pid <= 1 || pid > INT_MAX) return 1;
    long uid = strtol(uid_text, &end, 10);
    if (errno || *end || uid > INT_MAX || uid % 100000 < 10000 || uid % 100000 > 19999) return 1;
    size_t len = strlen(peer);
    if (!len || len > 255) return 1;
    int fd = syscall(__NR_pidfd_open, (int)pid, 0);
    if (fd < 0) return 1;
    char path[64], cmd[256], line[512];
    snprintf(path, sizeof(path), "/proc/%ld/cmdline", pid);
    int file = open(path, O_RDONLY | O_CLOEXEC);
    if (file < 0 || read(file, cmd, len + 1) != (ssize_t)len + 1 || memcmp(cmd, peer, len + 1)) return 1;
    close(file);
    snprintf(path, sizeof(path), "/proc/%ld/status", pid);
    FILE *status = fopen(path, "r");
    if (!status) return 1;
    while (fgets(line, sizeof(line), status)) {
        if (strncmp(line, "Uid:", 4)) continue;
        unsigned r, e, s, fs;
        char extra;
        if (sscanf(line + 4, "%u%u%u%u %c", &r, &e, &s, &fs, &extra) != 4 ||
            r != (unsigned)uid || e != r || s != r || fs != r) return 1;
        return syscall(__NR_pidfd_send_signal, fd, SIGKILL, NULL, 0) == 0 ? 0 : 1;
    }
#else
    (void)pid_text; (void)uid_text; (void)peer;
#endif
    // No fallback to kill(pid) on older kernels, permission errors or ambiguity.
    return 1;
}

int main(int argc, char **argv) {
    if (argc == 6 && !strcmp(argv[1], "prepare")) return prepare_stage(argv[2], argv[3], argv[4], argv[5]);
    if (argc == 5 && !strcmp(argv[1], "stop-peer")) return stop_peer(argv[2], argv[3], argv[4]);
    if (argc == 6 && !strcmp(argv[1], "move")) return move(argv[2], argv[3], argv[4], argv[5]);
    if (argc == 4 && !strcmp(argv[1], "digest"))
        return digest(open_dir(AT_FDCWD, argv[2]), argv[3], NULL, NULL);
    if (argc == 7 && !strcmp(argv[1], "prune")) {
        require(!strcmp(argv[3], "old") || !strcmp(argv[3], "removed") || !strcmp(argv[3], "new"));
        require(strlen(argv[5]) == 64 && strspn(argv[5], "0123456789abcdef") == 64);
        int parent = open_dir(AT_FDCWD, argv[2]);
        struct stat work;
        require(fstat(parent, &work) == 0);
        check_key(work, argv[6]);
        int fd = open_dir(parent, argv[3]);
        struct entry plan = {.name = strdup(argv[3])};
        require(plan.name && fstat(fd, &plan.st) == 0);
        digest(fd, argv[4], &plan, argv[5]);
        prune(parent, parent, &plan);
        return 0;
    }
    return 2;
}
