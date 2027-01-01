#include <cerrno>
#include <climits>
#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <ctime>
#include <dirent.h>
#include <fcntl.h>
#include <libgen.h>
#include <string>
#include <string_view>
#include <sys/stat.h>
#include <sys/system_properties.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>
#include "android.h"
#include "cgroup.h"
#include "misc.h"
#include "scoped_fd.h"
#include "selinux.h"

// Set before logging.h so the tag is this one rather than the default.
#define LOG_TAG "ShizukuServiceStarter"
#include "logging.h"

#ifdef DEBUG
#define JAVA_DEBUGGABLE
#endif

/*
 * Every message goes to logcat as well as stderr. The device exploits that start this
 * binary run it from another app, whose stdout is not ours to read, so without this the
 * whole start is silent: the manager waits a minute for a binder, reports a timeout, and
 * nothing says whether this process even ran.
 */
static FILE *s_manager_log = nullptr;

/** Writes one already formatted message to the manager's copy of this log, if it has one. */
static void log_to_manager(const char *fmt, ...) __attribute__((format(printf, 1, 2)));

static void log_to_manager(const char *fmt, ...) {
    if (s_manager_log == nullptr) return;

    va_list args;
    va_start(args, fmt);
    vfprintf(s_manager_log, fmt, args);
    va_end(args);
    fflush(s_manager_log);
}

// Every message goes to stdout, stderr and logcat as before, and a copy is written where
// the manager can read it. It is a copy, not a redirection: the adb and root starts show
// their progress through this process's stdout, and that has to keep working.
#define perrorf(...) do { fprintf(stderr, __VA_ARGS__); LOGE(__VA_ARGS__); log_to_manager(__VA_ARGS__); } while (0)
#define info(...) do { printf(__VA_ARGS__); LOGI(__VA_ARGS__); fflush(stdout); log_to_manager(__VA_ARGS__); } while (0)

static constexpr int kExitFatalSetClasspath = 3;
static constexpr int kExitFatalFork = 4;
static constexpr int kExitFatalAppProcess = 5;
static constexpr int kExitFatalUid = 6;
static constexpr int kExitFatalPmPath = 7;
static constexpr int kExitFatalBinderBlockedBySelinux = 10;

static constexpr const char *kServerName = "shizuku_server";
static constexpr const char *kServerClassPath = "rikka.shizuku.server.ShizukuService";

/** How many times to exec the server before giving up, and how far apart. */
static constexpr int kServerAttempts = 16;
static constexpr useconds_t kServerAttemptIntervalUs = 16000;

/** How long the parent watches the forked server before it reports success, and how often. */
static constexpr int kServerWatchAttempts = 30;
static constexpr useconds_t kServerWatchIntervalUs = 100000;

/** How large the manager's copy of the starter's log may grow before it is started over. */
static constexpr off_t kManagerLogMaxSize = 256 * 1024;

#if defined(__arm__)
static constexpr const char *kAbi = "arm";
#elif defined(__i386__)
static constexpr const char *kAbi = "x86";
#elif defined(__x86_64__)
static constexpr const char *kAbi = "x86_64";
#elif defined(__aarch64__)
static constexpr const char *kAbi = "arm64";
#endif

/*
 * app_process is exec'd from a shell this binary did not create. A root manager, a terminal
 * app, or the exploit that started this process can leave LD_PRELOAD pointing at its own
 * libraries, which breaks the linker before the runtime starts.
 *
 * LD_LIBRARY_PATH is left as it is. The process that starts this binary already has the
 * platform and APK directories the runtime and the framework expect; replacing them made
 * Android 17 abort later, in JVM_NativeLoad while RuntimeInit loaded a framework library.
 * Clearing LD_PRELOAD is the part that stops a caller's library from taking over the start.
 */
static void clear_preload() {
    unsetenv("LD_PRELOAD");
}

