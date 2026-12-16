#include <cassert>
#include <iostream>
#include <string>

#include "vendor_video/VendorVideoProfileJson.h"

using namespace rawrcam::vendor_video;

namespace {

std::string replaceOnce(std::string source, const std::string& from, const std::string& to) {
    const size_t at = source.find(from);
    if (at == std::string::npos) {
        std::cerr << "test bug: '" << from << "' not found\n";
        std::abort();
    }
    return source.replace(at, from.size(), to);
}

std::string baseProfile() {
    return R"({
      "schema":2, "id":"test", "name":"Test",
      "match":{"models":["MODEL"],"verifiedModels":["MODEL"],"propertyPrefixes":{"ro.vendor.model":"PD1"}},
      "gate":{"name":"vivoFullSize","hold":"closed"},
      "defaultLens":"main",
      "lenses":[{
        "id":"main","label":"1x","order":10,"camera":{"id":"2","physical":""},"mirror":false,"defaultMode":"1080p60",
        "modes":{
          "1080p30":{
            "flashMode":"off",
            "session":{"class":"regular","template":"record"},
            "streams":{"preview":{"kind":"surfaceTexture"},"encoder":{"kind":"encoderSurface"}},
            "aeFpsRange":"exactOr30Floor",
            "public":{"videoStabilization":"on","opticalStabilization":"off"},
            "requestKeys":[{"tag":"vendor.mode","type":"int32","values":[1080]},{"tag":"vendor.streams","type":"int32Array","values":[3,1,0,0]}],
            "encoder":{"mime":"video/hevc","profile":"main","bitDepth":8,"bitrateMbps":30,"bitrateRangeMbps":[10,60],"cbr":true,"maxBFrames":0}
          },
          "1080p60":{
            "fallbackMode":"1080p30",
            "flashMode":"off",
            "session":{"class":"regular","template":"record"},
            "streams":{"preview":{"kind":"surfaceTexture"},"encoder":{"kind":"encoderSurface"},"snapshot":{"kind":"yuv420","buffers":3}},
            "aeFpsRange":"exactOr30Floor",
            "sessionKeys":[{"tag":"vendor.session","type":"int64","values":[16384]}],
            "requestKeys":[{"tag":"vendor.fps","type":"int32","values":[60]}],
            "encoder":{"mime":"video/hevc","profile":"main","bitDepth":8,"bitrateMbps":45,"bitrateRangeMbps":[15,90],"cbr":true,"maxBFrames":0}
          },
          "4k30":{
            "fallbackMode":"1080p30",
            "flashMode":"off",
            "session":{"class":"regular","template":"record"},
            "streams":{"preview":{"kind":"surfaceTexture"},"encoder":{"kind":"encoderSurface"}},
            "aeFpsRange":"exactOr30Floor",
            "public":{"videoStabilization":"on","opticalStabilization":"off"},
            "requestKeys":[{"tag":"vendor.videoMode","type":"int32","values":[4000]}],
            "encoder":{"mime":"video/hevc","profile":"main","bitDepth":8,"bitrateMbps":60,"bitrateRangeMbps":[20,120],"cbr":true,"maxBFrames":0}
          }
        }
      }]
    })";
}

