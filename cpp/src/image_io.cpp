#include "spherecam/image_io.hpp"

#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <cmath>
#include <cstdint>

#include "spherecam/frames.hpp"

namespace spherecam {

namespace {

// OpenCV JPEG IDCT reduced-decode scale denominators supported by IMREAD_REDUCED_COLOR_{2,4,8}.
constexpr int32_t kReduceDenom8 = 8;
constexpr int32_t kReduceDenom4 = 4;
constexpr int32_t kReduceDenom2 = 2;
constexpr int32_t kReduceDenom1 = 1;
// Pixels per megapixel (10^6) matching CONTRACT `presets` feature working target (0.75 MP).
constexpr double kPixelsPerMegapixel = 1'000'000.0;

int imreadFlagsForDenom(int32_t denom) noexcept {
    int mode = cv::IMREAD_COLOR;
    if (denom >= kReduceDenom8) {
        mode = cv::IMREAD_REDUCED_COLOR_8;
    } else if (denom >= kReduceDenom4) {
        mode = cv::IMREAD_REDUCED_COLOR_4;
    } else if (denom >= kReduceDenom2) {
        mode = cv::IMREAD_REDUCED_COLOR_2;
    }
    // Frames are saved upright in sensor layout (EXIF orientation 1) per CONTRACT `frames`.
    return mode | cv::IMREAD_IGNORE_ORIENTATION;
}

}  // namespace

CountingMatAllocator::CountingMatAllocator(const cv::MatAllocator* base)
    : base_(base != nullptr ? base : cv::Mat::getStdAllocator()) {}

cv::UMatData* CountingMatAllocator::allocate(
    int dims,
    const int* sizes,
    int type,
    void* data,
    size_t* step,
    cv::AccessFlag flags,
    cv::UMatUsageFlags usageFlags
) const {
    cv::UMatData* u = base_->allocate(dims, sizes, type, data, step, flags, usageFlags);
    if (u != nullptr && data == nullptr) {
        u->currAllocator = this;
        std::lock_guard<std::mutex> lock(mutex_);
        const std::size_t bytes = u->size;
        activeSizes_[u] = bytes;
        stats_.liveBytes += bytes;
        stats_.liveBuffers += 1;
        stats_.peakBytes = std::max(stats_.peakBytes, stats_.liveBytes);
        stats_.peakBuffers = std::max(stats_.peakBuffers, stats_.liveBuffers);
        stats_.totalAllocations += 1;
    }
    return u;
}

bool CountingMatAllocator::allocate(
    cv::UMatData* data,
    cv::AccessFlag accessflags,
    cv::UMatUsageFlags usageFlags
) const {
    return base_->allocate(data, accessflags, usageFlags);
}

void CountingMatAllocator::deallocate(cv::UMatData* data) const {
    if (data == nullptr) {
        return;
    }
    {
        std::lock_guard<std::mutex> lock(mutex_);
        const auto it = activeSizes_.find(data);
        if (it != activeSizes_.end()) {
            const std::size_t bytes = it->second;
            stats_.liveBytes = (stats_.liveBytes >= bytes) ? (stats_.liveBytes - bytes) : 0;
            stats_.liveBuffers = (stats_.liveBuffers > 0) ? (stats_.liveBuffers - 1) : 0;
            activeSizes_.erase(it);
        }
    }
    data->currAllocator = base_;
    base_->deallocate(data);
}

AllocatorStats CountingMatAllocator::stats() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return stats_;
}

void CountingMatAllocator::resetPeaks() {
    std::lock_guard<std::mutex> lock(mutex_);
    stats_.peakBytes = stats_.liveBytes;
    stats_.peakBuffers = stats_.liveBuffers;
    stats_.totalAllocations = 0;
}

ScopedMatAllocator::ScopedMatAllocator(CountingMatAllocator& alloc)
    : previous_(cv::Mat::getDefaultAllocator()) {
    cv::Mat::setDefaultAllocator(&alloc);
}

ScopedMatAllocator::~ScopedMatAllocator() {
    cv::Mat::setDefaultAllocator(previous_);
}

int32_t chooseJpegReduceDenominator(double linearScale) noexcept {
    if (linearScale <= 0.0 || linearScale >= 1.0) {
        return kReduceDenom1;
    }
    if ((1.0 / static_cast<double>(kReduceDenom8)) >= linearScale) {
        return kReduceDenom8;
    }
    if ((1.0 / static_cast<double>(kReduceDenom4)) >= linearScale) {
        return kReduceDenom4;
    }
    if ((1.0 / static_cast<double>(kReduceDenom2)) >= linearScale) {
        return kReduceDenom2;
    }
    return kReduceDenom1;
}