static void run_server(const char *dex_path, const char *main_class, const char *process_name) {
    if (setenv("CLASSPATH", dex_path, 1) != 0) {
        LOGE("can't set CLASSPATH\n");
        exit(kExitFatalSetClasspath);
    }

    char lib_path[PATH_MAX]{};
    const char *last_slash = strrchr(dex_path, '/');
    if (last_slash == nullptr) {
        snprintf(lib_path, sizeof(lib_path), "./lib/%s", kAbi);
    } else if (last_slash == dex_path) {
        snprintf(lib_path, sizeof(lib_path), "/lib/%s", kAbi);
    } else {
        snprintf(lib_path, sizeof(lib_path), "%.*s/lib/%s",
                 static_cast<int>(last_slash - dex_path), dex_path, kAbi);
    }
    clear_preload();

    char classpath_arg[PATH_MAX + 32];
    char libpath_arg[PATH_MAX + 32];
    char nicename_arg[256];
    snprintf(classpath_arg, sizeof(classpath_arg), "-Djava.class.path=%s", dex_path);
    snprintf(libpath_arg, sizeof(libpath_arg), "-Dshizuku.library.path=%s", lib_path);
    snprintf(nicename_arg, sizeof(nicename_arg), "--nice-name=%s", process_name);

    /*
     * The hidden APIs, in every build rather than only a debugging one.
     *
     * Android refuses the platform's hidden APIs to a process that is not marked debuggable, and
     * calling those APIs is the whole of what this server is for: without the marking, a release
     * build's server starts and then cannot grant a permission, read a package or reach the
     * activity manager, which looks like a broken release and works in a debug build because a
     * debug build happens to pass this already. It is a runtime argument, so it costs the APK
     * nothing.
     *
     * The compiler filter is set back to speed with it, because a debuggable process otherwise
     * runs its own code through the interpreter instead of the version compiled at install time.
     *
     * No JDWP provider on API 28+. A debugger port was a debug-build nicety, but on Android 17
     * the art APEX's libadbconnection.so cannot find libadbconnection_client.so for this process,
     * and the runtime aborts before the server class loads. "none" loads no plugin and opens no
     * socket.
     */
    char *argv[16];
    size_t argc = 0;
    argv[argc++] = const_cast<char *>("/system/bin/app_process");
    argv[argc++] = classpath_arg;
    argv[argc++] = libpath_arg;
    argv[argc++] = const_cast<char *>("-Xcompiler-option");
    argv[argc++] = const_cast<char *>("--debuggable");
    argv[argc++] = const_cast<char *>("-Xcompiler-option");
    argv[argc++] = const_cast<char *>("--compiler-filter=speed");
    if (android_get_device_api_level() >= 28) {
        argv[argc++] = const_cast<char *>("-XjdwpProvider:none");
    }
    argv[argc++] = const_cast<char *>("/system/bin");
    argv[argc++] = nicename_arg;
    argv[argc++] = const_cast<char *>(main_class);
#ifdef JAVA_DEBUGGABLE
    argv[argc++] = const_cast<char *>("--debug");
#endif
    argv[argc] = nullptr;

    LOGD("exec app_process");

    if (execvp(argv[0], argv) != 0) {
        // Returns instead of exiting, so the caller can try again: the first exec in the
        // context a device exploit gives this process can fail where the next succeeds.
        perrorf("warn: can't exec %s (%d: %s)\n", argv[0], errno, strerror(errno));
    }
}

