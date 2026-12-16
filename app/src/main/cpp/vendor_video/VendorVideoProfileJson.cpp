#include "vendor_video/VendorVideoProfileJson.h"

#include <algorithm>
#include <cctype>
#include <cerrno>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <limits>
#include <map>
#include <set>
#include <string_view>
#include <utility>

namespace rawrcam::vendor_video {
namespace {

struct Json {
    enum class Kind { Null, Bool, Number, String, Array, Object };
    Kind kind = Kind::Null;
    bool boolean = false;
    double number = 0.0;
    bool integer = false;
    long long intValue = 0;
    std::string string;
    std::vector<Json> items;
    std::vector<std::pair<std::string, Json>> members;

    const Json* find(std::string_view key) const {
        for (const auto& member : members)
            if (member.first == key) return &member.second;
        return nullptr;
    }
};

class Parser {
   public:
    Parser(const std::string& source, std::string* error) : source_(source), error_(error) {}

    bool parse(Json& out) {
        if (!value(out, 0)) return false;
        space();
        if (index_ != source_.size()) return fail("unexpected trailing data");
        return true;
    }

   private:
    bool fail(const std::string& message) {
        if (error_ && error_->empty()) *error_ = message;
        return false;
    }

    void space() {
        while (index_ < source_.size()) {
            const char c = source_[index_];
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') ++index_;
            else break;
        }
    }

    bool literal(std::string_view text, const std::string& name) {
        if (source_.compare(index_, text.size(), text) != 0) return fail("invalid literal " + name);
        index_ += text.size();
        return true;
    }

    static void appendUtf8(std::string& out, uint32_t cp) {
        if (cp <= 0x7f) {
            out.push_back(char(cp));
        } else if (cp <= 0x7ff) {
            out.push_back(char(0xc0 | (cp >> 6)));
            out.push_back(char(0x80 | (cp & 0x3f)));
        } else if (cp <= 0xffff) {
            out.push_back(char(0xe0 | (cp >> 12)));
            out.push_back(char(0x80 | ((cp >> 6) & 0x3f)));
            out.push_back(char(0x80 | (cp & 0x3f)));
        } else {
            out.push_back(char(0xf0 | (cp >> 18)));
            out.push_back(char(0x80 | ((cp >> 12) & 0x3f)));
            out.push_back(char(0x80 | ((cp >> 6) & 0x3f)));
            out.push_back(char(0x80 | (cp & 0x3f)));
        }
    }

    bool hex4(uint32_t& out) {
        if (index_ + 4 > source_.size()) return fail("short unicode escape");
        out = 0;
        for (int i = 0; i < 4; ++i) {
            const char h = source_[index_++];
            out <<= 4;
            if (h >= '0' && h <= '9') out |= uint32_t(h - '0');
            else if (h >= 'a' && h <= 'f') out |= uint32_t(h - 'a' + 10);
            else if (h >= 'A' && h <= 'F') out |= uint32_t(h - 'A' + 10);
            else return fail("invalid unicode escape");
        }
        return true;
    }

    bool string(std::string& out) {
        if (index_ >= source_.size() || source_[index_] != '"') return fail("expected string");
        ++index_;
        out.clear();
        while (index_ < source_.size()) {
            const char c = source_[index_++];
            if (c == '"') return true;
            if (static_cast<unsigned char>(c) < 0x20) return fail("control character in string");
            if (c != '\\') {
                out.push_back(c);
                continue;
            }
            if (index_ >= source_.size()) return fail("unterminated escape");
            const char e = source_[index_++];
            switch (e) {
                case '"': case '\\': case '/': out.push_back(e); break;
                case 'b': out.push_back('\b'); break;
                case 'f': out.push_back('\f'); break;
                case 'n': out.push_back('\n'); break;
                case 'r': out.push_back('\r'); break;
                case 't': out.push_back('\t'); break;
                case 'u': {
                    uint32_t cp = 0;
                    if (!hex4(cp)) return false;
                    if (cp >= 0xd800 && cp < 0xdc00 && source_.compare(index_, 2, "\\u") == 0) {
                        index_ += 2;
                        uint32_t low = 0;
                        if (!hex4(low)) return false;
                        if (low < 0xdc00 || low > 0xdfff) return fail("invalid low surrogate");
                        cp = 0x10000 + ((cp - 0xd800) << 10) + (low - 0xdc00);
                    }
                    appendUtf8(out, cp);
                    break;
                }
                default: return fail("invalid escape");
            }
        }
        return fail("unterminated string");
    }

