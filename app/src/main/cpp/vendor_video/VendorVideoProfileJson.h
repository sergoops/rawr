#pragma once

#include <functional>
#include <optional>
#include <string>
#include <vector>

namespace rawrcam::vendor_video {

using PropertyReader = std::function<std::string(const std::string&)>;

struct SelectedVendorVideoProfile {
    std::string id;
    std::string json;
    std::string rule;
    bool verified = false;
};

/** Every embedded JSON in vendor_video/profiles, in file-name order. */
[[nodiscard]] std::vector<std::string> builtInVendorVideoProfileSources();

/** Strict validation of a vendor-video profile (schema 2, fixed modes). Returns false and sets error on any violation. */
[[nodiscard]] bool validateVendorVideoProfile(const std::string& json, std::string* error = nullptr);

/**
 * Validates every embedded profile and returns the one matching the device properties.
 * A broken file is skipped and reported in error while valid siblings still load.
 */
[[nodiscard]] std::optional<SelectedVendorVideoProfile> selectVendorVideoProfile(
    const std::vector<std::string>& embedded, const PropertyReader& props, std::string* error = nullptr);

/** Resolved JSON for this device, or "" when no valid profile matches. */
[[nodiscard]] std::string deviceVendorVideoProfileJson(const PropertyReader& props, std::string* error = nullptr);

}  // namespace rawrcam::vendor_video