static void start_server(const char *path, const char *main_class, const char *process_name) {
    int fds[2];
    if (pipe2(fds, O_CLOEXEC) < 0) {
        perrorf("fatal: can't create pipe\n");
        exit(kExitFatalFork);
    }
    shizuku::ScopedFd read_end(fds[0]);
    shizuku::ScopedFd write_end(fds[1]);

    const pid_t pid = fork();
    switch (pid) {
        case -1: {
            perrorf("fatal: can't fork\n");
            exit(kExitFatalFork);
        }
        case 0: {
            LOGD("child");
            read_end.reset();
            setsid();
            chdir("/");
            if (shizuku::ScopedFd null_fd(open("/dev/null", O_RDWR | O_CLOEXEC)); null_fd) {
                dup2(null_fd.get(), STDIN_FILENO);
                dup2(null_fd.get(), STDOUT_FILENO);
                dup2(null_fd.get(), STDERR_FILENO);
                if (null_fd.get() <= 2) {
                    null_fd.release();
                }
            }

            const char ready = 1;
            ssize_t wr;
            do {
                wr = write(write_end.get(), &ready, 1);
            } while (wr < 0 && errno == EINTR);
            write_end.reset();

            // Run to completion on success, because the server replaces this process image;
            // on failure try again, and if nothing works say so rather than disappearing.
            for (int attempt = 0; attempt < kServerAttempts; ++attempt) {
                run_server(path, main_class, process_name);
                usleep(kServerAttemptIntervalUs);
            }
            perrorf("fatal: can't start the server after %d attempts\n", kServerAttempts);
            exit(kExitFatalAppProcess);
        }
        default: {
            write_end.reset();
            char ready;
            ssize_t rd;
            do {
                rd = read(read_end.get(), &ready, 1);
            } while (rd < 0 && errno == EINTR);
            read_end.reset();

            info("info: shizuku_server pid is %d\n", pid);

            // Watch the child for a few seconds instead of assuming it survived.
            int status = 0;
            pid_t ended = 0;
            int watched = 0;
            for (; watched < kServerWatchAttempts; ++watched) {
                do {
                    ended = waitpid(pid, &status, WNOHANG);
                } while (ended < 0 && errno == EINTR);
                if (ended == pid) break;
                usleep(kServerWatchIntervalUs);
            }

            const int waited_ms = watched * static_cast<int>(kServerWatchIntervalUs / 1000);
            if (ended == pid) {
                if (WIFSIGNALED(status)) {
                    perrorf("warn: the server was killed by signal %d, %d ms after it started\n",
                            WTERMSIG(status), waited_ms);
                } else {
                    perrorf("warn: the server exited with %d, %d ms after it started\n",
                            WEXITSTATUS(status), waited_ms);
                }
            } else {
                info("info: the server is still running %d ms after it was started\n",
                     waited_ms);
            }

            info("info: shizuku_starter exit with 0\n");
            exit(EXIT_SUCCESS);
        }
    }
}

static int check_selinux(const char *s, const char *t, const char *c, const char *p) {
    const int res = se::selinux_check_access(s, t, c, p, nullptr);
#ifndef DEBUG
    if (res != 0) {
#endif
    printf("info: selinux_check_access %s %s %s %s: %d\n", s, t, c, p, res);
    fflush(stdout);
#ifndef DEBUG
    }
#endif
    return res;
}

/**
 * The cgroup this process is in, one line per hierarchy.
 */
static void log_cgroup(const char *when) {
    shizuku::ScopedFile file(fopen("/proc/self/cgroup", "re"));
    if (!file) {
        info("info: cgroup %s: can't read /proc/self/cgroup (%d: %s)\n", when, errno,
             strerror(errno));
        return;
    }

    char line[256];
    while (fgets(line, sizeof(line), file.get()) != nullptr) {
        const size_t length = strlen(line);
        if (length > 0 && line[length - 1] == '\n') line[length - 1] = '\0';
        info("info: cgroup %s: %s\n", when, line);
    }
}

/** One hierarchy, reported either way: silence about a refusal is what hid this before. */
static int move_into_cgroup(const char *path, int pid) {
    if (!cgroup::switch_cgroup(path, pid)) {
        info("info: switch cgroup, could not move this process into %s\n", path);
        return 0;
    }

    info("info: switch cgroup, moved this process into %s\n", path);
    return 1;
}

static int switch_cgroup(bool system_uid) {
    const int pid = getpid();
    int moved = 0;

    moved += move_into_cgroup("/acct", pid);
    moved += move_into_cgroup("/sys/fs/cgroup", pid);
    moved += move_into_cgroup("/dev/cg2_bpf", pid);

    if (system_uid) {
        moved += move_into_cgroup("/acct/uid_0", pid);
        moved += move_into_cgroup("/sys/fs/cgroup/uid_0", pid);
    }

    char buf[PROP_VALUE_MAX + 1];
    if (__system_property_get("ro.config.per_app_memcg", buf) > 0 &&
        strncmp(buf, "false", 5) != 0) {
        moved += move_into_cgroup("/dev/memcg/apps", pid);
        if (system_uid) {
            moved += move_into_cgroup("/dev/memcg/apps/uid_0", pid);
        }
    }

    if (moved == 0) {
        perrorf("warn: can't switch cgroup: every path refused\n");
        return -1;
    }

    info("info: switch cgroup, moved this process in %d hierarchies\n", moved);
    return 0;
}

