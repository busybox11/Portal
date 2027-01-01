/*
 * Managed by Portal: sanitizes buffer pointers on zero-length read/write calls
 * for Android ARM64 kernels built with 39-bit VA (TASK_SIZE = 512 GiB).
 *
 * V8's sandbox in Node 24 / Electron uses kEmptyBackingStoreBuffer =
 * 0x14fffffffff (1.34 TiB > TASK_SIZE) as the backing pointer for empty
 * Uint8Array(0) buffers. Linux vfs_read/vfs_write call access_ok(buf, count)
 * even when count == 0, which rejects addresses >= TASK_SIZE with -EFAULT.
 *
 * Unlike short-circuiting to 0, we substitute a mapped dummy address and
 * still forward to the real libc call so POSIX fd/mode checks (EBADF, etc.)
 * stay intact.
 *
 * Build (cross-compile against guest ARM64 glibc sysroot):
 *   clang --target=aarch64-unknown-linux-gnu --sysroot=<sysroot> -fuse-ld=lld \
 *       -shared -fPIC -O2 -Wall -Wextra -Werror -Wl,-z,max-page-size=16384 \
 *       -o portal-zerolen-io.so portal-zerolen-io.c
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <stddef.h>
#include <stdlib.h>
#include <sys/types.h>
#include <sys/uio.h>
#include <unistd.h>

typedef ssize_t (*read_fn)(int, void *, size_t);
typedef ssize_t (*write_fn)(int, const void *, size_t);
typedef ssize_t (*pread_fn)(int, void *, size_t, off_t);
typedef ssize_t (*pread64_fn)(int, void *, size_t, off64_t);
typedef ssize_t (*pwrite_fn)(int, const void *, size_t, off_t);
typedef ssize_t (*pwrite64_fn)(int, const void *, size_t, off64_t);
typedef ssize_t (*iov_fn)(int, const struct iovec *, int);
typedef ssize_t (*piov_fn)(int, const struct iovec *, int, off_t);
typedef ssize_t (*piov64_fn)(int, const struct iovec *, int, off64_t);
typedef ssize_t (*piov2_fn)(int, const struct iovec *, int, off_t, int);
typedef ssize_t (*piov64v2_fn)(int, const struct iovec *, int, off64_t, int);

#define RESOLVE(sym, fn_t)                                                     \
    static fn_t cached_fn;                                                     \
    fn_t fn = __atomic_load_n(&cached_fn, __ATOMIC_ACQUIRE);                   \
    if (__builtin_expect(!fn, 0)) {                                            \
        fn = (fn_t)dlsym(RTLD_NEXT, #sym);                                     \
        __atomic_store_n(&cached_fn, fn, __ATOMIC_RELEASE);                    \
    }                                                                          \
    if (__builtin_expect(!fn, 0)) {                                            \
        errno = ENOSYS;                                                        \
        return -1;                                                             \
    }

static char dummy_byte;

#define STACK_IOV_MAX 16

static const struct iovec *sanitize_iov(const struct iovec *iov, int iovcnt,
                                        struct iovec *stack_buf,
                                        struct iovec **heap_out) {
    *heap_out = NULL;
    if (!iov || iovcnt <= 0)
        return iov;

    int needs_copy = 0;
    for (int i = 0; i < iovcnt; i++) {
        if (iov[i].iov_len == 0) {
            needs_copy = 1;
            break;
        }
    }
    if (!needs_copy)
        return iov;

    struct iovec *copy = stack_buf;
    if (iovcnt > STACK_IOV_MAX) {
        int saved_errno = errno;
        copy = malloc((size_t)iovcnt * sizeof(*copy));
        if (!copy) {
            errno = saved_errno;
            return iov;
        }
        errno = saved_errno;
        *heap_out = copy;
    }

    for (int i = 0; i < iovcnt; i++) {
        copy[i] = iov[i];
        if (copy[i].iov_len == 0)
            copy[i].iov_base = &dummy_byte;
    }
    return copy;
}

ssize_t read(int fd, void *buf, size_t count) {
    RESOLVE(read, read_fn);
    return fn(fd, count == 0 ? (void *)&dummy_byte : buf, count);
}

ssize_t pread(int fd, void *buf, size_t count, off_t offset) {
    RESOLVE(pread, pread_fn);
    return fn(fd, count == 0 ? (void *)&dummy_byte : buf, count, offset);
}

ssize_t pread64(int fd, void *buf, size_t count, off64_t offset) {
    RESOLVE(pread64, pread64_fn);
    return fn(fd, count == 0 ? (void *)&dummy_byte : buf, count, offset);
}

ssize_t write(int fd, const void *buf, size_t count) {
    RESOLVE(write, write_fn);
    return fn(fd, count == 0 ? (const void *)&dummy_byte : buf, count);
}

ssize_t pwrite(int fd, const void *buf, size_t count, off_t offset) {
    RESOLVE(pwrite, pwrite_fn);
    return fn(fd, count == 0 ? (const void *)&dummy_byte : buf, count, offset);
}

ssize_t pwrite64(int fd, const void *buf, size_t count, off64_t offset) {
    RESOLVE(pwrite64, pwrite64_fn);
    return fn(fd, count == 0 ? (const void *)&dummy_byte : buf, count, offset);
}

#define WRAP_IOV(name, fn_t, call_args, ...)                                   \
    ssize_t name(__VA_ARGS__) {                                                \
        RESOLVE(name, fn_t);                                                   \
        struct iovec stack_buf[STACK_IOV_MAX];                                 \
        struct iovec *heap_buf = NULL;                                         \
        const struct iovec *use_iov =                                          \
            sanitize_iov(iov, iovcnt, stack_buf, &heap_buf);                   \
        ssize_t ret = fn call_args;                                            \
        if (heap_buf) {                                                        \
            int saved_errno = errno;                                           \
            free(heap_buf);                                                    \
            errno = saved_errno;                                               \
        }                                                                      \
        return ret;                                                            \
    }

WRAP_IOV(readv, iov_fn, (fd, use_iov, iovcnt), int fd, const struct iovec *iov,
         int iovcnt)
WRAP_IOV(writev, iov_fn, (fd, use_iov, iovcnt), int fd, const struct iovec *iov,
         int iovcnt)
WRAP_IOV(preadv, piov_fn, (fd, use_iov, iovcnt, offset), int fd,
         const struct iovec *iov, int iovcnt, off_t offset)
WRAP_IOV(pwritev, piov_fn, (fd, use_iov, iovcnt, offset), int fd,
         const struct iovec *iov, int iovcnt, off_t offset)
WRAP_IOV(preadv64, piov64_fn, (fd, use_iov, iovcnt, offset), int fd,
         const struct iovec *iov, int iovcnt, off64_t offset)
WRAP_IOV(pwritev64, piov64_fn, (fd, use_iov, iovcnt, offset), int fd,
         const struct iovec *iov, int iovcnt, off64_t offset)
WRAP_IOV(preadv2, piov2_fn, (fd, use_iov, iovcnt, offset, flags), int fd,
         const struct iovec *iov, int iovcnt, off_t offset, int flags)
WRAP_IOV(pwritev2, piov2_fn, (fd, use_iov, iovcnt, offset, flags), int fd,
         const struct iovec *iov, int iovcnt, off_t offset, int flags)
WRAP_IOV(preadv64v2, piov64v2_fn, (fd, use_iov, iovcnt, offset, flags), int fd,
         const struct iovec *iov, int iovcnt, off64_t offset, int flags)
WRAP_IOV(pwritev64v2, piov64v2_fn, (fd, use_iov, iovcnt, offset, flags), int fd,
         const struct iovec *iov, int iovcnt, off64_t offset, int flags)
