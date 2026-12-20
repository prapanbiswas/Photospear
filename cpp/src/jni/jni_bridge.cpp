#include <jni.h>

#include <atomic>
#include <exception>
#include <mutex>
#include <string>

#include <opencv2/core.hpp>

#include "spherecam/api.hpp"
#include "spherecam/cancel.hpp"
#include "spherecam/log.hpp"
#include "spherecam/pipeline.hpp"
#include "spherecam/request.hpp"

namespace {

constexpr const char* kNativeStitcherClass = "app/spherecam/stitcher/NativeStitcher";
constexpr const char* kProgressListenerClass = "app/spherecam/stitcher/NativeProgressListener";

std::atomic<JavaVM*> gJavaVm{nullptr};
jmethodID gOnProgressMethod = nullptr;
jmethodID gOnLogMethod = nullptr;

// Enforces single active nativeStitch call per CONTRACT jni_api / Prompt 23.
std::atomic<bool> gStitchBusy{false};
std::mutex gCancelMutex;
spherecam::CancelFlag* gActiveCancel = nullptr;

const char* detectAbiName() {
#if defined(__aarch64__)
    return "arm64-v8a";
#elif defined(__x86_64__)
    return "x86_64";
#elif defined(__arm__)
    return "armeabi-v7a";
#elif defined(__i386__)
    return "x86";
#else
    return "unknown";
#endif
}

class JniEnvScope {
public:
    JniEnvScope() = default;
    ~JniEnvScope() {
        if (attached_ && vm_ != nullptr) {
            vm_->DetachCurrentThread();
        }
    }

    JniEnvScope(const JniEnvScope&) = delete;
    JniEnvScope& operator=(const JniEnvScope&) = delete;

    JNIEnv* get() {
        vm_ = gJavaVm.load(std::memory_order_acquire);
        if (vm_ == nullptr) {
            return nullptr;
        }
        JNIEnv* env = nullptr;
        const jint status = vm_->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
        if (status == JNI_OK) {
            return env;
        }
        if (status == JNI_EDETACHED) {
            if (vm_->AttachCurrentThread(&env, nullptr) == JNI_OK) {
                attached_ = true;
                return env;
            }
        }
        return nullptr;
    }

private:
    JavaVM* vm_ = nullptr;
    bool attached_ = false;
};

class GlobalRefGuard {
public:
    GlobalRefGuard(JNIEnv* env, jobject localObj) {
        if (env != nullptr && localObj != nullptr) {
            ref_ = env->NewGlobalRef(localObj);
        }
    }

    ~GlobalRefGuard() {
        if (ref_ != nullptr) {
            JniEnvScope envScope;
            if (JNIEnv* env = envScope.get()) {
                env->DeleteGlobalRef(ref_);
            }
            ref_ = nullptr;
        }
    }

    GlobalRefGuard(const GlobalRefGuard&) = delete;
    GlobalRefGuard& operator=(const GlobalRefGuard&) = delete;

    jobject get() const noexcept { return ref_; }

private:
    jobject ref_ = nullptr;
};

class BusyGuard {
public:
    BusyGuard() noexcept {
        bool expected = false;
        acquired_ = gStitchBusy.compare_exchange_strong(
            expected,
            true,
            std::memory_order_acq_rel,
            std::memory_order_acquire
        );
    }

    ~BusyGuard() noexcept {
        if (acquired_) {
            gStitchBusy.store(false, std::memory_order_release);
        }
    }

    BusyGuard(const BusyGuard&) = delete;
    BusyGuard& operator=(const BusyGuard&) = delete;

    bool acquired() const noexcept { return acquired_; }

private:
    bool acquired_ = false;
};

class ActiveCancelGuard {
public:
    explicit ActiveCancelGuard(spherecam::CancelFlag& flag) noexcept : flag_(&flag) {
        flag_->reset();
        std::lock_guard<std::mutex> lock(gCancelMutex);
        gActiveCancel = flag_;
    }

    ~ActiveCancelGuard() noexcept {
        {
            std::lock_guard<std::mutex> lock(gCancelMutex);
            if (gActiveCancel == flag_) {
                gActiveCancel = nullptr;
            }
        }
        flag_->reset();
    }

