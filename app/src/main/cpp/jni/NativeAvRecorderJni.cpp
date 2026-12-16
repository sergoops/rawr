#include <android/native_window_jni.h>
#include <jni.h>
#include <fcntl.h>
#include <unistd.h>

#include <cstdint>
#include <exception>
#include <memory>
#include <string>

#include "jni/CaptureGps.h"
 #include "video/MovMuxer.h"
 #include "video/Mp4MetadataPatcher.h"
 #include "video/NativeEncoderSlot.h"
 #include "video/NativeAvRecorder.h"

namespace {
using rawrcam::video::NativeAvRecorder;

 NativeAvRecorder* recorder(jlong handle) noexcept {
     return reinterpret_cast<NativeAvRecorder*>(static_cast<intptr_t>(handle));
}

rawrcam::video::NativeEncoderSlot* encoderSlot(jlong handle) noexcept {
    return reinterpret_cast<rawrcam::video::NativeEncoderSlot*>(static_cast<intptr_t>(handle));
}

std::string javaString(JNIEnv* env, jstring value) {
    if (!value) return {};
    const char* chars = env->GetStringUTFChars(value, nullptr);
    std::string out = chars ? chars : "";
    if (chars) env->ReleaseStringUTFChars(value, chars);
    return out;
}

rawrcam::video::MovMuxer::CaptureTime readCaptureTime(JNIEnv* env, jobject value) {
    if (!value) throw std::invalid_argument("movie capture time is required");
    const jclass cls = env->GetObjectClass(value);
    if (!cls) throw std::runtime_error("movie capture time transport failed");
    const jfieldID millis = env->GetFieldID(cls, "wallClockUnixMillis", "J");
    const jfieldID offset = millis ? env->GetFieldID(cls, "utcOffsetMinutes", "I") : nullptr;
    env->DeleteLocalRef(cls);
    if (!millis || !offset) throw std::runtime_error("movie capture time transport failed");
    const rawrcam::video::MovMuxer::CaptureTime result{
        env->GetLongField(value, millis), env->GetIntField(value, offset)};
    if (env->ExceptionCheck()) throw std::runtime_error("movie capture time transport failed");
    return result;
}

void throwJava(JNIEnv* env, const char* message) {
    jclass type = env->FindClass("java/lang/IllegalStateException");
    if (type) env->ThrowNew(type, message);
}
}  // namespace

