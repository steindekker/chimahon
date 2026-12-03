#pragma once

// Read-only pread()-backed SQLite VFS over an already-open file descriptor.
// Allows opening read-only SQLite databases handed across app UID boundaries
// via ContentProvider / ParcelFileDescriptor without copying or relying on
// /proc/self/fd/N path resolution.

#include <sqlite3.h>

#include <algorithm>
#include <cerrno>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <sys/time.h>
#include <time.h>
#include <unistd.h>
#include <utility>

namespace chimahon::fd_sqlite {

struct FdSource {
    int fd;
    sqlite3_int64 size;
};

namespace detail {

constexpr char kVfsName[] = "hoshi_fd_ro";
constexpr char kMainFileName[] = "hoshi-fd-ro";

inline thread_local FdSource* g_opening_source = nullptr;

struct FdFile {
    sqlite3_file base;
    FdSource* source;
};

inline int fileClose(sqlite3_file* file) {
    file->pMethods = nullptr;
    return SQLITE_OK;
}

inline int fileRead(sqlite3_file* file, void* dst, int count, sqlite3_int64 offset) {
    auto* src = reinterpret_cast<FdFile*>(file)->source;
    if (!src || offset < 0 || count < 0) return SQLITE_IOERR_READ;
    const sqlite3_int64 available = std::min<sqlite3_int64>(
        count, std::max<sqlite3_int64>(0, src->size - offset));
    auto* bytes = static_cast<unsigned char*>(dst);
    sqlite3_int64 total = 0;
    while (total < available) {
        const ssize_t got = pread(src->fd, bytes + total, static_cast<size_t>(available - total),
                                  static_cast<off_t>(offset + total));
        if (got == -1 && errno == EINTR) continue;
        if (got == -1) return SQLITE_IOERR_READ;
        if (got == 0) break;
        total += got;
    }
    if (total == count) return SQLITE_OK;
    std::memset(bytes + total, 0, static_cast<size_t>(count - total));
    return SQLITE_IOERR_SHORT_READ;
}

inline int fileSize(sqlite3_file* file, sqlite3_int64* outSize) {
    auto* src = reinterpret_cast<FdFile*>(file)->source;
    if (!src) return SQLITE_IOERR_FSTAT;
    *outSize = src->size;
    return SQLITE_OK;
}

inline const sqlite3_io_methods kIoMethods{
    .iVersion = 1,
    .xClose = fileClose,
    .xRead = fileRead,
    .xWrite = [](sqlite3_file*, const void*, int, sqlite3_int64) { return SQLITE_READONLY; },
    .xTruncate = [](sqlite3_file*, sqlite3_int64) { return SQLITE_READONLY; },
    .xSync = [](sqlite3_file*, int) { return SQLITE_READONLY; },
    .xFileSize = fileSize,
    .xLock = [](sqlite3_file*, int level) {
        return level <= SQLITE_LOCK_SHARED ? SQLITE_OK : SQLITE_READONLY;
    },
    .xUnlock = [](sqlite3_file*, int) { return SQLITE_OK; },
    .xCheckReservedLock = [](sqlite3_file*, int* reserved) {
        *reserved = 0;
        return SQLITE_OK;
    },
    .xFileControl = [](sqlite3_file*, int, void*) { return SQLITE_NOTFOUND; },
    .xSectorSize = [](sqlite3_file*) { return 0; },
    .xDeviceCharacteristics = [](sqlite3_file*) { return SQLITE_IOCAP_IMMUTABLE; },
    .xShmMap = nullptr,
    .xShmLock = nullptr,
    .xShmBarrier = nullptr,
    .xShmUnmap = nullptr,
    .xFetch = nullptr,
    .xUnfetch = nullptr,
};

inline int vfsOpen(sqlite3_vfs*, const char* name, sqlite3_file* file, int flags, int* outFlags) {
    file->pMethods = nullptr;
    if (!g_opening_source || !name || std::strcmp(name, kMainFileName) != 0) {
        return SQLITE_CANTOPEN;
    }
    if ((flags & (SQLITE_OPEN_MAIN_DB | SQLITE_OPEN_READONLY)) !=
            (SQLITE_OPEN_MAIN_DB | SQLITE_OPEN_READONLY) ||
        (flags & (SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE | SQLITE_OPEN_DELETEONCLOSE))) {
        return SQLITE_CANTOPEN;
    }
    reinterpret_cast<FdFile*>(file)->source = std::exchange(g_opening_source, nullptr);
    file->pMethods = &kIoMethods;
    if (outFlags) *outFlags = SQLITE_OPEN_READONLY;
    return SQLITE_OK;
}

inline int vfsPathname(sqlite3_vfs*, const char* name, int count, char* out) {
    if (!name || std::strcmp(name, kMainFileName) != 0 ||
        count < static_cast<int>(sizeof(kMainFileName))) {
        return SQLITE_CANTOPEN;
    }
    std::memcpy(out, kMainFileName, sizeof(kMainFileName));
    return SQLITE_OK;
}

inline int vfsRandomness(sqlite3_vfs*, int count, char* out) {
    arc4random_buf(out, static_cast<size_t>(count));
    return count;
}

inline int vfsSleep(sqlite3_vfs*, int microseconds) {
    timespec remaining{microseconds / 1000000, (microseconds % 1000000) * 1000L};
    while (nanosleep(&remaining, &remaining) == -1 && errno == EINTR) {}
    return microseconds;
}

inline int vfsTime(sqlite3_vfs*, sqlite3_int64* milliseconds) {
    constexpr sqlite3_int64 kJulianUnixEpochMs = 210866760000000;
    timeval now{};
    if (gettimeofday(&now, nullptr) != 0) return SQLITE_ERROR;
    *milliseconds = kJulianUnixEpochMs + static_cast<sqlite3_int64>(now.tv_sec) * 1000 +
                    static_cast<sqlite3_int64>(now.tv_usec) / 1000;
    return SQLITE_OK;
}

inline sqlite3_vfs& vfsInstance() {
    static sqlite3_vfs vfs{
        .iVersion = 2,
        .szOsFile = sizeof(FdFile),
        .mxPathname = sizeof(kMainFileName) + 8,
        .pNext = nullptr,
        .zName = kVfsName,
        .pAppData = nullptr,
        .xOpen = vfsOpen,
        .xDelete = [](sqlite3_vfs*, const char*, int) { return SQLITE_READONLY; },
        .xAccess = [](sqlite3_vfs*, const char*, int, int* exists) {
            *exists = 0;
            return SQLITE_OK;
        },
        .xFullPathname = vfsPathname,
        .xDlOpen = nullptr,
        .xDlError = nullptr,
        .xDlSym = nullptr,
        .xDlClose = nullptr,
        .xRandomness = vfsRandomness,
        .xSleep = vfsSleep,
        .xCurrentTime = nullptr,
        .xGetLastError = nullptr,
        .xCurrentTimeInt64 = vfsTime,
        .xSetSystemCall = nullptr,
        .xGetSystemCall = nullptr,
        .xNextSystemCall = nullptr,
    };
    return vfs;
}

inline int ensureRegistered() {
    static std::once_flag once;
    static int rc = SQLITE_OK;
    std::call_once(once, []() {
        rc = sqlite3_vfs_register(&vfsInstance(), /*makeDflt=*/0);
    });
    return rc;
}

} // namespace detail

inline int openReadOnly(FdSource* source, sqlite3** outDb) {
    const int reg = detail::ensureRegistered();
    if (reg != SQLITE_OK) return reg;
    detail::g_opening_source = source;
    const int rc = sqlite3_open_v2(
        detail::kMainFileName,
        outDb,
        SQLITE_OPEN_READONLY | SQLITE_OPEN_FULLMUTEX | SQLITE_OPEN_PRIVATECACHE,
        detail::kVfsName);
    detail::g_opening_source = nullptr;
    if (rc == SQLITE_OK && *outDb) {
        sqlite3_exec(*outDb, "PRAGMA query_only=1;", nullptr, nullptr, nullptr);
        sqlite3_exec(*outDb, "PRAGMA cache_size=-4096;", nullptr, nullptr, nullptr);
    }
    return rc;
}

} // namespace chimahon::fd_sqlite
