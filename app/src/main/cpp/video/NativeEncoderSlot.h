#pragma once

#include <android/native_window.h>

#include <atomic>
#include <cstdint>
#include <string>

struct AMediaCodec;

namespace rawrcam::video {

/**
 * Persistent encoder input Surface created with AMediaCodec_createPersistentInputSurface. Camera2 writes into
 * this Surface while the vendor preview/recording session is alive. The slot keeps one HEVC encoder configured
 * and attached to the Surface (not started) so the vendor HAL sees real stream geometry; NativeAvRecorder
 * takes that codec at recording start, starts it, deletes it after stop, and the slot prepares a fresh one.
 */
class NativeEncoderSlot final {
public:
    struct EncoderConfig {
        int width = 0;
        int height = 0;
        int fps = 30;
        int bitrate = 12'000'000;
        int intraFrames = 1;
        int bitrateMode = 2;
        int maxBFrames = 0;
        int bitDepth = 8;
    };

    explicit NativeEncoderSlot(EncoderConfig config);
    ~NativeEncoderSlot();
    NativeEncoderSlot(const NativeEncoderSlot&) = delete;
    NativeEncoderSlot& operator=(const NativeEncoderSlot&) = delete;

    [[nodiscard]] int width() const noexcept { return config_.width; }
    [[nodiscard]] int height() const noexcept { return config_.height; }
    [[nodiscard]] int fps() const noexcept { return config_.fps; }
    [[nodiscard]] int bitrate() const noexcept { return config_.bitrate; }
    [[nodiscard]] ANativeWindow* window() const noexcept { return window_; }
    [[nodiscard]] const std::string& preparedCodecName() const noexcept { return codecName_; }

    [[nodiscard]] bool tryBeginRecording() noexcept;
    /** Called when the recorder releases ownership after cleanup; prepares a fresh attached codec. */
    void endRecording() noexcept;
    [[nodiscard]] bool recording() const noexcept { return recording_.load(); }

    /** Transfers the configured, attached, not-started codec to the caller (nullptr + error if unavailable). */
    [[nodiscard]] AMediaCodec* takePreparedCodec(std::string& error) noexcept;

private:
    bool prepareCodec(std::string& error) noexcept;

    EncoderConfig config_{};
    ANativeWindow* window_ = nullptr;
    AMediaCodec* codec_ = nullptr;
    std::string codecName_;
    std::string prepareError_;
    std::atomic<bool> recording_{false};
};

}  // namespace rawrcam::video
