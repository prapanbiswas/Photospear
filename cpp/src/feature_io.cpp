#include "spherecam/feature_io.hpp"

#include <cmath>
#include <cstdio>
#include <cstring>
#include <filesystem>
#include <limits>
#include <string_view>
#include <type_traits>

namespace spherecam {
namespace {

// FourCC magic identifiers ("SPHF" and "SPHM" in little-endian byte order) for SphereCam binary cache files.
constexpr uint32_t kFeatMagic = 0x46485053u;
constexpr uint32_t kMatchesMagic = 0x4D485053u;

// On-disk binary format versions for forward compatibility checks.
constexpr uint32_t kFeatFormatVersion = 1u;
constexpr uint32_t kMatchesFormatVersion = 1u;

// Upper sanity limits preventing malformed headers from triggering huge allocations.
constexpr uint32_t kMaxSerializedKeypoints = 200000u;
constexpr int32_t kMaxDescriptorCols = 4096;
constexpr int32_t kMaxFrameCount = 4096;
constexpr uint32_t kMaxPairMatches = 200000u;

// Fixed header byte counts matching exact serialized field layouts below.
constexpr std::size_t kFeatHeaderBytes = 44;
constexpr std::size_t kKeypointRecordBytes = 24;
constexpr std::size_t kMatchesHeaderBytes = 16;

// Homography matrix row/col count (3x3 CV_64F).
constexpr int32_t kHomographyDim = 3;
constexpr std::size_t kHomographyCount = 9;

// OpenCV Mat descriptor element size lookup for supported descriptor types (CV_8U, CV_32F).
std::size_t descriptorElemSize(int32_t matType) noexcept {
    if (matType == CV_8U || matType == CV_8UC1) {
        return sizeof(uint8_t);
    }
    if (matType == CV_32F || matType == CV_32FC1) {
        return sizeof(float);
    }
    return 0;
}

template <typename T>
void appendPod(std::string& out, const T& val) {
    static_assert(std::is_trivially_copyable_v<T>, "POD serialization requires trivially copyable type");
    out.append(reinterpret_cast<const char*>(&val), sizeof(T));
}

template <typename T>
bool readPod(const std::string& buf, std::size_t& offset, T& outVal) {
    static_assert(std::is_trivially_copyable_v<T>, "POD deserialization requires trivially copyable type");
    if (offset > buf.size() || buf.size() - offset < sizeof(T)) {
        return false;
    }
    std::memcpy(&outVal, buf.data() + offset, sizeof(T));
    offset += sizeof(T);
    return true;
}

bool parseFeatHeaderFields(
    const std::string& bytes,
    FrameFeatureHeader& outHeader,
    std::size_t& outOffset
) {
    if (bytes.size() < kFeatHeaderBytes) {
        return false;
    }

    std::size_t off = 0;
    uint32_t magic = 0;
    uint32_t version = 0;
    int32_t frameId = 0;
    int32_t workW = 0;
    int32_t workH = 0;
    double scaleToFull = 0.0;
    uint8_t featurelessByte = 0;
    uint8_t reserved0 = 0;
    uint8_t reserved1 = 0;
    uint8_t reserved2 = 0;
    uint32_t kpCount = 0;
    int32_t descType = 0;
    int32_t descCols = 0;

    if (!readPod(bytes, off, magic) ||
        !readPod(bytes, off, version) ||
        !readPod(bytes, off, frameId) ||
        !readPod(bytes, off, workW) ||
        !readPod(bytes, off, workH) ||
        !readPod(bytes, off, scaleToFull) ||
        !readPod(bytes, off, featurelessByte) ||
        !readPod(bytes, off, reserved0) ||
        !readPod(bytes, off, reserved1) ||
        !readPod(bytes, off, reserved2) ||
        !readPod(bytes, off, kpCount) ||
        !readPod(bytes, off, descType) ||
        !readPod(bytes, off, descCols)) {
        return false;
    }

    (void)reserved0;
    (void)reserved1;
    (void)reserved2;

    if (magic != kFeatMagic || version != kFeatFormatVersion) {
        return false;
    }
    if (frameId < 0 || workW < 0 || workH < 0 || !std::isfinite(scaleToFull) || scaleToFull <= 0.0) {
        return false;
    }
    if (kpCount > kMaxSerializedKeypoints || descCols < 0 || descCols > kMaxDescriptorCols) {
        return false;
    }
    const std::size_t elemSize = descriptorElemSize(descType);
    if (elemSize == 0) {
        return false;
    }
    if (kpCount > 0 && descCols == 0) {
        return false;
    }

    const uint64_t kpBytes = static_cast<uint64_t>(kpCount) * kKeypointRecordBytes;
    const uint64_t descBytes = static_cast<uint64_t>(kpCount) *
                               static_cast<uint64_t>(descCols) *
                               static_cast<uint64_t>(elemSize);
    const uint64_t expectedTotal = static_cast<uint64_t>(off) + kpBytes + descBytes;
    if (expectedTotal != static_cast<uint64_t>(bytes.size())) {
        return false;
    }

    outHeader.frameId = frameId;
    outHeader.workWidth = workW;
    outHeader.workHeight = workH;
    outHeader.scaleToFull = scaleToFull;
    outHeader.featureless = (featurelessByte != 0);
    outHeader.keypointCount = kpCount;
    outHeader.descriptorType = descType;
    outHeader.descriptorCols = descCols;
    outOffset = off;
    return true;
}

}  // namespace

std::string featureFilePath(const std::string& workDir, int32_t frameId) {
    char nameBuf[32];
    std::snprintf(nameBuf, sizeof(nameBuf), "f%03d.feat", frameId);
    return (std::filesystem::path(workDir) / "features" / nameBuf).string();
}

std::string matchesFilePath(const std::string& workDir) {
    return (std::filesystem::path(workDir) / "matches.bin").string();
}

Status saveFeatures(const std::string& path, const FrameFeatureData& data) {
    if (path.empty()) {
        return Status::failure(StitchErrorCode::INVALID_REQUEST, "Feature output path is empty");
    }
    if (data.frameId < 0 || data.workWidth < 0 || data.workHeight < 0 ||
        !std::isfinite(data.scaleToFull) || data.scaleToFull <= 0.0) {
        return Status::failure(StitchErrorCode::INVALID_REQUEST, "Invalid feature header metadata");
    }
    if (data.keypoints.size() > kMaxSerializedKeypoints) {
        return Status::failure(StitchErrorCode::INVALID_REQUEST, "Keypoint count exceeds limit");
    }

    const int32_t kpCountInt = static_cast<int32_t>(data.keypoints.size());
    int32_t descType = data.descriptorType;
    int32_t descCols = data.descriptorCols;
    cv::Mat descContinuous;

    if (!data.descriptors.empty()) {
        if (data.descriptors.rows != kpCountInt) {
            return Status::failure(
                StitchErrorCode::INVALID_REQUEST,
                "Descriptor row count does not match keypoint count"
            );
        }
        descType = data.descriptors.type();
        descCols = data.descriptors.cols;
        descContinuous = data.descriptors.isContinuous() ? data.descriptors : data.descriptors.clone();
    } else if (!data.keypoints.empty()) {
        return Status::failure(
            StitchErrorCode::INVALID_REQUEST,
            "Descriptors matrix is empty despite non-empty keypoints"
        );
    }

    const std::size_t elemSize = descriptorElemSize(descType);
    if (elemSize == 0 || descCols < 0 || descCols > kMaxDescriptorCols) {
        return Status::failure(
            StitchErrorCode::INVALID_REQUEST,
            "Unsupported feature descriptor type or column count"
        );
    }

    const uint32_t kpCount = static_cast<uint32_t>(data.keypoints.size());
    const std::size_t totalBytes =
        kFeatHeaderBytes +
        static_cast<std::size_t>(kpCount) * kKeypointRecordBytes +
        static_cast<std::size_t>(kpCount) * static_cast<std::size_t>(descCols) * elemSize;

    std::string out;
    out.reserve(totalBytes);

    appendPod(out, kFeatMagic);
    appendPod(out, kFeatFormatVersion);
    appendPod(out, data.frameId);
    appendPod(out, data.workWidth);
    appendPod(out, data.workHeight);
    appendPod(out, data.scaleToFull);
    const uint8_t featurelessByte = data.featureless ? 1u : 0u;
    const uint8_t zero = 0u;
    appendPod(out, featurelessByte);
    appendPod(out, zero);
    appendPod(out, zero);
    appendPod(out, zero);
    appendPod(out, kpCount);
    appendPod(out, descType);
    appendPod(out, descCols);

    for (const cv::KeyPoint& kp : data.keypoints) {
        appendPod(out, kp.pt.x);
        appendPod(out, kp.pt.y);
        appendPod(out, kp.size);
        appendPod(out, kp.angle);
        appendPod(out, kp.response);
        const int32_t octave = static_cast<int32_t>(kp.octave);
        appendPod(out, octave);
    }

    if (kpCount > 0) {
        const std::size_t descByteCount =
            static_cast<std::size_t>(kpCount) * static_cast<std::size_t>(descCols) * elemSize;
        out.append(reinterpret_cast<const char*>(descContinuous.data), descByteCount);
    }

    return writeFileAtomic(path, std::string_view(out.data(), out.size()));
}

Result<FrameFeatureHeader> loadFeatureHeader(const std::string& path) {
    const Result<std::string> raw = readFileString(path);
    if (!raw.ok) {
        return Result<FrameFeatureHeader>::failure(raw.errorCode, raw.errorMessage);
    }

    FrameFeatureHeader header;
    std::size_t offset = 0;
    if (!parseFeatHeaderFields(raw.value, header, offset)) {
        return Result<FrameFeatureHeader>::failure(
            StitchErrorCode::IO_ERROR,
            "Corrupt or invalid .feat header: " + path
        );
    }
    return Result<FrameFeatureHeader>::success(header);
}

Result<FrameFeatureData> loadFeatures(const std::string& path) {
    const Result<std::string> raw = readFileString(path);
    if (!raw.ok) {
        return Result<FrameFeatureData>::failure(raw.errorCode, raw.errorMessage);
    }

    const std::string& bytes = raw.value;
    FrameFeatureHeader header;
    std::size_t off = 0;
    if (!parseFeatHeaderFields(bytes, header, off)) {
        return Result<FrameFeatureData>::failure(
            StitchErrorCode::IO_ERROR,
            "Corrupt or invalid .feat file: " + path
        );
    }

    FrameFeatureData data;
    data.frameId = header.frameId;
    data.workWidth = header.workWidth;
    data.workHeight = header.workHeight;
    data.scaleToFull = header.scaleToFull;
    data.featureless = header.featureless;
    data.descriptorType = header.descriptorType;
    data.descriptorCols = header.descriptorCols;

    data.keypoints.resize(header.keypointCount);
    for (uint32_t i = 0; i < header.keypointCount; ++i) {
        float x = 0.0f;
        float y = 0.0f;
        float size = 0.0f;
        float angle = 0.0f;
        float response = 0.0f;
        int32_t octave = 0;
        if (!readPod(bytes, off, x) ||
            !readPod(bytes, off, y) ||
            !readPod(bytes, off, size) ||
            !readPod(bytes, off, angle) ||
            !readPod(bytes, off, response) ||
            !readPod(bytes, off, octave)) {
            return Result<FrameFeatureData>::failure(
                StitchErrorCode::IO_ERROR,
                "Truncated keypoint payload in: " + path
            );
        }
        data.keypoints[i] = cv::KeyPoint(x, y, size, angle, response, octave, -1);
    }

    if (header.keypointCount > 0 && header.descriptorCols > 0) {
        const std::size_t elemSize = descriptorElemSize(header.descriptorType);
        const std::size_t descBytes = static_cast<std::size_t>(header.keypointCount) *
                                      static_cast<std::size_t>(header.descriptorCols) * elemSize;
        if (bytes.size() - off != descBytes) {
            return Result<FrameFeatureData>::failure(
                StitchErrorCode::IO_ERROR,
                "Descriptor byte length mismatch in: " + path
            );
        }
        data.descriptors.create(
            static_cast<int>(header.keypointCount),
            header.descriptorCols,
            header.descriptorType
        );
        std::memcpy(data.descriptors.data, bytes.data() + off, descBytes);
    }

    return Result<FrameFeatureData>::success(std::move(data));
}

Status saveMatches(
    const std::string& path,
    int32_t numFrames,
    const std::vector<cv::detail::MatchesInfo>& pairwiseMatches
) {
    if (path.empty()) {
        return Status::failure(StitchErrorCode::INVALID_REQUEST, "Matches output path is empty");
    }
    if (numFrames < 0 || numFrames > kMaxFrameCount) {
        return Status::failure(StitchErrorCode::INVALID_REQUEST, "Invalid frame count for matches.bin");
    }
    const std::size_t expectedSize =
        static_cast<std::size_t>(numFrames) * static_cast<std::size_t>(numFrames);
    if (pairwiseMatches.size() != expectedSize) {
        return Status::failure(
            StitchErrorCode::INVALID_REQUEST,
            "pairwiseMatches size must equal numFrames * numFrames"
        );
    }

    std::vector<std::size_t> activeIndices;
    activeIndices.reserve(expectedSize);
    for (std::size_t idx = 0; idx < pairwiseMatches.size(); ++idx) {
        const auto& m = pairwiseMatches[idx];
        if (!m.matches.empty() || !m.H.empty()) {
            activeIndices.push_back(idx);
        }
    }

    std::string out;
    out.reserve(kMatchesHeaderBytes + activeIndices.size() * 256);
    appendPod(out, kMatchesMagic);
    appendPod(out, kMatchesFormatVersion);
    appendPod(out, numFrames);
    const uint32_t entryCount = static_cast<uint32_t>(activeIndices.size());
    appendPod(out, entryCount);

    for (std::size_t idx : activeIndices) {
        const cv::detail::MatchesInfo& info = pairwiseMatches[idx];
        if (info.src_img_idx < 0 || info.src_img_idx >= numFrames ||
            info.dst_img_idx < 0 || info.dst_img_idx >= numFrames) {
            return Status::failure(
                StitchErrorCode::INVALID_REQUEST,
                "MatchesInfo has out-of-range src_img_idx or dst_img_idx"
            );
        }
        if (info.matches.size() > kMaxPairMatches) {
            return Status::failure(StitchErrorCode::INVALID_REQUEST, "Too many matches in pair");
        }
        if (!info.inliers_mask.empty() && info.inliers_mask.size() != info.matches.size()) {
            return Status::failure(
                StitchErrorCode::INVALID_REQUEST,
                "MatchesInfo inliers_mask size does not match matches size"
            );
        }

        const int32_t srcIdx = info.src_img_idx;
        const int32_t dstIdx = info.dst_img_idx;
        const int32_t numInliers = info.num_inliers;
        const double confidence = info.confidence;
        appendPod(out, srcIdx);
        appendPod(out, dstIdx);
        appendPod(out, numInliers);
        appendPod(out, confidence);

        const uint8_t hasH = (!info.H.empty()) ? 1u : 0u;
        const uint8_t zero = 0u;
        appendPod(out, hasH);
        appendPod(out, zero);
        appendPod(out, zero);
        appendPod(out, zero);
        if (hasH != 0u) {
            if (info.H.rows != kHomographyDim || info.H.cols != kHomographyDim) {
                return Status::failure(
                    StitchErrorCode::INVALID_REQUEST,
                    "MatchesInfo homography H must be 3x3"
                );
            }
            cv::Mat h64;
            info.H.convertTo(h64, CV_64F);
            for (int r = 0; r < kHomographyDim; ++r) {
                for (int c = 0; c < kHomographyDim; ++c) {
                    const double val = h64.at<double>(r, c);
                    appendPod(out, val);
                }
            }
        }

        const uint32_t matchCount = static_cast<uint32_t>(info.matches.size());
        const uint32_t maskCount = static_cast<uint32_t>(info.inliers_mask.size());
        appendPod(out, matchCount);
        appendPod(out, maskCount);

        for (const cv::DMatch& dm : info.matches) {
            const int32_t q = dm.queryIdx;
            const int32_t t = dm.trainIdx;
            const int32_t img = dm.imgIdx;
            const float d = dm.distance;
            appendPod(out, q);
            appendPod(out, t);
            appendPod(out, img);
            appendPod(out, d);
        }
        if (maskCount > 0) {
            out.append(reinterpret_cast<const char*>(info.inliers_mask.data()), maskCount);
        }
    }

    return writeFileAtomic(path, std::string_view(out.data(), out.size()));
}

Result<MatchesFileData> loadMatches(const std::string& path) {
    const Result<std::string> raw = readFileString(path);
    if (!raw.ok) {
        return Result<MatchesFileData>::failure(raw.errorCode, raw.errorMessage);
    }
    const std::string& bytes = raw.value;
    if (bytes.size() < kMatchesHeaderBytes) {
        return Result<MatchesFileData>::failure(
            StitchErrorCode::IO_ERROR,
            "Truncated matches.bin header: " + path
        );
    }

    std::size_t off = 0;
    uint32_t magic = 0;
    uint32_t version = 0;
    int32_t numFrames = 0;
    uint32_t entryCount = 0;
    if (!readPod(bytes, off, magic) ||
        !readPod(bytes, off, version) ||
        !readPod(bytes, off, numFrames) ||
        !readPod(bytes, off, entryCount)) {
        return Result<MatchesFileData>::failure(
            StitchErrorCode::IO_ERROR,
            "Failed reading matches.bin header: " + path
        );
    }
    if (magic != kMatchesMagic || version != kMatchesFormatVersion ||
        numFrames < 0 || numFrames > kMaxFrameCount ||
        static_cast<uint64_t>(entryCount) >
            static_cast<uint64_t>(numFrames) * static_cast<uint64_t>(numFrames)) {
        return Result<MatchesFileData>::failure(
            StitchErrorCode::IO_ERROR,
            "Corrupt or incompatible matches.bin header: " + path
        );
    }

    MatchesFileData result;
    result.numFrames = numFrames;
    result.pairwiseMatches.resize(
        static_cast<std::size_t>(numFrames) * static_cast<std::size_t>(numFrames)
    );

    for (uint32_t e = 0; e < entryCount; ++e) {
        int32_t srcIdx = 0;
        int32_t dstIdx = 0;
        int32_t numInliers = 0;
        double confidence = 0.0;
        uint8_t hasH = 0;
        uint8_t z0 = 0;
        uint8_t z1 = 0;
        uint8_t z2 = 0;

        if (!readPod(bytes, off, srcIdx) ||
            !readPod(bytes, off, dstIdx) ||
            !readPod(bytes, off, numInliers) ||
            !readPod(bytes, off, confidence) ||
            !readPod(bytes, off, hasH) ||
            !readPod(bytes, off, z0) ||
            !readPod(bytes, off, z1) ||
            !readPod(bytes, off, z2)) {
            return Result<MatchesFileData>::failure(
                StitchErrorCode::IO_ERROR,
                "Truncated pair entry in matches.bin: " + path
            );
        }
        (void)z0;
        (void)z1;
        (void)z2;

        if (srcIdx < 0 || srcIdx >= numFrames || dstIdx < 0 || dstIdx >= numFrames) {
            return Result<MatchesFileData>::failure(
                StitchErrorCode::IO_ERROR,
                "Out-of-range frame index in matches.bin: " + path
            );
        }

        cv::detail::MatchesInfo info;
        info.src_img_idx = srcIdx;
        info.dst_img_idx = dstIdx;
        info.num_inliers = numInliers;
        info.confidence = confidence;

        if (hasH != 0u) {
            info.H.create(kHomographyDim, kHomographyDim, CV_64F);
            for (std::size_t k = 0; k < kHomographyCount; ++k) {
                double v = 0.0;
                if (!readPod(bytes, off, v)) {
                    return Result<MatchesFileData>::failure(
                        StitchErrorCode::IO_ERROR,
                        "Truncated H matrix in matches.bin: " + path
                    );
                }
                info.H.at<double>(static_cast<int>(k / kHomographyDim), static_cast<int>(k % kHomographyDim)) = v;
            }
        }

        uint32_t matchCount = 0;
        uint32_t maskCount = 0;
        if (!readPod(bytes, off, matchCount) || !readPod(bytes, off, maskCount)) {
            return Result<MatchesFileData>::failure(
                StitchErrorCode::IO_ERROR,
                "Truncated match count in matches.bin: " + path
            );
        }
        if (matchCount > kMaxPairMatches || (maskCount != 0u && maskCount != matchCount)) {
            return Result<MatchesFileData>::failure(
                StitchErrorCode::IO_ERROR,
                "Invalid match/mask count in matches.bin: " + path
            );
        }

        info.matches.resize(matchCount);
        for (uint32_t m = 0; m < matchCount; ++m) {
            int32_t q = 0;
            int32_t t = 0;
            int32_t img = 0;
            float d = 0.0f;
            if (!readPod(bytes, off, q) ||
                !readPod(bytes, off, t) ||
                !readPod(bytes, off, img) ||
                !readPod(bytes, off, d)) {
                return Result<MatchesFileData>::failure(
                    StitchErrorCode::IO_ERROR,
                    "Truncated DMatch payload in matches.bin: " + path
                );
            }
            info.matches[m] = cv::DMatch(q, t, img, d);
        }

        if (maskCount > 0) {
            if (bytes.size() - off < maskCount) {
                return Result<MatchesFileData>::failure(
                    StitchErrorCode::IO_ERROR,
                    "Truncated inliers_mask in matches.bin: " + path
                );
            }
            info.inliers_mask.resize(maskCount);
            std::memcpy(info.inliers_mask.data(), bytes.data() + off, maskCount);
            off += maskCount;
        }

        const std::size_t slot =
            static_cast<std::size_t>(srcIdx) * static_cast<std::size_t>(numFrames) +
            static_cast<std::size_t>(dstIdx);
        result.pairwiseMatches[slot] = std::move(info);
    }

    if (off != bytes.size()) {
        return Result<MatchesFileData>::failure(
            StitchErrorCode::IO_ERROR,
            "Trailing unexpected bytes in matches.bin: " + path
        );
    }

    return Result<MatchesFileData>::success(std::move(result));
}

}  // namespace spherecam
