#ifndef SHIZUKU_SCOPED_FD_H
#define SHIZUKU_SCOPED_FD_H

#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <dirent.h>
#include <unistd.h>

namespace shizuku {

class ScopedFd final {
public:
    explicit ScopedFd(int fd = -1) noexcept : fd_(fd) {}

    ~ScopedFd() noexcept {
        reset();
    }

    ScopedFd(const ScopedFd &) = delete;
    ScopedFd &operator=(const ScopedFd &) = delete;

    ScopedFd(ScopedFd &&other) noexcept : fd_(other.release()) {}

    ScopedFd &operator=(ScopedFd &&other) noexcept {
        if (this != &other) {
            reset(other.release());
        }
        return *this;
    }

    [[nodiscard]] int get() const noexcept { return fd_; }
    [[nodiscard]] bool valid() const noexcept { return fd_ >= 0; }
    explicit operator bool() const noexcept { return valid(); }

    int release() noexcept {
        int out = fd_;
        fd_ = -1;
        return out;
    }

    void reset(int new_fd = -1) noexcept {
        if (fd_ >= 0) {
            int saved_errno = errno;
            close(fd_);
            errno = saved_errno;
        }
        fd_ = new_fd;
    }

private:
    int fd_;
};

class ScopedDir final {
public:
    explicit ScopedDir(DIR *dir = nullptr) noexcept : dir_(dir) {}

    ~ScopedDir() noexcept {
        if (dir_ != nullptr) {
            int saved_errno = errno;
            closedir(dir_);
            errno = saved_errno;
        }
    }

    ScopedDir(const ScopedDir &) = delete;
    ScopedDir &operator=(const ScopedDir &) = delete;

    [[nodiscard]] DIR *get() const noexcept { return dir_; }
    explicit operator bool() const noexcept { return dir_ != nullptr; }

private:
    DIR *dir_;
};

class ScopedFile final {
public:
    explicit ScopedFile(FILE *file = nullptr) noexcept : file_(file) {}

    ~ScopedFile() noexcept {
        if (file_ != nullptr) {
            int saved_errno = errno;
            fclose(file_);
            errno = saved_errno;
        }
    }

    ScopedFile(const ScopedFile &) = delete;
    ScopedFile &operator=(const ScopedFile &) = delete;

    [[nodiscard]] FILE *get() const noexcept { return file_; }
    explicit operator bool() const noexcept { return file_ != nullptr; }

private:
    FILE *file_;
};

template <typename T>
class ScopedMallocBuffer final {
public:
    explicit ScopedMallocBuffer(T *ptr = nullptr) noexcept : ptr_(ptr) {}

    ~ScopedMallocBuffer() noexcept {
        reset();
    }

    ScopedMallocBuffer(const ScopedMallocBuffer &) = delete;
    ScopedMallocBuffer &operator=(const ScopedMallocBuffer &) = delete;

    [[nodiscard]] T *get() const noexcept { return ptr_; }
    explicit operator bool() const noexcept { return ptr_ != nullptr; }

    T *release() noexcept {
        T *out = ptr_;
        ptr_ = nullptr;
        return out;
    }

    void reset(T *new_ptr = nullptr) noexcept {
        if (ptr_ != nullptr) {
            int saved_errno = errno;
            free(ptr_);
            errno = saved_errno;
        }
        ptr_ = new_ptr;
    }

private:
    T *ptr_;
};

} // namespace shizuku

#endif // SHIZUKU_SCOPED_FD_H
