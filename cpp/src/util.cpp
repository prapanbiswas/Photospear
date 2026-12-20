#include "spherecam/util.hpp"

#include <cerrno>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <filesystem>
#include <fstream>
#include <iomanip>
#include <sstream>
#include <system_error>
#include <unistd.h>

#include "spherecam/cancel.hpp"

namespace spherecam {
namespace {

// Standard 64-bit FNV-1a parameters (Fowler-Noll-Vo hash specification).
constexpr uint64_t kFnv1aOffsetBasis = 14695981039346656037ULL;
constexpr uint64_t kFnv1aPrime = 1099511628211ULL;

// Conversion factor from nanoseconds to milliseconds.
constexpr double kNsPerMs = 1'000'000.0;

std::string strerrorSafe(int errnum) {
    return std::string(std::strerror(errnum));
}

bool writeAllFd(int fd, const char* data, size_t size) {
    size_t offset = 0;
    while (offset < size) {
        const ssize_t written = ::write(fd, data + offset, size - offset);
        if (written < 0) {
            if (errno == EINTR) {
                continue;
            }
            return false;
        }
        offset += static_cast<size_t>(written);
    }
    return true;
}

void fsyncParentDirectory(const std::filesystem::path& parentPath) noexcept {
    if (parentPath.empty()) {
        return;
    }
    const int dirFd = ::open(parentPath.c_str(), O_RDONLY);
    if (dirFd >= 0) {
        ::fsync(dirFd);
        ::close(dirFd);
    }
}

}  // namespace

void checkCancelled() {
    if (isCancelled()) {
        throw CancelledException();
    }
}

ScopedTimer::ScopedTimer(double* outElapsedMs) noexcept
    : start_(std::chrono::steady_clock::now()), outElapsedMs_(outElapsedMs) {}

ScopedTimer::~ScopedTimer() noexcept {
    if (outElapsedMs_ != nullptr) {
        *outElapsedMs_ = elapsedMs();
    }
}

double ScopedTimer::elapsedMs() const noexcept {
    const auto now = std::chrono::steady_clock::now();
    const auto ns = std::chrono::duration_cast<std::chrono::nanoseconds>(now - start_).count();
    return static_cast<double>(ns) / kNsPerMs;
}

TempFileGuard::TempFileGuard(std::string path) noexcept
    : path_(std::move(path)), armed_(!path_.empty()) {}

TempFileGuard::~TempFileGuard() noexcept {
    if (armed_ && !path_.empty()) {
        std::remove(path_.c_str());
    }
}

TempFileGuard::TempFileGuard(TempFileGuard&& other) noexcept
    : path_(std::move(other.path_)), armed_(other.armed_) {
    other.armed_ = false;
}

TempFileGuard& TempFileGuard::operator=(TempFileGuard&& other) noexcept {
    if (this != &other) {
        if (armed_ && !path_.empty()) {
            std::remove(path_.c_str());
        }
        path_ = std::move(other.path_);
        armed_ = other.armed_;
        other.armed_ = false;
    }
    return *this;
}

uint64_t fnv1a64(std::string_view data) noexcept {
    return fnv1a64Append(kFnv1aOffsetBasis, data);
}

uint64_t fnv1a64Append(uint64_t seed, std::string_view data) noexcept {
    uint64_t hash = seed;
    for (unsigned char byte : data) {
        hash ^= static_cast<uint64_t>(byte);
        hash *= kFnv1aPrime;
    }
    return hash;
}

std::string toHex64(uint64_t value) {
    std::ostringstream oss;
    oss << std::hex << std::nouppercase << std::setw(16) << std::setfill('0') << value;
    return oss.str();
}

Result<std::string> readFileString(const std::string& path) {
    std::ifstream ifs(path, std::ios::binary | std::ios::ate);
    if (!ifs.is_open()) {
        return Result<std::string>::failure(
            StitchErrorCode::IO_ERROR,
            "Failed to open file for reading: " + path
        );
    }
    const std::streamsize size = ifs.tellg();
    if (size < 0) {
        return Result<std::string>::failure(
            StitchErrorCode::IO_ERROR,
            "Failed to determine size of file: " + path
        );
    }
    std::string buffer(static_cast<size_t>(size), '\0');
    ifs.seekg(0, std::ios::beg);
    if (size > 0 && !ifs.read(buffer.data(), size)) {
        return Result<std::string>::failure(
            StitchErrorCode::IO_ERROR,
            "Failed to read file contents: " + path
        );
    }
    return Result<std::string>::success(std::move(buffer));
}

Status ensureDirectory(const std::string& dirPath) {
    if (dirPath.empty()) {
        return Status::failure(StitchErrorCode::INVALID_REQUEST, "Directory path is empty");
    }
    std::error_code ec;
    std::filesystem::create_directories(dirPath, ec);
    if (ec) {
        return Status::failure(
            StitchErrorCode::IO_ERROR,
            "Failed to create directory " + dirPath + ": " + ec.message()
        );
    }
    return Status::success();
}

bool removeDirectoryRecursive(const std::string& dirPath) {
    if (dirPath.empty()) {
        return false;
    }
    std::error_code ec;
    std::filesystem::remove_all(dirPath, ec);
    return !ec;
}

Status writeFileAtomic(const std::string& targetPath, std::string_view content) {
    if (targetPath.empty()) {
        return Status::failure(StitchErrorCode::INVALID_REQUEST, "Target path is empty");
    }

    const std::filesystem::path target(targetPath);
    const std::filesystem::path parent = target.parent_path();
    if (!parent.empty()) {
        const Status dirStatus = ensureDirectory(parent.string());
        if (!dirStatus.ok) {
            return dirStatus;
        }
    }

    const std::string tmpPath = targetPath + ".tmp." + std::to_string(static_cast<long>(::getpid()));
    TempFileGuard tmpGuard(tmpPath);

    constexpr mode_t kFileMode = 0644;
    const int fd = ::open(tmpPath.c_str(), O_WRONLY | O_CREAT | O_TRUNC, kFileMode);
    if (fd < 0) {
        const int err = errno;
        const StitchErrorCode code = (err == ENOSPC) ? StitchErrorCode::NO_SPACE : StitchErrorCode::IO_ERROR;
        return Status::failure(code, "Failed to open temp file " + tmpPath + ": " + strerrorSafe(err));
    }

    if (!writeAllFd(fd, content.data(), content.size())) {
        const int err = errno;
        ::close(fd);
        const StitchErrorCode code = (err == ENOSPC) ? StitchErrorCode::NO_SPACE : StitchErrorCode::IO_ERROR;
        return Status::failure(code, "Failed to write temp file " + tmpPath + ": " + strerrorSafe(err));
    }

    if (::fsync(fd) != 0) {
        const int err = errno;
        ::close(fd);
        const StitchErrorCode code = (err == ENOSPC) ? StitchErrorCode::NO_SPACE : StitchErrorCode::IO_ERROR;
        return Status::failure(code, "Failed to fsync temp file " + tmpPath + ": " + strerrorSafe(err));
    }

    if (::close(fd) != 0) {
        const int err = errno;
        return Status::failure(StitchErrorCode::IO_ERROR, "Failed to close temp file " + tmpPath + ": " + strerrorSafe(err));
    }

    if (std::rename(tmpPath.c_str(), targetPath.c_str()) != 0) {
        const int err = errno;
        const StitchErrorCode code = (err == ENOSPC) ? StitchErrorCode::NO_SPACE : StitchErrorCode::IO_ERROR;
        return Status::failure(code, "Failed to rename " + tmpPath + " -> " + targetPath + ": " + strerrorSafe(err));
    }

    tmpGuard.release();
    fsyncParentDirectory(parent);
    return Status::success();
}

}  // namespace spherecam