static constexpr int kMaxTrackedKilledPids = 16;
static pid_t s_killed_pids[kMaxTrackedKilledPids];
static int s_killed_count = 0;

/**
 * The manager's package name, from a path inside its own directories: an APK
 * (/data/app/<id>/base.apk) or the executable this binary is
 * (/data/app/<id>/lib/arm64/libshizuku.so). The directory is
 * <package>-<hash>, and a package name cannot contain a dash, so the first one ends it.
 */
static std::string package_from_path(std::string_view value) {
    constexpr std::string_view kDataAppPrefix = "/data/app/";
    const size_t app = value.find(kDataAppPrefix);
    if (app == std::string_view::npos) return {};

    size_t start = app + kDataAppPrefix.size();

    // Android 11 and later give each install a directory of its own:
    //   /data/app/~~<token>/<package>-<hash>/...
    if (value.substr(start).starts_with("~~")) {
        const size_t level = value.find('/', start);
        if (level == std::string_view::npos) return {};
        start = level + 1;
    }

    const size_t end = value.find('/', start);
    const std::string_view dir = value.substr(
            start, end == std::string_view::npos ? std::string_view::npos : end - start);

    const size_t dash = dir.find('-');
    return std::string(dash == std::string_view::npos ? dir : dir.substr(0, dash));
}

/** Opens one candidate log for appending, starting it over when it has grown too large. */
static bool open_log(const char *path, bool append) {
    struct stat st{};
    if (stat(path, &st) == 0 && st.st_size > kManagerLogMaxSize) {
        append = false;
    }

    s_manager_log = fopen(path, append ? "ae" : "we");
    if (s_manager_log != nullptr) {
        fcntl(fileno(s_manager_log), F_SETFD, FD_CLOEXEC);
    }
    return s_manager_log != nullptr;
}

static void open_manager_log(const char *manager_path) {
    const std::string package = package_from_path(manager_path);
    if (package.empty()) return;

    char dir[PATH_MAX];
    snprintf(dir, sizeof(dir), "/storage/emulated/0/Android/data/%s", package.c_str());
    mkdir(dir, 0775);
    strncat(dir, "/files", sizeof(dir) - strlen(dir) - 1);
    mkdir(dir, 0775);

    char candidates[2][PATH_MAX];
    snprintf(candidates[0], sizeof(candidates[0]), "%s/starter.log", dir);

    char media_dir[PATH_MAX];
    snprintf(media_dir, sizeof(media_dir), "/storage/emulated/0/Android/media/%s",
             package.c_str());
    mkdir(media_dir, 0775);
    snprintf(candidates[1], sizeof(candidates[1]), "%s/starter.log", media_dir);

    const char *chosen = nullptr;
    for (int i = 0; i < 2 && chosen == nullptr; ++i) {
        chosen = open_log(candidates[i], true) ? candidates[i] : nullptr;
    }
    if (s_manager_log == nullptr) {
        perrorf("warn: no writable place for the starter's log in %s\n", dir);
    } else {
        info("info: ---- start ----\n");
        info("info: starter log is %s\n", chosen);
    }
}

