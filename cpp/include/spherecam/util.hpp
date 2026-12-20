#pragma once

#include <chrono>
#include <cstdint>
#include <exception>
#include <string>
#include <string_view>
#include <utility>

#include "spherecam/api.hpp"

namespace spherecam {

template <typename T>
struct Result {
    bool ok = false;
    T value{};
    StitchErrorCode errorCode = StitchErrorCode::INTERNAL_ERROR;
    std::string errorMessage;

    static Result<T> success(T val) {
        Result<T> r;
        r.ok = true;
        r.value = std::move(val);
        r.errorCode = StitchErrorCode::OK;
        return r;
    }

    static Result<T> failure(StitchErrorCode code, std::string message) {
        Result<T> r;
        r.ok = false;
        r.errorCode = code;
        r.errorMessage = std::move(message);
        return r;
    }
};

struct Status {
    bool ok = false;
    StitchErrorCode errorCode = StitchErrorCode::INTERNAL_ERROR;
    std::string errorMessage;

    static Status success() {
        Status s;
        s.ok = true;
        s.errorCode = StitchErrorCode::OK;
        return s;
    }

    static Status failure(StitchErrorCode code, std::string message) {
        Status s;
        s.ok = false;
        s.errorCode = code;
        s.errorMessage = std::move(message);
        return s;
    }
};

class CancelledException final : public std::exception {
public:
    const char* what() const noexcept override { return "Stitch operation cancelled"; }
};

// Checks global atomic cancel flag and throws CancelledException if set.
void checkCancelled();

class ScopedTimer {
public:
    explicit ScopedTimer(double* outElapsedMs = nullptr) noexcept;
    ~ScopedTimer() noexcept;

    ScopedTimer(const ScopedTimer&) = delete;
    ScopedTimer& operator=(const ScopedTimer&) = delete;

    double elapsedMs() const noexcept;

private:
    std::chrono::steady_clock::time_point start_;
    double* outElapsedMs_;
};

// RAII guard deleting a temporary file on destruction unless released.
class TempFileGuard {
public:
    explicit TempFileGuard(std::string path = {}) noexcept;
    ~TempFileGuard() noexcept;

    TempFileGuard(const TempFileGuard&) = delete;
    TempFileGuard& operator=(const TempFileGuard&) = delete;
    TempFileGuard(TempFileGuard&& other) noexcept;
    TempFileGuard& operator=(TempFileGuard&& other) noexcept;

    void release() noexcept { armed_ = false; }
    const std::string& path() const noexcept { return path_; }

private:
    std::string path_;
    bool armed_ = false;
};

// Pure FNV-1a 64-bit hash and hex helper for deterministic checkpoint keys.
uint64_t fnv1a64(std::string_view data) noexcept;
uint64_t fnv1a64Append(uint64_t seed, std::string_view data) noexcept;
std::string toHex64(uint64_t value);

// Reads an entire file as UTF-8/bytes, or writes atomically via temp -> fsync -> rename.
Result<std::string> readFileString(const std::string& path);
Status writeFileAtomic(const std::string& targetPath, std::string_view content);
Status ensureDirectory(const std::string& dirPath);
bool removeDirectoryRecursive(const std::string& dirPath);

}  // namespace spherecam
