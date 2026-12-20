#include "spherecam/checkpoint.hpp"

#include <nlohmann/json.hpp>

#include <filesystem>
#include <string>
#include <utility>

namespace spherecam {

namespace {

constexpr uint64_t kFnvOffsetBasis = 14695981039346656037ULL;

void appendField(uint64_t& h, std::string_view tag, std::string_view val) {
    h = fnv1a64Append(h, tag);
    h = fnv1a64Append(h, "=");
    h = fnv1a64Append(h, val);
    h = fnv1a64Append(h, ";");
}

void appendInt(uint64_t& h, std::string_view tag, int64_t val) {
    appendField(h, tag, std::to_string(val));
}

}  // namespace

std::string stageIdToString(StageId stage) {
    switch (stage) {
        case StageId::PREFLIGHT: return "PREFLIGHT";
        case StageId::HDR_FUSE: return "HDR_FUSE";
        case StageId::FEATURES: return "FEATURES";
        case StageId::MATCHING: return "MATCHING";
        case StageId::ALIGNMENT: return "ALIGNMENT";
        case StageId::SEAMS: return "SEAMS";
        case StageId::BLEND: return "BLEND";
        case StageId::ENCODE: return "ENCODE";
        case StageId::FINALIZE: return "FINALIZE";
    }
    return "UNKNOWN";
}

std::array<std::string, kStageCount> computeStageKeys(const CheckpointInputs& inputs) {
    std::array<std::string, kStageCount> keys;

    // 0: PREFLIGHT depends on session, hdr flag, and the full frame list + dimensions + brackets.
    uint64_t hPreflight = kFnvOffsetBasis;
    appendField(hPreflight, "stage", "PREFLIGHT");
    appendField(hPreflight, "session", inputs.sessionId);
    appendInt(hPreflight, "hdr", inputs.hdrFusion ? 1 : 0);
    appendInt(hPreflight, "nFrames", static_cast<int64_t>(inputs.frames.size()));
    for (std::size_t i = 0; i < inputs.frames.size(); ++i) {
        const auto& f = inputs.frames[i];
        appendField(hPreflight, "file", f.file);
        appendInt(hPreflight, "w", f.width);
        appendInt(hPreflight, "h", f.height);
        appendInt(hPreflight, "expN", static_cast<int64_t>(f.exposureFiles.size()));
        for (const auto& expPath : f.exposureFiles) {
            appendField(hPreflight, "exp", expPath);
        }
    }
    keys[static_cast<std::size_t>(StageId::PREFLIGHT)] = toHex64(hPreflight);

    // 1: HDR_FUSE depends on PREFLIGHT + hdr flag + tiled Mertens constants.
    // Constants mirror hdr_fusion.hpp (kHdrTileCorePx=1024, kHdrTileMarginPx=192, kHdrMertensLevels=6).
    constexpr int64_t kCkptHdrTileCorePx = 1024;
    constexpr int64_t kCkptHdrTileMarginPx = 192;
    constexpr int64_t kCkptHdrMertensLevels = 6;
    constexpr int64_t kCkptHdrJpegQuality = 95;
    uint64_t hHdr = kFnvOffsetBasis;
    appendField(hHdr, "stage", "HDR_FUSE");
    appendField(hHdr, "prev", keys[static_cast<std::size_t>(StageId::PREFLIGHT)]);
    appendInt(hHdr, "hdr", inputs.hdrFusion ? 1 : 0);
    appendInt(hHdr, "hdrTileCore", kCkptHdrTileCorePx);
    appendInt(hHdr, "hdrTileMargin", kCkptHdrTileMarginPx);
    appendInt(hHdr, "hdrLevels", kCkptHdrMertensLevels);
    appendInt(hHdr, "hdrQuality", kCkptHdrJpegQuality);
    keys[static_cast<std::size_t>(StageId::HDR_FUSE)] = toHex64(hHdr);

    // 2: FEATURES depends on HDR_FUSE + featureType (SIFT vs AKAZE).
    uint64_t hFeatures = kFnvOffsetBasis;
    appendField(hFeatures, "stage", "FEATURES");
    appendField(hFeatures, "prev", keys[static_cast<std::size_t>(StageId::HDR_FUSE)]);
    appendField(hFeatures, "featureType", inputs.featureType);
    keys[static_cast<std::size_t>(StageId::FEATURES)] = toHex64(hFeatures);

    // 3: MATCHING depends on FEATURES.
    uint64_t hMatching = kFnvOffsetBasis;
    appendField(hMatching, "stage", "MATCHING");
    appendField(hMatching, "prev", keys[static_cast<std::size_t>(StageId::FEATURES)]);
    keys[static_cast<std::size_t>(StageId::MATCHING)] = toHex64(hMatching);

    // 4: ALIGNMENT depends on MATCHING (independent of degradeLevel/canvas/bands/seams).
    uint64_t hAlignment = kFnvOffsetBasis;
    appendField(hAlignment, "stage", "ALIGNMENT");
    appendField(hAlignment, "prev", keys[static_cast<std::size_t>(StageId::MATCHING)]);
    keys[static_cast<std::size_t>(StageId::ALIGNMENT)] = toHex64(hAlignment);

    // 5: SEAMS depends on ALIGNMENT + canvasWidth + seamFinder.
    uint64_t hSeams = kFnvOffsetBasis;
    appendField(hSeams, "stage", "SEAMS");
    appendField(hSeams, "prev", keys[static_cast<std::size_t>(StageId::ALIGNMENT)]);
    appendInt(hSeams, "canvasW", inputs.canvasWidth);
    appendField(hSeams, "seamFinder", inputs.seamFinder);
    keys[static_cast<std::size_t>(StageId::SEAMS)] = toHex64(hSeams);

    // 6: BLEND depends on SEAMS + numBands + canvasWidth (+ gainsHash when provided).
    uint64_t hBlend = kFnvOffsetBasis;
    appendField(hBlend, "stage", "BLEND");
    appendField(hBlend, "prev", keys[static_cast<std::size_t>(StageId::SEAMS)]);
    appendInt(hBlend, "bands", inputs.numBands);
    appendInt(hBlend, "canvasW", inputs.canvasWidth);
    if (!inputs.gainsHash.empty()) {
        appendField(hBlend, "gainsHash", inputs.gainsHash);
    }
    keys[static_cast<std::size_t>(StageId::BLEND)] = toHex64(hBlend);

    // 7: ENCODE depends on BLEND + canvasWidth + jpegQuality.
    uint64_t hEncode = kFnvOffsetBasis;
    appendField(hEncode, "stage", "ENCODE");
    appendField(hEncode, "prev", keys[static_cast<std::size_t>(StageId::BLEND)]);
    appendInt(hEncode, "canvasW", inputs.canvasWidth);
    appendInt(hEncode, "jpegQuality", inputs.jpegQuality);
    keys[static_cast<std::size_t>(StageId::ENCODE)] = toHex64(hEncode);

    // 8: FINALIZE depends on ENCODE.
    uint64_t hFinalize = kFnvOffsetBasis;
    appendField(hFinalize, "stage", "FINALIZE");
    appendField(hFinalize, "prev", keys[static_cast<std::size_t>(StageId::ENCODE)]);
    keys[static_cast<std::size_t>(StageId::FINALIZE)] = toHex64(hFinalize);

    return keys;
}

std::string computeRequestHash(const CheckpointInputs& inputs) {
    const auto keys = computeStageKeys(inputs);
    return keys[static_cast<std::size_t>(StageId::FINALIZE)];
}

std::string CheckpointLedger::ledgerPath() const {
    return (std::filesystem::path(workDir_) / "stage.json").string();
}

Result<CheckpointLedger> CheckpointLedger::loadOrRecover(
    const std::string& workDir,
    const CheckpointInputs& inputs
) {
    CheckpointLedger ledger;
    ledger.workDir_ = workDir;
    ledger.canvasWidth_ = inputs.canvasWidth;
    ledger.numBands_ = inputs.numBands;
    ledger.jpegQuality_ = inputs.jpegQuality;
    ledger.expectedKeys_ = computeStageKeys(inputs);
    ledger.requestHash_ = ledger.expectedKeys_[static_cast<std::size_t>(StageId::FINALIZE)];
    for (std::size_t i = 0; i < kStageCount; ++i) {
        ledger.entries_[i] = StageEntry{false, ledger.expectedKeys_[i]};
    }

    const Status dirStatus = ensureDirectory(workDir);
    if (!dirStatus.ok) {
        return Result<CheckpointLedger>::failure(dirStatus.errorCode, dirStatus.errorMessage);
    }

    const std::string path = ledger.ledgerPath();
    std::error_code ec;
    if (!std::filesystem::exists(path, ec)) {
        return Result<CheckpointLedger>::success(std::move(ledger));
    }

    const Result<std::string> content = readFileString(path);
    bool corrupt = !content.ok;
    nlohmann::json root;
    if (!corrupt) {
        root = nlohmann::json::parse(content.value, nullptr, false);
        if (root.is_discarded() || !root.is_object() ||
            !root.contains("stages") || !root.at("stages").is_object()) {
            corrupt = true;
        }
    }

    if (!corrupt) {
        const auto& stagesObj = root.at("stages");
        for (std::size_t i = 0; i < kStageCount; ++i) {
            const std::string name = stageIdToString(static_cast<StageId>(i));
            if (!stagesObj.contains(name)) {
                continue;
            }
            const auto& val = stagesObj.at(name);
            if (!val.is_object() ||
                !val.contains("state") || !val.at("state").is_string() ||
                !val.contains("key") || !val.at("key").is_string()) {
                corrupt = true;
                break;
            }
            const std::string stateStr = val.at("state").get<std::string>();
            const std::string storedKey = val.at("key").get<std::string>();
            if (stateStr != "DONE" && stateStr != "PENDING") {
                corrupt = true;
                break;
            }
            if (stateStr == "DONE" && storedKey == ledger.expectedKeys_[i]) {
                ledger.entries_[i].done = true;
                ledger.entries_[i].key = storedKey;
            } else {
                ledger.entries_[i].done = false;
                ledger.entries_[i].key = ledger.expectedKeys_[i];
            }
        }
    }

    if (corrupt) {
        // Corrupt ledger: wipe scratch work/ directory cleanly and treat ledger as empty.
        removeDirectoryRecursive(workDir);
        const Status recreateStatus = ensureDirectory(workDir);
        if (!recreateStatus.ok) {
            return Result<CheckpointLedger>::failure(
                recreateStatus.errorCode,
                recreateStatus.errorMessage
            );
        }
        for (std::size_t i = 0; i < kStageCount; ++i) {
            ledger.entries_[i] = StageEntry{false, ledger.expectedKeys_[i]};
        }
        ledger.recoveredFromCorruption_ = true;
    }

    return Result<CheckpointLedger>::success(std::move(ledger));
}

bool CheckpointLedger::isDone(StageId stage) const noexcept {
    const auto idx = static_cast<std::size_t>(stage);
    if (idx >= kStageCount) {
        return false;
    }
    return entries_[idx].done && entries_[idx].key == expectedKeys_[idx];
}

const std::string& CheckpointLedger::stageKey(StageId stage) const noexcept {
    const auto idx = static_cast<std::size_t>(stage);
    return expectedKeys_[idx < kStageCount ? idx : 0];
}

void CheckpointLedger::updateBlendGainsHash(std::string_view gainsHash) {
    uint64_t hBlend = kFnvOffsetBasis;
    appendField(hBlend, "stage", "BLEND");
    appendField(hBlend, "prev", expectedKeys_[static_cast<std::size_t>(StageId::SEAMS)]);
    appendInt(hBlend, "bands", numBands_);
    appendInt(hBlend, "canvasW", canvasWidth_);
    if (!gainsHash.empty()) {
        appendField(hBlend, "gainsHash", gainsHash);
    }
    const std::string newBlendKey = toHex64(hBlend);

    uint64_t hEncode = kFnvOffsetBasis;
    appendField(hEncode, "stage", "ENCODE");
    appendField(hEncode, "prev", newBlendKey);
    appendInt(hEncode, "canvasW", canvasWidth_);
    appendInt(hEncode, "jpegQuality", jpegQuality_);
    const std::string newEncodeKey = toHex64(hEncode);

    uint64_t hFinalize = kFnvOffsetBasis;
    appendField(hFinalize, "stage", "FINALIZE");
    appendField(hFinalize, "prev", newEncodeKey);
    const std::string newFinalizeKey = toHex64(hFinalize);

    expectedKeys_[static_cast<std::size_t>(StageId::BLEND)] = newBlendKey;
    expectedKeys_[static_cast<std::size_t>(StageId::ENCODE)] = newEncodeKey;
    expectedKeys_[static_cast<std::size_t>(StageId::FINALIZE)] = newFinalizeKey;
    requestHash_ = newFinalizeKey;

    const std::size_t blendIdx = static_cast<std::size_t>(StageId::BLEND);
    if (entries_[blendIdx].key != newBlendKey) {
        for (std::size_t i = blendIdx; i < kStageCount; ++i) {
            entries_[i].done = false;
            entries_[i].key = expectedKeys_[i];
        }
    }
}

Status CheckpointLedger::markDone(StageId stage) {
    const auto idx = static_cast<std::size_t>(stage);
    if (idx >= kStageCount) {
        return Status::failure(StitchErrorCode::INVALID_REQUEST, "Invalid StageId");
    }
    entries_[idx].done = true;
    entries_[idx].key = expectedKeys_[idx];
    return save();
}

Status CheckpointLedger::invalidateFrom(StageId stage) {
    const auto startIdx = static_cast<std::size_t>(stage);
    if (startIdx >= kStageCount) {
        return Status::failure(StitchErrorCode::INVALID_REQUEST, "Invalid StageId");
    }
    for (std::size_t i = startIdx; i < kStageCount; ++i) {
        entries_[i].done = false;
        entries_[i].key = expectedKeys_[i];
    }
    return save();
}

Status CheckpointLedger::save() const {
    nlohmann::json stagesObj = nlohmann::json::object();
    for (std::size_t i = 0; i < kStageCount; ++i) {
        const std::string name = stageIdToString(static_cast<StageId>(i));
        stagesObj[name] = {
            {"state", entries_[i].done ? "DONE" : "PENDING"},
            {"key", entries_[i].key},
        };
    }

    const nlohmann::json root = {
        {"requestHash", requestHash_},
        {"stages", stagesObj},
    };
    return writeFileAtomic(ledgerPath(), root.dump(2));
}

}  // namespace spherecam