    ActiveCancelGuard(const ActiveCancelGuard&) = delete;
    ActiveCancelGuard& operator=(const ActiveCancelGuard&) = delete;

private:
    spherecam::CancelFlag* flag_;
};

// Ensures bytes passed to JNI NewStringUTF are safe Modified UTF-8 without embedded NULs.
std::string sanitizeForJniUtf8(const std::string& raw) {
    std::string clean;
    clean.reserve(raw.size());
    for (unsigned char ch : raw) {
        if (ch == 0) {
            continue;
        }
        if (ch < 0x80 || (ch >= 0xC2 && ch <= 0xF4)) {
            clean.push_back(static_cast<char>(ch));
        } else {
            // Keep valid UTF-8 continuation bytes; replace stray invalid bytes safely.
            if (!clean.empty() && (static_cast<unsigned char>(clean.back()) >= 0x80)) {
                clean.push_back(static_cast<char>(ch));
            } else {
                clean.push_back('?');
            }
        }
    }
    return clean;
}

class JniProgressListener final : public spherecam::ProgressListener {
public:
    explicit JniProgressListener(jobject listenerGlobalRef) noexcept
        : listener_(listenerGlobalRef) {}

    void onProgress(
        int32_t stageId,
        int32_t overallTenths,
        int32_t current,
        int32_t total
    ) override {
        if (gOnProgressMethod == nullptr || listener_ == nullptr) {
            return;
        }
        std::lock_guard<std::mutex> lock(callMutex_);
        JniEnvScope envScope;
        JNIEnv* callEnv = envScope.get();
        if (callEnv == nullptr) {
            return;
        }
        callEnv->CallVoidMethod(
            listener_,
            gOnProgressMethod,
            static_cast<jint>(stageId),
            static_cast<jint>(overallTenths),
            static_cast<jint>(current),
            static_cast<jint>(total)
        );
        if (callEnv->ExceptionCheck()) {
            callEnv->ExceptionClear();
        }
    }

    void onLog(spherecam::LogLevel level, const std::string& message) override {
        if (gOnLogMethod == nullptr || listener_ == nullptr) {
            return;
        }
        std::lock_guard<std::mutex> lock(callMutex_);
        JniEnvScope envScope;
        JNIEnv* callEnv = envScope.get();
        if (callEnv == nullptr) {
            return;
        }
        const std::string safeMsg = sanitizeForJniUtf8(message);
        jstring jMsg = callEnv->NewStringUTF(safeMsg.c_str());
        if (callEnv->ExceptionCheck()) {
            callEnv->ExceptionClear();
            return;
        }
        if (jMsg != nullptr) {
            callEnv->CallVoidMethod(listener_, gOnLogMethod, static_cast<jint>(level), jMsg);
            if (callEnv->ExceptionCheck()) {
                callEnv->ExceptionClear();
            }
            callEnv->DeleteLocalRef(jMsg);
        }
    }

private:
    jobject listener_;
    std::mutex callMutex_;
};

std::string toStdString(JNIEnv* env, jstring jstr) {
    if (env == nullptr || jstr == nullptr) {
        return {};
    }
    const char* chars = env->GetStringUTFChars(jstr, nullptr);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    if (chars == nullptr) {
        return {};
    }
    std::string out(chars);
    env->ReleaseStringUTFChars(jstr, chars);
    return out;
}

jstring toJStringSafe(JNIEnv* env, const std::string& text) {
    if (env == nullptr) {
        return nullptr;
    }
    const std::string safe = sanitizeForJniUtf8(text);
    jstring result = env->NewStringUTF(safe.c_str());
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return env->NewStringUTF("");
    }
    return result;
}

jstring JNICALL jniNativeVersion(JNIEnv* env, jclass) {
    try {
        return toJStringSafe(env, spherecam::nativeVersionString());
    } catch (...) {
        return toJStringSafe(env, "");
    }
}

jstring JNICALL jniNativeSelfTest(JNIEnv* env, jclass) {
    try {
        return toJStringSafe(env, spherecam::runSelfTestJson(detectAbiName()));
    } catch (const std::exception& ex) {
        return toJStringSafe(env, std::string("{\"error\":\"") + ex.what() + "\"}");
    } catch (...) {
        return toJStringSafe(env, "{\"error\":\"unknown native exception\"}");
    }
}

