#include <cerrno>
#include <cstdlib>
#include <cstring>
#include <dlfcn.h>
#include <fcntl.h>
#include <mutex>
#include <syscall.h>
#include <unistd.h>
#include "scoped_fd.h"
#include "selinux.h"

namespace se {

    static int __getcon(char **context) {
        if (context == nullptr) {
            return -1;
        }
        *context = nullptr;

        shizuku::ScopedFd fd(open("/proc/self/attr/current", O_RDONLY | O_CLOEXEC));
        if (!fd) {
            return -1;
        }

        const long page_size = sysconf(_SC_PAGE_SIZE);
        const size_t size = page_size > 0 ? static_cast<size_t>(page_size) : 4096U;
        shizuku::ScopedMallocBuffer<char> buf(static_cast<char *>(calloc(1, size)));
        if (!buf) {
            return -1;
        }

        ssize_t ret;
        do {
            ret = read(fd.get(), buf.get(), size - 1);
        } while (ret < 0 && errno == EINTR);
        if (ret <= 0) {
            return -1;
        }

        *context = strdup(buf.get());
        return *context != nullptr ? 0 : -1;
    }

    static int __setcon(const char *ctx) {
        if (ctx == nullptr) {
            errno = EINVAL;
            return -1;
        }
        shizuku::ScopedFd fd(open("/proc/self/attr/current", O_WRONLY | O_CLOEXEC));
        if (!fd) {
            return -1;
        }
        const size_t len = strlen(ctx) + 1;
        ssize_t rc;
        do {
            rc = write(fd.get(), ctx, len);
        } while (rc < 0 && errno == EINTR);
        return rc == static_cast<ssize_t>(len) ? 0 : -1;
    }

    static int __setfilecon(const char *path, const char *ctx) {
        if (path == nullptr || ctx == nullptr) {
            errno = EINVAL;
            return -1;
        }
        const long rc = syscall(__NR_setxattr, path, "security.selinux" /*XATTR_NAME_SELINUX*/,
                                ctx, strlen(ctx) + 1, 0);
        return rc == 0 ? 0 : -1;
    }

    static int __selinux_check_access(const char * /*scon*/, const char * /*tcon*/,
                                      const char * /*tclass*/, const char * /*perm*/,
                                      void * /*auditdata*/) {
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
            if (access("/system/lib/libselinux.so", F_OK) != 0 &&
                access("/system/lib64/libselinux.so", F_OK) != 0) {
                return;
            }

            void *handle = dlopen("libselinux.so", RTLD_LAZY | RTLD_LOCAL);
            if (handle == nullptr) {
                return;
            }

            if (auto *fn = reinterpret_cast<getcon_t *>(dlsym(handle, "getcon"))) {
                getcon = fn;
            }
            if (auto *fn = reinterpret_cast<setcon_t *>(dlsym(handle, "setcon"))) {
                setcon = fn;
            }
            if (auto *fn = reinterpret_cast<setfilecon_t *>(dlsym(handle, "setfilecon"))) {
                setfilecon = fn;
            }
            if (auto *fn = reinterpret_cast<selinux_check_access_t *>(dlsym(handle, "selinux_check_access"))) {
                selinux_check_access = fn;
            }
            if (auto *fn = reinterpret_cast<freecon_t *>(dlsym(handle, "freecon"))) {
                freecon = fn;
            }
        });
    }
}