    bool number(Json& out) {
        const size_t start = index_;
        bool isInteger = true;
        if (source_[index_] == '-') ++index_;
        if (index_ >= source_.size() || !std::isdigit(static_cast<unsigned char>(source_[index_])))
            return fail("invalid number");
        if (source_[index_] == '0') {
            ++index_;
        } else {
            while (index_ < source_.size() && std::isdigit(static_cast<unsigned char>(source_[index_]))) ++index_;
        }
        if (index_ < source_.size() && source_[index_] == '.') {
            isInteger = false;
            ++index_;
            if (index_ >= source_.size() || !std::isdigit(static_cast<unsigned char>(source_[index_])))
                return fail("invalid fraction");
            while (index_ < source_.size() && std::isdigit(static_cast<unsigned char>(source_[index_]))) ++index_;
        }
        if (index_ < source_.size() && (source_[index_] == 'e' || source_[index_] == 'E')) {
            isInteger = false;
            ++index_;
            if (index_ < source_.size() && (source_[index_] == '+' || source_[index_] == '-')) ++index_;
            if (index_ >= source_.size() || !std::isdigit(static_cast<unsigned char>(source_[index_])))
                return fail("invalid exponent");
            while (index_ < source_.size() && std::isdigit(static_cast<unsigned char>(source_[index_]))) ++index_;
        }
        const std::string token = source_.substr(start, index_ - start);
        out = Json{};
        out.kind = Json::Kind::Number;
        if (isInteger) {
            errno = 0;
            char* end = nullptr;
            const long long value = std::strtoll(token.c_str(), &end, 10);
            if (errno == ERANGE || !end || *end != '\0') return fail("integer out of range");
            out.integer = true;
            out.intValue = value;
            out.number = static_cast<double>(value);
        } else {
            char* end = nullptr;
            const double value = std::strtod(token.c_str(), &end);
            if (!std::isfinite(value) || !end || *end != '\0') return fail("invalid number");
            out.integer = false;
            out.number = value;
        }
        return true;
    }

    bool array(Json& out, int depth) {
        if (depth > 64) return fail("nesting too deep");
        out = Json{};
        out.kind = Json::Kind::Array;
        ++index_;
        space();
        if (index_ < source_.size() && source_[index_] == ']') {
            ++index_;
            return true;
        }
        while (true) {
            out.items.emplace_back();
            if (!value(out.items.back(), depth + 1)) return false;
            space();
            if (index_ >= source_.size()) return fail("unterminated array");
            if (source_[index_] == ',') {
                ++index_;
                continue;
            }
            if (source_[index_] == ']') {
                ++index_;
                return true;
            }
            return fail("expected , or ]");
        }
    }

    bool object(Json& out, int depth) {
        if (depth > 64) return fail("nesting too deep");
        out = Json{};
        out.kind = Json::Kind::Object;
        ++index_;
        space();
        if (index_ < source_.size() && source_[index_] == '}') {
            ++index_;
            return true;
        }
        while (true) {
            space();
            std::string key;
            if (!string(key)) return false;
            if (out.find(key)) return fail("duplicate key " + key);
            space();
            if (index_ >= source_.size() || source_[index_] != ':') return fail("expected :");
            ++index_;
            out.members.emplace_back(std::move(key), Json{});
            if (!value(out.members.back().second, depth + 1)) return false;
            space();
            if (index_ >= source_.size()) return fail("unterminated object");
            if (source_[index_] == ',') {
                ++index_;
                continue;
            }
            if (source_[index_] == '}') {
                ++index_;
                return true;
            }
            return fail("expected , or }");
        }
    }

    bool value(Json& out, int depth) {
        space();
        if (index_ >= source_.size()) return fail("unexpected end of JSON");
        const char c = source_[index_];
        switch (c) {
            case '{': return object(out, depth);
            case '[': return array(out, depth);
            case '"': {
                out = Json{};
                out.kind = Json::Kind::String;
                return string(out.string);
            }
            case 't':
                if (!literal("true", "true")) return false;
                out = Json{};
                out.kind = Json::Kind::Bool;
                out.boolean = true;
                return true;
            case 'f':
                if (!literal("false", "false")) return false;
                out = Json{};
                out.kind = Json::Kind::Bool;
                out.boolean = false;
                return true;
            case 'n':
                if (!literal("null", "null")) return false;
                out = Json{};
                out.kind = Json::Kind::Null;
                return true;
            default:
                if (c == '-' || std::isdigit(static_cast<unsigned char>(c))) return number(out);
                return fail("unexpected character");
        }
    }

