#include <cctype>
#include <cerrno>
#include <climits>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dirent.h>
#include <fcntl.h>
#include <sched.h>
#include <sys/sendfile.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>
#include "misc.h"
#include "scoped_fd.h"

ssize_t fdgets(char *buf, const size_t size, int fd) {
    if (buf == nullptr || size == 0) {
        return -1;
    }
    buf[0] = '\0';
    ssize_t ret;
    do {
        ret = read(fd, buf, size - 1);
    } while (ret < 0 && errno == EINTR);
    if (ret < 0) {
        return -1;
    }
    buf[ret] = '\0';
    return ret;
}

int get_proc_name(int pid, char *name, size_t size) {
    char buf[PATH_MAX];
    snprintf(buf, sizeof(buf), "/proc/%d/cmdline", pid);
    shizuku::ScopedFd fd(open(buf, O_RDONLY | O_CLOEXEC));
    if (!fd) {
        return 1;
    }
    const ssize_t n = fdgets(name, size, fd.get());
    return n < 0 ? 1 : 0;
}

// Identify a running Shizuku server process using several /proc vectors, so a
// stale server started by any path (starter, root, adb) can be cleaned up.
int is_shizuku_server(int pid, const char *target_name, int self_pid) {
    if (pid <= 1) return 0;
    if (self_pid < 0) self_pid = getpid();
    if (pid == self_pid) return 0;

    // Avoid redundant strcmp/strstr passes when target_name is already one of the built-in names.
    const bool check_custom_target = target_name != nullptr &&
                                     target_name[0] != '\0' &&
                                     strcmp(target_name, "shizuku_server") != 0 &&
                                     strcmp(target_name, "shizuku_serve") != 0;

    char path[64];
    char comm_buf[64];

    // 1. /proc/<pid>/comm (kernel thread name, truncated to 15 chars)
    bool comm_read = false;
    snprintf(path, sizeof(path), "/proc/%d/comm", pid);
    if (shizuku::ScopedFd fd(open(path, O_RDONLY | O_CLOEXEC)); fd) {
        const ssize_t n = fdgets(comm_buf, sizeof(comm_buf), fd.get());
        if (n > 0) {
            comm_read = true;
            trim(comm_buf);
            if (strcmp(comm_buf, "shizuku_server") == 0 ||
                strcmp(comm_buf, "shizuku_serve") == 0 ||
                (check_custom_target && strcmp(comm_buf, target_name) == 0)) {
                return 1;
            }
        }
    }

    char buf[4096];

    // 2. /proc/<pid>/cmdline across all NUL-separated arguments
    snprintf(path, sizeof(path), "/proc/%d/cmdline", pid);
    if (shizuku::ScopedFd fd(open(path, O_RDONLY | O_CLOEXEC)); fd) {
        ssize_t n;
        do {
            n = read(fd.get(), buf, sizeof(buf) - 1);
        } while (n < 0 && errno == EINTR);
        if (n > 0) {
            buf[n] = '\0';
            for (ssize_t i = 0; i < n; ++i) {
                if (buf[i] == '\0') buf[i] = ' ';
            }
            if (strstr(buf, "rikka.shizuku.server.ShizukuService") != nullptr ||
                strstr(buf, "shizuku_server") != nullptr ||
                (check_custom_target && strstr(buf, target_name) != nullptr)) {
                return 1;
            }
        }
    }

    // 3. /proc/<pid>/stat (comm inside parentheses) — only needed if /proc/<pid>/comm failed,
    // since both expose the same kernel task->comm string.
    if (!comm_read) {
        snprintf(path, sizeof(path), "/proc/%d/stat", pid);
        if (shizuku::ScopedFd fd(open(path, O_RDONLY | O_CLOEXEC)); fd) {
            const ssize_t n = fdgets(buf, sizeof(buf), fd.get());
            if (n > 0) {
                char *open_p = strchr(buf, '(');
                char *close_p = strrchr(buf, ')');
                if (open_p != nullptr && close_p != nullptr && close_p > open_p) {
                    *close_p = '\0';
                    const char *comm = open_p + 1;
                    if (strcmp(comm, "shizuku_server") == 0 ||
                        strcmp(comm, "shizuku_serve") == 0 ||
                        (check_custom_target && strcmp(comm, target_name) == 0)) {
                        return 1;
                    }
                }
            }
        }
    }

    return 0;
}

