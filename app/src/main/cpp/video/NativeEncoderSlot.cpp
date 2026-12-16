#include "video/NativeEncoderSlot.h"

#include <android/log.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>

#include <stdexcept>
#include <string>

namespace rawrcam::video {
namespace {
constexpr char kTag[] = "RawrNativeVideo";
constexpr int kSurfaceColorFormat = 2130708361;  // HAL_PIXEL_FORMAT_IMPLEMENT_FORMAT_DEFINED
constexpr int kMainProfile = 1;
constexpr int kMain10Profile = 2;
}

NativeEncoderSlot::NativeEncoderSlot(EncoderConfig config) : config_(config) {
    if (config_.width <= 0 || config_.height <= 0 || (config_.width & 1) != 0 || (config_.height & 1) != 0 ||
        (config_.fps != 24 && config_.fps != 30 && config_.fps != 60) || config_.bitrate < 1'000'000 ||
        config_.bitrate > 400'000'000 || config_.intraFrames < 1 || config_.intraFrames > 60 ||
        config_.bitrateMode < -1 || config_.bitrateMode > 2 || config_.maxBFrames < -1 || config_.maxBFrames > 4 ||
        (config_.bitDepth != 8 && config_.bitDepth != 10))
        throw std::invalid_argument("invalid persistent encoder slot config");
    const media_status_t status = AMediaCodec_createPersistentInputSurface(&window_);
    if (status != AMEDIA_OK || !window_) {
        if (window_) {
            ANativeWindow_release(window_);
            window_ = nullptr;
        }
        throw std::runtime_error("create persistent input surface status=" + std::to_string(status));
    }
    std::string error;
    if (!prepareCodec(error)) {
        if (window_) {
            ANativeWindow_release(window_);
            window_ = nullptr;
        }
        throw std::runtime_error("prepare persistent encoder: " + error);
    }
    __android_log_print(
        ANDROID_LOG_INFO, kTag,
        "ENCODER_SLOT_PREPARED width=%d height=%d fps=%d bitrate=%d codec=%s window=%dx%d format=%d",
        config_.width, config_.height, config_.fps, config_.bitrate, codecName_.c_str(),
        ANativeWindow_getWidth(window_), ANativeWindow_getHeight(window_), ANativeWindow_getFormat(window_));
}

NativeEncoderSlot::~NativeEncoderSlot() {
    if (codec_) {
        AMediaCodec_delete(codec_);
        codec_ = nullptr;
    }
    if (window_) {
        ANativeWindow_release(window_);
        window_ = nullptr;
    }
}

bool NativeEncoderSlot::prepareCodec(std::string& error) noexcept {
    try {
        if (codec_) {
            AMediaCodec_delete(codec_);
            codec_ = nullptr;
        }
        AMediaCodec* codec = AMediaCodec_createEncoderByType("video/hevc");
        if (!codec) {
            error = "HEVC encoder unavailable";
            prepareError_ = error;
            return false;
        }
        char* codecName = nullptr;
        if (AMediaCodec_getName(codec, &codecName) == AMEDIA_OK && codecName) {
            codecName_ = codecName;
            AMediaCodec_releaseName(codec, codecName);
        } else {
            codecName_.clear();
        }
        if (codecName_.rfind("c2.android.", 0) == 0 || codecName_.rfind("OMX.google.", 0) == 0) {
            AMediaCodec_delete(codec);
            error = "software HEVC encoder selected: " + codecName_;
            prepareError_ = error;
            return false;
        }
        const auto configureWith = [&](bool realtime) {
            AMediaFormat* format = AMediaFormat_new();
            if (!format) return AMEDIA_ERROR_UNKNOWN;
            AMediaFormat_setString(format, AMEDIAFORMAT_KEY_MIME, "video/hevc");
            AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_WIDTH, config_.width);
            AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_HEIGHT, config_.height);
            AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_COLOR_FORMAT, kSurfaceColorFormat);
            AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_PROFILE,
                                  config_.bitDepth == 8 ? kMainProfile : kMain10Profile);
            AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_BIT_RATE, config_.bitrate);
            AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_FRAME_RATE, config_.fps);
            AMediaFormat_setFloat(format, AMEDIAFORMAT_KEY_I_FRAME_INTERVAL,
                                  config_.intraFrames <= 1 ? 0.0f
                                                           : static_cast<float>(config_.intraFrames) / config_.fps);
            if (config_.bitrateMode >= 0)
                AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_BITRATE_MODE, config_.bitrateMode);
            const int maxBFrames = config_.intraFrames <= 1 ? 0 : config_.maxBFrames;
            if (maxBFrames >= 0) AMediaFormat_setInt32(format, "max-bframes", maxBFrames);
            AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_COLOR_STANDARD, 1);
            AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_COLOR_TRANSFER, 3);
            AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_COLOR_RANGE, 2);
            if (realtime) {
                AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_OPERATING_RATE, config_.fps);
                AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_PRIORITY, 0);
            }
            const media_status_t status =
                AMediaCodec_configure(codec, format, nullptr, nullptr, AMEDIACODEC_CONFIGURE_FLAG_ENCODE);
            AMediaFormat_delete(format);
            return status;
        };
        media_status_t configured = configureWith(true);
        if (configured != AMEDIA_OK) {
            __android_log_print(ANDROID_LOG_WARN, kTag,
                                "ENCODER_SLOT_REALTIME_REFUSED status=%d codec=%s", int(configured),
                                codecName_.c_str());
            AMediaCodec_delete(codec);
            codec = AMediaCodec_createEncoderByType("video/hevc");
            if (!codec) {
                error = "HEVC encoder unavailable";
                prepareError_ = error;
                return false;
            }
            configured = configureWith(false);
        }
        if (configured != AMEDIA_OK) {
            AMediaCodec_delete(codec);
            error = "configure HEVC status=" + std::to_string(configured);
            prepareError_ = error;
            return false;
        }
        const media_status_t attached = AMediaCodec_setInputSurface(codec, window_);
        if (attached != AMEDIA_OK) {
            AMediaCodec_delete(codec);
            error = "setInputSurface status=" + std::to_string(attached);
            prepareError_ = error;
            return false;
        }
        codec_ = codec;
        prepareError_.clear();
        return true;
    } catch (const std::exception& failure) {
        error = failure.what();
        prepareError_ = error;
        return false;
    } catch (...) {
        error = "unknown prepare failure";
        prepareError_ = error;
        return false;
    }
}

AMediaCodec* NativeEncoderSlot::takePreparedCodec(std::string& error) noexcept {
    if (!codec_) {
        error = prepareError_.empty() ? "prepared encoder unavailable" : prepareError_;
        return nullptr;
    }
    AMediaCodec* codec = codec_;
    codec_ = nullptr;
    return codec;
}

bool NativeEncoderSlot::tryBeginRecording() noexcept {
    bool expected = false;
    return recording_.compare_exchange_strong(expected, true);
}

void NativeEncoderSlot::endRecording() noexcept {
    const bool wasRecording = recording_.exchange(false);
    if (!wasRecording || codec_) return;
    std::string error;
    if (!prepareCodec(error)) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "ENCODER_SLOT_REPREPARE_FAILED error=%s", error.c_str());
    } else {
        __android_log_print(
            ANDROID_LOG_INFO, kTag,
            "ENCODER_SLOT_REPREPARED width=%d height=%d fps=%d bitrate=%d codec=%s",
            config_.width, config_.height, config_.fps, config_.bitrate, codecName_.c_str());
    }
}

}  // namespace rawrcam::video
