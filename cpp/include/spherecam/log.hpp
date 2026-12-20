#pragma once

#include <cstdint>
#include <functional>
#include <string>

namespace spherecam {

// Severity levels matching CONTRACT `jni_api`: 0=DEBUG, 1=INFO, 2=WARN, 3=ERROR.
enum class LogLevel : int32_t {
    Debug = 0,
    Info = 1,
    Warn = 2,
    Error = 3,
};

using LogSink = std::function<void(LogLevel, const std::string&)>;

void setLogSink(LogSink sink);
void clearLogSink();
void logMessage(LogLevel level, const std::string& message);

// RAII guard that installs a temporary log sink and clears it on scope exit.
class ScopedLogSink {
public:
    explicit ScopedLogSink(LogSink sink);
    ~ScopedLogSink();

    ScopedLogSink(const ScopedLogSink&) = delete;
    ScopedLogSink& operator=(const ScopedLogSink&) = delete;
};

}  // namespace spherecam
