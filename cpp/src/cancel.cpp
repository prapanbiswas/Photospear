#include "spherecam/cancel.hpp"

#include <atomic>

namespace spherecam {
namespace {

// Global cancellation signal polled >= every 100 ms by active native stages (CONTRACT `jni_api`).
std::atomic<bool> gCancelRequested{false};

}  // namespace

void requestCancel() noexcept {
    gCancelRequested.store(true, std::memory_order_release);
}

void resetCancel() noexcept {
    gCancelRequested.store(false, std::memory_order_release);
}

bool isCancelled() noexcept {
    return gCancelRequested.load(std::memory_order_acquire);
}

}  // namespace spherecam
