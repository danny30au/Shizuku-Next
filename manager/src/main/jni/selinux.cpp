#include <fcntl.h>
#include <cstring>
#include <unistd.h>
#include <dlfcn.h>
#include <cerrno>
#include <syscall.h>
#include <cstdlib>
#include <mutex>
#include "selinux.h"

namespace se {

    static int __getcon(char **context) {
        if (!context)
            return -1;
        *context = nullptr;

        int fd = open("/proc/self/attr/current", O_RDONLY | O_CLOEXEC);
        if (fd < 0)
            return fd;

        char *buf;
        size_t size;
        int errno_hold;
        ssize_t ret;

        long page_size = sysconf(_SC_PAGE_SIZE);
        size = page_size > 0 ? (size_t) page_size : 4096;
        buf = (char *) malloc(size);
        if (!buf) {
            ret = -1;
            goto out;
        }
        memset(buf, 0, size);

        do {
            ret = read(fd, buf, size - 1);
        } while (ret < 0 && errno == EINTR);
        if (ret < 0)
            goto out2;

        if (ret == 0) {
            *context = nullptr;
            ret = -1;
            goto out2;
        }

        *context = strdup(buf);
        if (!(*context)) {
            ret = -1;
            goto out2;
        }
        ret = 0;
        out2:
        errno_hold = errno;
        free(buf);
        close(fd);
        errno = errno_hold;
        return (int) ret;
        out:
        errno_hold = errno;
        close(fd);
        errno = errno_hold;
        return (int) ret;
    }

    static int __setcon(const char *ctx) {
        if (!ctx) {
            errno = EINVAL;
            return -1;
        }
        int fd = open("/proc/self/attr/current", O_WRONLY | O_CLOEXEC);
        if (fd < 0)
            return -1;
        size_t len = strlen(ctx) + 1;
        ssize_t rc;
        do {
            rc = write(fd, ctx, len);
        } while (rc < 0 && errno == EINTR);
        int errno_hold = errno;
        close(fd);
        errno = errno_hold;
        return rc == (ssize_t) len ? 0 : -1;
    }

    static int __setfilecon(const char *path, const char *ctx) {
        if (!path || !ctx) {
            errno = EINVAL;
            return -1;
        }
        long rc = syscall(__NR_setxattr, path, "security.selinux"/*XATTR_NAME_SELINUX*/, ctx,
                          strlen(ctx) + 1, 0);
        return rc == 0 ? 0 : -1;
    }

    static int __selinux_check_access(const char *scon, const char *tcon,
                                      const char *tclass, const char *perm, void *auditdata) {
        return 0;
    }

    static void __freecon(char *con) {
        free(con);
    }

    getcon_t *getcon = __getcon;
    setcon_t *setcon = __setcon;
    setfilecon_t *setfilecon = __setfilecon;
    selinux_check_access_t *selinux_check_access = __selinux_check_access;
    freecon_t *freecon = __freecon;

    void init() {
        static std::once_flag once;
        std::call_once(once, []() {
            if (access("/system/lib/libselinux.so", F_OK) != 0 && access("/system/lib64/libselinux.so", F_OK) != 0)
                return;

            void *handle = dlopen("libselinux.so", RTLD_LAZY | RTLD_LOCAL);
            if (handle == nullptr)
                return;

            if (auto fn = (getcon_t *) dlsym(handle, "getcon")) getcon = fn;
            if (auto fn = (setcon_t *) dlsym(handle, "setcon")) setcon = fn;
            if (auto fn = (setfilecon_t *) dlsym(handle, "setfilecon")) setfilecon = fn;
            if (auto fn = (selinux_check_access_t *) dlsym(handle, "selinux_check_access")) selinux_check_access = fn;
            if (auto fn = (freecon_t *) dlsym(handle, "freecon")) freecon = fn;
        });
    }
}