static bool is_num(const char *s) {
    if (s == nullptr || s[0] == '\0') {
        return false;
    }
    for (const char *p = s; *p != '\0'; ++p) {
        if (*p < '0' || *p > '9') {
            return false;
        }
    }
    return true;
}

int copyfileat(int src_path_fd, const char *src_path, int dst_path_fd, const char *dst_path) {
    shizuku::ScopedFd src_fd(openat(src_path_fd, src_path, O_RDONLY | O_CLOEXEC));
    if (!src_fd) {
        return -1;
    }

    struct stat stat_buf{};
    if (fstat(src_fd.get(), &stat_buf) == -1) {
        return -1;
    }

    shizuku::ScopedFd dst_fd(openat(dst_path_fd, dst_path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC,
                                    stat_buf.st_mode));
    if (!dst_fd) {
        return -1;
    }

    int64_t size_remaining = stat_buf.st_size;
    while (size_remaining > 0) {
        const size_t count = size_remaining > 0x7ffff000
                ? 0x7ffff000U
                : static_cast<size_t>(size_remaining);

        const ssize_t result = sendfile(dst_fd.get(), src_fd.get(), nullptr, count);
        if (result == -1) {
            if (errno == EINTR) {
                continue;
            }
            dst_fd.reset();
            unlinkat(dst_path_fd, dst_path, 0);
            return -1;
        }
        if (result == 0) {
            dst_fd.reset();
            unlinkat(dst_path_fd, dst_path, 0);
            return -1;
        }

        size_remaining -= result;
    }
    return 0;
}

int copyfile(const char *src_path, const char *dst_path) {
    return copyfileat(AT_FDCWD, src_path, AT_FDCWD, dst_path);
}

uintptr_t memsearch(const uintptr_t start, const uintptr_t end, const void *value, size_t size) {
    if (size == 0 || start > end || size > end - start) {
        return 0;
    }
    const auto *needle = static_cast<const unsigned char *>(value);
    const unsigned char first = needle[0];
    const auto *cur = reinterpret_cast<const unsigned char *>(start);
    const auto *limit = reinterpret_cast<const unsigned char *>(end - size);
    while (cur <= limit) {
        const auto *hit = static_cast<const unsigned char *>(
                memchr(cur, first, static_cast<size_t>(limit - cur) + 1));
        if (hit == nullptr) {
            return 0;
        }
        if (size == 1 || memcmp(hit + 1, needle + 1, size - 1) == 0) {
            return reinterpret_cast<uintptr_t>(hit);
        }
        cur = hit + 1;
    }
    return 0;
}

int switch_mnt_ns(int pid) {
    char mnt[32];
    snprintf(mnt, sizeof(mnt), "/proc/%d/ns/mnt", pid);
    shizuku::ScopedFd fd(open(mnt, O_RDONLY | O_CLOEXEC));
    if (!fd) {
        return -1;
    }
    return setns(fd.get(), 0);
}

void foreach_proc(foreach_proc_function *func) {
    shizuku::ScopedDir dir(opendir("/proc"));
    if (!dir) {
        return;
    }

    struct dirent *entry;
    while ((entry = readdir(dir.get())) != nullptr) {
        if (entry->d_type != DT_DIR && entry->d_type != DT_UNKNOWN) continue;
        if (!is_num(entry->d_name)) continue;
        const pid_t pid = static_cast<pid_t>(strtol(entry->d_name, nullptr, 10));
        func(pid);
    }
}

char *trim(char *str) {
    if (str == nullptr) {
        return nullptr;
    }
    if (str[0] == '\0') {
        return str;
    }

    char *frontp = str;
    char *endp = str + strlen(str);

    while (isspace(static_cast<unsigned char>(*frontp))) {
        ++frontp;
    }
    if (frontp == endp) {
        *str = '\0';
        return str;
    }
    while (endp > frontp && isspace(static_cast<unsigned char>(*(endp - 1)))) {
        --endp;
    }
    *endp = '\0';

    if (frontp != str) {
        const size_t trimmed_len = static_cast<size_t>(endp - frontp);
        memmove(str, frontp, trimmed_len + 1);
    }

    return str;
}
