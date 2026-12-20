#include "spherecam/api.hpp"

#include <algorithm>
#include <cctype>
#include <cstdint>
#include <cstdio>
#include <sstream>
#include <string>

#include <jpeglib.h>
#include <nlohmann/json.hpp>
#include <opencv2/core.hpp>
#include <opencv2/core/version.hpp>
#include <opencv2/features2d.hpp>
#include <opencv2/photo.hpp>
#include <opencv2/stitching/detail/matchers.hpp>

#include "spherecam/log.hpp"
#include "spherecam/request.hpp"

#if defined(__unix__) || defined(__ANDROID__) || defined(__APPLE__)
#include <unistd.h>
#endif

namespace spherecam {
namespace {

// Fallback page size when POSIX sysconf(_SC_PAGESIZE) is unavailable.
constexpr int64_t kFallbackPageSizeBytes = 4096;

std::string toLowerAscii(std::string value) {
    std::transform(value.begin(), value.end(), value.begin(), [](unsigned char c) {
        return static_cast<char>(std::tolower(c));
    });
    return value;
}

bool detectNonFreeEnabled(const std::string& buildInfo) {
    std::istringstream stream(buildInfo);
    std::string line;
    while (std::getline(stream, line)) {
        const std::string lower = toLowerAscii(line);
        if (lower.find("non-free algorithms") != std::string::npos ||
            lower.find("opencv_enable_nonfree") != std::string::npos) {
            const auto colon = lower.find(':');
            const std::string value = colon != std::string::npos ? lower.substr(colon + 1) : lower;
            if (value.find("yes") != std::string::npos || value.find("on") != std::string::npos) {
                return true;
            }
        }
    }
    return false;
}

int64_t queryHostPageSize() {
#if defined(__unix__) || defined(__ANDROID__) || defined(__APPLE__)
    const long raw = sysconf(_SC_PAGESIZE);
    if (raw > 0) {
        return static_cast<int64_t>(raw);
    }
#endif
    return kFallbackPageSizeBytes;
}

}  // namespace

std::string nativeVersionString() {
    return std::string("spherecam-native ") + kEngineVersion +
           " (opencv " + CV_VERSION + ", libjpeg-turbo " + kLibJpegTurboVersion + ")";
}

std::string runSelfTestJson(const std::string& abiName) {
    // Exercise static libjpeg-turbo linkage so check_symbols.sh verifies hidden symbol hygiene.
    jpeg_error_mgr jerr{};
    jpeg_std_error(&jerr);

    const std::string buildInfo = cv::getBuildInformation();
    const bool nonfree = detectNonFreeEnabled(buildInfo);

    bool hasSift = false;
    try {
        auto sift = cv::SIFT::create();
        hasSift = !sift.empty();
    } catch (...) {
        hasSift = false;
    }

    bool hasAkaze = false;
    try {
        auto akaze = cv::AKAZE::create();
        hasAkaze = !akaze.empty();
    } catch (...) {
        hasAkaze = false;
    }

    bool hasMertens = false;
    try {
        auto mertens = cv::createMergeMertens();
        hasMertens = !mertens.empty();
    } catch (...) {
        hasMertens = false;
    }

    bool hasDetailStitching = false;
    try {
        cv::detail::BestOf2NearestMatcher matcher;
        (void)matcher;
        hasDetailStitching = true;
    } catch (...) {
        hasDetailStitching = false;
    }

    nlohmann::json result;
    result["abi"] = abiName;
    result["opencv"] = CV_VERSION;
    result["nonfree"] = nonfree;
    result["hasSift"] = hasSift;
    result["hasAkaze"] = hasAkaze;
    result["hasMertens"] = hasMertens;
    result["hasDetailStitching"] = hasDetailStitching;
    result["jpegTurbo"] = kLibJpegTurboVersion;
    result["pageSize"] = queryHostPageSize();
    return result.dump();
}

StitchErrorCode runStitchPipeline(const std::string& requestJson) {
    const Result<StitchRequest> parsed = parseRequest(requestJson);
    if (!parsed.ok) {
        logMessage(LogLevel::Error, parsed.errorMessage);
        return parsed.errorCode;
    }
    logMessage(LogLevel::Info, "pipeline not built yet");
    return StitchErrorCode::INTERNAL_ERROR;
}

}  // namespace spherecam