jint JNICALL jniNativeStitch(JNIEnv* env, jclass, jstring requestJson, jobject listenerObj) {
    if (env == nullptr || requestJson == nullptr || listenerObj == nullptr) {
        return static_cast<jint>(spherecam::StitchErrorCode::INVALID_REQUEST);
    }

    GlobalRefGuard listenerRef(env, listenerObj);
    if (listenerRef.get() == nullptr) {
        return static_cast<jint>(spherecam::StitchErrorCode::OUT_OF_MEMORY);
    }
    JniProgressListener bridgeListener(listenerRef.get());

    BusyGuard busyGuard;
    if (!busyGuard.acquired()) {
        bridgeListener.onLog(spherecam::LogLevel::Error, "busy");
        return static_cast<jint>(spherecam::StitchErrorCode::INVALID_REQUEST);
    }

    try {
        const std::string requestStr = toStdString(env, requestJson);
        spherecam::CancelFlag cancelFlag;
        ActiveCancelGuard cancelGuard(cancelFlag);

        const spherecam::Result<spherecam::StitchRequest> parsed = spherecam::parseRequest(requestStr);
        if (!parsed.ok) {
            bridgeListener.onLog(spherecam::LogLevel::Error, parsed.errorMessage);
            return static_cast<jint>(parsed.errorCode);
        }

        const spherecam::StitchErrorCode code = spherecam::runPipeline(
            parsed.value,
            bridgeListener,
            cancelFlag
        );
        return static_cast<jint>(code);
    } catch (const std::bad_alloc&) {
        bridgeListener.onLog(spherecam::LogLevel::Error, "Native out of memory (std::bad_alloc)");
        return static_cast<jint>(spherecam::StitchErrorCode::OUT_OF_MEMORY);
    } catch (const cv::Exception& ex) {
        bridgeListener.onLog(spherecam::LogLevel::Error, ex.what());
        const auto code = (ex.code == cv::Error::StsNoMem)
            ? spherecam::StitchErrorCode::OUT_OF_MEMORY
            : spherecam::StitchErrorCode::INTERNAL_ERROR;
        return static_cast<jint>(code);
    } catch (const std::exception& ex) {
        bridgeListener.onLog(spherecam::LogLevel::Error, ex.what());
        return static_cast<jint>(spherecam::StitchErrorCode::INTERNAL_ERROR);
    } catch (...) {
        bridgeListener.onLog(spherecam::LogLevel::Error, "Unknown native exception in nativeStitch");
        return static_cast<jint>(spherecam::StitchErrorCode::INTERNAL_ERROR);
    }
}

void JNICALL jniNativeCancel(JNIEnv*, jclass) {
    try {
        spherecam::requestCancel();
        std::lock_guard<std::mutex> lock(gCancelMutex);
        if (gActiveCancel != nullptr) {
            gActiveCancel->cancel();
        }
    } catch (...) {
    }
}

const JNINativeMethod kNativeMethods[] = {
    {"nativeVersion", "()Ljava/lang/String;", reinterpret_cast<void*>(jniNativeVersion)},
    {"nativeSelfTest", "()Ljava/lang/String;", reinterpret_cast<void*>(jniNativeSelfTest)},
    {"nativeStitch", "(Ljava/lang/String;Lapp/spherecam/stitcher/NativeProgressListener;)I",
     reinterpret_cast<void*>(jniNativeStitch)},
    {"nativeCancel", "()V", reinterpret_cast<void*>(jniNativeCancel)},
};

}  // namespace

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    if (vm == nullptr) {
        return JNI_ERR;
    }
    gJavaVm.store(vm, std::memory_order_release);

    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK || env == nullptr) {
        return JNI_ERR;
    }

    jclass nativeStitcherCls = env->FindClass(kNativeStitcherClass);
    if (nativeStitcherCls == nullptr) {
        return JNI_ERR;
    }

    const jint regStatus = env->RegisterNatives(
        nativeStitcherCls,
        kNativeMethods,
        static_cast<jint>(sizeof(kNativeMethods) / sizeof(kNativeMethods[0]))
    );
    env->DeleteLocalRef(nativeStitcherCls);
    if (regStatus != JNI_OK) {
        return JNI_ERR;
    }

    jclass listenerCls = env->FindClass(kProgressListenerClass);
    if (listenerCls == nullptr) {
        return JNI_ERR;
    }
    gOnProgressMethod = env->GetMethodID(listenerCls, "onProgress", "(IIII)V");
    gOnLogMethod = env->GetMethodID(listenerCls, "onLog", "(ILjava/lang/String;)V");
    env->DeleteLocalRef(listenerCls);

    if (gOnProgressMethod == nullptr || gOnLogMethod == nullptr) {
        return JNI_ERR;
    }

    return JNI_VERSION_1_6;
}