    const std::string& source_;
    std::string* error_;
    size_t index_ = 0;
};

bool allowed(const Json& object, const std::vector<std::string_view>& keys, const std::string& path,
             std::string& error) {
    if (object.kind != Json::Kind::Object) {
        error = path + ": expected object";
        return false;
    }
    for (const auto& member : object.members) {
        if (std::find(keys.begin(), keys.end(), std::string_view(member.first)) == keys.end()) {
            error = path + ": unknown field " + member.first;
            return false;
        }
    }
    return true;
}

bool has(const Json& object, std::string_view key) { return object.find(key) != nullptr; }

bool readString(const Json& object, std::string_view key, const std::string& path, std::string& out,
                std::string& error, bool required = true) {
    const Json* value = object.find(key);
    if (!value) {
        if (!required) return true;
        error = path + "." + std::string(key) + ": missing";
        return false;
    }
    if (value->kind != Json::Kind::String) {
        error = path + "." + std::string(key) + ": expected string";
        return false;
    }
    out = value->string;
    return true;
}

bool readInt(const Json& object, std::string_view key, const std::string& path, long long& out,
             std::string& error, bool required = true) {
    const Json* value = object.find(key);
    if (!value) {
        if (!required) return true;
        error = path + "." + std::string(key) + ": missing";
        return false;
    }
    if (value->kind != Json::Kind::Number || !value->integer) {
        error = path + "." + std::string(key) + ": expected integer";
        return false;
    }
    out = value->intValue;
    return true;
}

bool readBool(const Json& object, std::string_view key, const std::string& path, bool& out, std::string& error,
              bool required = true) {
    const Json* value = object.find(key);
    if (!value) {
        if (!required) return true;
        error = path + "." + std::string(key) + ": missing";
        return false;
    }
    if (value->kind != Json::Kind::Bool) {
        error = path + "." + std::string(key) + ": expected bool";
        return false;
    }
    out = value->boolean;
    return true;
}

enum class ValueType { Int32, Int64, Float, Double, Int32Array, Int64Array, FloatArray, ByteArray };

bool parseKeyType(const std::string& name, ValueType& out) {
    if (name == "int32") out = ValueType::Int32;
    else if (name == "int64") out = ValueType::Int64;
    else if (name == "float") out = ValueType::Float;
    else if (name == "double") out = ValueType::Double;
    else if (name == "int32Array") out = ValueType::Int32Array;
    else if (name == "int64Array") out = ValueType::Int64Array;
    else if (name == "floatArray") out = ValueType::FloatArray;
    else if (name == "byteArray") out = ValueType::ByteArray;
    else return false;
    return true;
}

bool validateNumbers(const Json& values, ValueType type, const std::string& path, std::string& error) {
    if (values.kind != Json::Kind::Array) {
        error = path + ": expected values array";
        return false;
    }
    const bool array = type == ValueType::Int32Array || type == ValueType::Int64Array ||
                       type == ValueType::FloatArray || type == ValueType::ByteArray;
    if (array ? values.items.empty() : values.items.size() != 1) {
        error = path + (array ? ": values must not be empty" : ": scalar values need exactly one entry");
        return false;
    }
    for (size_t i = 0; i < values.items.size(); ++i) {
        const Json& item = values.items[i];
        if (item.kind != Json::Kind::Number) {
            error = path + ": values must be numbers";
            return false;
        }
        switch (type) {
            case ValueType::Int32:
            case ValueType::Int32Array:
                if (!item.integer || item.intValue < std::numeric_limits<int32_t>::min() ||
                    item.intValue > std::numeric_limits<int32_t>::max()) {
                    error = path + ": expected int32 values";
                    return false;
                }
                break;
            case ValueType::Int64:
            case ValueType::Int64Array:
                if (!item.integer) {
                    error = path + ": expected int64 values";
                    return false;
                }
                break;
            case ValueType::ByteArray:
                if (!item.integer || item.intValue < 0 || item.intValue > 255) {
                    error = path + ": expected byte values";
                    return false;
                }
                break;
            case ValueType::Float:
            case ValueType::FloatArray:
            case ValueType::Double:
                break;
        }
    }
    return true;
}

bool validateKeyList(const Json* list, const std::string& path, bool required, std::set<std::string>& tags,
                     std::string& error) {
    if (!list) {
        if (!required) return true;
        error = path + ": missing";
        return false;
    }
    if (list->kind != Json::Kind::Array) {
        error = path + ": expected array";
        return false;
    }
    for (size_t i = 0; i < list->items.size(); ++i) {
        const Json& key = list->items[i];
        const std::string keyPath = path + "[" + std::to_string(i) + "]";
        if (!allowed(key, {"tag", "type", "values"}, keyPath, error)) return false;
        std::string tag, typeName;
        if (!readString(key, "tag", keyPath, tag, error)) return false;
        if (tag.empty()) {
            error = keyPath + ".tag: must not be empty";
            return false;
        }
        if (!readString(key, "type", keyPath, typeName, error)) return false;
        ValueType type;
        if (!parseKeyType(typeName, type)) {
            error = keyPath + ".type: unsupported type " + typeName;
            return false;
        }
        const Json* values = key.find("values");
        if (!values) {
            error = keyPath + ".values: missing";
            return false;
        }
        if (!validateNumbers(*values, type, keyPath + ".values", error)) return false;
        if (!tags.insert(tag).second) {
            error = keyPath + ".tag: duplicate tag " + tag;
            return false;
        }
    }
    return true;
}

bool isEnum(const std::string& value, const std::vector<std::string_view>& allowedValues) {
    for (const auto v : allowedValues)
        if (value == v) return true;
    return false;
}

struct ModeInfo {
    std::string id;
    std::string family;
    long long width = 0;
    long long height = 0;
    long long fps = 0;
    long long uiOrder = 0;
    std::string fallback;
};

struct MatchInfo {
    std::vector<std::string> models;
    std::vector<std::string> verifiedModels;
    std::vector<std::pair<std::string, std::string>> propertyPrefixes;
};

bool validateMatch(const Json& match, MatchInfo& info, std::string& error) {
    const std::string path = "profile.match";
    if (!allowed(match, {"models", "verifiedModels", "propertyPrefixes"}, path, error)) return false;
    const Json* models = match.find("models");
    if (models) {
        if (models->kind != Json::Kind::Array) {
            error = path + ".models: expected array";
            return false;
        }
        for (const Json& item : models->items) {
            if (item.kind != Json::Kind::String || item.string.empty()) {
                error = path + ".models: expected non-empty strings";
                return false;
            }
            if (std::find(info.models.begin(), info.models.end(), item.string) != info.models.end()) {
                error = path + ".models: duplicate model " + item.string;
                return false;
            }
            info.models.push_back(item.string);
        }
    }
    const Json* verified = match.find("verifiedModels");
    if (verified) {
        if (verified->kind != Json::Kind::Array) {
            error = path + ".verifiedModels: expected array";
            return false;
        }
        for (const Json& item : verified->items) {
            if (item.kind != Json::Kind::String || item.string.empty()) {
                error = path + ".verifiedModels: expected non-empty strings";
                return false;
            }
            if (std::find(info.models.begin(), info.models.end(), item.string) == info.models.end()) {
                error = path + ".verifiedModels: model not listed in models: " + item.string;
                return false;
            }
            if (std::find(info.verifiedModels.begin(), info.verifiedModels.end(), item.string) !=
                info.verifiedModels.end()) {
                error = path + ".verifiedModels: duplicate model " + item.string;
                return false;
            }
            info.verifiedModels.push_back(item.string);
        }
    }
    const Json* prefixes = match.find("propertyPrefixes");
    if (prefixes) {
        if (prefixes->kind != Json::Kind::Object) {
            error = path + ".propertyPrefixes: expected object";
            return false;
        }
        for (const auto& member : prefixes->members) {
            if (member.first.empty() || member.second.kind != Json::Kind::String || member.second.string.empty()) {
                error = path + ".propertyPrefixes: expected property -> non-empty prefix";
                return false;
            }
            info.propertyPrefixes.emplace_back(member.first, member.second.string);
        }
    }
    if (info.models.empty() && info.propertyPrefixes.empty()) {
        error = path + ": profile matches nothing";
        return false;
    }
    return true;
}

bool validateGate(const Json& gate, std::string& error) {
    const std::string path = "profile.gate";
    if (!allowed(gate, {"name", "hold"}, path, error)) return false;
    std::string name, hold;
    if (!readString(gate, "name", path, name, error)) return false;
    if (name != "vivoFullSize" && name != "vivoFullSizeVcf") {
        error = path + ".name: unknown gate " + name;
        return false;
    }
    if (!readString(gate, "hold", path, hold, error)) return false;
    if (hold != "closed") {
        error = path + ".hold: only closed is supported";
        return false;
    }
    return true;
}

bool validateStream(const Json& stream, const std::string& path, const std::string& kind, std::string& error) {
    if (!allowed(stream, {"kind"}, path, error)) return false;
    std::string actual;
    if (!readString(stream, "kind", path, actual, error)) return false;
    if (actual != kind) {
        error = path + ".kind: expected " + kind;
        return false;
    }
    return true;
}

bool validateEncoder(const Json& encoder, long long bitrateMbps, long long& minRange, long long& maxRange,
                     std::string& error) {
    const std::string path = "encoder";
    if (!allowed(encoder, {"mime", "profile", "bitDepth", "bitrateMbps", "bitrateRangeMbps", "cbr", "maxBFrames"},
                 path, error))
        return false;
    std::string mime, profile;
    if (!readString(encoder, "mime", path, mime, error)) return false;
    if (mime != "video/hevc" && mime != "video/avc") {
        error = path + ".mime: unsupported mime " + mime;
        return false;
    }
    if (!readString(encoder, "profile", path, profile, error)) return false;
    if (profile.empty()) {
        error = path + ".profile: must not be empty";
        return false;
    }
    long long bitDepth = 0, maxBFrames = 0;
    if (!readInt(encoder, "bitDepth", path, bitDepth, error)) return false;
    if (bitDepth != 8) {
        error = path + ".bitDepth: must be 8";
        return false;
    }
    if (!readInt(encoder, "bitrateMbps", path, bitrateMbps, error)) return false;
    if (bitrateMbps <= 0) {
        error = path + ".bitrateMbps: must be positive";
        return false;
    }
    if (!readInt(encoder, "maxBFrames", path, maxBFrames, error)) return false;
    if (maxBFrames != 0) {
        error = path + ".maxBFrames: must be 0";
        return false;
    }
    bool cbr = false;
    if (!readBool(encoder, "cbr", path, cbr, error)) return false;
    const Json* range = encoder.find("bitrateRangeMbps");
    if (!range) {
        error = path + ".bitrateRangeMbps: missing";
        return false;
    }
    if (range->kind != Json::Kind::Array || range->items.size() != 2 ||
        range->items[0].kind != Json::Kind::Number || !range->items[0].integer ||
        range->items[1].kind != Json::Kind::Number || !range->items[1].integer) {
        error = path + ".bitrateRangeMbps: expected [min,max] integers";
        return false;
    }
    minRange = range->items[0].intValue;
    maxRange = range->items[1].intValue;
    if (minRange <= 0 || minRange > bitrateMbps || bitrateMbps > maxRange) {
        error = path + ".bitrateRangeMbps: must satisfy 0 < min <= bitrateMbps <= max";
        return false;
    }
    return true;
}

bool validateFamily(const Json& family, const std::string& path, std::string& idOut, bool& highSpeedOut,
                    std::set<std::string>& sessionTags, std::set<std::string>& requestTags, std::string& error) {
    if (!allowed(family, {"id", "session", "streams", "aeFpsRange", "public", "sessionKeys", "requestKeys"}, path,
                 error))
        return false;
    if (!readString(family, "id", path, idOut, error)) return false;
    if (idOut.empty()) {
        error = path + ".id: must not be empty";
        return false;
    }
    const std::string sessionPath = path + ".session";
    const Json* session = family.find("session");
    if (!session) {
        error = sessionPath + ": missing";
        return false;
    }
    if (!allowed(*session, {"class", "template"}, sessionPath, error)) return false;
    std::string sessionClass, templateName;
    if (!readString(*session, "class", sessionPath, sessionClass, error)) return false;
    if (sessionClass != "regular" && sessionClass != "constrainedHighSpeed") {
        error = sessionPath + ".class: unsupported class " + sessionClass;
        return false;
    }
    highSpeedOut = sessionClass == "constrainedHighSpeed";
    if (!readString(*session, "template", sessionPath, templateName, error)) return false;
    if (templateName != "record") {
        error = sessionPath + ".template: only record is supported";
        return false;
    }
    const Json* streams = family.find("streams");
    if (!streams) {
        error = path + ".streams: missing";
        return false;
    }
    const std::string streamsPath = path + ".streams";
    if (!allowed(*streams, {"preview", "encoder", "snapshot"}, streamsPath, error)) return false;
    const Json* preview = streams->find("preview");
    const Json* encoder = streams->find("encoder");
    if (!preview) {
        error = streamsPath + ".preview: missing";
        return false;
    }
    if (!encoder) {
        error = streamsPath + ".encoder: missing";
        return false;
    }
    if (!validateStream(*preview, streamsPath + ".preview", "surfaceTexture", error)) return false;
    if (!validateStream(*encoder, streamsPath + ".encoder", "encoderSurface", error)) return false;
    if (const Json* snapshot = streams->find("snapshot")) {
        const std::string snapPath = streamsPath + ".snapshot";
        if (!allowed(*snapshot, {"kind", "buffers"}, snapPath, error)) return false;
        std::string kind;
        if (!readString(*snapshot, "kind", snapPath, kind, error)) return false;
        if (kind != "yuv420") {
            error = snapPath + ".kind: expected yuv420";
            return false;
        }
        long long buffers = 0;
        if (!readInt(*snapshot, "buffers", snapPath, buffers, error)) return false;
        if (buffers <= 0) {
            error = snapPath + ".buffers: must be positive";
            return false;
        }
    }
    std::string ae;
    if (!readString(family, "aeFpsRange", path, ae, error)) return false;
    if (ae != "exactOr30Floor" && ae != "exact") {
        error = path + ".aeFpsRange: unsupported value " + ae;
        return false;
    }
    if (const Json* pub = family.find("public")) {
        const std::string pubPath = path + ".public";
        if (!allowed(*pub, {"videoStabilization", "opticalStabilization"}, pubPath, error)) return false;
        for (const char* field : {"videoStabilization", "opticalStabilization"}) {
            if (has(*pub, field)) {
                std::string value;
                if (!readString(*pub, field, pubPath, value, error)) return false;
                if (!isEnum(value, {"default", "on", "off"})) {
                    error = pubPath + "." + field + ": unsupported value " + value;
                    return false;
                }
            }
        }
    }
    if (!validateKeyList(family.find("sessionKeys"), path + ".sessionKeys", false, sessionTags, error)) return false;
    if (!validateKeyList(family.find("requestKeys"), path + ".requestKeys", false, sessionTags, error)) return false;
    requestTags = sessionTags;
    return true;
}

bool validateMode(const Json& mode, const std::string& path, ModeInfo& out, bool& hasFallback,
                  const std::set<std::string>& familySessionTags, const std::set<std::string>& familyRequestTags,
                  std::string& error) {
    if (!allowed(mode, {"id", "family", "uiOrder", "width", "height", "fps", "fallbackMode", "flashMode", "encoder",
                        "sessionKeys", "requestKeys"},
                 path, error))
        return false;
    if (!readString(mode, "id", path, out.id, error)) return false;
    if (out.id.empty()) {
        error = path + ".id: must not be empty";
        return false;
    }
    if (!readString(mode, "family", path, out.family, error)) return false;
    if (!readInt(mode, "uiOrder", path, out.uiOrder, error)) return false;
    if (!readInt(mode, "width", path, out.width, error)) return false;
    if (!readInt(mode, "height", path, out.height, error)) return false;
    if (!readInt(mode, "fps", path, out.fps, error)) return false;
    if (out.width <= 0 || out.height <= 0) {
        error = path + ": width and height must be positive";
        return false;
    }
    if (out.fps <= 0 || out.fps > 480) {
        error = path + ".fps: out of range";
        return false;
    }
    std::string flash;
    if (!readString(mode, "flashMode", path, flash, error)) return false;
    if (!isEnum(flash, {"off", "on", "auto"})) {
        error = path + ".flashMode: unsupported value " + flash;
        return false;
    }
    const Json* encoder = mode.find("encoder");
    if (!encoder) {
        error = path + ".encoder: missing";
        return false;
    }
    long long bitrate = 0, minRange = 0, maxRange = 0;
    if (!validateEncoder(*encoder, bitrate, minRange, maxRange, error)) return false;
    std::set<std::string> allTags = familySessionTags;
    allTags.insert(familyRequestTags.begin(), familyRequestTags.end());
    if (!validateKeyList(mode.find("sessionKeys"), path + ".sessionKeys", false, allTags, error)) return false;
    if (!validateKeyList(mode.find("requestKeys"), path + ".requestKeys", false, allTags, error)) return false;
    hasFallback = false;
    if (const Json* fallback = mode.find("fallbackMode")) {
        if (fallback->kind != Json::Kind::String || fallback->string.empty()) {
            error = path + ".fallbackMode: expected non-empty string";
            return false;
        }
        out.fallback = fallback->string;
        hasFallback = true;
    }
    return true;
}

bool validateLens(const Json& lens, const std::string& path, std::string& idOut, long long& orderOut,
                  std::string& defaultModeOut, std::string& error) {
    if (!allowed(lens, {"id", "label", "order", "camera", "mirror", "defaultMode", "families", "modes"}, path, error))
        return false;
    if (!readString(lens, "id", path, idOut, error)) return false;
    if (idOut.empty()) {
        error = path + ".id: must not be empty";
        return false;
    }
    std::string label;
    if (!readString(lens, "label", path, label, error)) return false;
    if (label.empty()) {
        error = path + ".label: must not be empty";
        return false;
    }
    if (!readInt(lens, "order", path, orderOut, error)) return false;
    if (orderOut < 0) {
        error = path + ".order: must not be negative";
        return false;
    }
    const Json* camera = lens.find("camera");
    if (!camera) {
        error = path + ".camera: missing";
        return false;
    }
    const std::string cameraPath = path + ".camera";
    if (!allowed(*camera, {"id", "physical"}, cameraPath, error)) return false;
    std::string cameraId;
    if (!readString(*camera, "id", cameraPath, cameraId, error)) return false;
    if (cameraId.empty()) {
        error = cameraPath + ".id: must not be empty";
        return false;
    }
    std::string physical;
    if (!readString(*camera, "physical", cameraPath, physical, error, false)) return false;
    bool mirror = false;
    if (!readBool(lens, "mirror", path, mirror, error, false)) return false;
    if (!readString(lens, "defaultMode", path, defaultModeOut, error)) return false;
    const Json* families = lens.find("families");
    const Json* modes = lens.find("modes");
    if (!families || families->kind != Json::Kind::Array || families->items.empty()) {
        error = path + ".families: expected non-empty array";
        return false;
    }
    if (!modes || modes->kind != Json::Kind::Array || modes->items.empty()) {
        error = path + ".modes: expected non-empty array";
        return false;
    }
    std::map<std::string, std::pair<bool, std::pair<std::set<std::string>, std::set<std::string>>>> familyInfo;
    for (size_t i = 0; i < families->items.size(); ++i) {
        const std::string familyPath = path + ".families[" + std::to_string(i) + "]";
        std::string familyId;
        bool highSpeed = false;
        std::set<std::string> sessionTags, requestTags;
        if (!validateFamily(families->items[i], familyPath, familyId, highSpeed, sessionTags, requestTags, error))
            return false;
        if (!familyInfo.emplace(familyId, std::make_pair(highSpeed, std::make_pair(sessionTags, requestTags)))
                 .second) {
            error = familyPath + ".id: duplicate family id " + familyId;
            return false;
        }
    }
    std::set<std::string> modeIds;
    std::set<long long> uiOrders;
    std::vector<ModeInfo> modeInfo;
    for (size_t i = 0; i < modes->items.size(); ++i) {
        const std::string modePath = path + ".modes[" + std::to_string(i) + "]";
        ModeInfo info;
        bool hasFallback = false;
        // Family must exist before mode key duplication can be checked against it.
        std::string family;
        const Json* familyValue = modes->items[i].find("family");
        if (familyValue && familyValue->kind == Json::Kind::String) family = familyValue->string;
        const auto familyIt = familyInfo.find(family);
        static const std::set<std::string> emptySet;
        if (familyIt == familyInfo.end()) {
            error = modePath + ".family: unknown family " + family;
            return false;
        }
        if (!validateMode(modes->items[i], modePath, info, hasFallback, familyIt->second.second.first,
                          familyIt->second.second.second, error))
            return false;
        if (!modeIds.insert(info.id).second) {
            error = modePath + ".id: duplicate mode id " + info.id;
            return false;
        }
        if (!uiOrders.insert(info.uiOrder).second) {
            error = modePath + ".uiOrder: duplicate uiOrder";
            return false;
        }
        if (familyIt->second.first && (info.fps < 120 || info.width > 1920 || info.height > 1080)) {
            error = modePath + ": constrainedHighSpeed requires fps >= 120 and at most 1920x1080";
            return false;
        }
        modeInfo.push_back(info);
    }
    if (modeIds.find(defaultModeOut) == modeIds.end()) {
        error = path + ".defaultMode: unknown mode " + defaultModeOut;
        return false;
    }
    // Every fallback chain must stay inside the lens, avoid cycles and strictly reduce the frame area without
    // increasing the frame rate.
    for (const ModeInfo& start : modeInfo) {
        if (start.fallback.empty()) continue;
        std::string currentId = start.id;
        ModeInfo current = start;
        std::set<std::string> seen{start.id};
        while (!current.fallback.empty()) {
            if (current.fallback == currentId) {
                error = path + ".modes: fallbackMode points to itself for " + currentId;
                return false;
            }
            const auto targetIt = std::find_if(modeInfo.begin(), modeInfo.end(), [&](const ModeInfo& m) {
                return m.id == current.fallback;
            });
            if (targetIt == modeInfo.end()) {
                error = path + ".modes: fallbackMode references unknown mode " + current.fallback;
                return false;
            }
            if (!seen.insert(targetIt->id).second) {
                error = path + ".modes: fallbackMode cycle at " + targetIt->id;
                return false;
            }
            const long long area = current.width * current.height;
            const long long targetArea = targetIt->width * targetIt->height;
            if (targetArea > area || targetIt->fps > current.fps ||
                (targetArea == area && targetIt->fps == current.fps)) {
                error = path + ".modes: fallbackMode must reduce frame area or fps and not increase either (" +
                        currentId + " -> " + targetIt->id + ")";
                return false;
            }
            currentId = targetIt->id;
            current = *targetIt;
        }
    }
    return true;
}

bool parseRoot(const std::string& source, Json& root, std::string& error) {
    Parser parser(source, &error);
    return parser.parse(root);
}

struct RootInfo {
    std::string id;
    MatchInfo match;
};

bool validateRoot(const Json& root, RootInfo* info, std::string& error) {
    if (!allowed(root, {"schema", "id", "name", "description", "match", "gate", "defaultLens", "lenses"}, "profile",
                 error))
        return false;
    long long schema = 0;
    if (!readInt(root, "schema", "profile", schema, error)) return false;
    if (schema != 1) {
        error = "profile.schema: unsupported schema";
        return false;
    }
    std::string id, name;
    if (!readString(root, "id", "profile", id, error)) return false;
    if (id.empty()) {
        error = "profile.id: must not be empty";
        return false;
    }
    if (!readString(root, "name", "profile", name, error)) return false;
    if (name.empty()) {
        error = "profile.name: must not be empty";
        return false;
    }
    std::string description;
    if (!readString(root, "description", "profile", description, error, false)) return false;
    const Json* match = root.find("match");
    if (!match) {
        error = "profile.match: missing";
        return false;
    }
    MatchInfo matchInfo;
    if (!validateMatch(*match, matchInfo, error)) return false;
    const Json* gate = root.find("gate");
    if (!gate) {
        error = "profile.gate: missing";
        return false;
    }
    if (!validateGate(*gate, error)) return false;
    std::string defaultLens;
    if (!readString(root, "defaultLens", "profile", defaultLens, error)) return false;
    const Json* lenses = root.find("lenses");
    if (!lenses || lenses->kind != Json::Kind::Array || lenses->items.empty()) {
        error = "profile.lenses: expected non-empty array";
        return false;
    }
    std::set<std::string> lensIds;
    std::set<long long> lensOrders;
    for (size_t i = 0; i < lenses->items.size(); ++i) {
        const std::string path = "profile.lenses[" + std::to_string(i) + "]";
        std::string lensId, defaultMode;
        long long order = 0;
        if (!validateLens(lenses->items[i], path, lensId, order, defaultMode, error)) return false;
        if (!lensIds.insert(lensId).second) {
            error = path + ".id: duplicate lens id " + lensId;
            return false;
        }
        if (!lensOrders.insert(order).second) {
            error = path + ".order: duplicate order";
            return false;
        }
    }
    if (lensIds.find(defaultLens) == lensIds.end()) {
        error = "profile.defaultLens: unknown lens " + defaultLens;
        return false;
    }
    if (info) {
        info->id = id;
        info->match = std::move(matchInfo);
    }
    return true;
}

}  // namespace

std::vector<std::string> builtInVendorVideoProfileSources() {
    static const char* const sources[] = {
#include "vendor_video/BuiltInVendorVideoProfiles.inc"
    };
    return std::vector<std::string>(std::begin(sources), std::end(sources));
}

bool validateVendorVideoProfile(const std::string& json, std::string* error) {
    std::string message;
    Json root;
    if (!parseRoot(json, root, message)) {
        if (error) *error = message;
        return false;
    }
    const bool ok = validateRoot(root, nullptr, message);
    if (!ok && error) *error = message;
    return ok;
}

std::optional<SelectedVendorVideoProfile> selectVendorVideoProfile(const std::vector<std::string>& embedded,
                                                                    const PropertyReader& props,
                                                                    std::string* error) {
    std::string errors;
    const auto model = props("ro.product.model");
    for (const std::string& source : embedded) {
        std::string message;
        Json root;
        if (!parseRoot(source, root, message) || !validateRoot(root, nullptr, message)) {
            if (!errors.empty()) errors += "; ";
            errors += message;
            continue;
        }
        RootInfo info;
        std::string ignored;
        // Already validated above; parse the match metadata again without failing.
        if (!parseRoot(source, root, ignored) || !validateRoot(root, &info, ignored)) continue;
        std::string rule;
        bool matched = false;
        bool verified = false;
        if (!model.empty() &&
            std::find(info.match.models.begin(), info.match.models.end(), model) != info.match.models.end()) {
            matched = true;
            rule = "model";
            verified = std::find(info.match.verifiedModels.begin(), info.match.verifiedModels.end(), model) !=
                       info.match.verifiedModels.end();
        } else if (!info.match.propertyPrefixes.empty()) {
            bool all = true;
            std::string lastKey;
            for (const auto& entry : info.match.propertyPrefixes) {
                const std::string value = props(entry.first);
                if (value.empty() || value.rfind(entry.second, 0) != 0) {
                    all = false;
                    break;
                }
                lastKey = entry.first;
            }
            if (all) {
                matched = true;
                rule = "property:" + lastKey;
            }
        }
        if (matched) {
            if (error && !errors.empty()) *error = errors;
            return SelectedVendorVideoProfile{info.id, source, rule, verified};
        }
    }
    if (error && !errors.empty()) *error = errors;
    return std::nullopt;
}

std::string deviceVendorVideoProfileJson(const PropertyReader& props, std::string* error) {
    const auto selected = selectVendorVideoProfile(builtInVendorVideoProfileSources(), props, error);
    return selected ? selected->json : std::string();
}

}  // namespace rawrcam::vendor_video