Result<LoadedImage> loadForWork(const std::string& path, double targetMegapixels) {
    checkCancelled();

    const Result<JpegDimensions> dimsResult = jpegSize(path);
    if (!dimsResult.ok) {
        return Result<LoadedImage>::failure(dimsResult.errorCode, dimsResult.errorMessage);
    }

    const int32_t fullW = dimsResult.value.width;
    const int32_t fullH = dimsResult.value.height;
    const double fullPixels = static_cast<double>(fullW) * static_cast<double>(fullH);

    double idealScale = 1.0;
    if (targetMegapixels > 0.0) {
        const double targetPixels = targetMegapixels * kPixelsPerMegapixel;
        if (targetPixels < fullPixels) {
            idealScale = std::sqrt(targetPixels / fullPixels);
        }
    }

    const int32_t targetW = std::max<int32_t>(1, static_cast<int32_t>(std::llround(fullW * idealScale)));
    const int32_t targetH = std::max<int32_t>(1, static_cast<int32_t>(std::llround(fullH * idealScale)));

    const int32_t denom = chooseJpegReduceDenominator(idealScale);
    cv::Mat decoded = cv::imread(path, imreadFlagsForDenom(denom));
    if (decoded.empty() || decoded.channels() != 3 || decoded.depth() != CV_8U) {
        return Result<LoadedImage>::failure(
            StitchErrorCode::IO_ERROR,
            "Failed to decode BGR8 image at " + path
        );
    }

    LoadedImage out;
    out.fullWidth = fullW;
    out.fullHeight = fullH;

    if (decoded.cols == targetW && decoded.rows == targetH) {
        out.bgr8 = std::move(decoded);
        out.scale = static_cast<double>(out.bgr8.cols) / static_cast<double>(fullW);
        return Result<LoadedImage>::success(std::move(out));
    }

    cv::Mat resized;
    cv::resize(decoded, resized, cv::Size(targetW, targetH), 0.0, 0.0, cv::INTER_AREA);
    // Drop the decoded intermediate immediately so at most one work image stays allocated.
    decoded.release();

    out.bgr8 = std::move(resized);
    out.scale = static_cast<double>(out.bgr8.cols) / static_cast<double>(fullW);
    return Result<LoadedImage>::success(std::move(out));
}

Result<cv::Mat> loadCrop(
    const std::string& path,
    const cv::Rect& rectInFullRes,
    double scale
) {
    checkCancelled();

    if (scale <= 0.0 || scale > 1.0) {
        return Result<cv::Mat>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "loadCrop scale must be in (0.0, 1.0]"
        );
    }

    const Result<JpegDimensions> dimsResult = jpegSize(path);
    if (!dimsResult.ok) {
        return Result<cv::Mat>::failure(dimsResult.errorCode, dimsResult.errorMessage);
    }

    const int32_t fullW = dimsResult.value.width;
    const int32_t fullH = dimsResult.value.height;
    const cv::Rect fullBounds(0, 0, fullW, fullH);
    const cv::Rect clippedFull = rectInFullRes & fullBounds;
    if (clippedFull.empty()) {
        return Result<cv::Mat>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "Requested crop rectangle does not intersect image bounds"
        );
    }

    const int32_t denom = chooseJpegReduceDenominator(scale);
    cv::Mat decoded = cv::imread(path, imreadFlagsForDenom(denom));
    if (decoded.empty() || decoded.channels() != 3 || decoded.depth() != CV_8U) {
        return Result<cv::Mat>::failure(
            StitchErrorCode::IO_ERROR,
            "Failed to decode BGR8 image at " + path
        );
    }

    const double sx = static_cast<double>(decoded.cols) / static_cast<double>(fullW);
    const double sy = static_cast<double>(decoded.rows) / static_cast<double>(fullH);

    const int x0 = std::clamp(static_cast<int>(std::floor(clippedFull.x * sx)), 0, decoded.cols - 1);
    const int y0 = std::clamp(static_cast<int>(std::floor(clippedFull.y * sy)), 0, decoded.rows - 1);
    const int x1 = std::clamp(
        static_cast<int>(std::ceil((clippedFull.x + clippedFull.width) * sx)),
        x0 + 1,
        decoded.cols
    );
    const int y1 = std::clamp(
        static_cast<int>(std::ceil((clippedFull.y + clippedFull.height) * sy)),
        y0 + 1,
        decoded.rows
    );

    const cv::Rect decodedRoi(x0, y0, x1 - x0, y1 - y0);
    // Deep-copy only the small tile crop and drop the decoded frame buffer immediately.
    cv::Mat roi = decoded(decodedRoi).clone();
    decoded.release();

    const int dstW = std::max(1, static_cast<int>(std::llround(clippedFull.width * scale)));
    const int dstH = std::max(1, static_cast<int>(std::llround(clippedFull.height * scale)));
    if (roi.cols == dstW && roi.rows == dstH) {
        return Result<cv::Mat>::success(std::move(roi));
    }

    cv::Mat scaled;
    cv::resize(roi, scaled, cv::Size(dstW, dstH), 0.0, 0.0, cv::INTER_AREA);
    roi.release();
    return Result<cv::Mat>::success(std::move(scaled));
}

}  // namespace spherecam
