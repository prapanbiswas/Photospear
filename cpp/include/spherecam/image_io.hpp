#pragma once

#include <opencv2/core.hpp>

#include <cstddef>
#include <cstdint>
#include <mutex>
#include <string>
#include <unordered_map>

#include "spherecam/util.hpp"

namespace spherecam {

struct LoadedImage {
    cv::Mat bgr8;
    double scale = 1.0;
    int32_t fullWidth = 0;
    int32_t fullHeight = 0;
};

struct AllocatorStats {
    std::size_t liveBytes = 0;
    std::size_t peakBytes = 0;
    std::size_t liveBuffers = 0;
    std::size_t peakBuffers = 0;
    std::size_t totalAllocations = 0;
};

// Thread-safe cv::MatAllocator wrapper around cv::Mat::getStdAllocator() that tracks live and peak
// matrix buffer counts/bytes to verify the one-live-decoded-image memory invariant.
class CountingMatAllocator final : public cv::MatAllocator {
public:
    explicit CountingMatAllocator(const cv::MatAllocator* base = nullptr);

    cv::UMatData* allocate(
        int dims,
        const int* sizes,
        int type,
        void* data,
        size_t* step,
        cv::AccessFlag flags,
        cv::UMatUsageFlags usageFlags
    ) const override;

    bool allocate(
        cv::UMatData* data,
        cv::AccessFlag accessflags,
        cv::UMatUsageFlags usageFlags
    ) const override;

    void deallocate(cv::UMatData* data) const override;

    AllocatorStats stats() const;
    void resetPeaks();

private:
    const cv::MatAllocator* base_;
    mutable std::mutex mutex_;
    mutable std::unordered_map<const cv::UMatData*, std::size_t> activeSizes_;
    mutable AllocatorStats stats_;
};

// RAII guard installing a CountingMatAllocator as cv::Mat::getDefaultAllocator().
// Any cv::Mat tracked by alloc must be destroyed before alloc itself goes out of scope.
class ScopedMatAllocator {
public:
    explicit ScopedMatAllocator(CountingMatAllocator& alloc);
    ~ScopedMatAllocator();

    ScopedMatAllocator(const ScopedMatAllocator&) = delete;
    ScopedMatAllocator& operator=(const ScopedMatAllocator&) = delete;

private:
    cv::MatAllocator* previous_;
};

// Chooses the largest JPEG IDCT downscale denominator in {8, 4, 2, 1} such that 1/denom >= linearScale.
int32_t chooseJpegReduceDenominator(double linearScale) noexcept;

// Decodes a BGR8 working image near targetMegapixels using IMREAD_IGNORE_ORIENTATION paired with
// IMREAD_REDUCED_COLOR_{2,4,8} based on jpegSize(), then resizes with INTER_AREA and releases the
// intermediate decode buffer immediately so at most one work image remains live.
Result<LoadedImage> loadForWork(const std::string& path, double targetMegapixels);

// Decodes a BGR8 crop covering rectInFullRes at optional output scale (default 1.0).
// Uses reduced JPEG decoding whenever scale <= 0.5 and releases the decoded frame immediately
// after cloning the cropped region so only the tile crop remains live.
Result<cv::Mat> loadCrop(
    const std::string& path,
    const cv::Rect& rectInFullRes,
    double scale = 1.0
);

}  // namespace spherecam