void testValidAndEmbedded() {
    std::string error;
    if (!validateVendorVideoProfile(baseProfile(), &error)) {
        std::cerr << "base profile rejected: " << error << '\n';
        std::abort();
    }
    const auto sources = builtInVendorVideoProfileSources();
    assert(!sources.empty());
    bool found = false;
    for (const auto& source : sources) {
        std::string message;
        if (!validateVendorVideoProfile(source, &message)) {
            std::cerr << "embedded vendor profile rejected: " << message << '\n';
            assert(false);
        }
        const auto selected = selectVendorVideoProfile({source}, [](const std::string& name) {
            return name == "ro.product.model" ? std::string("V2527A") : std::string();
        });
        if (selected && selected->id == "vivo_s50_pro_mini") {
            found = true;
            assert(selected->verified);
            assert(selected->rule == "model");
            assert(selected->json.find("vivo.control.videoMode") != std::string::npos);
            assert(selected->json.find("4k60") != std::string::npos);
            assert(selected->json.find("4k30") != std::string::npos);
            assert(selected->json.find("3840") == std::string::npos);  // fixed sizes stay out of the config
        }
    }
    assert(found);
    // Prefix rule and no-match.
    const auto prefix = selectVendorVideoProfile({baseProfile()}, [](const std::string& name) {
        return name == "ro.product.model" ? std::string("OTHER") :
               name == "ro.vendor.model" ? std::string("PD1_CN") : std::string();
    });
    assert(prefix && prefix->id == "test" && prefix->rule == "property:ro.vendor.model" && !prefix->verified);
    const auto none = selectVendorVideoProfile({baseProfile()}, [](const std::string&) { return std::string(); });
    assert(!none);
    // A broken embedded profile is skipped without affecting valid ones.
    const auto mixed = selectVendorVideoProfile({std::string("{broken"), baseProfile()},
                                                [](const std::string& name) {
                                                    return name == "ro.product.model" ? std::string("MODEL") : std::string();
                                                },
                                                &error);
    assert(mixed && mixed->id == "test" && !error.empty());
    assert(deviceVendorVideoProfileJson([](const std::string& name) {
              return name == "ro.product.model" ? std::string("V2527A") : std::string();
          }).find("vivo_s50_pro_mini") != std::string::npos);
}

void rejects(const std::string& json, const std::string& needle, int line) {
    std::string error;
    if (validateVendorVideoProfile(json, &error)) {
        std::cerr << "line " << line << ": invalid profile accepted\n";
        std::abort();
    }
    if (!needle.empty() && error.find(needle) == std::string::npos) {
        std::cerr << "line " << line << ": error '" << error << "' does not contain '" << needle << "'\n";
        std::abort();
    }
}

#define REJECT(json, needle) rejects((json), (needle), __LINE__)

