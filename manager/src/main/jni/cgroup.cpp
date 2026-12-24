#include <cerrno>
#include <cstring>
#include <fcntl.h>
#include <unistd.h>
#include <cstdio>

namespace cgroup {
    bool switch_cgroup(const char *cgroup, int pid) {
        char buf[1024];
        int path_len = snprintf(buf, sizeof(buf), "%s/cgroup.procs", cgroup);
        if (path_len <= 0 || (size_t) path_len >= sizeof(buf))
            return false;
        if (access(buf, F_OK) != 0)
            return false;
        int fd = open(buf, O_WRONLY | O_APPEND | O_CLOEXEC);
        if (fd == -1)
            return false;
        int len = snprintf(buf, sizeof(buf), "%d\n", pid);
        if (len <= 0 || (size_t) len >= sizeof(buf)) {
            close(fd);
            return false;
        }
        ssize_t c;
        do {
            c = write(fd, buf, (size_t) len);
        } while (c == -1 && errno == EINTR);
        close(fd);
        return c == len;
    }
}