extern "C" JNIEXPORT jlong JNICALL Java_com_rawr_camera_video_NativeAvEngine_nativeStart(
    JNIEnv* env, jobject, jint fd, jint width, jint height, jint fps, jint bitrate, jint intraFrames,
    jint rotationDegrees, jint bitrateMode, jint maxBFrames, jint audioChannels, jint audioBitrate, jint audioPreset,
    jint audioDeviceId, jfloat audioGainDb, jint audioLowCutHz, jint audioPcmBits, jint bitDepth,
    jint timestampPolicy, jstring deviceMake, jstring deviceModel, jstring software, jstring renderProfile, jstring gamut, jstring transfer, jboolean log, jstring indexPath, jobject gps,
    jobject captureTime, jboolean externalInput) {
    bool ownsFd = false;
    try {
        NativeAvRecorder::Settings settings{};
        settings.width = width;
        settings.height = height;
        settings.fps = fps;
        settings.bitrate = bitrate;
        settings.intraFrames = intraFrames;
        settings.rotationDegrees = rotationDegrees;
        settings.bitrateMode = bitrateMode;
        settings.maxBFrames = maxBFrames;
        settings.audioChannels = audioChannels;
        settings.audioBitrate = audioBitrate;
        settings.audioPreset = audioPreset;
        settings.audioDeviceId = audioDeviceId;
        settings.audioGainDb = audioGainDb;
        settings.audioLowCutHz = audioLowCutHz;
        settings.audioPcmBits = audioPcmBits;
        settings.bitDepth = bitDepth;
        settings.deviceMake = javaString(env, deviceMake);
        settings.deviceModel = javaString(env, deviceModel);
        settings.software = javaString(env, software);
        settings.renderProfile = javaString(env, renderProfile);
        settings.gamut = javaString(env, gamut);
        settings.transfer = javaString(env, transfer);
        settings.log = log;
        settings.indexPath = javaString(env, indexPath);
        settings.captureTime = readCaptureTime(env, captureTime);
        settings.externalInput = externalInput == JNI_TRUE;
        if (gps) {
            const auto location = rawrcam::jni::readCaptureGps(env, gps);
            if (!location) throw std::runtime_error("movie location transport failed");
            settings.location = rawrcam::video::MovMuxer::Location{
                location->latitude, location->longitude, location->altitude, location->accuracy,
                location->fixTimeMillis};
        }
        settings.timestampPolicy = static_cast<NativeAvRecorder::TimestampPolicy>(timestampPolicy);
        auto instance = std::make_unique<NativeAvRecorder>(fd, settings);
        ownsFd = true;
        instance->start();
        return static_cast<jlong>(reinterpret_cast<intptr_t>(instance.release()));
    } catch (const std::exception& error) {
        if (!ownsFd && fd >= 0) close(fd);
        if (!env->ExceptionCheck()) throwJava(env, error.what());
        return 0;
    }
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_rawr_camera_video_NativeAvEngine_nativeSupportedTimestampPolicies(JNIEnv* env, jobject) {
    constexpr auto realTime = NativeAvRecorder::TimestampPolicy::PreserveRealtime;
    constexpr auto repeat = NativeAvRecorder::TimestampPolicy::FixedCadenceRepeat;
    jint values[2]{};
    jsize count = 0;
    if (NativeAvRecorder::supportsTimestampPolicy(realTime)) values[count++] = static_cast<jint>(realTime);
    if (NativeAvRecorder::supportsTimestampPolicy(repeat)) values[count++] = static_cast<jint>(repeat);
    jintArray result = env->NewIntArray(count);
    if (result) env->SetIntArrayRegion(result, 0, count, values);
    return result;
}

extern "C" JNIEXPORT jobject JNICALL Java_com_rawr_camera_video_NativeAvEngine_nativeSurface(JNIEnv* env, jobject,
                                                                                             jlong handle) {
    NativeAvRecorder* instance = recorder(handle);
    if (!instance || !instance->inputWindow()) {
        throwJava(env, "native video surface unavailable");
        return nullptr;
    }
    return ANativeWindow_toSurface(env, instance->inputWindow());
}

 extern "C" JNIEXPORT jlong JNICALL Java_com_rawr_camera_video_NativeAvEngine_nativePrepareEncoderSlot(
    JNIEnv* env, jobject, jint width, jint height, jint fps, jint bitrate, jint intraFrames, jint bitrateMode,
    jint maxBFrames, jint bitDepth) {
    try {
        rawrcam::video::NativeEncoderSlot::EncoderConfig config{};
        config.width = width;
        config.height = height;
        config.fps = fps;
        config.bitrate = bitrate;
        config.intraFrames = intraFrames;
        config.bitrateMode = bitrateMode;
        config.maxBFrames = maxBFrames;
        config.bitDepth = bitDepth;
        auto slot = std::make_unique<rawrcam::video::NativeEncoderSlot>(config);
        return static_cast<jlong>(reinterpret_cast<intptr_t>(slot.release()));
    } catch (const std::exception& error) {
        if (!env->ExceptionCheck()) throwJava(env, error.what());
        return 0;
    }
}

extern "C" JNIEXPORT jobject JNICALL Java_com_rawr_camera_video_NativeAvEngine_nativeEncoderSlotSurface(
    JNIEnv* env, jobject, jlong handle) {
    auto* slot = encoderSlot(handle);
    if (!slot || !slot->window()) {
        throwJava(env, "persistent encoder surface unavailable");
        return nullptr;
    }
    jobject surface = ANativeWindow_toSurface(env, slot->window());
    if (!surface) throwJava(env, "persistent encoder surface conversion failed");
    return surface;
}

extern "C" JNIEXPORT void JNICALL Java_com_rawr_camera_video_NativeAvEngine_nativeReleaseEncoderSlot(
    JNIEnv* env, jobject, jlong handle) {
    auto* slot = encoderSlot(handle);
    if (!slot) {
        throwJava(env, "encoder slot handle is null");
        return;
    }
    if (slot->recording()) {
        throwJava(env, "encoder slot is still recording");
        return;
    }
    delete slot;
}

extern "C" JNIEXPORT jlong JNICALL Java_com_rawr_camera_video_NativeAvEngine_nativeStartFromSlot(
    JNIEnv* env, jobject, jlong slotHandle, jint fd, jint fps, jint bitrate, jint intraFrames, jint rotationDegrees,
    jint bitrateMode, jint maxBFrames, jint audioChannels, jint audioBitrate, jint audioPreset, jint audioDeviceId,
    jfloat audioGainDb, jint audioLowCutHz, jint audioPcmBits, jint bitDepth, jint timestampPolicy, jstring deviceMake,
    jstring deviceModel, jstring software, jstring renderProfile, jstring gamut, jstring transfer, jboolean log,
    jstring indexPath, jobject gps, jobject captureTime) {
    auto* slot = encoderSlot(slotHandle);
    if (!slot) {
        if (fd >= 0) close(fd);
        throwJava(env, "encoder slot handle is null");
        return 0;
    }
    if (!slot->tryBeginRecording()) {
        if (fd >= 0) close(fd);
        throwJava(env, "encoder slot is already recording");
        return 0;
    }
    bool ownsFd = false;
    try {
        NativeAvRecorder::Settings settings{};
        settings.width = slot->width();
        settings.height = slot->height();
        settings.fps = fps;
        settings.bitrate = bitrate;
        settings.intraFrames = intraFrames;
        settings.rotationDegrees = rotationDegrees;
        settings.bitrateMode = bitrateMode;
        settings.maxBFrames = maxBFrames;
        settings.audioChannels = audioChannels;
        settings.audioBitrate = audioBitrate;
        settings.audioPreset = audioPreset;
        settings.audioDeviceId = audioDeviceId;
        settings.audioGainDb = audioGainDb;
        settings.audioLowCutHz = audioLowCutHz;
        settings.audioPcmBits = audioPcmBits;
        settings.bitDepth = bitDepth;
        settings.deviceMake = javaString(env, deviceMake);
        settings.deviceModel = javaString(env, deviceModel);
        settings.software = javaString(env, software);
        settings.renderProfile = javaString(env, renderProfile);
        settings.gamut = javaString(env, gamut);
        settings.transfer = javaString(env, transfer);
        settings.log = log;
        settings.indexPath = javaString(env, indexPath);
        settings.captureTime = readCaptureTime(env, captureTime);
        settings.externalInput = true;
        if (gps) {
            const auto location = rawrcam::jni::readCaptureGps(env, gps);
            if (!location) throw std::runtime_error("movie location transport failed");
            settings.location = rawrcam::video::MovMuxer::Location{
                location->latitude, location->longitude, location->altitude, location->accuracy,
                location->fixTimeMillis};
        }
        settings.timestampPolicy = static_cast<NativeAvRecorder::TimestampPolicy>(timestampPolicy);
        auto instance = std::make_unique<NativeAvRecorder>(fd, settings, slot);
        ownsFd = true;
        instance->start();
        return static_cast<jlong>(reinterpret_cast<intptr_t>(instance.release()));
    } catch (const std::exception& error) {
        slot->endRecording();
        if (!ownsFd && fd >= 0) close(fd);
        if (!env->ExceptionCheck()) throwJava(env, error.what());
        return 0;
    }
}

extern "C" JNIEXPORT jstring JNICALL Java_com_rawr_camera_video_NativeAvEngine_nativeStats(JNIEnv* env, jobject,
                                                                                           jlong handle) {
    NativeAvRecorder* instance = recorder(handle);
    if (!instance) {
        throwJava(env, "native recorder handle is null");
        return nullptr;
    }
    const std::string stats = instance->statsJson();
    return env->NewStringUTF(stats.c_str());
}

extern "C" JNIEXPORT jstring JNICALL Java_com_rawr_camera_video_NativeAvEngine_nativeStop(JNIEnv* env, jobject,
                                                                                          jlong handle) {
    std::unique_ptr<NativeAvRecorder> instance(recorder(handle));
    if (!instance) {
        throwJava(env, "native recorder handle is null");
        return nullptr;
    }
    const bool ok = instance->stop();
    const std::string result =
        std::string("{\"ok\":") + (ok ? "true" : "false") + ",\"stats\":" + instance->statsJson() + "}";
    return env->NewStringUTF(result.c_str());
}

extern "C" JNIEXPORT jboolean JNICALL Java_com_rawr_camera_video_NativeAvEngine_nativeStopAudio(
    JNIEnv* env, jobject, jlong handle) {
    NativeAvRecorder* instance = recorder(handle);
    if (!instance) {
        throwJava(env, "native recorder handle is null");
        return JNI_FALSE;
    }
    return instance->stopAudio() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL Java_com_rawr_camera_video_NativeAvEngine_nativeStopBoundaryReached(
    JNIEnv* env, jobject, jlong handle) {
    NativeAvRecorder* instance = recorder(handle);
    if (!instance) {
        throwJava(env, "native recorder handle is null");
        return JNI_FALSE;
    }
    return instance->stopBoundaryReached() ? JNI_TRUE : JNI_FALSE;
}

// Finishes a recording interrupted before stop(): rebuilds moov from its sample
// index, then writes device/LOG metadata as stop() would. Takes ownership of fd.
extern "C" JNIEXPORT void JNICALL Java_com_rawr_camera_video_NativeAvEngine_nativeRecover(
    JNIEnv* env, jobject, jint fd, jstring indexPath, jstring deviceMake, jstring deviceModel, jstring software,
    jstring renderProfile, jstring gamut, jstring transfer, jint bitDepth, jboolean log) {
    const int indexFd = open(javaString(env, indexPath).c_str(), O_RDONLY | O_CLOEXEC);
    try {
        if (indexFd < 0) throw std::runtime_error("sample index unavailable");
        rawrcam::video::MovMuxer::recover(fd, indexFd);
        std::string error;
        const bool patched = rawrcam::video::patchMp4DeviceMetadata(
            fd, {javaString(env, deviceMake), javaString(env, deviceModel), javaString(env, software),
                 javaString(env, renderProfile), javaString(env, gamut), javaString(env, transfer),
                 std::to_string(bitDepth), log != JNI_FALSE}, &error);
        if (!patched && log) throw std::runtime_error("LOG metadata finalization failed: " + error);
        (void)fsync(fd);
    } catch (const std::exception& error) {
        throwJava(env, error.what());
    }
    if (indexFd >= 0) close(indexFd);
    close(fd);
}
