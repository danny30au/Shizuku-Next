#include <sys/types.h>
#include <sys/sendfile.h>
#include <sys/stat.h>
#include <zconf.h>
#include <dirent.h>
#include <fcntl.h>
#include <cstdio>
#include <cstring>
#include <cstdlib>
#include <sched.h>
#include <cctype>
#include <cerrno>
#include "misc.h"

ssize_t fdgets(char *buf, const size_t size, int fd) {
    if (buf == nullptr || size == 0)
        return -1;
    buf[0] = '\0';
    ssize_t ret;
    do {
        ret = read(fd, buf, size - 1);
    } while (ret < 0 && errno == EINTR);
    if (ret < 0)
        return -1;
    buf[ret] = '\0';
    return ret;
}

int get_proc_name(int pid, char *name, size_t size) {
    int fd;
    char buf[PATH_MAX];
    snprintf(buf, sizeof(buf), "/proc/%d/cmdline", pid);
    if ((fd = open(buf, O_RDONLY | O_CLOEXEC)) == -1)
        return 1;
    ssize_t n = fdgets(name, size, fd);
    close(fd);
    return n < 0 ? 1 : 0;
}

// Identify a running Shizuku server process using several /proc vectors, so a
// stale server started by any path (starter, root, adb) can be cleaned up.
int is_shizuku_server(int pid, const char *target_name) {
    if (pid <= 1 || pid == getpid()) return 0;

    char buf[4096];

    // 1. /proc/<pid>/comm (kernel thread name, truncated to 15 chars)
    bool comm_read = false;
    snprintf(buf, sizeof(buf), "/proc/%d/comm", pid);
    int fd = open(buf, O_RDONLY | O_CLOEXEC);
    if (fd != -1) {
        ssize_t n = fdgets(buf, sizeof(buf), fd);
        close(fd);
        if (n > 0) {
            comm_read = true;
            trim(buf);
            if (strcmp(buf, "shizuku_server") == 0 ||
                strcmp(buf, "shizuku_serve") == 0 ||
                (target_name && strcmp(buf, target_name) == 0)) {
                return 1;
            }
        }
    }

    // 2. /proc/<pid>/cmdline across all NUL-separated arguments
    snprintf(buf, sizeof(buf), "/proc/%d/cmdline", pid);
    fd = open(buf, O_RDONLY | O_CLOEXEC);
    if (fd != -1) {
        ssize_t n;
        do {
            n = read(fd, buf, sizeof(buf) - 1);
        } while (n < 0 && errno == EINTR);
        close(fd);
        if (n > 0) {
            buf[n] = '\0';
            for (ssize_t i = 0; i < n; ++i) {
                if (buf[i] == '\0') buf[i] = ' ';
            }
            if (strstr(buf, "rikka.shizuku.server.ShizukuService") != nullptr ||
                strstr(buf, "--nice-name=shizuku_server") != nullptr ||
                strstr(buf, "shizuku_server") != nullptr ||
                (target_name && strstr(buf, target_name) != nullptr)) {
                return 1;
            }
        }
    }

    // 3. /proc/<pid>/stat (comm inside parentheses) — only needed if /proc/<pid>/comm failed,
    // since both expose the same kernel task->comm string.
    if (!comm_read) {
        snprintf(buf, sizeof(buf), "/proc/%d/stat", pid);
        fd = open(buf, O_RDONLY | O_CLOEXEC);
        if (fd != -1) {
            ssize_t n = fdgets(buf, sizeof(buf), fd);
            close(fd);
            if (n > 0) {
                char *open_p = strchr(buf, '(');
                char *close_p = strrchr(buf, ')');
                if (open_p && close_p && close_p > open_p) {
                    *close_p = '\0';
                    char *comm = open_p + 1;
                    if (strcmp(comm, "shizuku_server") == 0 ||
                        strcmp(comm, "shizuku_serve") == 0 ||
                        (target_name && strcmp(comm, target_name) == 0)) {
                        return 1;
                    }
                }
            }
        }
    }

    return 0;
}

