#include "spherecam/log.hpp"

#include <mutex>
#include <utility>

#if defined(__ANDROID__)
#include <android/log.h>
#endif

namespace spherecam {
namespace {

constexpr const char* kAndroidLogTag = "SphereCamNative";

std::mutex gLogMutex;
LogSink gLogSink;

#if defined(__ANDROID__)
int toAndroidPriority(LogLevel level) {
    switch (level) {
        case LogLevel::Debug:
            return ANDROID_LOG_DEBUG;
        case LogLevel::Info:
            return ANDROID_LOG_INFO;
        case LogLevel::Warn:
            return ANDROID_LOG_WARN;
        case LogLevel::Error:
            return ANDROID_LOG_ERROR;
    }
    return ANDROID_LOG_INFO;
}
#endif

}  // namespace

void setLogSink(LogSink sink) {
    std::lock_guard<std::mutex> lock(gLogMutex);
    gLogSink = std::move(sink);
}

void clearLogSink() {
    std::lock_guard<std::mutex> lock(gLogMutex);
    gLogSink = nullptr;
}

void logMessage(LogLevel level, const std::string& message) {
    LogSink sinkCopy;
    {
        std::lock_guard<std::mutex> lock(gLogMutex);
        sinkCopy = gLogSink;
    }
    if (sinkCopy) {
        sinkCopy(level, message);
    }
#if defined(__ANDROID__)
    __android_log_write(toAndroidPriority(level), kAndroidLogTag, message.c_str());
#endif
}

ScopedLogSink::ScopedLogSink(LogSink sink) {
    setLogSink(std::move(sink));
}

ScopedLogSink::~ScopedLogSink() {
    clearLogSink();
}

}  // namespace spherecam
