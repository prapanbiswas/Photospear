#pragma once

#include <cstdint>
#include <string>

namespace spherecam {

// Error codes shared symmetrically with Kotlin StitchErrorCode (CONTRACT `jni_api`).
enum class StitchErrorCode : int32_t {
    OK = 0,
    CANCELLED = 1,
    INVALID_REQUEST = 2,
    IO_ERROR = 3,
    NO_SPACE = 4,
    BUDGET_INFEASIBLE = 5,
    ALIGNMENT_FAILED = 6,
    OUT_OF_MEMORY = 7,
    INTERNAL_ERROR = 8,
};

// Native engine version string matching CONTRACT `jni_api`.
inline constexpr const char* kEngineVersion = "1.0.0";

// Pinned libjpeg-turbo version built from third_party source (CONTRACT `versions`).
inline constexpr const char* kLibJpegTurboVersion = "3.2.0";

// Human-readable version banner returned by nativeVersion().
std::string nativeVersionString();

// JSON capability report returned by nativeSelfTest() and `stitch_cli --selftest`.
std::string runSelfTestJson(const std::string& abiName);

// Entry point for native stitching. Step 15 validates the request and returns
// INTERNAL_ERROR (8) with "pipeline not built yet"; algorithm stages arrive in steps 16-22.
StitchErrorCode runStitchPipeline(const std::string& requestJson);

}  // namespace spherecam