int is_num(const char *s) {
    if (!s || s[0] == '\0')
        return 0;
    size_t len = strlen(s);
    for (size_t i = 0; i < len; ++i)
        if (s[i] < '0' || s[i] > '9')
            return 0;
    return 1;
}

int copyfileat(int src_path_fd, const char *src_path, int dst_path_fd, const char *dst_path) {
    int src_fd;
    int dst_fd;
    struct stat stat_buf{};
    int64_t size_remaining;
    size_t count;
    ssize_t result;

    if ((src_fd = openat(src_path_fd, src_path, O_RDONLY | O_CLOEXEC)) == -1)
        return -1;

    if (fstat(src_fd, &stat_buf) == -1) {
        close(src_fd);
        return -1;
    }

    dst_fd = openat(dst_path_fd, dst_path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, stat_buf.st_mode);
    if (dst_fd == -1) {
        close(src_fd);
        return -1;
    }

    size_remaining = stat_buf.st_size;
    while (size_remaining > 0) {
        if (size_remaining > 0x7ffff000)
            count = 0x7ffff000;
        else
            count = static_cast<size_t>(size_remaining);

        result = sendfile(dst_fd, src_fd, nullptr, count);
        if (result == -1) {
            if (errno == EINTR)
                continue;
            close(src_fd);
            close(dst_fd);
            unlinkat(dst_path_fd, dst_path, 0);
            return -1;
        }
        if (result == 0) {
            close(src_fd);
            close(dst_fd);
            unlinkat(dst_path_fd, dst_path, 0);
            return -1;
        }

        size_remaining -= result;
    }
    close(src_fd);
    close(dst_fd);
    return 0;
}

int copyfile(const char *src_path, const char *dst_path) {
    return copyfileat(AT_FDCWD, src_path, AT_FDCWD, dst_path);
}

uintptr_t memsearch(const uintptr_t start, const uintptr_t end, const void *value, size_t size) {
    if (size == 0 || start > end || size > end - start)
        return 0;
    uintptr_t _start = start;
    uintptr_t limit = end - size;
    while (_start <= limit) {
        if (memcmp((const void *) _start, value, size) == 0)
            return _start;

        _start += 1;
    }
    return 0;
}

int switch_mnt_ns(int pid) {
    char mnt[32];
    snprintf(mnt, sizeof(mnt), "/proc/%d/ns/mnt", pid);
    if (access(mnt, R_OK) == -1) return -1;

    int fd = open(mnt, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;

    int res = setns(fd, 0);
    close(fd);
    return res;
}

void foreach_proc(foreach_proc_function *func) {
    DIR *dir;
    struct dirent *entry;

    if (!(dir = opendir("/proc")))
        return;

    while ((entry = readdir(dir))) {
        if (entry->d_type != DT_DIR && entry->d_type != DT_UNKNOWN) continue;
        if (!is_num(entry->d_name)) continue;
        pid_t pid = atoi(entry->d_name);
        func(pid);
    }

    closedir(dir);
}

char *trim(char *str) {
    size_t len = 0;
    char *frontp = str;
    char *endp = nullptr;

    if (str == nullptr) { return nullptr; }
    if (str[0] == '\0') { return str; }

    len = strlen(str);
    endp = str + len;

    /* Move the front and back pointers to address the first non-whitespace
     * characters from each end.
     */
    while (isspace((unsigned char) *frontp)) { ++frontp; }
    if (frontp == endp) {
        *str = '\0';
        return str;
    }
    while (endp > frontp && isspace((unsigned char) *(endp - 1))) { --endp; }
    *endp = '\0';

    /* Shift the string so that it starts at str so that if it's dynamically
     * allocated, we can still free it on the returned pointer.  Note the reuse
     * of endp to mean the front of the string buffer now.
     */
    endp = str;
    if (frontp != str) {
        while (*frontp) { *endp++ = *frontp++; }
        *endp = '\0';
    }

    return str;
}
