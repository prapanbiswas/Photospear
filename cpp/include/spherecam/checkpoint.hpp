#pragma once

#include <array>
#include <cstdint>
#include <string>
#include <vector>

#include "spherecam/progress.hpp"
#include "spherecam/util.hpp"

namespace spherecam {

struct CheckpointFrameInput {
    std::string file;
    int32_t width = 0;
    int32_t height = 0;
    std::vector<std::string> exposureFiles;
};

struct CheckpointInputs {
    std::string sessionId;
    std::vector<CheckpointFrameInput> frames;
    std::string featureType;
    int32_t canvasWidth = 0;
    int32_t jpegQuality = 95;
    std::string seamFinder;
    int32_t numBands = 5;
    bool hdrFusion = false;
    std::string gainsHash;
};

struct StageEntry {
    bool done = false;
    std::string key;
};

std::string stageIdToString(StageId stage);

// Pure deterministic FNV-1a 64 hex keys per stage (depends strictly on upstream + stage inputs).
std::array<std::string, kStageCount> computeStageKeys(const CheckpointInputs& inputs);
std::string computeRequestHash(const CheckpointInputs& inputs);

// Checkpoint ledger persisted atomically at <workDir>/stage.json.
// If stage.json is corrupt or unreadable as valid JSON schema, wipes workDir and starts empty.
class CheckpointLedger {
public:
    static Result<CheckpointLedger> loadOrRecover(
        const std::string& workDir,
        const CheckpointInputs& inputs
    );

    bool isDone(StageId stage) const noexcept;
    const std::string& stageKey(StageId stage) const noexcept;
    const std::string& requestHash() const noexcept { return requestHash_; }
    bool wasRecoveredFromCorruption() const noexcept { return recoveredFromCorruption_; }

    // Incorporates gains.bin hash into BLEND (and downstream ENCODE/FINALIZE) expected keys.
    // If stored BLEND key differs, marks BLEND..FINALIZE pending without touching earlier stages.
    void updateBlendGainsHash(std::string_view gainsHash);

    Status markDone(StageId stage);
    Status invalidateFrom(StageId stage);
    Status save() const;

    std::string ledgerPath() const;

private:
    std::string workDir_;
    std::string requestHash_;
    std::array<std::string, kStageCount> expectedKeys_;
    std::array<StageEntry, kStageCount> entries_;
    int32_t canvasWidth_ = 0;
    int32_t numBands_ = 5;
    int32_t jpegQuality_ = 95;
    bool recoveredFromCorruption_ = false;
};

}  // namespace spherecam
