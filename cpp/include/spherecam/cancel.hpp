#pragma once

namespace spherecam {

// Thread-safe global cancellation flag polled >= every 100 ms by native stages.
void requestCancel() noexcept;
void resetCancel() noexcept;
bool isCancelled() noexcept;

}  // namespace spherecam