void testNegativeCases() {
    const std::string base = baseProfile();
    REJECT(replaceOnce(base, "\"schema\":2", "\"schema\":1"), "unsupported schema");
    REJECT(replaceOnce(base, "\"schema\":2,", "\"schema\":2, \"extra\":true,"), "unknown field extra");
    REJECT(replaceOnce(base, "\"id\":\"test\"", "\"id\":\"\""), "must not be empty");
    REJECT(replaceOnce(base, "\"defaultLens\":\"main\"", "\"defaultLens\":\"missing\""), "unknown lens");
    REJECT(replaceOnce(base, "\"defaultLens\":\"main\"", "\"defaultLens\":\"main\",\"extra\":1"), "unknown field extra");
    REJECT(replaceOnce(base, "\"gate\":{\"name\":\"vivoFullSize\",\"hold\":\"closed\"}", "\"gate\":{\"name\":\"other\",\"hold\":\"closed\"}"), "unknown gate");
    REJECT(replaceOnce(base, "\"hold\":\"closed\"", "\"hold\":\"open\""), "only closed");
    REJECT(replaceOnce(base, "\"match\":{", "\"match\":{\"extra\":1,"), "unknown field extra");
    REJECT(replaceOnce(base, "\"models\":[\"MODEL\"]", "\"models\":[]"), "not listed in models");
    REJECT(replaceOnce(base, "\"verifiedModels\":[\"MODEL\"]", "\"verifiedModels\":[\"OTHER\"]"), "not listed in models");
    // Lens/mode structure and fixed-mode keys.
    REJECT(replaceOnce(base, "\"id\":\"main\"", "\"id\":\"main2\""), "defaultLens");
    REJECT(replaceOnce(base, "\"defaultMode\":\"1080p60\"", "\"defaultMode\":\"missing\""), "unknown mode");
    REJECT(replaceOnce(base, "\"order\":10", "\"order\":-1"), "must not be negative");
    REJECT(replaceOnce(base, "\"order\":10", "\"order\":-0.5"), "expected int");
    REJECT(replaceOnce(base, "\"1080p30\":{", "\"720p30\":{"), "unknown fixed mode 720p30");
    REJECT(replaceOnce(base, "\"1080p30\":{", "\"1080p30\":{\"id\":\"1080p30\","), "unknown field id");
    REJECT(replaceOnce(base, "\"4k30\":{", "\"4k30\":{\"width\":1280,"), "unknown field width");
    REJECT(replaceOnce(base, "\"4k30\":{", "\"4k30\":{\"fps\":60,"), "unknown field fps");
    // Fallback chains inside the lens.
    REJECT(replaceOnce(base, "\"fallbackMode\":\"1080p30\"", "\"fallbackMode\":\"1080p60\""), "fallbackMode points to itself");
    REJECT(replaceOnce(base, "\"fallbackMode\":\"1080p30\"", "\"fallbackMode\":\"missing\""), "unknown mode");
    REJECT(replaceOnce(base, "\"4k30\":{\n            \"fallbackMode\":\"1080p30\"", "\"4k30\":{\n            \"fallbackMode\":\"1080p60\""), "fallbackMode must reduce");
    // Keys.
    REJECT(replaceOnce(base, "\"requestKeys\":[{\"tag\":\"vendor.fps\"", "\"requestKeys\":[{\"tag\":\"vendor.session\""), "duplicate tag");
    REJECT(replaceOnce(base, "\"values\":[1080]", "\"values\":[1080, 2]"), "scalar values need exactly one");
    REJECT(replaceOnce(base, "\"type\":\"int32Array\",\"values\":[3,1,0,0]", "\"type\":\"int32Array\",\"values\":[]"), "must not be empty");
    REJECT(replaceOnce(base, "\"type\":\"int64\",\"values\":[16384]", "\"type\":\"bogus\",\"values\":[1]"), "unsupported type");
    REJECT(replaceOnce(base, "\"type\":\"int64\",\"values\":[16384]", "\"type\":\"int64\",\"values\":[1.5]"), "expected int64");
    // Sessions and streams.
    REJECT(replaceOnce(base, "\"class\":\"regular\"", "\"class\":\"other\""), "unsupported class");
    REJECT(replaceOnce(base, "\"template\":\"record\"", "\"template\":\"still\""), "only record");
    REJECT(replaceOnce(base, "\"kind\":\"surfaceTexture\"", "\"kind\":\"surfaceView\""), "expected surfaceTexture");
    REJECT(replaceOnce(base, "\"preview\":{\"kind\":\"surfaceTexture\"},", ""), "preview");
    REJECT(replaceOnce(base, "\"buffers\":3", "\"buffers\":0"), "must be positive");
    REJECT(replaceOnce(base, "\"class\":\"regular\"", "\"class\":\"constrainedHighSpeed\""), "constrainedHighSpeed");
    // Encoder.
    REJECT(replaceOnce(base, "\"mime\":\"video/hevc\"", "\"mime\":\"video/avc1\""), "unsupported mime");
    REJECT(replaceOnce(base, "\"bitDepth\":8", "\"bitDepth\":10"), "must be 8");
    REJECT(replaceOnce(base, "\"maxBFrames\":0", "\"maxBFrames\":1"), "must be 0");
    REJECT(replaceOnce(base, "\"cbr\":true", "\"cbr\":1"), "expected bool");
    REJECT(replaceOnce(base, "\"bitrateMbps\":30,\"bitrateRangeMbps\":[10,60]", "\"bitrateMbps\":70,\"bitrateRangeMbps\":[10,60]"), "bitrateRangeMbps");
    REJECT(replaceOnce(base, "\"bitrateRangeMbps\":[10,60]", "\"bitrateRangeMbps\":[0,60]"), "bitrateRangeMbps");
    // Enums.
    REJECT(replaceOnce(base, "\"videoStabilization\":\"on\"", "\"videoStabilization\":\"auto\""), "unsupported value auto");
    REJECT(replaceOnce(base, "\"flashMode\":\"off\"", "\"flashMode\":\"torch\""), "unsupported value torch");
    REJECT(replaceOnce(base, "\"aeFpsRange\":\"exactOr30Floor\"", "\"aeFpsRange\":\"range\""), "unsupported value range");
    REJECT(std::string("{\"schema\":2,") + base.substr(12), "");  // malformed JSON sanity
}

}  // namespace

int main() {
    testValidAndEmbedded();
    testNegativeCases();
    std::cout << "Vendor video profile tests passed\n";
    return 0;
}
