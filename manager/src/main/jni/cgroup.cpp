#include <cerrno>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <unistd.h>
#include "scoped_fd.h"

namespace cgroup {
    bool switch_cgroup(const char *cgroup, int pid) {
        char buf[1024];
        const int path_len = snprintf(buf, sizeof(buf), "%s/cgroup.procs", cgroup);
        if (path_len <= 0 || static_cast<size_t>(path_len) >= sizeof(buf)) {
            return false;
        }
        shizuku::ScopedFd fd(open(buf, O_WRONLY | O_APPEND | O_CLOEXEC));
        if (!fd) {
            return false;
        }
        const int len = snprintf(buf, sizeof(buf), "%d\n", pid);
        if (len <= 0 || static_cast<size_t>(len) >= sizeof(buf)) {
            return false;
        }
        ssize_t written;
        do {
            written = write(fd.get(), buf, static_cast<size_t>(len));
        } while (written == -1 && errno == EINTR);
        return written == len;
    }
}