int main(int argc, char *argv[]) {
    std::string apk_path;
    for (int i = 0; i < argc; ++i) {
        if (strncmp(argv[i], "--apk=", 6) == 0) {
            apk_path = argv[i] + 6;
        }
    }

    char self_exe[PATH_MAX];
    ssize_t self_exe_len = readlink("/proc/self/exe", self_exe, sizeof(self_exe) - 1);
    if (self_exe_len > 0) {
        self_exe[self_exe_len] = '\0';
        open_manager_log(self_exe);
    }

    const uid_t uid = getuid();
    if (uid != 0 && uid != 1000 && uid != 2000) {
        perrorf("fatal: run Shizuku from non root/system/adb user (uid=%d).\n", uid);
        exit(kExitFatalUid);
    }

    se::init();

    if (uid == 0 || uid == 1000) {
        log_cgroup("before switch");
        switch_cgroup(uid == 1000);
        log_cgroup("after switch");

        if (android_get_device_api_level() >= 29) {
            printf("info: switching mount namespace to init...\n");
            switch_mnt_ns(1);
        }
    }

    if (uid == 0) {
        char *context = nullptr;
        if (se::getcon(&context) == 0 && context != nullptr) {
            int res = 0;

            res |= check_selinux("u:r:untrusted_app:s0", context, "binder", "call");
            res |= check_selinux("u:r:untrusted_app:s0", context, "binder", "transfer");

            if (res != 0) {
                perrorf("fatal: the su you are using does not allow app (u:r:untrusted_app:s0) to connect to su (%s) with binder.\n",
                        context);
                se::freecon(context);
                exit(kExitFatalBinderBlockedBySelinux);
            }
            se::freecon(context);
        }
    }

    info("info: starter begin\n");

    // kill old server(s)
    printf("info: checking for existing server processes...\n");
    fflush(stdout);

    static pid_t s_self_pid = 0;
    s_self_pid = getpid();
    s_killed_count = 0;
    foreach_proc([](pid_t pid) {
        if (pid == s_self_pid) return;

        if (!is_shizuku_server(pid, kServerName, s_self_pid)) {
            return;
        }

        printf("info: found active server process %d\n", pid);
        if (kill(pid, SIGKILL) == 0) {
            printf("info: killed process %d\n", pid);
            if (s_killed_count < kMaxTrackedKilledPids) {
                s_killed_pids[s_killed_count] = pid;
            }
            s_killed_count++;
        } else if (errno == EPERM) {
            perrorf("warn: can't kill %d (owned by another uid), starting anyway\n", pid);
        } else {
            printf("warn: failed to kill %d\n", pid);
        }
    });

    if (s_killed_count == 0) {
        printf("info: no existing server process running\n");
    } else {
        printf("info: cleanly terminated %d existing process(es)\n", s_killed_count);
        const int tracked = s_killed_count < kMaxTrackedKilledPids
                ? s_killed_count
                : kMaxTrackedKilledPids;
        // Poll every 10ms up to 100ms so restarts proceed as soon as the kernel reaps the old
        // server(s) instead of unconditionally sleeping 100ms.
        for (int attempt = 0; attempt < 10; ++attempt) {
            bool any_alive = false;
            for (int i = 0; i < tracked; ++i) {
                if (kill(s_killed_pids[i], 0) == 0 || errno != ESRCH) {
                    any_alive = true;
                    break;
                }
            }
            if (!any_alive) break;
            usleep(10000);
        }
    }
    fflush(stdout);

    if (!apk_path.empty() && access(apk_path.c_str(), R_OK) == 0) {
        printf("info: use apk path from argv\n");
        fflush(stdout);
    }

    if (apk_path.empty()) {
        // Reuse /proc/self/exe resolved at startup instead of repeating the readlink syscall.
        if (self_exe_len <= 0) {
            self_exe_len = readlink("/proc/self/exe", self_exe, sizeof(self_exe) - 1);
            if (self_exe_len == -1) {
                perror("readlink");
                return 1;
            }
            self_exe[self_exe_len] = '\0';
        }
        const std::string_view exe_path(self_exe, static_cast<size_t>(self_exe_len));

        // Find "/lib/" and replace from there with "/base.apk"
        const size_t lib_pos = exe_path.find("/lib/");
        if (lib_pos != std::string_view::npos) {
            apk_path.assign(exe_path.substr(0, lib_pos));
            apk_path.append("/base.apk");
        }
    }

    if (apk_path.empty()) {
        perrorf("fatal: can't get path of manager\n");
        exit(kExitFatalPmPath);
    }

    info("info: apk path is %s\n", apk_path.c_str());
    if (access(apk_path.c_str(), R_OK) != 0) {
        perrorf("fatal: can't access manager %s\n", apk_path.c_str());
        exit(kExitFatalPmPath);
    }

    info("info: starting server...\n");
    LOGD("start_server");
    start_server(apk_path.c_str(), kServerClassPath, kServerName);
}
