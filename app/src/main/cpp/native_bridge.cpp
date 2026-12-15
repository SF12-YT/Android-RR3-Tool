#include <jni.h>

#include <algorithm>
#include <cmath>
#include <cctype>
#include <iomanip>
#include <array>
#include <chrono>
#include <cstring>
#include <fstream>
#include <functional>
#include <filesystem>
#include <cstdint>
#include <cstdlib>
#include <stdexcept>
#include <cstddef>
#include <limits>
#include <memory>
#include <map>
#include <new>
#include <sstream>
#include <string>
#include <set>
#include <thread>
#include <unordered_set>
#include <utility>
#include <cerrno>
#include <sys/stat.h>
#include <memory>

#include "nfsnl.h"
#include "nfsnl_save.h"

namespace {

namespace android_nct {
#include "nct_rc4.inc"

struct Stream {
    uint8_t state[256];
    unsigned i = 0;
    unsigned j = 0;

    Stream(const uint8_t* key = kNctRc4Key, unsigned drop = kNctRc4Drop) {
        std::memcpy(state, kNctRc4Init, 256);
        for (unsigned k = 0; k < 256; ++k) {
            uint8_t t = state[k];
            j = (j + t + key[k & 7]) & 255;
            state[k] = state[j];
            state[j] = t;
        }
        j = 0;
        for (unsigned k = 0; k < drop; ++k) next();
    }

    uint8_t next() {
        i = (i + 1) & 255;
        j = (j + state[i]) & 255;
        std::swap(state[i], state[j]);
        return state[(state[i] + state[j]) & 255];
    }
};

bool textFileIsPlain(const std::string& path) {
    std::ifstream input(path, std::ios::binary);
    if (!input) return false;
    uint8_t sample[256];
    input.read(reinterpret_cast<char*>(sample), sizeof(sample));
    const std::streamsize count = input.gcount();
    return count > 0 && nfsnl::rr3TextIsPlain(sample, static_cast<size_t>(count));
}

jlong transformTextFile(const std::string& inputPath, const std::string& outputPath) {
    if (inputPath.empty() || outputPath.empty() || inputPath == outputPath) return -1;
    std::ifstream input(inputPath, std::ios::binary);
    if (!input) return -1;
    std::ofstream output(outputPath, std::ios::binary | std::ios::trunc);
    if (!output) return -1;

    Stream stream(kTextRc4Key, kTextRc4Drop);
    std::array<uint8_t, 256 * 1024> buffer{};
    uint64_t total = 0;
    while (input) {
        input.read(reinterpret_cast<char*>(buffer.data()),
                   static_cast<std::streamsize>(buffer.size()));
        const std::streamsize got = input.gcount();
        if (got <= 0) break;
        for (std::streamsize i = 0; i < got; ++i) buffer[static_cast<size_t>(i)] ^= stream.next();
        output.write(reinterpret_cast<const char*>(buffer.data()), got);
        if (!output) return -1;
        total += static_cast<uint64_t>(got);
    }
    if (input.bad() || !input.eof() || !output) return -1;
    output.flush();
    if (!output || total > static_cast<uint64_t>(std::numeric_limits<jlong>::max())) return -1;
    return static_cast<jlong>(total);
}

bool verifyAgainstUpstream() {
    nfsnl::Bytes sample(8193);
    for (size_t i = 0; i < sample.size(); ++i)
        sample[i] = static_cast<uint8_t>((i * 37 + 11) & 0xff);

    nfsnl::Bytes expected;
    if (!nfsnl::nctTransform(sample.data(), sample.size(), expected))
        return false;

    Stream stream;
    const size_t chunks[] = { 1, 17, 1024, 4093, 257 };
    size_t offset = 0, turn = 0;
    while (offset < sample.size()) {
        const size_t count = std::min(chunks[turn++ % 5], sample.size() - offset);
        for (size_t i = 0; i < count; ++i)
            sample[offset + i] ^= stream.next();
        offset += count;
    }
    return sample == expected;
}
} // namespace android_nct

thread_local std::string gDataEditError;
thread_local std::string gRr3AudioError;
thread_local std::string gRr3PointsError;
thread_local std::string gRr3TransformError;
thread_local std::string gRr3CarError;
thread_local std::string gRr3CareerError;

std::string fromJava(JNIEnv* env, jstring value) {
    if (!value) return {};
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (!chars) return {};
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

jstring toJava(JNIEnv* env, const std::string& value) {
    return env->NewStringUTF(value.c_str());
}

std::string jsonString(const std::string& value) {
    std::ostringstream out;
    out << '"';
    for (unsigned char c : value) {
        switch (c) {
            case '"': out << "\\\""; break;
            case '\\': out << "\\\\"; break;
            case '\b': out << "\\b"; break;
            case '\f': out << "\\f"; break;
            case '\n': out << "\\n"; break;
            case '\r': out << "\\r"; break;
            case '\t': out << "\\t"; break;
            default:
                if (c < 0x20) {
                    const char* hex = "0123456789abcdef";
                    out << "\\u00" << hex[(c >> 4) & 0xf] << hex[c & 0xf];
                } else {
                    out << static_cast<char>(c);
                }
        }
    }
    out << '"';
    return out.str();
}

std::string errorJson(const std::string& error) {
    return std::string("{\"ok\":false,\"error\":") + jsonString(error) + "}";
}

std::string okJson() {
    return "{\"ok\":true,\"error\":\"\"}";
}

std::string stampNow() {
    // Unique per write so a second edit never overwrites an earlier backup.
    const auto now = std::chrono::system_clock::now().time_since_epoch();
    return std::to_string(
        std::chrono::duration_cast<std::chrono::milliseconds>(now).count());
}


std::string careerTextEscape(const std::string& value) {
    static const char* hex = "0123456789ABCDEF";
    std::string out;
    out.reserve(value.size());
    for (unsigned char c : value) {
        switch (c) {
            case '\\': out += "\\\\"; break;
            case '\t': out += "\\t"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            default:
                if (c < 0x20 || c == 0x7f) {
                    out += "\\x";
                    out += hex[(c >> 4) & 0xf];
                    out += hex[c & 0xf];
                } else out += static_cast<char>(c);
        }
    }
    return out;
}

int careerHexDigit(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

bool careerTextUnescape(const std::string& value, std::string& out) {
    out.clear();
    for (size_t i = 0; i < value.size(); ++i) {
        if (value[i] != '\\') { out.push_back(value[i]); continue; }
        if (++i >= value.size()) return false;
        switch (value[i]) {
            case '\\': out.push_back('\\'); break;
            case 't': out.push_back('\t'); break;
            case 'n': out.push_back('\n'); break;
            case 'r': out.push_back('\r'); break;
            case 'x': {
                if (i + 2 >= value.size()) return false;
                int hi = careerHexDigit(value[i + 1]), lo = careerHexDigit(value[i + 2]);
                if (hi < 0 || lo < 0) return false;
                out.push_back(static_cast<char>((hi << 4) | lo));
                i += 2;
                break;
            }
            default: return false;
        }
    }
    return true;
}

std::vector<std::string> careerSplitTabs(const std::string& line) {
    std::vector<std::string> fields;
    size_t start = 0;
    while (true) {
        size_t end = line.find('\t', start);
        if (end == std::string::npos) { fields.push_back(line.substr(start)); break; }
        fields.push_back(line.substr(start, end - start));
        start = end + 1;
    }
    return fields;
}

bool careerParseI32(const std::string& value, int32_t& out) {
    try {
        size_t used = 0;
        long long parsed = std::stoll(value, &used, 10);
        if (used != value.size() || parsed < std::numeric_limits<int32_t>::min() ||
            parsed > std::numeric_limits<int32_t>::max()) return false;
        out = static_cast<int32_t>(parsed);
        return true;
    } catch (...) { return false; }
}

bool careerParseIndex(const std::string& value, size_t& out) {
    int32_t parsed = 0;
    if (!careerParseI32(value, parsed) || parsed < 0) return false;
    out = static_cast<size_t>(parsed);
    return true;
}

bool careerToEditableText(const nfsnl::Rr3Career& career,
                          std::string& text, std::string& why) {
    std::ostringstream out;
    out << "# RR3_CAREER_TEXT_V1\n"
        << "# Editable working copy for data/events.dat.\n"
        << "# Keep every SERIES, TIER and EVENT row. Do not change index or ID columns.\n"
        << "# SERIES: index, id, type, title_key, description_key, completion_reward\n"
        << "# TIER: index, id, series_id, index_in_series, name_key, display_key\n"
        << "# EVENT: tier_index, event_index, id, type, track, laps, fame, reward\n"
        << "# Strings support \\\\, \\t, \\n, \\r and \\xHH escapes.\n\n";
    for (size_t i = 0; i < career.series.size(); ++i) {
        const auto& s = career.series[i];
        if (s.head.size() < 4 || s.tail.size() < 5) {
            why = "A series record is missing fields required by the editor."; return false;
        }
        out << "SERIES\t" << i << '\t' << static_cast<int32_t>(s.head[0].u) << '\t'
            << static_cast<int32_t>(s.head[2].u) << '\t'
            << careerTextEscape(s.head[1].s) << '\t'
            << careerTextEscape(s.head[3].s) << '\t'
            << careerTextEscape(s.tail[3].s) << '\n';
    }
    out << '\n';
    size_t eventCount = 0;
    for (size_t i = 0; i < career.tiers.size(); ++i) {
        const auto& t = career.tiers[i];
        if (t.head.size() < 8) {
            why = "A tier record is missing fields required by the editor."; return false;
        }
        out << "TIER\t" << i << '\t' << static_cast<int32_t>(t.head[3].u) << '\t'
            << static_cast<int32_t>(t.head[4].u) << '\t'
            << static_cast<int32_t>(t.head[2].u) << '\t'
            << careerTextEscape(t.head[0].s) << '\t'
            << careerTextEscape(t.head[1].s) << '\n';
        eventCount += t.events.size();
    }
    out << '\n';
    for (size_t ti = 0; ti < career.tiers.size(); ++ti) {
        const auto& t = career.tiers[ti];
        for (size_t ei = 0; ei < t.events.size(); ++ei) {
            const auto& e = t.events[ei];
            if (e.a.size() < 9) {
                why = "An event record is missing fields required by the editor."; return false;
            }
            out << "EVENT\t" << ti << '\t' << ei << '\t'
                << static_cast<int32_t>(e.a[1].u) << '\t'
                << static_cast<int32_t>(e.a[0].u) << '\t'
                << careerTextEscape(e.a[2].s) << '\t'
                << static_cast<int32_t>(e.a[3].u) << '\t'
                << static_cast<int32_t>(e.a[7].u) << '\t'
                << static_cast<int32_t>(e.a[8].u) << '\n';
        }
    }
    text = out.str();
    return true;
}

bool careerApplyEditableText(nfsnl::Rr3Career& career,
                             const std::string& text, std::string& why) {
    std::vector<bool> seenSeries(career.series.size(), false);
    std::vector<bool> seenTiers(career.tiers.size(), false);
    std::vector<std::vector<bool>> seenEvents;
    for (const auto& tier : career.tiers) seenEvents.emplace_back(tier.events.size(), false);

    std::istringstream input(text);
    std::string line;
    size_t lineNumber = 0, seriesCount = 0, tierCount = 0, eventCount = 0;
    while (std::getline(input, line)) {
        ++lineNumber;
        if (!line.empty() && line.back() == '\r') line.pop_back();
        if (line.empty() || line[0] == '#') continue;
        auto f = careerSplitTabs(line);
        auto bad = [&](const std::string& message) {
            why = "Line " + std::to_string(lineNumber) + ": " + message; return false;
        };
        if (f[0] == "SERIES") {
            if (f.size() != 7) return bad("SERIES rows need 6 tab-separated values.");
            size_t i = 0; int32_t id = 0, type = 0;
            std::string title, desc, reward;
            if (!careerParseIndex(f[1], i) || i >= career.series.size()) return bad("invalid series index.");
            if (seenSeries[i]) return bad("duplicate series row.");
            auto& s = career.series[i];
            if (!careerParseI32(f[2], id) || !careerParseI32(f[3], type) ||
                id != s.id() || type != s.type()) return bad("series ID and type columns are fixed.");
            if (!careerTextUnescape(f[4], title) || !careerTextUnescape(f[5], desc) ||
                !careerTextUnescape(f[6], reward)) return bad("invalid string escape.");
            if (s.head.size() < 4 || s.tail.size() < 5) return bad("source series record is incomplete.");
            s.head[1].s = std::move(title); s.head[3].s = std::move(desc);
            s.tail[3].s = std::move(reward);
            seenSeries[i] = true; ++seriesCount;
        } else if (f[0] == "TIER") {
            if (f.size() != 7) return bad("TIER rows need 6 tab-separated values.");
            size_t i = 0; int32_t id = 0, seriesId = 0, pos = 0;
            std::string name, display;
            if (!careerParseIndex(f[1], i) || i >= career.tiers.size()) return bad("invalid tier index.");
            if (seenTiers[i]) return bad("duplicate tier row.");
            auto& t = career.tiers[i];
            if (!careerParseI32(f[2], id) || id != t.id() ||
                !careerParseI32(f[4], pos) || pos != t.indexInSeries())
                return bad("tier ID and index columns are fixed.");
            if (!careerParseI32(f[3], seriesId)) return bad("invalid series ID.");
            if (!careerTextUnescape(f[5], name) || !careerTextUnescape(f[6], display))
                return bad("invalid string escape.");
            if (t.head.size() < 8) return bad("source tier record is incomplete.");
            t.head[4].u = static_cast<uint32_t>(seriesId);
            t.head[0].s = std::move(name); t.head[1].s = std::move(display);
            seenTiers[i] = true; ++tierCount;
        } else if (f[0] == "EVENT") {
            if (f.size() != 9) return bad("EVENT rows need 8 tab-separated values.");
            size_t ti = 0, ei = 0;
            int32_t id = 0, type = 0, laps = 0, fame = 0, reward = 0;
            std::string track;
            if (!careerParseIndex(f[1], ti) || ti >= career.tiers.size()) return bad("invalid event tier index.");
            if (!careerParseIndex(f[2], ei) || ei >= career.tiers[ti].events.size())
                return bad("invalid event index.");
            if (seenEvents[ti][ei]) return bad("duplicate event row.");
            auto& e = career.tiers[ti].events[ei];
            if (!careerParseI32(f[3], id) || id != e.id()) return bad("event ID column is fixed.");
            if (!careerParseI32(f[4], type) || !careerTextUnescape(f[5], track) ||
                !careerParseI32(f[6], laps) || !careerParseI32(f[7], fame) ||
                !careerParseI32(f[8], reward)) return bad("invalid event value or string escape.");
            if (e.a.size() < 9) return bad("source event record is incomplete.");
            e.a[0].u = static_cast<uint32_t>(type); e.a[2].s = std::move(track);
            e.a[3].u = static_cast<uint32_t>(laps); e.a[7].u = static_cast<uint32_t>(fame);
            e.a[8].u = static_cast<uint32_t>(reward);
            seenEvents[ti][ei] = true; ++eventCount;
        } else return bad("unknown record type. Only SERIES, TIER and EVENT rows are supported.");
    }

    if (seriesCount != career.series.size()) {
        why = "The text copy is missing one or more SERIES rows; keep every row in the file."; return false;
    }
    if (tierCount != career.tiers.size()) {
        why = "The text copy is missing one or more TIER rows; keep every row in the file."; return false;
    }
    size_t expectedEvents = 0;
    for (size_t i = 0; i < career.tiers.size(); ++i) {
        expectedEvents += career.tiers[i].events.size();
        if (std::find(seenEvents[i].begin(), seenEvents[i].end(), false) != seenEvents[i].end()) {
            why = "The text copy is missing one or more EVENT rows; keep every row in the file.";
            return false;
        }
    }
    if (eventCount != expectedEvents) {
        why = "The text copy does not contain the expected number of EVENT rows."; return false;
    }
    return true;
}

bool rr3CareerHasCustomHubPromotions(
    const nfsnl::Rr3Career& career, const nfsnl::Rr3Texts* texts);
bool rr3CareerSanitizeCustomHubPromotions(
    nfsnl::Rr3Career& career, const nfsnl::Rr3Texts* texts, std::string& why);

} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeStatus(JNIEnv* env, jobject /* thiz */) {
    std::string rr3Profile = "not found";
    for (const auto& profile : nfsnl::gameProfiles()) {
        if (profile.id == "real_racing_3") {
            rr3Profile = profile.name;
            break;
        }
    }

    const auto hiddenFields = nfsnl::saves::rr3HiddenFields();
    std::string status =
        "C++17 engine loaded; profile: " + rr3Profile +
        "; hidden save fields: " + std::to_string(hiddenFields.size()) + ".";
    status += std::string("; streaming NCT self-test: ") +
        (android_nct::verifyAgainstUpstream() ? "passed" : "FAILED");
    return toJava(env, status);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeInspectRr3Save(
    JNIEnv* env, jobject /* thiz */, jstring savePath, jstring keysPath) {
    const std::string path = fromJava(env, savePath);
    const std::string keyFile = fromJava(env, keysPath);
    if (path.empty()) return toJava(env, errorJson("Save path is empty."));

    nfsnl::saves::Rr3Save save;
    std::string error;
    if (!save.load(path, error)) return toJava(env, errorJson(error));

    const auto keys = nfsnl::saves::loadKeys(keyFile);
    std::ostringstream out;
    out << "{\"ok\":true,\"error\":\"\",\"fields\":[";

    bool first = true;
    for (size_t index : save.sortedRoot()) {
        if (index >= save.root.size()) continue;
        const auto& record = save.root[index];
        if (!first) out << ',';
        first = false;
        out << "{\"name\":" << jsonString(record.name)
            << ",\"value\":" << jsonString(record.valueString())
            << ",\"editable\":" << (record.editable() ? "true" : "false")
            << ",\"type\":" << record.type() << '}';
    }

    out << "],\"hidden\":[";
    const auto& hiddenFields = nfsnl::saves::rr3HiddenFields();
    for (size_t i = 0; i < hiddenFields.size(); ++i) {
        const auto& hidden = hiddenFields[i];
        uint64_t value = 0;
        const bool calibrated = save.hiddenGet(hidden, keys, value);
        if (i) out << ',';
        out << "{\"label\":" << jsonString(hidden.label)
            << ",\"field\":" << jsonString(hidden.field)
            << ",\"keyName\":" << jsonString(hidden.keyName)
            << ",\"wide\":" << (hidden.wide ? "true" : "false")
            << ",\"calibrated\":" << (calibrated ? "true" : "false")
            << ",\"value\":";
        if (calibrated) out << jsonString(std::to_string(value));
        else out << "null";
        out << '}';
    }
    out << "]}";
    return toJava(env, out.str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeCalibrateRr3Save(
    JNIEnv* env, jobject /* thiz */, jstring savePath, jstring keysPath,
    jint hiddenIndex, jstring displayedValue) {
    const std::string path = fromJava(env, savePath);
    const std::string keyFile = fromJava(env, keysPath);
    const std::string shownText = fromJava(env, displayedValue);

    const auto& hiddenFields = nfsnl::saves::rr3HiddenFields();
    if (hiddenIndex < 0 || static_cast<size_t>(hiddenIndex) >= hiddenFields.size())
        return toJava(env, errorJson("Unknown hidden field."));

    uint64_t shown = 0;
    std::string error;
    if (!nfsnl::saves::rr3ParseNum(shownText, shown, error))
        return toJava(env, errorJson(error));

    nfsnl::saves::Rr3Save save;
    if (!save.load(path, error)) return toJava(env, errorJson(error));

    auto keys = nfsnl::saves::loadKeys(keyFile);
    if (!save.calibrate(hiddenFields[static_cast<size_t>(hiddenIndex)], keys, shown, error))
        return toJava(env, errorJson(error));
    if (!nfsnl::saves::saveKeys(keyFile, keys))
        return toJava(env, errorJson("Could not save calibration keys."));
    return toJava(env, okJson());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeSetRr3SaveField(
    JNIEnv* env, jobject /* thiz */, jstring savePath, jstring keysPath,
    jstring fieldName, jstring valueText) {
    const std::string path = fromJava(env, savePath);
    const std::string keyFile = fromJava(env, keysPath);
    const std::string name = fromJava(env, fieldName);
    const std::string value = fromJava(env, valueText);

    nfsnl::saves::Rr3Save save;
    std::string error;
    if (!save.load(path, error)) return toJava(env, errorJson(error));

    const auto& hiddenFields = nfsnl::saves::rr3HiddenFields();
    auto keys = nfsnl::saves::loadKeys(keyFile);
    bool handled = false;
    for (const auto& hidden : hiddenFields) {
        if (name != hidden.field) continue;
        uint64_t parsed = 0;
        if (!nfsnl::saves::rr3ParseNum(value, parsed, error))
            return toJava(env, errorJson(error));
        if (!save.hiddenSet(hidden, keys, parsed, error))
            return toJava(env, errorJson(error));
        handled = true;
        break;
    }

    if (!handled) {
        nfsnl::saves::Rr3Rec* record = save.find(name);
        if (!record) return toJava(env, errorJson("Field not found in this save."));
        if (!record->setFromString(value, error))
            return toJava(env, errorJson(error));
    }

    std::string backupDir;
    if (!save.save(stampNow(), backupDir, error))
        return toJava(env, errorJson(error));
    return toJava(env, std::string("{\"ok\":true,\"error\":\"\",\"backup\":") +
                         jsonString(backupDir) + "}");
}




extern "C" JNIEXPORT jlong JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeCreateRr3TransformStream(
    JNIEnv* /* env */, jobject /* thiz */) {
    if (!android_nct::verifyAgainstUpstream()) return 0;
    try {
        return static_cast<jlong>(
            reinterpret_cast<intptr_t>(new android_nct::Stream()));
    } catch (const std::bad_alloc&) {
        return 0;
    } catch (...) {
        return 0;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeTransformRr3Chunk(
    JNIEnv* env, jobject /* thiz */, jlong handle, jbyteArray chunk, jint length) {
    auto* stream = reinterpret_cast<android_nct::Stream*>(
        static_cast<intptr_t>(handle));
    if (!stream || !chunk || length < 0 || length > env->GetArrayLength(chunk))
        return JNI_FALSE;
    if (length == 0) return JNI_TRUE;

    jbyte* data = env->GetByteArrayElements(chunk, nullptr);
    if (!data) return JNI_FALSE;
    uint8_t* bytes = reinterpret_cast<uint8_t*>(data);
    for (jint k = 0; k < length; ++k)
        bytes[k] ^= stream->next();
    env->ReleaseByteArrayElements(chunk, data, 0);
    return env->ExceptionCheck() ? JNI_FALSE : JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeFreeRr3TransformStream(
    JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    auto* stream = reinterpret_cast<android_nct::Stream*>(
        static_cast<intptr_t>(handle));
    delete stream;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeTransformRr3Data(
    JNIEnv* env, jobject /* thiz */, jbyteArray input) {
    gRr3TransformError.clear();
    if (!input) { gRr3TransformError = "No input data was supplied."; return nullptr; }
    const jsize length = env->GetArrayLength(input);
    if (length <= 0) { gRr3TransformError = "The selected file is empty."; return nullptr; }

    // Work directly from the Java array and reuse that same array for the
    // output. This avoids both an extra native input copy and a second Java
    // allocation for large assets such as the 14 MB career file.
    jbyte* source = env->GetByteArrayElements(input, nullptr);
    if (!source) {
        gRr3TransformError = "Android could not access the input data buffer.";
        return nullptr;
    }

    nfsnl::Bytes transformed;
    bool ok = false;
    try {
        ok = nfsnl::nctTransform(
            reinterpret_cast<const uint8_t*>(source),
            static_cast<size_t>(length), transformed);
    } catch (const std::bad_alloc&) {
        gRr3TransformError = "Not enough memory to decode this file. Close other apps and try again.";
    } catch (...) {
        gRr3TransformError = "The native RR3 transform failed unexpectedly.";
    }

    if (!ok || !gRr3TransformError.empty()) {
        env->ReleaseByteArrayElements(input, source, JNI_ABORT);
        if (gRr3TransformError.empty()) gRr3TransformError = "The RR3 data transform failed.";
        return nullptr;
    }
    if (transformed.size() != static_cast<size_t>(length)) {
        env->ReleaseByteArrayElements(input, source, JNI_ABORT);
        gRr3TransformError = "The RR3 transform returned an unexpected output length.";
        return nullptr;
    }

    std::memcpy(source, transformed.data(), transformed.size());
    // Mode 0 copies the modified bytes back if JNI gave us a temporary copy.
    env->ReleaseByteArrayElements(input, source, 0);
    return input;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeGetRr3TransformError(
    JNIEnv* env, jobject /* thiz */) {
    return toJava(env, gRr3TransformError.empty()
        ? "The RR3 data transform failed." : gRr3TransformError);
}


extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeTransformRr3Text(
    JNIEnv* env, jobject /* thiz */, jbyteArray input) {
    if (!input) return nullptr;
    const jsize length = env->GetArrayLength(input);
    if (length <= 0) return nullptr;

    nfsnl::Bytes source(static_cast<size_t>(length));
    env->GetByteArrayRegion(
        input, 0, length, reinterpret_cast<jbyte*>(source.data()));
    if (env->ExceptionCheck()) return nullptr;

    nfsnl::Bytes transformed;
    if (!nfsnl::rr3TextTransform(source.data(), source.size(), transformed))
        return nullptr;
    if (transformed.size() > static_cast<size_t>(std::numeric_limits<jsize>::max()))
        return nullptr;

    jbyteArray output = env->NewByteArray(static_cast<jsize>(transformed.size()));
    if (!output) return nullptr;
    env->SetByteArrayRegion(
        output, 0, static_cast<jsize>(transformed.size()),
        reinterpret_cast<const jbyte*>(transformed.data()));
    return output;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeRr3TextIsPlain(
    JNIEnv* env, jobject /* thiz */, jbyteArray input) {
    if (!input) return JNI_FALSE;
    const jsize length = env->GetArrayLength(input);
    if (length <= 0) return JNI_FALSE;

    nfsnl::Bytes source(static_cast<size_t>(length));
    env->GetByteArrayRegion(
        input, 0, length, reinterpret_cast<jbyte*>(source.data()));
    if (env->ExceptionCheck()) return JNI_FALSE;
    return nfsnl::rr3TextIsPlain(source.data(), source.size()) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeRr3TextFileIsPlain(
    JNIEnv* env, jobject /* thiz */, jstring pathText) {
    const std::string path = fromJava(env, pathText);
    return android_nct::textFileIsPlain(path) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeTransformRr3TextFile(
    JNIEnv* env, jobject /* thiz */, jstring inputPathText, jstring outputPathText) {
    const std::string inputPath = fromJava(env, inputPathText);
    const std::string outputPath = fromJava(env, outputPathText);
    try {
        return android_nct::transformTextFile(inputPath, outputPath);
    } catch (...) {
        return -1;
    }
}


extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeOpenDataAsText(
    JNIEnv* env, jobject /* thiz */, jstring fileName, jbyteArray input) {
    if (!input) return nullptr;
    const jsize length = env->GetArrayLength(input);
    if (length <= 0) return nullptr;

    const std::string path = fromJava(env, fileName);
    nfsnl::Bytes source(static_cast<size_t>(length));
    env->GetByteArrayRegion(
        input, 0, length, reinterpret_cast<jbyte*>(source.data()));
    if (env->ExceptionCheck()) return nullptr;

    std::string text;
    gDataEditError.clear();
    if (!nfsnl::dataEditableText(path, source.data(), source.size(), text, gDataEditError))
        return nullptr;
    return toJava(env, text);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeBuildEditedData(
    JNIEnv* env, jobject /* thiz */, jstring fileName, jstring editedText,
    jbyteArray original) {
    if (!original) return nullptr;
    const jsize length = env->GetArrayLength(original);
    if (length <= 0) return nullptr;

    const std::string path = fromJava(env, fileName);
    const std::string text = fromJava(env, editedText);
    nfsnl::Bytes source(static_cast<size_t>(length));
    env->GetByteArrayRegion(
        original, 0, length, reinterpret_cast<jbyte*>(source.data()));
    if (env->ExceptionCheck()) return nullptr;

    nfsnl::Bytes output;
    gDataEditError.clear();
    if (!nfsnl::dataFromEditedText(
            path, text, source.data(), source.size(), output, gDataEditError))
        return nullptr;
    if (output.size() > static_cast<size_t>(std::numeric_limits<jsize>::max()))
        return nullptr;

    jbyteArray result = env->NewByteArray(static_cast<jsize>(output.size()));
    if (!result) return nullptr;
    env->SetByteArrayRegion(
        result, 0, static_cast<jsize>(output.size()),
        reinterpret_cast<const jbyte*>(output.data()));
    return result;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeGetDataEditHelp(
    JNIEnv* env, jobject /* thiz */) {
    return toJava(
        env,
        "Supported RR3 data files are converted by the upstream data editor. "
        "The editor preserves the original file as a reference while building a new output file.");
}


extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeGetDataEditError(
    JNIEnv* env, jobject /* thiz */) {
    return toJava(env, gDataEditError.empty() ? "The data operation failed." : gDataEditError);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeUnwrapRr3Asset(
    JNIEnv* env, jobject /* thiz */, jstring fileName, jbyteArray input) {
    if (!input) return nullptr;
    const jsize length = env->GetArrayLength(input);
    if (length <= 0) return nullptr;

    const std::string name = fromJava(env, fileName);
    nfsnl::Bytes source(static_cast<size_t>(length));
    env->GetByteArrayRegion(
        input, 0, length, reinterpret_cast<jbyte*>(source.data()));
    if (env->ExceptionCheck()) return nullptr;

    nfsnl::Bytes output;
    std::string innerName;
    if (!nfsnl::rr3Unwrap(name, source.data(), source.size(), output, &innerName, nullptr))
        return nullptr;
    if (output.size() > static_cast<size_t>(std::numeric_limits<jsize>::max()))
        return nullptr;

    jbyteArray result = env->NewByteArray(static_cast<jsize>(output.size()));
    if (!result) return nullptr;
    env->SetByteArrayRegion(
        result, 0, static_cast<jsize>(output.size()),
        reinterpret_cast<const jbyte*>(output.data()));
    return result;
}


extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeInspectRr3Points(
    JNIEnv* env, jobject /* thiz */, jbyteArray input) {
    gRr3PointsError.clear();
    if (!input) {
        gRr3PointsError = "No RR3 .points data was supplied.";
        return toJava(env, errorJson(gRr3PointsError));
    }
    const jsize length = env->GetArrayLength(input);
    if (length < 4) {
        gRr3PointsError = "The selected .points file is too small.";
        return toJava(env, errorJson(gRr3PointsError));
    }

    nfsnl::Bytes source(static_cast<size_t>(length));
    env->GetByteArrayRegion(
        input, 0, length, reinterpret_cast<jbyte*>(source.data()));
    if (env->ExceptionCheck()) return nullptr;

    std::vector<nfsnl::Hardpoint> points;
    try {
        points = nfsnl::rr3ReadPoints(source.data(), source.size());
    } catch (...) {
        points.clear();
    }
    if (points.empty()) {
        gRr3PointsError = "Monkey Tool could not identify any editable points in this file.";
        return toJava(env, errorJson(gRr3PointsError));
    }

    std::ostringstream out;
    out << std::setprecision(9)
        << "{\"ok\":true,\"count\":" << points.size() << ",\"points\":[";
    for (size_t i = 0; i < points.size(); ++i) {
        const auto& point = points[i];
        if (i) out << ",";
        out << "{\"name\":" << jsonString(point.name)
            << ",\"x\":" << point.pos[0]
            << ",\"y\":" << point.pos[1]
            << ",\"z\":" << point.pos[2]
            << ",\"hinge\":" << (point.hinge ? "true" : "false")
            << ",\"basis\":[";
        for (int k = 0; k < 9; ++k) {
            if (k) out << ",";
            out << point.basis[k];
        }
        out << "]}";
    }
    out << "]}";
    return toJava(env, out.str());
}


extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeUpdateRr3Points(
    JNIEnv* env, jobject /* thiz */, jbyteArray input,
    jobjectArray namesArray, jfloatArray positionsArray, jfloatArray basesArray) {
    gRr3PointsError.clear();
    if (!input || !namesArray || !positionsArray || !basesArray) {
        gRr3PointsError = "The original points and edited values are required.";
        return nullptr;
    }
    const jsize length = env->GetArrayLength(input);
    const jsize count = env->GetArrayLength(namesArray);
    if (length < 4 || count <= 0 || count > 4096 ||
        env->GetArrayLength(positionsArray) != count * 3 ||
        env->GetArrayLength(basesArray) != count * 9) {
        gRr3PointsError = "The edited point list does not match the original file.";
        return nullptr;
    }

    nfsnl::Bytes output(static_cast<size_t>(length));
    env->GetByteArrayRegion(
        input, 0, length, reinterpret_cast<jbyte*>(output.data()));
    if (env->ExceptionCheck()) return nullptr;

    std::vector<jfloat> positions(static_cast<size_t>(count) * 3);
    std::vector<jfloat> bases(static_cast<size_t>(count) * 9);
    env->GetFloatArrayRegion(positionsArray, 0, count * 3, positions.data());
    env->GetFloatArrayRegion(basesArray, 0, count * 9, bases.data());
    if (env->ExceptionCheck()) return nullptr;

    std::vector<nfsnl::Hardpoint> original;
    try {
        original = nfsnl::rr3ReadPoints(output.data(), output.size());
    } catch (...) {
        original.clear();
    }
    if (original.size() != static_cast<size_t>(count)) {
        gRr3PointsError = "The .points file changed or could not be parsed consistently.";
        return nullptr;
    }

    int changed = 0;
    for (jsize i = 0; i < count; ++i) {
        jstring nameValue = static_cast<jstring>(env->GetObjectArrayElement(namesArray, i));
        if (!nameValue) {
            gRr3PointsError = "A point name is missing.";
            return nullptr;
        }
        const std::string name = fromJava(env, nameValue);
        env->DeleteLocalRef(nameValue);
        if (env->ExceptionCheck() || name != original[static_cast<size_t>(i)].name) {
            gRr3PointsError = "The edited point order no longer matches the source file.";
            return nullptr;
        }

        float pos[3];
        bool positionChanged = false;
        for (int k = 0; k < 3; ++k) {
            const float value = positions[static_cast<size_t>(i) * 3 + k];
            if (!std::isfinite(value)) {
                gRr3PointsError = "Point coordinates must be finite numbers.";
                return nullptr;
            }
            pos[k] = value;
            if (value != original[static_cast<size_t>(i)].pos[k]) positionChanged = true;
        }
        if (positionChanged) {
            if (!nfsnl::rr3PointsSetPosition(output, name, pos)) {
                gRr3PointsError = "Could not write the position for " + name + ".";
                return nullptr;
            }
            ++changed;
        }

        if (original[static_cast<size_t>(i)].hinge) {
            float basis[9];
            bool basisChanged = false;
            for (int k = 0; k < 9; ++k) {
                const float value = bases[static_cast<size_t>(i) * 9 + k];
                if (!std::isfinite(value)) {
                    gRr3PointsError = "Hinge orientation values must be finite numbers.";
                    return nullptr;
                }
                basis[k] = value;
                if (value != original[static_cast<size_t>(i)].basis[k]) basisChanged = true;
            }
            if (basisChanged) {
                if (!nfsnl::rr3PointsSetBasis(output, name, basis)) {
                    gRr3PointsError = "Could not write the hinge orientation for " + name + ".";
                    return nullptr;
                }
                ++changed;
            }
        }
    }

    // Re-read the built file. This catches a mismatched name or an unsupported
    // record before any output is offered to the user.
    std::vector<nfsnl::Hardpoint> verified;
    try {
        verified = nfsnl::rr3ReadPoints(output.data(), output.size());
    } catch (...) {
        verified.clear();
    }
    if (verified.size() != static_cast<size_t>(count)) {
        gRr3PointsError = "The rebuilt .points file failed its read-back check.";
        return nullptr;
    }
    for (jsize i = 0; i < count; ++i) {
        const auto& point = verified[static_cast<size_t>(i)];
        for (int k = 0; k < 3; ++k) {
            if (std::fabs(point.pos[k] - positions[static_cast<size_t>(i) * 3 + k]) > 0.0001f) {
                gRr3PointsError = "The saved coordinates did not pass verification for " +
                                  point.name + ".";
                return nullptr;
            }
        }
        if (point.hinge) {
            for (int k = 0; k < 9; ++k) {
                if (std::fabs(point.basis[k] - bases[static_cast<size_t>(i) * 9 + k]) > 0.0001f) {
                    gRr3PointsError = "The saved hinge orientation did not pass verification for " +
                                      point.name + ".";
                    return nullptr;
                }
            }
        }
    }

    if (output.size() > static_cast<size_t>(std::numeric_limits<jsize>::max())) {
        gRr3PointsError = "The edited .points file is too large to export.";
        return nullptr;
    }
    jbyteArray result = env->NewByteArray(static_cast<jsize>(output.size()));
    if (!result) return nullptr;
    env->SetByteArrayRegion(
        result, 0, static_cast<jsize>(output.size()),
        reinterpret_cast<const jbyte*>(output.data()));
    if (env->ExceptionCheck()) return nullptr;
    return result;
}


extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeWrapRr3PointsZ(
    JNIEnv* env, jobject /* thiz */, jbyteArray input) {
    if (!input) return nullptr;
    const jsize length = env->GetArrayLength(input);
    if (length <= 0) return nullptr;
    nfsnl::Bytes plain(static_cast<size_t>(length));
    env->GetByteArrayRegion(
        input, 0, length, reinterpret_cast<jbyte*>(plain.data()));
    if (env->ExceptionCheck()) return nullptr;
    nfsnl::Bytes wrapped;
    try {
        wrapped = nfsnl::rr3WrapZ(plain);
    } catch (...) {
        return nullptr;
    }
    if (wrapped.empty() ||
        wrapped.size() > static_cast<size_t>(std::numeric_limits<jsize>::max()))
        return nullptr;
    jbyteArray result = env->NewByteArray(static_cast<jsize>(wrapped.size()));
    if (!result) return nullptr;
    env->SetByteArrayRegion(
        result, 0, static_cast<jsize>(wrapped.size()),
        reinterpret_cast<const jbyte*>(wrapped.data()));
    return result;
}


extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeGetRr3PointsError(
    JNIEnv* env, jobject /* thiz */) {
    return toJava(
        env,
        gRr3PointsError.empty()
            ? "The RR3 points editor could not complete the operation."
            : gRr3PointsError);
}


extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeConvertRr3Audio(
    JNIEnv* env, jobject /* thiz */, jstring fileName, jbyteArray input) {
    if (!input) return nullptr;
    const jsize length = env->GetArrayLength(input);
    if (length <= 0) return nullptr;

    std::string name = fromJava(env, fileName);
    for (char& c : name) {
        if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a');
    }

    nfsnl::Bytes source(static_cast<size_t>(length));
    env->GetByteArrayRegion(
        input, 0, length, reinterpret_cast<jbyte*>(source.data()));
    if (env->ExceptionCheck()) return nullptr;

    nfsnl::Bytes wav;
    std::string error;
    bool converted = false;
    if (name.size() >= 4 && name.compare(name.size() - 4, 4, ".wem") == 0) {
        converted = nfsnl::wemToWav(source.data(), source.size(), wav, &error);
    } else if (name.size() >= 5 && name.compare(name.size() - 5, 5, ".gnsu") == 0) {
        converted = nfsnl::gnsuToWav(source.data(), source.size(), wav, &error);
    }
    if (!converted || wav.empty() ||
        wav.size() > static_cast<size_t>(std::numeric_limits<jsize>::max())) {
        gRr3AudioError = error.empty()
            ? "This file is not a supported RR3 WEM/GNSU audio stream."
            : error;
        return nullptr;
    }
    gRr3AudioError.clear();

    jbyteArray result = env->NewByteArray(static_cast<jsize>(wav.size()));
    if (!result) return nullptr;
    env->SetByteArrayRegion(
        result, 0, static_cast<jsize>(wav.size()),
        reinterpret_cast<const jbyte*>(wav.data()));
    return result;
}


extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeInspectRr3AudioBank(
    JNIEnv* env, jobject /* thiz */, jbyteArray input) {
    gRr3AudioError.clear();
    if (!input) {
        gRr3AudioError = "No Wwise sound-bank data was supplied.";
        return toJava(env, errorJson(gRr3AudioError));
    }

    const jsize length = env->GetArrayLength(input);
    if (length < 12) {
        gRr3AudioError = "The selected file is too small to be a Wwise sound bank.";
        return toJava(env, errorJson(gRr3AudioError));
    }

    nfsnl::Bytes source(static_cast<size_t>(length));
    env->GetByteArrayRegion(
        input, 0, length, reinterpret_cast<jbyte*>(source.data()));
    if (env->ExceptionCheck()) return nullptr;

    nfsnl::Bank bank;
    bool parsed = false;
    try {
        parsed = nfsnl::readBank(source.data(), source.size(), bank);
    } catch (...) {
        parsed = false;
    }
    if (!parsed) {
        gRr3AudioError = "This file is not a readable Wwise .bnk SoundBank.";
        return toJava(env, errorJson(gRr3AudioError));
    }

    for (const auto& entry : bank.entries) {
        if (entry.offset > source.size() ||
            entry.size > source.size() - entry.offset) {
            gRr3AudioError = "The SoundBank contains an invalid sound offset or size.";
            return toJava(env, errorJson(gRr3AudioError));
        }
    }

    std::ostringstream out;
    out << "{\"ok\":true"
        << ",\"bankId\":" << bank.id
        << ",\"version\":" << bank.version
        << ",\"hircObjects\":" << bank.hircObjects
        << ",\"sections\":[";
    for (size_t i = 0; i < bank.sections.size(); ++i) {
        if (i) out << ",";
        out << jsonString(bank.sections[i]);
    }
    out << "],\"sources\":[";
    for (size_t i = 0; i < bank.sources.size(); ++i) {
        if (i) out << ",";
        out << bank.sources[i];
    }
    out << "],\"entries\":[";
    for (size_t i = 0; i < bank.entries.size(); ++i) {
        const auto& entry = bank.entries[i];
        if (i) out << ",";
        out << "{\"id\":" << entry.id
            << ",\"offset\":" << static_cast<unsigned long long>(entry.offset)
            << ",\"size\":" << static_cast<unsigned long long>(entry.size)
            << ",\"kind\":" << jsonString(entry.kind)
            << ",\"codec\":" << entry.codec
            << ",\"channels\":" << entry.channels
            << ",\"sampleRate\":" << entry.sampleRate
            << ",\"samples\":" << entry.samples
            << "}";
    }
    out << "]}";
    return toJava(env, out.str());
}


extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeGetRr3AudioError(
    JNIEnv* env, jobject /* thiz */) {
    return toJava(
        env,
        gRr3AudioError.empty()
            ? "The RR3 audio conversion failed."
            : gRr3AudioError);
}


extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeInspectRr3Car(
    JNIEnv* env, jobject /* thiz */, jbyteArray input) {
    gRr3CarError.clear();
    if (!input) return toJava(env, errorJson("No car data was supplied."));
    const jsize length = env->GetArrayLength(input);
    if (length <= 0) return toJava(env, errorJson("The car data file is empty."));
    jbyte* bytes = env->GetByteArrayElements(input, nullptr);
    if (!bytes) return toJava(env, errorJson("Could not read the car data buffer."));

    nfsnl::Rr3Car car;
    bool ok = false;
    try {
        ok = nfsnl::rr3CarRead(reinterpret_cast<const uint8_t*>(bytes),
                               static_cast<size_t>(length), car);
    } catch (const std::bad_alloc&) {
        gRr3CarError = "Not enough memory to inspect this car file.";
    } catch (...) {
        gRr3CarError = "The native car parser failed unexpectedly.";
    }
    env->ReleaseByteArrayElements(input, bytes, JNI_ABORT);
    if (!ok) {
        if (gRr3CarError.empty()) gRr3CarError = car.why.empty()
            ? "This file does not match the RR3 car-data format." : car.why;
        return toJava(env, errorJson(gRr3CarError));
    }

    std::ostringstream out;
    out << "{\"ok\":true,\"fields\":[";
    const auto fields = nfsnl::rr3CarFields(car);
    for (size_t i = 0; i < fields.size(); ++i) {
        if (i) out << ',';
        out << "{\"key\":" << jsonString(fields[i].key)
            << ",\"label\":" << jsonString(fields[i].label)
            << ",\"value\":" << jsonString(fields[i].value)
            << ",\"text\":" << (fields[i].text ? "true" : "false") << '}';
    }
    out << "]}";
    return toJava(env, out.str());
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeSetRr3CarField(
    JNIEnv* env, jobject /* thiz */, jbyteArray input, jstring keyText, jstring valueText) {
    gRr3CarError.clear();
    if (!input) { gRr3CarError = "No car data was supplied."; return nullptr; }
    const jsize length = env->GetArrayLength(input);
    if (length <= 0) { gRr3CarError = "The car data file is empty."; return nullptr; }

    jbyte* bytes = env->GetByteArrayElements(input, nullptr);
    if (!bytes) { gRr3CarError = "Could not read the car data buffer."; return nullptr; }
    nfsnl::Rr3Car car;
    bool parsed = false;
    try {
        parsed = nfsnl::rr3CarRead(reinterpret_cast<const uint8_t*>(bytes),
                                   static_cast<size_t>(length), car);
    } catch (const std::bad_alloc&) {
        gRr3CarError = "Not enough memory to update this car file.";
    } catch (...) {
        gRr3CarError = "The native car parser failed unexpectedly.";
    }
    env->ReleaseByteArrayElements(input, bytes, JNI_ABORT);
    if (!parsed) {
        if (gRr3CarError.empty()) gRr3CarError = car.why.empty()
            ? "This file does not match the RR3 car-data format." : car.why;
        return nullptr;
    }

    std::string why;
    if (!nfsnl::rr3CarSet(car, fromJava(env, keyText), fromJava(env, valueText), why)) {
        gRr3CarError = why.empty() ? "The car field could not be changed." : why;
        return nullptr;
    }

    nfsnl::Bytes output;
    try {
        if (!nfsnl::rr3CarWrite(car, output, why)) {
            gRr3CarError = why.empty() ? "The car file could not be rebuilt." : why;
            return nullptr;
        }
    } catch (const std::bad_alloc&) {
        gRr3CarError = "Not enough memory to rebuild this car file.";
        return nullptr;
    } catch (...) {
        gRr3CarError = "The native car writer failed unexpectedly.";
        return nullptr;
    }
    if (output.size() > static_cast<size_t>(std::numeric_limits<jsize>::max())) {
        gRr3CarError = "The rebuilt car file is too large for Android.";
        return nullptr;
    }
    jbyteArray result = env->NewByteArray(static_cast<jsize>(output.size()));
    if (!result) { gRr3CarError = "Android could not allocate the rebuilt car file."; return nullptr; }
    env->SetByteArrayRegion(result, 0, static_cast<jsize>(output.size()),
                            reinterpret_cast<const jbyte*>(output.data()));
    if (env->ExceptionCheck()) {
        gRr3CarError = "Android could not copy the rebuilt car file.";
        return nullptr;
    }
    return result;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeGetRr3CarError(
    JNIEnv* env, jobject /* thiz */) {
    return toJava(env, gRr3CarError.empty() ? "The RR3 car operation failed." : gRr3CarError);
}



namespace {
std::vector<std::string> stringsFromJava(JNIEnv* env, jobjectArray array) {
    std::vector<std::string> out;
    if (!array) return out;
    const jsize count = env->GetArrayLength(array);
    out.reserve(static_cast<size_t>(count));
    for (jsize i = 0; i < count; ++i) {
        auto value = static_cast<jstring>(env->GetObjectArrayElement(array, i));
        out.push_back(fromJava(env, value));
        if (value) env->DeleteLocalRef(value);
    }
    return out;
}

bool makeParentDirectories(const std::string& filePath) {
    const size_t last = filePath.find_last_of('/');
    if (last == std::string::npos) return true;
    const std::string parent = filePath.substr(0, last);
    size_t start = !parent.empty() && parent[0] == '/' ? 1 : 0;
    for (size_t i = start; i <= parent.size(); ++i) {
        if (i != parent.size() && parent[i] != '/') continue;
        const std::string part = parent.substr(0, i);
        if (part.empty()) continue;
        if (mkdir(part.c_str(), 0700) != 0 && errno != EEXIST) return false;
    }
    return true;
}
} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeInspectRr3Liveries(
    JNIEnv* env, jobject /* thiz */, jbyteArray input) {
    if (!input) return toJava(env, errorJson("No livery-list data was supplied."));
    const jsize length = env->GetArrayLength(input);
    if (length <= 0) return toJava(env, errorJson("The livery-list file is empty."));

    jbyte* bytes = env->GetByteArrayElements(input, nullptr);
    if (!bytes) return toJava(env, errorJson("Could not read the livery-list buffer."));
    nfsnl::Bytes plain;
    bool transformed = false;
    try {
        size_t covered = 0;
        transformed = nfsnl::nctTransform(
            reinterpret_cast<const uint8_t*>(bytes),
            static_cast<size_t>(length), plain, &covered) && covered >= static_cast<size_t>(length);
    } catch (...) {
        transformed = false;
    }
    env->ReleaseByteArrayElements(input, bytes, JNI_ABORT);
    if (!transformed)
        return toJava(env, errorJson("The .liveries.bin.nct file could not be decoded."));

    nfsnl::Rr3Liveries liveries;
    bool parsed = false;
    try {
        parsed = nfsnl::rr3LiveriesRead(plain.data(), plain.size(), liveries);
    } catch (const std::bad_alloc&) {
        return toJava(env, errorJson("Not enough memory to inspect this livery list."));
    } catch (...) {
        return toJava(env, errorJson("The native livery-list parser failed."));
    }
    if (!parsed)
        return toJava(env, errorJson("This file does not match the RR3 livery-list format."));

    std::ostringstream out;
    out << "{\"ok\":true,\"car\":" << jsonString(liveries.car)
        << ",\"count\":" << liveries.liveries.size() << ",\"liveries\":[";
    for (size_t i = 0; i < liveries.liveries.size(); ++i) {
        const auto& item = liveries.liveries[i];
        if (i) out << ',';
        std::string texture;
        for (const auto& overrideEntry : item.overrides) {
            if (overrideEntry.second.compare(0, 7, "livery/") == 0) {
                texture = overrideEntry.second;
                break;
            }
        }
        out << "{\"file\":" << jsonString(item.file)
            << ",\"display\":" << jsonString(item.display)
            << ",\"texture\":" << jsonString(texture)
            << ",\"swatch\":" << jsonString(item.swatch)
            << ",\"logo\":" << jsonString(item.logo)
            << ",\"flag\":" << static_cast<unsigned>(item.flag)
            << ",\"arms\":" << jsonString(item.arms)
            << ",\"driver\":" << jsonString(item.driver)
            << ",\"red\":" << static_cast<unsigned>(item.rgb[0])
            << ",\"green\":" << static_cast<unsigned>(item.rgb[1])
            << ",\"blue\":" << static_cast<unsigned>(item.rgb[2])
            << ",\"overrides\":[";
        for (size_t j = 0; j < item.overrides.size(); ++j) {
            if (j) out << ',';
            out << "{\"slot\":" << item.overrides[j].first
                << ",\"path\":" << jsonString(item.overrides[j].second) << '}';
        }
        out << "],\"materials\":[";
        for (size_t j = 0; j < item.materials.size(); ++j) {
            if (j) out << ',';
            out << "{\"mesh\":" << item.materials[j].first
                << ",\"material\":" << item.materials[j].second << '}';
        }
        out << "]}";
    }
    out << "]}";
    return toJava(env, out.str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeInspectRr3LiveryStringTable(
    JNIEnv* env, jobject /* thiz */, jbyteArray input) {
    if (!input) return toJava(env, errorJson("No livery string-table data was supplied."));
    const jsize length = env->GetArrayLength(input);
    if (length < 4) return toJava(env, errorJson("The livery string table is empty or truncated."));
    jbyte* bytes = env->GetByteArrayElements(input, nullptr);
    if (!bytes) return toJava(env, errorJson("Could not read the livery string-table buffer."));
    nfsnl::Bytes plain;
    bool ok = false;
    try {
        size_t covered = 0;
        ok = nfsnl::nctTransform(
            reinterpret_cast<const uint8_t*>(bytes),
            static_cast<size_t>(length), plain, &covered) &&
            covered >= static_cast<size_t>(length);
    } catch (...) {
        ok = false;
    }
    env->ReleaseByteArrayElements(input, bytes, JNI_ABORT);
    if (!ok || plain.size() < 4)
        return toJava(env, errorJson("The livery string table could not be decoded."));

    auto readU32 = [&](size_t at, uint32_t& value) -> bool {
        if (at + 4 > plain.size()) return false;
        const uint8_t* p = plain.data() + at;
        value = static_cast<uint32_t>(p[0]) |
                (static_cast<uint32_t>(p[1]) << 8) |
                (static_cast<uint32_t>(p[2]) << 16) |
                (static_cast<uint32_t>(p[3]) << 24);
        return true;
    };

    uint32_t count = 0;
    if (!readU32(0, count) || count > 200000)
        return toJava(env, errorJson("The livery string-table count is invalid."));
    size_t cursor = 4;
    std::ostringstream out;
    out << "{\"ok\":true,\"count\":" << count << ",\"strings\":[";
    for (uint32_t i = 0; i < count; ++i) {
        uint32_t length = 0;
        if (!readU32(cursor, length) || length > plain.size() - std::min(cursor + 4, plain.size()))
            return toJava(env, errorJson("The livery string table contains a truncated string."));
        cursor += 4;
        if (length > plain.size() - cursor)
            return toJava(env, errorJson("The livery string table contains a truncated string."));
        if (i) out << ',';
        out << "{\"id\":" << i << ",\"value\":"
            << jsonString(std::string(reinterpret_cast<const char*>(plain.data() + cursor), length))
            << '}';
        cursor += length;
    }
    if (cursor != plain.size())
        return toJava(env, errorJson("The livery string table has unexpected trailing data."));
    out << "]}";
    return toJava(env, out.str());
}


namespace {
bool copyJavaByteArray(JNIEnv* env, jbyteArray input, nfsnl::Bytes& out) {
    if (!input) return false;
    const jsize length = env->GetArrayLength(input);
    if (length <= 0) return false;
    jbyte* bytes = env->GetByteArrayElements(input, nullptr);
    if (!bytes) return false;
    out.assign(reinterpret_cast<const uint8_t*>(bytes),
               reinterpret_cast<const uint8_t*>(bytes) + length);
    env->ReleaseByteArrayElements(input, bytes, JNI_ABORT);
    return true;
}

std::vector<std::string> readGameTextKeys(const nfsnl::Bytes& plain) {
    std::vector<std::string> keys;
    std::set<std::string> seen;
    static const char prefix[] = "GAMETEXT_";
    const size_t prefixLength = sizeof(prefix) - 1;

    auto addKey = [&](const char* value, size_t length) {
        if (length < prefixLength || length > 160 ||
            std::memcmp(value, prefix, prefixLength) != 0) return;
        for (size_t i = 0; i < length; ++i) {
            const uint8_t c = static_cast<uint8_t>(value[i]);
            const bool valid = (c >= 'A' && c <= 'Z') ||
                               (c >= '0' && c <= '9') || c == '_';
            if (!valid) return;
        }
        std::string key(value, length);
        if (seen.insert(key).second) keys.push_back(std::move(key));
    };

    // Most RR3 paint tables store strings as a little-endian 32-bit length
    // followed by the key. Keep supporting that representation.
    for (size_t at = 0; at + 4 + prefixLength <= plain.size(); ++at) {
        const uint8_t* p = plain.data() + at;
        const uint32_t length = static_cast<uint32_t>(p[0]) |
                                (static_cast<uint32_t>(p[1]) << 8) |
                                (static_cast<uint32_t>(p[2]) << 16) |
                                (static_cast<uint32_t>(p[3]) << 24);
        if (length >= prefixLength && length <= 160 &&
            length <= plain.size() - at - 4) {
            addKey(reinterpret_cast<const char*>(p + 4), length);
        }
    }

    // Some RR3 revisions embed the same keys as ordinary terminated ASCII
    // strings rather than length-prefixed values. Scan those too; otherwise
    // only the few entries using the first representation appear in the UI.
    for (size_t at = 0; at + prefixLength <= plain.size(); ++at) {
        if (std::memcmp(plain.data() + at, prefix, prefixLength) != 0) continue;
        size_t end = at;
        while (end < plain.size() && end - at < 160) {
            const uint8_t c = plain[end];
            const bool valid = (c >= 'A' && c <= 'Z') ||
                               (c >= '0' && c <= '9') || c == '_';
            if (!valid) break;
            ++end;
        }
        addKey(reinterpret_cast<const char*>(plain.data() + at), end - at);
    }
    // Some versions store Unity strings as UTF-16LE/BE. The old scan
    // only saw byte-oriented ASCII and silently missed those paint entries.
    for (size_t at = 0; at + prefixLength * 2 <= plain.size(); ++at) {
        for (int endian = 0; endian < 2; ++endian) {
            std::string wideKey;
            wideKey.reserve(64);
            bool validPrefix = true;
            for (size_t i = 0; i < prefixLength; ++i) {
                const uint8_t first = plain[at + i * 2];
                const uint8_t second = plain[at + i * 2 + 1];
                const uint8_t character = endian == 0 ? first : second;
                const uint8_t zero = endian == 0 ? second : first;
                if (character != static_cast<uint8_t>(prefix[i]) || zero != 0) {
                    validPrefix = false;
                    break;
                }
            }
            if (!validPrefix) continue;

            const size_t limit = std::min<size_t>(160, (plain.size() - at) / 2);
            for (size_t i = 0; i < limit; ++i) {
                const uint8_t first = plain[at + i * 2];
                const uint8_t second = plain[at + i * 2 + 1];
                const uint8_t character = endian == 0 ? first : second;
                const uint8_t zero = endian == 0 ? second : first;
                const bool valid = (character >= 'A' && character <= 'Z') ||
                                   (character >= '0' && character <= '9') ||
                                   character == '_';
                if (zero != 0 || !valid) break;
                wideKey.push_back(static_cast<char>(character));
            }
            addKey(wideKey.data(), wideKey.size());
        }
    }
    return keys;
}

std::string base64Encode(const uint8_t* data, size_t length) {
    static const char alphabet[] =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    std::string out;
    out.reserve(((length + 2) / 3) * 4);
    for (size_t i = 0; i < length; i += 3) {
        const uint32_t a = data[i];
        const uint32_t b = i + 1 < length ? data[i + 1] : 0;
        const uint32_t c = i + 2 < length ? data[i + 2] : 0;
        const uint32_t n = (a << 16) | (b << 8) | c;
        out.push_back(alphabet[(n >> 18) & 63]);
        out.push_back(alphabet[(n >> 12) & 63]);
        out.push_back(i + 1 < length ? alphabet[(n >> 6) & 63] : '=');
        out.push_back(i + 2 < length ? alphabet[n & 63] : '=');
    }
    return out;
}


uint32_t rr3ReadU32(const nfsnl::Bytes& b, size_t at) {
    if (at + 4 > b.size()) throw std::runtime_error("Truncated RR3 registry.");
    return static_cast<uint32_t>(b[at]) |
        (static_cast<uint32_t>(b[at + 1]) << 8) |
        (static_cast<uint32_t>(b[at + 2]) << 16) |
        (static_cast<uint32_t>(b[at + 3]) << 24);
}
void rr3WriteU32(nfsnl::Bytes& b, size_t at, uint32_t v) {
    if (at + 4 > b.size()) throw std::runtime_error("Truncated RR3 registry.");
    for (int i = 0; i < 4; ++i) b[at + i] = static_cast<uint8_t>(v >> (8 * i));
}
void rr3PutString(nfsnl::Bytes& b, const std::string& s) {
    const uint32_t n = static_cast<uint32_t>(s.size());
    for (int i = 0; i < 4; ++i) b.push_back(static_cast<uint8_t>(n >> (8 * i)));
    b.insert(b.end(), s.begin(), s.end());
}
nfsnl::Bytes rr3DecodeNct(const nfsnl::Bytes& raw, const char* label) {
    nfsnl::Bytes plain;
    if (raw.empty() || !nfsnl::nctTransform(raw.data(), raw.size(), plain) || plain.empty())
        throw std::runtime_error(std::string("Could not decode ") + label + ".");
    return plain;
}
nfsnl::Bytes rr3EncodeNct(const nfsnl::Bytes& plain, const char* label) {
    nfsnl::Bytes encoded;
    size_t uncertain = 0, pastPad = 0;
    if (plain.empty() || !nfsnl::nctEncode(plain.data(), plain.size(), encoded, &uncertain, &pastPad) ||
        encoded.size() != plain.size() || uncertain != 0)
        throw std::runtime_error(std::string("Could not safely encode ") + label + ".");
    return encoded;
}
std::string rr3Md5(const nfsnl::Bytes& bytes) {
    uint8_t digest[16];
    nfsnl::saves::md5(bytes.data(), bytes.size(), digest);
    static const char hex[] = "0123456789abcdef";
    std::string out;
    for (uint8_t b : digest) { out.push_back(hex[b >> 4]); out.push_back(hex[b & 15]); }
    return out;
}
nfsnl::Bytes rr3RemoveCardesc(const nfsnl::Bytes& plain, const std::string& wanted) {
    nfsnl::Bytes out;
    size_t at = 0;
    int removed = 0;
    while (at < plain.size()) {
        if (at + 4 > plain.size()) throw std::runtime_error("cardesc.list has a truncated string length.");
        const uint32_t n = rr3ReadU32(plain, at);
        if (n > plain.size() - at - 4) throw std::runtime_error("cardesc.list has a string outside the file.");
        std::string value(reinterpret_cast<const char*>(plain.data() + at + 4), n);
        if (value == wanted) ++removed;
        else out.insert(out.end(), plain.begin() + at, plain.begin() + at + 4 + n);
        at += 4 + n;
    }
    if (removed != 1) throw std::runtime_error("cardesc.list did not contain exactly one matching car entry.");
    return out;
}
struct Rr3AppearanceSpan { size_t start = 0, end = 0; uint32_t index = 0; std::string folder; };
std::vector<Rr3AppearanceSpan> rr3AppearanceSpans(const nfsnl::Bytes& plain) {
    if (plain.size() < 16) throw std::runtime_error("carappearances is too short.");
    const uint32_t count = rr3ReadU32(plain, 4);
    std::vector<Rr3AppearanceSpan> spans;
    for (size_t i = 8; i + 12 <= plain.size(); ++i) {
        const uint32_t n = rr3ReadU32(plain, i + 4);
        if (n < 6 || n > 96 || n > plain.size() - i - 8) continue;
        const uint8_t* s = plain.data() + i + 8;
        if (!(s[0] >= '0' && s[0] <= '9' && s[1] >= '0' && s[1] <= '9' &&
              s[2] >= '0' && s[2] <= '9' && s[3] >= '0' && s[3] <= '9' && s[4] == '_')) continue;
        bool valid = true;
        for (uint32_t k = 0; k < n && valid; ++k) {
            const uint8_t c = s[k];
            valid = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') ||
                c == '_' || c == '-' || c == '.' || c == '(' || c == ')';
        }
        if (!valid || rr3ReadU32(plain, i) > 100000) continue;
        if (!spans.empty() && i < spans.back().start + 8 + spans.back().folder.size()) continue;
        Rr3AppearanceSpan span;
        span.start = i;
        span.index = rr3ReadU32(plain, i);
        span.folder.assign(reinterpret_cast<const char*>(s), n);
        spans.push_back(std::move(span));
    }
    for (size_t i = 0; i < spans.size(); ++i)
        spans[i].end = i + 1 < spans.size() ? spans[i + 1].start : plain.size();
    if (spans.size() != count)
        throw std::runtime_error("carappearances record count does not match its header; refusing to modify it.");
    return spans;
}
nfsnl::Bytes rr3RemoveAppearance(const nfsnl::Bytes& plain, uint32_t appearance, const std::string& folder) {
    const auto spans = rr3AppearanceSpans(plain);
    nfsnl::Bytes out(plain.begin(), plain.begin() + 8);
    size_t removed = 0;
    for (const auto& span : spans) {
        if (span.index == appearance && span.folder == folder) { ++removed; continue; }
        out.insert(out.end(), plain.begin() + span.start, plain.begin() + span.end);
    }
    if (removed != 1) throw std::runtime_error("carappearances did not contain exactly one matching appearance record.");
    rr3WriteU32(out, 4, static_cast<uint32_t>(spans.size() - 1));
    return out;
}
nfsnl::Bytes rr3RemoveFixedCarRecord(const nfsnl::Bytes& plain, uint32_t id, size_t countAt,
                                    size_t recordsAt, size_t recordSize, const char* label) {
    if (plain.size() < recordsAt || (plain.size() - recordsAt) % recordSize != 0)
        throw std::runtime_error(std::string(label) + " has an invalid record layout.");
    const uint32_t count = rr3ReadU32(plain, countAt);
    if (plain.size() != recordsAt + static_cast<size_t>(count) * recordSize)
        throw std::runtime_error(std::string(label) + " count does not match its file size.");
    nfsnl::Bytes out(plain.begin(), plain.begin() + recordsAt);
    uint32_t removed = 0;
    for (uint32_t i = 0; i < count; ++i) {
        const size_t at = recordsAt + static_cast<size_t>(i) * recordSize;
        if (rr3ReadU32(plain, at) == id) { ++removed; continue; }
        out.insert(out.end(), plain.begin() + at, plain.begin() + at + recordSize);
    }
    if (removed != 1) throw std::runtime_error(std::string(label) + " did not contain exactly one record for this car ID.");
    rr3WriteU32(out, countAt, count - 1);
    return out;
}
nfsnl::Bytes rr3RemoveAssetListEntries(const nfsnl::Bytes& raw,
                                       const std::vector<std::string>& removedPaths,
                                       const std::vector<std::pair<std::string, nfsnl::Bytes>>& changedFiles) {
    nfsnl::Rr3AssetList list;
    if (!nfsnl::rr3AssetListRead(raw, list))
        throw std::runtime_error("asset_list_base.txtCache.txt could not be parsed.");
    auto normalise = [](std::string p) {
        std::replace(p.begin(), p.end(), '\\', '/');
        std::transform(p.begin(), p.end(), p.begin(), [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
        if (!p.empty() && p[0] != '/') p.insert(p.begin(), '/');
        return p;
    };
    std::set<std::string> exact;
    std::vector<std::string> prefixes;
    for (const auto& p : removedPaths) {
        std::string n = normalise(p);
        if (!n.empty() && n.back() == '/') prefixes.push_back(n);
        else exact.insert(n);
    }
    list.entries.erase(std::remove_if(list.entries.begin(), list.entries.end(), [&](const auto& entry) {
        const std::string p = normalise(entry.first);
        if (exact.count(p)) return true;
        return std::any_of(prefixes.begin(), prefixes.end(), [&](const std::string& prefix) {
            return p.compare(0, prefix.size(), prefix) == 0;
        });
    }), list.entries.end());
    for (const auto& changed : changedFiles) {
        const std::string md5 = rr3Md5(changed.second);
        // Existing RR3 assets must retain the official server digest. The game
        // compares asset_list_base against its download manifest; replacing an
        // existing digest with the locally edited bytes makes RR3 redownload
        // the stock file and overwrite the user's edit. New paths still get
        // their local digest because no official manifest entry exists yet.
        nfsnl::rr3AssetListSet(list, changed.first, md5, true);
    }
    return nfsnl::rr3AssetListWrite(list);
}

struct Rr3TextDocument {
    bool encrypted = false;
    std::vector<std::string> lines;
    std::vector<std::string> endings; // exact line ending after each line
};

bool rr3ReadTextDocument(const nfsnl::Bytes& raw, Rr3TextDocument& doc) {
    if (raw.empty()) return false;
    doc = Rr3TextDocument();
    doc.encrypted = !nfsnl::rr3TextIsPlain(raw.data(), raw.size());

    nfsnl::Bytes decoded;
    if (doc.encrypted) {
        if (!nfsnl::rr3TextTransform(raw.data(), raw.size(), decoded) ||
            decoded.size() != raw.size()) return false;
    } else {
        decoded = raw;
    }

    const std::string text(decoded.begin(), decoded.end());
    size_t start = 0;
    while (true) {
        size_t end = start;
        while (end < text.size() && text[end] != '\r' && text[end] != '\n') ++end;
        doc.lines.push_back(text.substr(start, end - start));
        if (end == text.size()) break;

        if (text[end] == '\r' && end + 1 < text.size() && text[end + 1] == '\n') {
            doc.endings.emplace_back("\r\n");
            start = end + 2;
        } else {
            doc.endings.emplace_back(1, text[end]);
            start = end + 1;
        }
        if (start == text.size()) {
            // Keep the final empty line when the source ends with a newline.
            doc.lines.emplace_back();
            break;
        }
    }
    return !doc.lines.empty() && doc.endings.size() + 1 == doc.lines.size();
}

std::string rr3JoinTextDocument(const Rr3TextDocument& doc) {
    std::string text;
    size_t reserve = 0;
    for (const auto& line : doc.lines) reserve += line.size();
    for (const auto& ending : doc.endings) reserve += ending.size();
    text.reserve(reserve);
    for (size_t i = 0; i < doc.lines.size(); ++i) {
        text += doc.lines[i];
        if (i < doc.endings.size()) text += doc.endings[i];
    }
    return text;
}

bool rr3EncodeTextDocument(const Rr3TextDocument& doc, nfsnl::Bytes& output) {
    const std::string plain = rr3JoinTextDocument(doc);
    nfsnl::Bytes input(plain.begin(), plain.end());
    if (!doc.encrypted) {
        output.swap(input);
        return true;
    }

    if (!nfsnl::rr3TextTransform(input.data(), input.size(), output) ||
        output.size() != input.size()) return false;

    // Never emit a rebuilt language file unless the same game cipher decodes
    // it byte-for-byte to the text we intended to write.
    nfsnl::Bytes roundTrip;
    if (!nfsnl::rr3TextTransform(output.data(), output.size(), roundTrip) ||
        roundTrip != input) {
        output.clear();
        return false;
    }
    return true;
}

bool rr3EnsureTextOutputTerminators(
    std::vector<nfsnl::Rr3CarOutput>& outputs, std::string& why) {
    for (auto& output : outputs) {
        const size_t slash = output.path.find_last_of("/\\");
        std::string leaf = slash == std::string::npos
            ? output.path : output.path.substr(slash + 1);
        std::transform(leaf.begin(), leaf.end(), leaf.begin(),
            [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
        const bool isGameText = leaf == "gametext.txt" ||
            (leaf.size() > 9 && leaf.compare(0, 5, "text_") == 0 &&
             leaf.compare(leaf.size() - 4, 4, ".txt") == 0);
        if (!isGameText) continue;

        Rr3TextDocument document;
        if (!rr3ReadTextDocument(output.data, document)) {
            why = "Could not decode " + output.path + " while finalising its text rows.";
            return false;
        }
        // RR3's line tables retain a final empty row. Rr3Texts::set() can
        // append a translation to a shorter table without that final CRLF;
        // then the final translation is not consistently read by the game.
        if (!document.lines.empty() && !document.lines.back().empty()) {
            const std::string ending = document.endings.empty()
                ? "\r\n" : document.endings.back();
            document.endings.push_back(ending);
            document.lines.emplace_back();
            nfsnl::Bytes encoded;
            if (!rr3EncodeTextDocument(document, encoded)) {
                why = "Could not safely re-encode " + output.path +
                    " after adding its final text-row terminator.";
                return false;
            }
            output.data.swap(encoded);
        }
    }
    return true;
}

std::string rr3KeyWithoutBom(const std::string& line) {
    if (line.size() >= 3 &&
        static_cast<uint8_t>(line[0]) == 0xEF &&
        static_cast<uint8_t>(line[1]) == 0xBB &&
        static_cast<uint8_t>(line[2]) == 0xBF) {
        return line.substr(3);
    }
    return line;
}

std::string rr3NormaliseGameTextKey(const std::string& key) {
    return key.compare(0, 9, "GAMETEXT_") == 0 ? key : "GAMETEXT_" + key;
}

bool rr3LoadPaintTextDocuments(const nfsnl::Bytes& gameText,
                               const nfsnl::Bytes& englishText,
                               Rr3TextDocument& keys,
                               Rr3TextDocument& english,
                               std::map<std::string, size_t>& keyLines,
                               std::string& why) {
    if (!rr3ReadTextDocument(gameText, keys)) {
        why = "Could not decode gametext.txt.";
        return false;
    }
    if (!rr3ReadTextDocument(englishText, english)) {
        why = "Could not decode text_en.txt.";
        return false;
    }

    if (keys.lines.size() != english.lines.size()) {
        why = "gametext.txt and text_en.txt have different line counts. No files were changed.";
        return false;
    }

    keyLines.clear();
    for (size_t i = 0; i < keys.lines.size(); ++i) {
        const std::string key = rr3KeyWithoutBom(keys.lines[i]);
        if (key.compare(0, 9, "GAMETEXT_") == 0) keyLines[key] = i;
    }
    if (keyLines.empty()) {
        why = "No GAMETEXT keys were found in gametext.txt.";
        return false;
    }
    return true;
}

std::string rr3PaintTextValue(const Rr3TextDocument& english,
                              const std::map<std::string, size_t>& keyLines,
                              const std::string& key) {
    const auto found = keyLines.find(rr3NormaliseGameTextKey(key));
    if (found == keyLines.end() || found->second >= english.lines.size()) return {};
    return rr3KeyWithoutBom(english.lines[found->second]);
}
 } // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeRemoveRr3CarRegistries(
    JNIEnv* env, jobject /* thiz */, jbyteArray carDataInput, jbyteArray cardescInput,
    jbyteArray appearancesInput, jbyteArray damageInput, jbyteArray suspensionInput,
    jbyteArray assetListInput, jstring folderText) {
    nfsnl::Bytes carData, cardescRaw, appearancesRaw, damageRaw, suspensionRaw, assetListRaw;
    const std::string folder = fromJava(env, folderText);
    try {
        if (folder.empty() || folder.find('/') != std::string::npos || folder.find('\\') != std::string::npos ||
            folder.find("..") != std::string::npos)
            throw std::runtime_error("Invalid vehicle model folder.");
        if (!copyJavaByteArray(env, carDataInput, carData) ||
            !copyJavaByteArray(env, cardescInput, cardescRaw) ||
            !copyJavaByteArray(env, appearancesInput, appearancesRaw) ||
            !copyJavaByteArray(env, damageInput, damageRaw) ||
            !copyJavaByteArray(env, suspensionInput, suspensionRaw) ||
            !copyJavaByteArray(env, assetListInput, assetListRaw))
            throw std::runtime_error("One or more required car registry files could not be read.");

        nfsnl::Rr3Car car;
        if (!nfsnl::rr3CarRead(carData.data(), carData.size(), car))
            throw std::runtime_error(car.why.empty() ? "The selected car data file is invalid." : car.why);
        uint32_t carId = 0, appearance = 0;
        for (const auto& field : nfsnl::rr3CarFields(car)) {
            if (field.key == "id") carId = static_cast<uint32_t>(std::strtoul(field.value.c_str(), nullptr, 10));
            else if (field.key == "appearance") appearance = static_cast<uint32_t>(std::strtoul(field.value.c_str(), nullptr, 10));
        }
        if (!carId) throw std::runtime_error("The selected car data file has no valid car ID.");

        nfsnl::Bytes cardesc = rr3DecodeNct(cardescRaw, "cardesc.list.nct");
        nfsnl::Bytes appearances = rr3DecodeNct(appearancesRaw, "carappearances.appearances.nct");
        nfsnl::Bytes damage = rr3DecodeNct(damageRaw, "cardamagethresholds.damage.nct");
        nfsnl::Bytes suspension = rr3DecodeNct(suspensionRaw, "suspensionbehaviour.suspensiondata.nct");

        const std::string descEntry = std::to_string(carId) + "_" + folder + ".bin";
        cardesc = rr3RemoveCardesc(cardesc, descEntry);
        appearances = rr3RemoveAppearance(appearances, appearance, folder);
        damage = rr3RemoveFixedCarRecord(damage, carId, 0, 4, 116, "cardamagethresholds");
        suspension = rr3RemoveFixedCarRecord(suspension, carId, 4, 8, 140, "suspensionbehaviour");

        const nfsnl::Bytes cardescEncoded = rr3EncodeNct(cardesc, "cardesc.list.nct");
        const nfsnl::Bytes appearancesEncoded = rr3EncodeNct(appearances, "carappearances.appearances.nct");
        const nfsnl::Bytes damageEncoded = rr3EncodeNct(damage, "cardamagethresholds.damage.nct");
        const nfsnl::Bytes suspensionEncoded = rr3EncodeNct(suspension, "suspensionbehaviour.suspensiondata.nct");

        const std::string dataPath = "vehicles/data/" + descEntry + ".nct";
        const std::string liveryPath = "vehicles/data/liveries/" + folder + ".liveries.bin.nct";
        const std::vector<std::string> removedPaths = {
            "vehicles/" + folder + "/",
            dataPath,
            liveryPath
        };
        const std::vector<std::pair<std::string, nfsnl::Bytes>> changedFiles = {
            {"vehicles/data/cardesc.list.nct", cardescEncoded},
            {"vehicles/data/carappearances.appearances.nct", appearancesEncoded},
            {"vehicles/data/cardamagethresholds.damage.nct", damageEncoded},
            {"vehicles/data/suspensionbehaviour.suspensiondata.nct", suspensionEncoded}
        };
        const nfsnl::Bytes assetList = rr3RemoveAssetListEntries(assetListRaw, removedPaths, changedFiles);

        std::ostringstream out;
        out << "{\"ok\":true,\"carId\":" << carId << ",\"appearance\":" << appearance << ",\"files\":[";
        const std::pair<const char*, const nfsnl::Bytes*> outputs[] = {
            {"vehicles/data/cardesc.list.nct", &cardescEncoded},
            {"vehicles/data/carappearances.appearances.nct", &appearancesEncoded},
            {"vehicles/data/cardamagethresholds.damage.nct", &damageEncoded},
            {"vehicles/data/suspensionbehaviour.suspensiondata.nct", &suspensionEncoded},
            {"asset_list_base.txtCache.txt", &assetList}
        };
        for (size_t i = 0; i < sizeof(outputs) / sizeof(outputs[0]); ++i) {
            if (i) out << ',';
            out << "{\"path\":" << jsonString(outputs[i].first)
                << ",\"data\":" << jsonString(base64Encode(outputs[i].second->data(), outputs[i].second->size())) << '}';
        }
        out << "]}";
        return toJava(env, out.str());
    } catch (const std::bad_alloc&) {
        return toJava(env, errorJson("Not enough memory to prepare the car registry updates. No depot files were changed."));
    } catch (const std::exception& error) {
        return toJava(env, errorJson(std::string(error.what()) + " No depot files were changed."));
    } catch (...) {
        return toJava(env, errorJson("The car registry removal failed unexpectedly. No depot files were changed."));
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeInspectRr3PaintLabels(
    JNIEnv* env, jobject /* thiz */, jbyteArray paintInput, jbyteArray packInput,
    jbyteArray gameTextInput, jbyteArray englishTextInput) {
    nfsnl::Bytes paintRaw, packRaw, gameText, englishText;
    if (!copyJavaByteArray(env, paintInput, paintRaw) ||
        !copyJavaByteArray(env, packInput, packRaw) ||
        !copyJavaByteArray(env, gameTextInput, gameText) ||
        !copyJavaByteArray(env, englishTextInput, englishText)) {
        return toJava(env, errorJson("One or more paint-label source files are missing or empty."));
    }

    nfsnl::Bytes paints, packs;
    try {
        size_t paintCovered = 0, packCovered = 0;
        if (!nfsnl::nctTransform(paintRaw.data(), paintRaw.size(), paints, &paintCovered) ||
            paintCovered < paintRaw.size() ||
            !nfsnl::nctTransform(packRaw.data(), packRaw.size(), packs, &packCovered) ||
            packCovered < packRaw.size()) {
            return toJava(env, errorJson("Could not decode custom.paints.nct or custom.paintpacks.nct."));
        }
    } catch (...) {
        return toJava(env, errorJson("The paint configuration decoder failed."));
    }

    Rr3TextDocument keys, english;
    std::map<std::string, size_t> keyLines;
    std::string why;
    if (!rr3LoadPaintTextDocuments(gameText, englishText, keys, english, keyLines, why)) {
        return toJava(env, errorJson(why));
    }

    const auto packKeys = readGameTextKeys(packs);
    const auto paintKeys = readGameTextKeys(paints);
    std::vector<std::string> specialLabels;
    for (const auto& key : packKeys) {
        const std::string prefix = "GAMETEXT_CUSTOMISATION_PAINTS_";
        // _SPECIAL is a category marker in the paint-pack table, not a
        // localisation string. Other entries remain visible even if this
        // game's gametext table has no editable English line for them.
        if (key.compare(0, prefix.size(), prefix) == 0 &&
            key.compare(key.size() >= 5 ? key.size() - 5 : 0, 5, "_NAME") != 0 &&
            key != "GAMETEXT_CUSTOMISATION_PAINTS_SPECIAL") {
            specialLabels.push_back(key);
        }
    }

    struct PaintOption {
        std::string materialKey;
        std::string colourKey;
    };
    std::vector<PaintOption> options;
    std::string pendingMaterial;
    const std::string materialPrefix = "GAMETEXT_CUSTOMISATION_PAINTS_";
    const std::string colourPrefix = "GAMETEXT_CUSTOMISATION_COLOUR_";
    const std::string colorPrefix = "GAMETEXT_CUSTOMISATION_COLOR_";
    for (const auto& key : paintKeys) {
        const bool isMaterialName =
            key.compare(0, materialPrefix.size(), materialPrefix) == 0 &&
            key.size() >= 5 && key.compare(key.size() - 5, 5, "_NAME") == 0;
        const bool isPaintTableEntry =
            key.compare(0, materialPrefix.size(), materialPrefix) == 0 &&
            key != "GAMETEXT_CUSTOMISATION_PAINTS_SPECIAL";
        const bool isColourName =
            key.compare(0, colourPrefix.size(), colourPrefix) == 0 ||
            key.compare(0, colorPrefix.size(), colorPrefix) == 0 ||
            (key.compare(0, 23, "GAMETEXT_CUSTOMISATION_") == 0 &&
             (key.find("COLOUR") != std::string::npos ||
              key.find("COLOR") != std::string::npos));

        if (isMaterialName) {
            if (!pendingMaterial.empty()) options.push_back({pendingMaterial, ""});
            pendingMaterial = key;
        } else if (isColourName || isPaintTableEntry) {
            // Some revisions use the PAINTS_* namespace for the colour too,
            // rather than the separate COLOUR_/COLOR_ prefixes. Keep those
            // entries visible instead of silently dropping everything but
            // the small subset matching the older naming convention.
            options.push_back({pendingMaterial, key});
            pendingMaterial.clear();
        }
    }
    if (!pendingMaterial.empty()) options.push_back({pendingMaterial, ""});

    std::ostringstream out;
    out << "{\"ok\":true,\"packLabels\":[";
    for (size_t i = 0; i < specialLabels.size(); ++i) {
        if (i) out << ',';
        const auto& key = specialLabels[i];
        out << "{\"key\":" << jsonString(key)
            << ",\"value\":" << jsonString(rr3PaintTextValue(english, keyLines, key))
            << ",\"editable\":" << (keyLines.find(key) != keyLines.end() ? "true" : "false") << '}';
    }
    out << "],\"paintOptions\":[";
    for (size_t i = 0; i < options.size(); ++i) {
        if (i) out << ',';
        const auto& option = options[i];
        const bool materialEditable = !option.materialKey.empty() &&
            keyLines.find(option.materialKey) != keyLines.end();
        const bool colourEditable = !option.colourKey.empty() &&
            keyLines.find(option.colourKey) != keyLines.end();
        out << "{\"materialKey\":" << jsonString(option.materialKey)
            << ",\"material\":" << jsonString(option.materialKey.empty() ? "" : rr3PaintTextValue(english, keyLines, option.materialKey))
            << ",\"materialEditable\":" << (materialEditable ? "true" : "false")
            << ",\"colourKey\":" << jsonString(option.colourKey)
            << ",\"colour\":" << jsonString(option.colourKey.empty() ? "" : rr3PaintTextValue(english, keyLines, option.colourKey))
            << ",\"colourEditable\":" << (colourEditable ? "true" : "false")
            << '}';
    }
    out << "]}";
    return toJava(env, out.str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeUpdateRr3PaintLabels(
    JNIEnv* env, jobject /* thiz */, jbyteArray gameTextInput, jbyteArray englishTextInput,
    jobjectArray keyArray, jobjectArray valueArray) {
    nfsnl::Bytes gameText, englishText;
    if (!copyJavaByteArray(env, gameTextInput, gameText) ||
        !copyJavaByteArray(env, englishTextInput, englishText)) {
        return toJava(env, errorJson("gametext.txt or text_en.txt is missing or empty."));
    }
    const jsize keyCount = keyArray ? env->GetArrayLength(keyArray) : 0;
    const jsize valueCount = valueArray ? env->GetArrayLength(valueArray) : 0;
    if (keyCount <= 0 || keyCount != valueCount || keyCount > 256) {
        return toJava(env, errorJson("Select at least one paint label to update."));
    }

    Rr3TextDocument keys, english;
    std::map<std::string, size_t> keyLines;
    std::string why;
    if (!rr3LoadPaintTextDocuments(gameText, englishText, keys, english, keyLines, why)) {
        return toJava(env, errorJson(why));
    }

    bool changed = false;
    for (jsize i = 0; i < keyCount; ++i) {
        auto keyObject = static_cast<jstring>(env->GetObjectArrayElement(keyArray, i));
        auto valueObject = static_cast<jstring>(env->GetObjectArrayElement(valueArray, i));
        if (!keyObject || !valueObject) {
            if (keyObject) env->DeleteLocalRef(keyObject);
            if (valueObject) env->DeleteLocalRef(valueObject);
            continue;
        }
        const std::string key = rr3NormaliseGameTextKey(fromJava(env, keyObject));
        const std::string value = fromJava(env, valueObject);
        env->DeleteLocalRef(keyObject);
        env->DeleteLocalRef(valueObject);

        if (key.empty() || value.empty()) continue;
        if (key.size() > 160 || value.size() > 160) {
            return toJava(env, errorJson("Paint labels must be no longer than 160 characters."));
        }
        const auto found = keyLines.find(key);
        if (found == keyLines.end() || found->second >= english.lines.size()) {
            return toJava(env, errorJson("The paint label key " + key + " does not exist in the indexed text files. No files were changed."));
        }

        std::string replacement = value;
        if (found->second == 0 && english.lines[0].size() >= 3 &&
            static_cast<uint8_t>(english.lines[0][0]) == 0xEF &&
            static_cast<uint8_t>(english.lines[0][1]) == 0xBB &&
            static_cast<uint8_t>(english.lines[0][2]) == 0xBF) {
            replacement = std::string("\xEF\xBB\xBF") + value;
        }
        if (english.lines[found->second] != replacement) {
            english.lines[found->second] = replacement;
            changed = true;
        }
    }

    if (!changed) {
        return toJava(env, errorJson("No paint-label changes were made."));
    }

    nfsnl::Bytes updatedEnglish;
    if (!rr3EncodeTextDocument(english, updatedEnglish) || updatedEnglish.empty()) {
        return toJava(env, errorJson("The updated text_en.txt failed its encoding check. No files were exported."));
    }

    std::ostringstream out;
    out << "{\"ok\":true,\"files\":[{\"name\":\"text_en.txt\",\"data\":"
        << jsonString(base64Encode(updatedEnglish.data(), updatedEnglish.size()))
        << "}]}";
    return toJava(env, out.str());
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeUpdateRr3Livery(
    JNIEnv* env, jobject /* thiz */, jbyteArray input, jint liveryIndex,
    jstring displayText, jstring swatchText, jstring logoText,
    jstring armsText, jstring driverText, jint flag,
    jint red, jint green, jint blue, jintArray meshArray, jintArray materialArray) {
    if (!input) return nullptr;
    const jsize length = env->GetArrayLength(input);
    if (length <= 0 || liveryIndex < 0) return nullptr;
    jbyte* bytes = env->GetByteArrayElements(input, nullptr);
    if (!bytes) return nullptr;

    nfsnl::Bytes plain;
    bool decoded = false;
    try {
        size_t covered = 0;
        decoded = nfsnl::nctTransform(
            reinterpret_cast<const uint8_t*>(bytes),
            static_cast<size_t>(length), plain, &covered) &&
            covered >= static_cast<size_t>(length);
    } catch (...) {
        decoded = false;
    }
    env->ReleaseByteArrayElements(input, bytes, JNI_ABORT);
    if (!decoded) return nullptr;

    nfsnl::Rr3Liveries liveries;
    try {
        if (!nfsnl::rr3LiveriesRead(plain.data(), plain.size(), liveries) ||
            static_cast<size_t>(liveryIndex) >= liveries.liveries.size()) return nullptr;
    } catch (...) {
        return nullptr;
    }
    if (red < 0 || red > 255 || green < 0 || green > 255 ||
        blue < 0 || blue > 255 || flag < 0 || flag > 255) return nullptr;

    const std::string display = fromJava(env, displayText);
    const std::string swatch = fromJava(env, swatchText);
    const std::string logo = fromJava(env, logoText);
    const std::string arms = fromJava(env, armsText);
    const std::string driver = fromJava(env, driverText);
    if (display.size() > 160 || swatch.size() > 1024 || logo.size() > 1024 ||
        arms.size() > 1024 || driver.size() > 1024) return nullptr;

    const jsize meshCount = meshArray ? env->GetArrayLength(meshArray) : 0;
    const jsize materialCount = materialArray ? env->GetArrayLength(materialArray) : 0;
    if (meshCount != materialCount || meshCount > 10000) return nullptr;
    std::vector<jint> meshes(static_cast<size_t>(meshCount));
    std::vector<jint> materials(static_cast<size_t>(materialCount));
    if (meshCount > 0) {
        env->GetIntArrayRegion(meshArray, 0, meshCount, meshes.data());
        env->GetIntArrayRegion(materialArray, 0, materialCount, materials.data());
        if (env->ExceptionCheck()) return nullptr;
    }
    for (jsize i = 0; i < meshCount; ++i) {
        if (meshes[static_cast<size_t>(i)] < 0 || materials[static_cast<size_t>(i)] < 0)
            return nullptr;
    }

    auto& item = liveries.liveries[static_cast<size_t>(liveryIndex)];
    item.display = display;
    item.swatch = swatch;
    item.logo = logo;
    item.arms = arms;
    item.driver = driver;
    item.flag = static_cast<uint8_t>(flag);
    item.rgb[0] = static_cast<uint8_t>(red);
    item.rgb[1] = static_cast<uint8_t>(green);
    item.rgb[2] = static_cast<uint8_t>(blue);
    item.materials.clear();
    for (jsize i = 0; i < meshCount; ++i) {
        item.materials.push_back({
            static_cast<uint32_t>(meshes[static_cast<size_t>(i)]),
            static_cast<uint32_t>(materials[static_cast<size_t>(i)])
        });
    }

    nfsnl::Bytes rebuilt = nfsnl::rr3LiveriesWrite(liveries);
    nfsnl::Bytes encoded;
    try {
        size_t covered = 0;
        if (!nfsnl::nctTransform(rebuilt.data(), rebuilt.size(), encoded, &covered) ||
            covered < rebuilt.size()) return nullptr;
    } catch (...) {
        return nullptr;
    }
    if (encoded.size() > static_cast<size_t>(std::numeric_limits<jsize>::max())) return nullptr;
    jbyteArray result = env->NewByteArray(static_cast<jsize>(encoded.size()));
    if (!result) return nullptr;
    env->SetByteArrayRegion(result, 0, static_cast<jsize>(encoded.size()),
                            reinterpret_cast<const jbyte*>(encoded.data()));
    if (env->ExceptionCheck()) return nullptr;
    return result;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeReplaceRr3Texture(
    JNIEnv* env, jobject /* thiz */, jstring assetPathText,
    jbyteArray originalArray, jbyteArray imageArray) {
    const std::string assetPath = fromJava(env, assetPathText);
    if (assetPath.empty() || !originalArray || !imageArray) return nullptr;
    const jsize originalLength = env->GetArrayLength(originalArray);
    const jsize imageLength = env->GetArrayLength(imageArray);
    if (originalLength <= 0 || imageLength <= 0) return nullptr;

    jbyte* originalBytes = env->GetByteArrayElements(originalArray, nullptr);
    if (!originalBytes) return nullptr;
    nfsnl::Bytes original(
        reinterpret_cast<const uint8_t*>(originalBytes),
        reinterpret_cast<const uint8_t*>(originalBytes) + originalLength);
    env->ReleaseByteArrayElements(originalArray, originalBytes, JNI_ABORT);

    jbyte* imageBytes = env->GetByteArrayElements(imageArray, nullptr);
    if (!imageBytes) return nullptr;
    nfsnl::Image picture;
    bool imageOk = false;
    try {
        imageOk = nfsnl::decodeImageFile(
            reinterpret_cast<const uint8_t*>(imageBytes),
            static_cast<size_t>(imageLength), picture);
    } catch (...) {
        imageOk = false;
    }
    env->ReleaseByteArrayElements(imageArray, imageBytes, JNI_ABORT);
    if (!imageOk) return nullptr;

    nfsnl::Bytes inner;
    std::string innerName;
    size_t frameCount = 0;
    const bool wrapped = nfsnl::rr3IsContainer(
        assetPath, original.data(), original.size());
    if (wrapped) {
        if (!nfsnl::rr3Unwrap(assetPath, original.data(), original.size(),
                              inner, &innerName, &frameCount)) return nullptr;
    } else {
        inner = original;
        innerName = assetPath;
    }

    nfsnl::Bytes imported;
    std::string report;
    bool importedOk = false;
    try {
        importedOk = nfsnl::importPicture(innerName, inner, picture, imported, report);
    } catch (...) {
        importedOk = false;
    }
    if (!importedOk || imported.empty()) return nullptr;

    nfsnl::Bytes output = wrapped ? nfsnl::rr3WrapZ(imported) : imported;
    if (output.size() > static_cast<size_t>(std::numeric_limits<jsize>::max())) return nullptr;
    jbyteArray result = env->NewByteArray(static_cast<jsize>(output.size()));
    if (!result) return nullptr;
    env->SetByteArrayRegion(result, 0, static_cast<jsize>(output.size()),
                            reinterpret_cast<const jbyte*>(output.data()));
    if (env->ExceptionCheck()) return nullptr;
    return result;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeUpdateRr3AssetList(
    JNIEnv* env, jobject /* thiz */, jbyteArray assetListArray,
    jstring assetPathText, jbyteArray updatedAssetArray) {
    const std::string assetPath = fromJava(env, assetPathText);
    if (assetPath.empty() || !assetListArray || !updatedAssetArray) return nullptr;
    const jsize listLength = env->GetArrayLength(assetListArray);
    const jsize assetLength = env->GetArrayLength(updatedAssetArray);
    if (listLength <= 0 || assetLength <= 0) return nullptr;

    jbyte* listBytes = env->GetByteArrayElements(assetListArray, nullptr);
    if (!listBytes) return nullptr;
    nfsnl::Bytes rawList(
        reinterpret_cast<const uint8_t*>(listBytes),
        reinterpret_cast<const uint8_t*>(listBytes) + listLength);
    env->ReleaseByteArrayElements(assetListArray, listBytes, JNI_ABORT);

    jbyte* assetBytes = env->GetByteArrayElements(updatedAssetArray, nullptr);
    if (!assetBytes) return nullptr;
    nfsnl::Bytes updatedAsset(
        reinterpret_cast<const uint8_t*>(assetBytes),
        reinterpret_cast<const uint8_t*>(assetBytes) + assetLength);
    env->ReleaseByteArrayElements(updatedAssetArray, assetBytes, JNI_ABORT);

    nfsnl::Rr3AssetList list;
    try {
        if (!nfsnl::rr3AssetListRead(rawList, list)) return nullptr;
    } catch (...) {
        return nullptr;
    }

    uint8_t digest[16];
    nfsnl::saves::md5(updatedAsset.data(), updatedAsset.size(), digest);
    static const char* hex = "0123456789abcdef";
    std::string md5;
    md5.reserve(32);
    for (uint8_t byte : digest) {
        md5.push_back(hex[(byte >> 4) & 0x0f]);
        md5.push_back(hex[byte & 0x0f]);
    }
    std::string expectedPath = "/" + assetPath;
    for (char& c : expectedPath) if (c == static_cast<char>(92)) c = '/';

    // For an existing asset, preserve the official server MD5 in the cache.
    // RR3 compares this cache with the server's asset list to decide whether
    // to download a file. Replacing the official digest with our edited file's
    // MD5 makes RR3 download the original asset again (often hanging at 99%).
    // A genuinely new path has no official digest, so rr3AssetListSet adds it
    // with the MD5 of the supplied bytes.
    std::string expectedDigest = md5;
    for (const auto& entry : list.entries) {
        if (entry.first == expectedPath) {
            expectedDigest = entry.second;
            break;
        }
    }
    nfsnl::rr3AssetListSet(list, assetPath, md5, true);

    nfsnl::Bytes output = nfsnl::rr3AssetListWrite(list);
    if (output.empty() || output.size() > static_cast<size_t>(std::numeric_limits<jsize>::max()))
        return nullptr;

    // Read the generated cache back and confirm the right digest is present:
    // the official digest for existing files, or the computed digest for new ones.
    nfsnl::Rr3AssetList verified;
    if (!nfsnl::rr3AssetListRead(output, verified)) return nullptr;
    bool digestVerified = false;
    for (const auto& entry : verified.entries) {
        if (entry.first == expectedPath) {
            digestVerified = entry.second == expectedDigest;
            break;
        }
    }
    if (!digestVerified) return nullptr;
    jbyteArray result = env->NewByteArray(static_cast<jsize>(output.size()));
    if (!result) return nullptr;
    env->SetByteArrayRegion(result, 0, static_cast<jsize>(output.size()),
                            reinterpret_cast<const jbyte*>(output.data()));
    if (env->ExceptionCheck()) return nullptr;
    return result;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeAddRr3Livery(
    JNIEnv* env, jobject /* thiz */,
    jstring carFolderText, jobjectArray assetPathArray, jobjectArray sourcePathArray,
    jstring outputDirectoryText, jstring liveryNameText, jint templateIndex,
    jint red, jint green, jint blue) {
    const std::string carFolder = fromJava(env, carFolderText);
    const std::string outputDirectory = fromJava(env, outputDirectoryText);
    const std::string liveryName = fromJava(env, liveryNameText);
    if (carFolder.empty() || outputDirectory.empty() || liveryName.empty())
        return toJava(env, errorJson("The car folder, output folder and livery name are required."));
    if (carFolder.find('/') != std::string::npos || carFolder.find('\\') != std::string::npos ||
        carFolder.find("..") != std::string::npos)
        return toJava(env, errorJson("Invalid car folder name."));
    if (red < 0 || red > 255 || green < 0 || green > 255 || blue < 0 || blue > 255)
        return toJava(env, errorJson("RGB values must be between 0 and 255."));
    if (liveryName.size() > 120)
        return toJava(env, errorJson("The livery display name is too long (maximum 120 UTF-8 bytes)."));

    const std::vector<std::string> assetsInput = stringsFromJava(env, assetPathArray);
    const std::vector<std::string> sourceFiles = stringsFromJava(env, sourcePathArray);
    if (assetsInput.empty() || assetsInput.size() != sourceFiles.size())
        return toJava(env, errorJson("The livery assets and their cached source files do not match."));

    std::vector<std::string> assets;
    std::map<std::string, std::string> pathByAsset;
    assets.reserve(assetsInput.size());
    for (size_t i = 0; i < assetsInput.size(); ++i) {
        const auto& asset = assetsInput[i];
        if (asset.empty() || asset[0] == '/' || asset.find("..") != std::string::npos ||
            asset.find('\\') != std::string::npos)
            return toJava(env, errorJson("An unsafe asset path was supplied."));
        if (std::find(assets.begin(), assets.end(), asset) == assets.end()) assets.push_back(asset);
        if (!sourceFiles[i].empty()) pathByAsset.emplace(asset, sourceFiles[i]);
    }

    const uint8_t sourceRgb[3] = {
        static_cast<uint8_t>(red), static_cast<uint8_t>(green), static_cast<uint8_t>(blue)
    };
    nfsnl::Rr3NewLivery spec;
    spec.name = liveryName;
    std::copy(sourceRgb, sourceRgb + 3, spec.rgb);
    spec.from = static_cast<int>(templateIndex);
    spec.repaint = true;

    auto readAsset = [&](const std::string& path, nfsnl::Bytes& output) -> bool {
        const auto found = pathByAsset.find(path);
        if (found == pathByAsset.end()) return false;
        return nfsnl::readFile(found->second, output);
    };

    std::vector<nfsnl::Rr3CarOutput> outputs;
    std::string report;
    bool ok = false;
    try {
        ok = nfsnl::rr3AddLiveries(
            carFolder, std::vector<nfsnl::Rr3NewLivery>{spec},
            assets, readAsset, outputs, report);
    } catch (const std::bad_alloc&) {
        return toJava(env, errorJson("Not enough native memory to add this livery. The original assets are unchanged."));
    } catch (...) {
        return toJava(env, errorJson("The RR3 livery writer failed unexpectedly. The original assets are unchanged."));
    }
    if (!ok || outputs.empty())
        return toJava(env, errorJson(report.empty() ? "The new livery could not be built." : report));

    std::ostringstream filesJson;
    filesJson << '[';
    for (size_t i = 0; i < outputs.size(); ++i) {
        const auto& item = outputs[i];
        if (item.path.empty() || item.path[0] == '/' || item.path.find("..") != std::string::npos ||
            item.path.find('\\') != std::string::npos)
            return toJava(env, errorJson("The livery writer returned an unsafe output path."));
        const std::string destination = outputDirectory + "/" + item.path;
        if (!makeParentDirectories(destination) || !nfsnl::writeFile(destination, item.data))
            return toJava(env, errorJson("Could not write livery output: " + item.path));
        if (i) filesJson << ',';
        filesJson << "{\"path\":" << jsonString(item.path)
                  << ",\"bytes\":" << item.data.size()
                  << ",\"note\":" << jsonString(item.note) << '}';
    }
    filesJson << ']';
    return toJava(env, "{\"ok\":true,\"report\":" + jsonString(report) +
        ",\"files\":" + filesJson.str() + "}");
}


namespace {
thread_local std::string gRr3CarCatalogueError;
std::string rr3CatalogueLower(std::string value) {
    for (char& c : value) if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a');
    return value;
}
std::string rr3CatalogueUnwrapName(std::string value) {
    const auto strip = [&](const char* suffix) {
        const size_t n = std::strlen(suffix);
        if (value.size() >= n && rr3CatalogueLower(value.substr(value.size() - n)) == suffix) {
            value.erase(value.size() - n);
            return true;
        }
        return false;
    };
    strip(".bin"); strip(".z");
    return value;
}
bool copyRr3CatalogueInputs(JNIEnv* env, jobjectArray pathArray, jobjectArray dataArray,
                            std::vector<std::string>& paths,
                            std::map<std::string, nfsnl::Bytes>& files) {
    if (!pathArray || !dataArray) return false;
    const jsize pathCount = env->GetArrayLength(pathArray);
    const jsize dataCount = env->GetArrayLength(dataArray);
    if (pathCount != dataCount || pathCount > 10000) return false;
    size_t total = 0;
    paths.reserve(static_cast<size_t>(pathCount));
    for (jsize i = 0; i < pathCount; ++i) {
        auto pathObject = static_cast<jstring>(env->GetObjectArrayElement(pathArray, i));
        auto dataObject = static_cast<jbyteArray>(env->GetObjectArrayElement(dataArray, i));
        if (!pathObject || !dataObject) {
            if (pathObject) env->DeleteLocalRef(pathObject);
            if (dataObject) env->DeleteLocalRef(dataObject);
            continue;
        }
        std::string path = rr3CatalogueUnwrapName(fromJava(env, pathObject));
        const jsize byteCount = env->GetArrayLength(dataObject);
        if (path.empty() || byteCount <= 0 || static_cast<size_t>(byteCount) > (64u << 20) ||
            total + static_cast<size_t>(byteCount) > (96u << 20)) {
            env->DeleteLocalRef(pathObject);
            env->DeleteLocalRef(dataObject);
            if (total + static_cast<size_t>(std::max(0, byteCount)) > (96u << 20))
                gRr3CarCatalogueError = "The selected car's sidecars exceed the 96 MiB memory limit.";
            continue;
        }
        nfsnl::Bytes bytes(static_cast<size_t>(byteCount));
        env->GetByteArrayRegion(dataObject, 0, byteCount, reinterpret_cast<jbyte*>(bytes.data()));
        env->DeleteLocalRef(pathObject);
        env->DeleteLocalRef(dataObject);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            gRr3CarCatalogueError = "Could not read one of the selected car's sidecar files.";
            return false;
        }
        total += bytes.size();
        std::string key = rr3CatalogueLower(path);
        paths.push_back(key);
        files[key] = std::move(bytes);
    }
    return !paths.empty() || pathCount == 0;
}
} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeInspectRr3CarCatalogue(
    JNIEnv* env, jobject /* thiz */, jobjectArray pathArray, jobjectArray dataArray) {
    gRr3CarCatalogueError.clear();
    std::vector<std::string> paths;
    std::map<std::string, nfsnl::Bytes> files;
    try {
        if (!copyRr3CatalogueInputs(env, pathArray, dataArray, paths, files))
            return toJava(env, errorJson(gRr3CarCatalogueError.empty()
                ? "The RR3 car catalogue input files could not be read." : gRr3CarCatalogueError));

        auto read = [&](const std::string& path, nfsnl::Bytes& output) -> bool {
            auto found = files.find(rr3CatalogueLower(path));
            if (found == files.end()) return false;
            output = found->second;
            return true;
        };
        const std::vector<nfsnl::Rr3CarInfo> cars = nfsnl::rr3ListCars(paths, read);
        std::ostringstream out;
        out << "{\"ok\":true,\"cars\":[";
        bool first = true;
        for (const nfsnl::Rr3CarInfo& car : cars) {
            if (!first) out << ',';
            first = false;
            out << "{\"id\":" << car.id
                << ",\"appearance\":" << car.appearance
                << ",\"readable\":" << (car.readable ? "true" : "false")
                << ",\"folder\":" << jsonString(car.folder)
                << ",\"modelFolder\":" << jsonString(car.modelFolder)
                << ",\"make\":" << jsonString(car.make)
                << ",\"model\":" << jsonString(car.model)
                << ",\"year\":" << jsonString(car.year)
                << ",\"class\":" << jsonString(car.cls)
                << ",\"drive\":" << jsonString(car.drive) << '}';
        }
        out << "]}";
        return toJava(env, out.str());
    } catch (const std::bad_alloc&) {
        return toJava(env, errorJson("Not enough native memory to read the RR3 car catalogue."));
    } catch (...) {
        return toJava(env, errorJson("The native RR3 car-catalogue reader failed unexpectedly."));
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeCreateRr3CarPackage(
    JNIEnv* env, jobject /* thiz */, jstring assetRootText, jobjectArray assetPathsArray,
    jstring donorText, jstring folderText, jstring makeText, jstring makeKeyText,
    jstring modelText, jstring outputRootText, jstring exteriorModelText,
    jstring interiorModelText) {
    const std::string assetRoot = fromJava(env, assetRootText);
    const std::string donor = fromJava(env, donorText);
    const std::string folder = fromJava(env, folderText);
    const std::string make = fromJava(env, makeText);
    const std::string makeKey = fromJava(env, makeKeyText);
    const std::string model = fromJava(env, modelText);
    const std::string outputRoot = fromJava(env, outputRootText);
    const std::string exteriorModel = fromJava(env, exteriorModelText);
    const std::string interiorModel = fromJava(env, interiorModelText);
    if (assetRoot.empty() || outputRoot.empty() || donor.empty() || folder.empty())
        return toJava(env, errorJson("The donor, new folder name, or working directory is missing."));
    if (!assetPathsArray)
        return toJava(env, errorJson("The indexed RR3 asset list is missing."));

    try {
        std::vector<std::string> assets;
        const jsize count = env->GetArrayLength(assetPathsArray);
        assets.reserve(static_cast<size_t>(count));
        for (jsize i = 0; i < count; ++i) {
            auto item = static_cast<jstring>(env->GetObjectArrayElement(assetPathsArray, i));
            std::string path = fromJava(env, item);
            if (item) env->DeleteLocalRef(item);
            if (path.empty() || path[0] == '/' || path.find("..") != std::string::npos)
                continue;
            std::replace(path.begin(), path.end(), '\\', '/');
            assets.push_back(std::move(path));
        }

        auto read = [&](const std::string& rel, nfsnl::Bytes& bytes) -> bool {
            if (rel.empty() || rel[0] == '/' || rel.find("..") != std::string::npos) return false;
            std::string safe = rel;
            std::replace(safe.begin(), safe.end(), '\\', '/');
            const std::filesystem::path path = std::filesystem::path(assetRoot) / safe;
            std::ifstream input(path, std::ios::binary);
            if (!input) return false;
            input.seekg(0, std::ios::end);
            const std::streamoff size = input.tellg();
            if (size < 0 || static_cast<uint64_t>(size) > (uint64_t(1) << 31)) return false;
            input.seekg(0, std::ios::beg);
            bytes.resize(static_cast<size_t>(size));
            if (size && !input.read(reinterpret_cast<char*>(bytes.data()), size)) return false;
            return true;
        };

        nfsnl::Rr3NewCarJob job;
        job.donor = donor;
        job.folder = folder;
        job.make = make;
        job.makeKey = makeKey;
        if (job.makeKey.empty() && !make.empty()) {
            std::string slug;
            for (unsigned char ch : make) {
                if (std::isalnum(ch)) slug.push_back(static_cast<char>(std::toupper(ch)));
                else if (!slug.empty() && slug.back() != '_') slug.push_back('_');
            }
            while (!slug.empty() && slug.back() == '_') slug.pop_back();
            job.makeKey = "CAR_MANUFACTURER_" + slug;
        }
        job.modelName = model;
        job.modelPath = exteriorModel;
        job.interiorPath = interiorModel;

        std::vector<nfsnl::Rr3CarOutput> outputs;
        std::string report;
        if (!nfsnl::rr3AddCar(job, assets, read, outputs, report))
            return toJava(env, errorJson(report.empty() ? "Monkey Tool could not create the new vehicle." : report));

        // New-car creation must retain the donor's original audio references.
        // The upstream add-car routine tries to clone/renumber sound samples;
        // if the depot index does not contain every matching sample, that can
        // leave the new data pointing at a non-existent audio path. Restore the
        // complete donor sound block verbatim and omit those cloned sidecars.
        {
            const std::string wantedDonor = job.donor;
            const auto cars = nfsnl::rr3ListCars(assets, read);
            auto donorInfo = std::find_if(cars.begin(), cars.end(), [&](const nfsnl::Rr3CarInfo& item) {
                return item.readable &&
                    (item.modelFolder == wantedDonor || item.folder == wantedDonor);
            });
            auto newData = std::find_if(outputs.begin(), outputs.end(), [&](const nfsnl::Rr3CarOutput& item) {
                std::string path = item.path;
                std::transform(path.begin(), path.end(), path.begin(), [](unsigned char ch) { return static_cast<char>(std::tolower(ch)); });
                const std::string suffix = "_" + job.folder + ".bin.nct";
                return path.rfind("vehicles/data/", 0) == 0 &&
                    path.size() >= suffix.size() &&
                    path.compare(path.size() - suffix.size(), suffix.size(), suffix) == 0;
            });
            if (donorInfo == cars.end() || newData == outputs.end()) {
                return toJava(env, errorJson("The new car was built, but its donor sound references could not be verified. No package was produced."));
            }
            nfsnl::Bytes donorRaw;
            nfsnl::Rr3Car donorCar, newCar;
            if (!read("vehicles/data/" + donorInfo->dataFile, donorRaw) ||
                !nfsnl::rr3CarRead(donorRaw.data(), donorRaw.size(), donorCar) ||
                !nfsnl::rr3CarRead(newData->data.data(), newData->data.size(), newCar)) {
                return toJava(env, errorJson("The donor or generated vehicle sound configuration could not be decoded. No package was produced."));
            }
            std::string soundWhy, soundWriteReport;
            nfsnl::Bytes restoredData;
            if (!nfsnl::rr3CarCopySound(newCar, donorCar, soundWhy) ||
                !nfsnl::rr3CarWrite(newCar, restoredData, soundWriteReport)) {
                return toJava(env, errorJson("Could not preserve the donor's original sound references: " +
                    (soundWhy.empty() ? soundWriteReport : soundWhy)));
            }
            newData->data = std::move(restoredData);
            outputs.erase(std::remove_if(outputs.begin(), outputs.end(), [](const nfsnl::Rr3CarOutput& item) {
                return item.note == "engine sample";
            }), outputs.end());
            report += "Sound: donor audio paths preserved exactly; no sound pointers were renumbered.\\n";
        }

        // A newly introduced manufacturer needs its own game-text key and
        // localized value. Existing manufacturer keys are left untouched.
        if (!job.make.empty() && !job.makeKey.empty()) {
            auto findOutput = [&](const std::string& path) -> nfsnl::Rr3CarOutput* {
                for (auto& item : outputs) if (item.path == path) return &item;
                return nullptr;
            };
            auto decodeText = [&](const nfsnl::Bytes& raw, nfsnl::Bytes& plain, bool& wasPlain) -> bool {
                wasPlain = nfsnl::rr3TextIsPlain(raw.data(), raw.size());
                if (wasPlain) { plain = raw; return true; }
                return nfsnl::rr3TextTransform(raw.data(), raw.size(), plain);
            };
            auto appendTextLine = [&](nfsnl::Bytes& raw, const std::string& line) -> bool {
                nfsnl::Bytes plain;
                bool wasPlain = false;
                if (!decodeText(raw, plain, wasPlain)) return false;
                std::string text(plain.begin(), plain.end());
                bool found = false;
                size_t start = 0;
                while (start <= text.size()) {
                    size_t end = text.find('\n', start);
                    if (end == std::string::npos) end = text.size();
                    size_t last = end;
                    if (last > start && text[last - 1] == '\r') --last;
                    if (text.compare(start, last - start, line) == 0) { found = true; break; }
                    if (end == text.size()) break;
                    start = end + 1;
                }
                if (!found) {
                    if (!text.empty() && text.back() != '\n') text.push_back('\n');
                    text += line;
                    text.push_back('\n');
                }
                nfsnl::Bytes updated(text.begin(), text.end());
                if (wasPlain) raw = std::move(updated);
                else if (!nfsnl::rr3TextTransform(updated.data(), updated.size(), raw)) return false;
                return true;
            };

            const std::string makeTextKey = "GAMETEXT_" + job.makeKey;
            nfsnl::Rr3CarOutput* gameText = findOutput("gametext.txt");
            if (!gameText) {
                nfsnl::Bytes original;
                if (read("gametext.txt", original)) {
                    outputs.push_back({"gametext.txt", std::move(original), "changed"});
                    gameText = &outputs.back();
                }
            }
            bool newBrandKey = false;
            if (gameText) {
                nfsnl::Bytes before = gameText->data;
                if (!appendTextLine(gameText->data, makeTextKey))
                    return toJava(env, errorJson("Could not update the manufacturer key in gametext.txt."));
                newBrandKey = gameText->data != before;
            }
            if (newBrandKey) {
                for (auto& item : outputs) {
                    const std::string leaf = std::filesystem::path(item.path).filename().string();
                    if (item.path.find('/') != std::string::npos ||
                        leaf.size() < 9 || leaf.compare(0, 5, "text_") != 0 ||
                        leaf.compare(leaf.size() - 4, 4, ".txt") != 0) continue;
                    if (!appendTextLine(item.data, job.make))
                        return toJava(env, errorJson("Could not add the new manufacturer name to " + leaf + "."));
                }
                report += "Manufacturer: added " + makeTextKey + " and its display name to available language files.\n";
            }
        }

        const std::filesystem::path destination(outputRoot);
        std::filesystem::create_directories(destination);
        for (const auto& item : outputs) {
            if (item.path.empty() || item.path[0] == '/' || item.path.find("..") != std::string::npos)
                return toJava(env, errorJson("The native creator returned an unsafe output path."));
            const std::filesystem::path target = destination / item.path;
            std::filesystem::create_directories(target.parent_path());
            std::ofstream file(target, std::ios::binary | std::ios::trunc);
            if (!file || (!item.data.empty() &&
                !file.write(reinterpret_cast<const char*>(item.data.data()),
                            static_cast<std::streamsize>(item.data.size()))))
                return toJava(env, errorJson("Could not write generated file: " + item.path));
        }
        std::ostringstream result;
        result << "{\"ok\":true,\"files\":" << outputs.size()
               << ",\"report\":" << jsonString(report) << '}';
        return toJava(env, result.str());
    } catch (const std::bad_alloc&) {
        return toJava(env, errorJson("Not enough memory to create the new car. No game files were changed."));
    } catch (const std::exception& e) {
        return toJava(env, errorJson(std::string("New-car creation failed: ") + e.what()));
    } catch (...) {
        return toJava(env, errorJson("New-car creation failed unexpectedly. No game files were changed."));
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeInspectRr3Career(
    JNIEnv* env, jobject /* thiz */, jbyteArray input) {
    gRr3CareerError.clear();
    if (!input) return toJava(env, errorJson("No career data was supplied."));
    const jsize length = env->GetArrayLength(input);
    if (length <= 0) return toJava(env, errorJson("The career data file is empty."));
    jbyte* bytes = env->GetByteArrayElements(input, nullptr);
    if (!bytes) return toJava(env, errorJson("Could not read the career data buffer."));

    nfsnl::Bytes plain;
    nfsnl::Rr3Career career;
    bool parsed = false;
    std::string why;
    try {
        if (!nfsnl::nctTransform(reinterpret_cast<const uint8_t*>(bytes),
                                 static_cast<size_t>(length), plain)) {
            why = "The NCT transform failed.";
        } else {
            parsed = nfsnl::rr3CareerRead(plain.data(), plain.size(), career, why);
        }
    } catch (const std::bad_alloc&) {
        gRr3CareerError = "Not enough memory to inspect this career file. Close other apps and try again.";
    } catch (...) {
        gRr3CareerError = "The native career parser failed unexpectedly.";
    }
    env->ReleaseByteArrayElements(input, bytes, JNI_ABORT);
    if (!parsed) {
        if (gRr3CareerError.empty()) gRr3CareerError = why.empty()
            ? "This file does not match the supported RR3 career format." : why;
        return toJava(env, errorJson(gRr3CareerError));
    }

    size_t eventCount = 0;
    for (const auto& tier : career.tiers) eventCount += tier.events.size();
    std::ostringstream out;
    out << "{\"ok\":true,\"version\":" << career.version
        << ",\"tracks\":" << career.tracks.size()
        << ",\"seriesCount\":" << career.series.size()
        << ",\"tiersCount\":" << career.tiers.size()
        << ",\"superGroups\":" << career.superGroups.size()
        << ",\"eventsCount\":" << eventCount
        << ",\"series\":[";
    for (size_t i = 0; i < career.series.size(); ++i) {
        const auto& series = career.series[i];
        if (i) out << ',';
        out << "{\"index\":" << i
            << ",\"id\":" << series.id()
            << ",\"type\":" << series.type()
            << ",\"titleKey\":" << jsonString(series.titleKey())
            << ",\"descriptionKey\":" << jsonString(series.descKey()) << '}';
    }
    out << "],\"tiers\":[";
    for (size_t i = 0; i < career.tiers.size(); ++i) {
        const auto& tier = career.tiers[i];
        if (i) out << ',';
        out << "{\"id\":" << tier.id()
            << ",\"seriesId\":" << tier.seriesId()
            << ",\"index\":" << tier.indexInSeries()
            << ",\"nameKey\":" << jsonString(tier.head.size() > 0 ? tier.head[0].s : std::string{})
            << ",\"displayKey\":" << jsonString(tier.head.size() > 1 ? tier.head[1].s : std::string{})
            << ",\"cars\":" << tier.cars.size()
            << ",\"allowedCars\":[";
        for (size_t carIndex = 0; carIndex < tier.cars.size(); ++carIndex) {
            if (carIndex) out << ',';
            out << tier.cars[carIndex].first;
        }
        out << "],\"events\":" << tier.events.size() << '}';
    }
    std::vector<int32_t> eventTypes;
    for (const auto& tier : career.tiers)
        for (const auto& event : tier.events) eventTypes.push_back(event.type());
    std::sort(eventTypes.begin(), eventTypes.end());
    eventTypes.erase(std::unique(eventTypes.begin(), eventTypes.end()), eventTypes.end());
    out << "],\"menu\":[";
    auto appendHub = [&](const nfsnl::Bytes& bytes) {
        size_t offset = 0;
        bool valid = true;
        auto readU32 = [&]() -> uint32_t {
            if (!valid || offset + 4 > bytes.size()) { valid = false; return 0; }
            uint32_t value = (uint32_t)bytes[offset] |
                ((uint32_t)bytes[offset + 1] << 8) |
                ((uint32_t)bytes[offset + 2] << 16) |
                ((uint32_t)bytes[offset + 3] << 24);
            offset += 4;
            return value;
        };
        auto readI32 = [&]() -> int32_t { return (int32_t)readU32(); };
        auto readU8 = [&]() -> uint8_t {
            if (!valid || offset >= bytes.size()) { valid = false; return 0; }
            return bytes[offset++];
        };
        auto readCount = [&]() -> uint32_t {
            int32_t value = readI32();
            if (!valid || value < 0 || value > 1000000) { valid = false; return 0; }
            return (uint32_t)value;
        };
        auto readString = [&]() -> std::string {
            uint32_t length = readU32();
            if (!valid || length > 0x800 || length > bytes.size() - offset) {
                valid = false;
                return {};
            }
            std::string value(reinterpret_cast<const char*>(bytes.data() + offset), length);
            offset += length;
            return value;
        };

        int32_t hubSeriesId = readI32();
        std::vector<std::vector<int32_t>> lists(3);
        for (auto& list : lists) {
            uint32_t count = readCount();
            for (uint32_t i = 0; i < count && valid; ++i) list.push_back(readI32());
        }
        readI32();
        std::vector<std::string> headerStrings;
        for (int i = 0; i < 5 && valid; ++i) headerStrings.push_back(readString());
        const uint8_t hubEnabled = readU8();
        readI32();
        std::vector<std::string> footerStrings;
        for (int i = 0; i < 14 && valid; ++i) footerStrings.push_back(readString());

        struct HubCard {
            int32_t seriesId;
            std::string image;
            std::string titleKey;
            std::string descriptionKey;
        };
        std::vector<HubCard> cards;
        uint32_t cardCount = readCount();
        for (uint32_t i = 0; i < cardCount && valid; ++i) {
            HubCard card{};
            card.seriesId = readI32();
            std::vector<std::string> fields;
            for (int k = 0; k < 5 && valid; ++k) fields.push_back(readString());
            readI32();
            readString();
            if (fields.size() == 5) {
                card.image = fields[0];
                card.titleKey = fields[1];
                card.descriptionKey = fields[2];
                cards.push_back(std::move(card));
            }
        }
        if (!valid) {
            out << "{\"parseError\":true}";
            return;
        }
        out << "{\"seriesId\":" << hubSeriesId << ",\"seriesLists\":[";
        for (size_t i = 0; i < lists.size(); ++i) {
            if (i) out << ',';
            out << '[';
            for (size_t j = 0; j < lists[i].size(); ++j) {
                if (j) out << ',';
                out << lists[i][j];
            }
            out << ']';
        }
        out << "],\"headerStrings\":[";
        for (size_t i = 0; i < headerStrings.size(); ++i) {
            if (i) out << ',';
            out << jsonString(headerStrings[i]);
        }
        out << "],\"footerStrings\":[";
        for (size_t i = 0; i < footerStrings.size(); ++i) {
            if (i) out << ',';
            out << jsonString(footerStrings[i]);
        }
        out << "],\"enabled\":" << static_cast<unsigned>(hubEnabled)
            << ",\"cards\":[";
        for (size_t i = 0; i < cards.size(); ++i) {
            if (i) out << ',';
            const auto& card = cards[i];
            out << "{\"seriesId\":" << card.seriesId
                << ",\"image\":" << jsonString(card.image)
                << ",\"titleKey\":" << jsonString(card.titleKey)
                << ",\"descriptionKey\":" << jsonString(card.descriptionKey) << '}';
        }
        out << "]}";
    };
    std::function<void(const nfsnl::Rr3GroupNode&)> appendNode;
    appendNode = [&](const nfsnl::Rr3GroupNode& node) {
        out << "{\"type\":" << node.type
            << ",\"nameKey\":" << jsonString(node.base.size() > 0 ? node.base[0].s : std::string{})
            << ",\"flavourKey\":" << jsonString(node.base.size() > 1 ? node.base[1].s : std::string{})
            << ",\"card\":" << jsonString(node.base.size() > 3 ? node.base[3].s : std::string{})
            << ",\"parentCardStrings\":[";
        for (size_t field = 0; field < node.base2.size(); ++field) {
            if (field) out << ',';
            out << jsonString(node.base2[field].s);
        }
        out << "],\"pages\":[";
        for (size_t p = 0; p < node.pages.size(); ++p) {
            if (p) out << ',';
            out << '[';
            for (size_t q = 0; q < node.pages[p].size(); ++q) {
                if (q) out << ',';
                out << node.pages[p][q];
            }
            out << ']';
        }
        out << "],\"hub\":";
        if (node.type == 2 && !node.type2.empty()) appendHub(node.type2);
        else out << "null";
        out << ",\"children\":[";
        for (size_t c = 0; c < node.children.size(); ++c) {
            if (c) out << ',';
            appendNode(node.children[c]);
        }
        out << "]}";
    };
    for (size_t i = 0; i < career.superGroups.size(); ++i) {
        if (i) out << ',';
        const auto& group = career.superGroups[i];
        out << "{\"kind\":" << group.kind
            << ",\"name\":" << jsonString(group.name)
            << ",\"card\":" << jsonString(group.card)
            << ",\"groups\":[";
        for (size_t j = 0; j < group.groups.size(); ++j) {
            if (j) out << ',';
            appendNode(group.groups[j]);
        }
        out << "]}";
    }
    out << "],\"eventTypes\":[";
    for (size_t i = 0; i < eventTypes.size(); ++i) {
        if (i) out << ',';
        out << eventTypes[i];
    }
    out << "],\"trackNames\":[";
    for (size_t i = 0; i < career.tracks.size(); ++i) {
        if (i) out << ',';
        out << jsonString(career.tracks[i].empty() ? std::string{} : career.tracks[i][0].s);
    }
    out << "]}";
    return toJava(env, out.str());
}


extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeInspectRr3CareerFile(
    JNIEnv* env, jobject /* thiz */, jstring plainPath) {
    gRr3CareerError.clear();
    const std::string path = fromJava(env, plainPath);
    nfsnl::Bytes plain;
    nfsnl::Rr3Career career;
    std::string why;
    bool parsed = false;
    try {
        if (path.empty() || !nfsnl::readFile(path, plain) || plain.empty())
            return toJava(env, errorJson("Could not read the decoded career file from temporary storage."));
        parsed = nfsnl::rr3CareerRead(plain.data(), plain.size(), career, why);
    } catch (const std::bad_alloc&) {
        gRr3CareerError = "Not enough native memory to load or inspect the career database.";
    } catch (...) {
        gRr3CareerError = "The career file could not be loaded or parsed safely.";
    }
    if (!parsed) {
        if (gRr3CareerError.empty()) gRr3CareerError = why.empty()
            ? "This file does not match the supported RR3 career format." : why;
        return toJava(env, errorJson(gRr3CareerError));
    }

    size_t eventCount = 0;
    for (const auto& tier : career.tiers) eventCount += tier.events.size();
    std::ostringstream out;
    out << "{\"ok\":true,\"version\":" << career.version
        << ",\"tracks\":" << career.tracks.size()
        << ",\"seriesCount\":" << career.series.size()
        << ",\"tiersCount\":" << career.tiers.size()
        << ",\"superGroups\":" << career.superGroups.size()
        << ",\"eventsCount\":" << eventCount
        << ",\"series\":[";
    for (size_t i = 0; i < career.series.size(); ++i) {
        const auto& series = career.series[i];
        if (i) out << ',';
        out << "{\"id\":" << series.id()
            << ",\"type\":" << series.type()
            << ",\"titleKey\":" << jsonString(series.titleKey())
            << ",\"descriptionKey\":" << jsonString(series.descKey()) << '}';
    }
    out << "],\"tiers\":[";
    for (size_t i = 0; i < career.tiers.size(); ++i) {
        const auto& tier = career.tiers[i];
        if (i) out << ',';
        out << "{\"id\":" << tier.id()
            << ",\"seriesId\":" << tier.seriesId()
            << ",\"index\":" << tier.indexInSeries()
            << ",\"nameKey\":" << jsonString(tier.head.size() > 0 ? tier.head[0].s : std::string{})
            << ",\"displayKey\":" << jsonString(tier.head.size() > 1 ? tier.head[1].s : std::string{})
            << ",\"cars\":" << tier.cars.size()
            << ",\"allowedCars\":[";
        for (size_t carIndex = 0; carIndex < tier.cars.size(); ++carIndex) {
            if (carIndex) out << ',';
            out << tier.cars[carIndex].first;
        }
        out << "],\"events\":" << tier.events.size() << '}';
    }
    std::vector<int32_t> eventTypes;
    for (const auto& tier : career.tiers)
        for (const auto& event : tier.events) eventTypes.push_back(event.type());
    std::sort(eventTypes.begin(), eventTypes.end());
    eventTypes.erase(std::unique(eventTypes.begin(), eventTypes.end()), eventTypes.end());
    out << "],\"eventTypes\":[";
    for (size_t i = 0; i < eventTypes.size(); ++i) {
        if (i) out << ',';
        out << eventTypes[i];
    }
    out << "],\"trackNames\":[";
    for (size_t i = 0; i < career.tracks.size(); ++i) {
        if (i) out << ',';
        out << jsonString(career.tracks[i].empty() ? std::string{} : career.tracks[i][0].s);
    }
    out << "]}";
    return toJava(env, out.str());
}


extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeInspectRr3CareerTierFile(
    JNIEnv* env, jobject /* thiz */, jstring plainPath, jint seriesId, jint tierId) {
    const std::string path = fromJava(env, plainPath);
    if (path.empty() || seriesId < 0 || tierId < 0)
        return toJava(env, errorJson("The career cache path, series ID or tier ID is invalid."));
    try {
        nfsnl::Bytes plain;
        if (!nfsnl::readFile(path, plain) || plain.empty())
            return toJava(env, errorJson("Could not read the decoded events.dat cache file."));
        nfsnl::Rr3Career career;
        std::string why;
        if (!nfsnl::rr3CareerRead(plain.data(), plain.size(), career, why))
            return toJava(env, errorJson(why.empty() ? "Could not parse events.dat." : why));
        const auto tier = std::find_if(career.tiers.begin(), career.tiers.end(),
            [&](const nfsnl::Rr3Tier& item) {
                return item.id() == tierId && item.seriesId() == seriesId;
            });
        if (tier == career.tiers.end())
            return toJava(env, errorJson("The selected tier was not found in this series."));
        std::ostringstream out;
        out << "{\"ok\":true,\"seriesId\":" << seriesId
            << ",\"tierId\":" << tierId << ",\"allowedCars\":[";
        for (size_t i = 0; i < tier->cars.size(); ++i) {
            if (i) out << ',';
            out << tier->cars[i].first;
        }
        out << "],\"eventItems\":[";
        for (size_t i = 0; i < tier->events.size(); ++i) {
            const auto& event = tier->events[i];
            if (i) out << ',';
            out << "{\"id\":" << event.id()
                << ",\"type\":" << event.type()
                << ",\"track\":" << jsonString(event.track())
                << ",\"laps\":" << event.laps()
                << ",\"fame\":" << event.fame()
                << ",\"reward\":" << event.reward() << '}';
        }
        out << "]}";
        return toJava(env, out.str());
    } catch (const std::bad_alloc&) {
        return toJava(env, errorJson("Not enough memory to load this tier's events."));
    } catch (...) {
        return toJava(env, errorJson("The native Career tier inspector failed unexpectedly."));
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeExportRr3CareerText(
    JNIEnv* env, jobject /* thiz */, jstring plainPath, jstring textPath) {
    gRr3CareerError.clear();
    const std::string sourcePath = fromJava(env, plainPath);
    const std::string outputPath = fromJava(env, textPath);
    if (sourcePath.empty() || outputPath.empty())
        return toJava(env, errorJson("The career cache paths are missing."));
    try {
        nfsnl::Bytes plain;
        if (!nfsnl::readFile(sourcePath, plain) || plain.empty())
            return toJava(env, errorJson("Could not read the decoded events.dat cache file."));
        nfsnl::Rr3Career career;
        std::string why;
        if (!nfsnl::rr3CareerRead(plain.data(), plain.size(), career, why))
            return toJava(env, errorJson(why.empty() ? "This is not a supported RR3 career database." : why));
        std::string editable;
        if (!careerToEditableText(career, editable, why))
            return toJava(env, errorJson(why));
        if (!nfsnl::writeFile(outputPath,
                reinterpret_cast<const uint8_t*>(editable.data()), editable.size()))
            return toJava(env, errorJson("Could not write the editable career .txt file to cache."));
        size_t events = 0;
        for (const auto& tier : career.tiers) events += tier.events.size();
        std::ostringstream result;
        result << "{\"ok\":true,\"series\":" << career.series.size()
               << ",\"tiers\":" << career.tiers.size()
               << ",\"events\":" << events << ",\"textBytes\":" << editable.size() << '}';
        return toJava(env, result.str());
    } catch (const std::bad_alloc&) {
        return toJava(env, errorJson("Not enough native memory to create the editable career text. The source file is unchanged."));
    } catch (...) {
        return toJava(env, errorJson("The career text export failed unexpectedly. The source file is unchanged."));
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeBuildRr3CareerText(
    JNIEnv* env, jobject /* thiz */, jstring plainPath, jstring textPath, jstring outputPath) {
    gRr3CareerError.clear();
    const std::string sourcePath = fromJava(env, plainPath);
    const std::string editablePath = fromJava(env, textPath);
    const std::string rebuiltPath = fromJava(env, outputPath);
    if (sourcePath.empty() || editablePath.empty() || rebuiltPath.empty())
        return toJava(env, errorJson("One or more career editor cache paths are missing."));
    try {
        nfsnl::Bytes plain, textBytes;
        if (!nfsnl::readFile(sourcePath, plain) || plain.empty())
            return toJava(env, errorJson("The original decoded events.dat cache file is missing."));
        if (!nfsnl::readFile(editablePath, textBytes) || textBytes.empty())
            return toJava(env, errorJson("The editable career .txt file is empty or missing."));
        nfsnl::Rr3Career career;
        std::string why;
        if (!nfsnl::rr3CareerRead(plain.data(), plain.size(), career, why))
            return toJava(env, errorJson(why.empty() ? "The original events.dat could not be parsed." : why));
        const std::string editable(textBytes.begin(), textBytes.end());
        if (!careerApplyEditableText(career, editable, why))
            return toJava(env, errorJson(why.empty() ? "The editable career text is invalid." : why));
        if (!rr3CareerSanitizeCustomHubPromotions(career, nullptr, why))
            return toJava(env, errorJson(why.empty()
                ? "Could not remove inherited promotions from custom season hubs." : why));
        nfsnl::Bytes rebuilt = nfsnl::rr3CareerWrite(career);
        if (rebuilt.empty()) return toJava(env, errorJson("The RR3 career writer produced an empty file."));
        nfsnl::Rr3Career verify;
        std::string verifyWhy;
        if (!nfsnl::rr3CareerRead(rebuilt.data(), rebuilt.size(), verify, verifyWhy) ||
            verify.series.size() != career.series.size() ||
            verify.tiers.size() != career.tiers.size())
            return toJava(env, errorJson("The rebuilt career database failed validation: " + verifyWhy));
        if (rr3CareerHasCustomHubPromotions(verify, nullptr))
            return toJava(env, errorJson(
                "The rebuilt career database still contains inherited promotion data in a custom season hub."));
        if (!nfsnl::writeFile(rebuiltPath, rebuilt))
            return toJava(env, errorJson("Could not write the rebuilt events.dat file to cache."));
        std::ostringstream result;
        result << "{\"ok\":true,\"bytes\":" << rebuilt.size() << '}';
        return toJava(env, result.str());
    } catch (const std::bad_alloc&) {
        return toJava(env, errorJson("Not enough native memory to rebuild events.dat. The original and editable text are unchanged."));
    } catch (...) {
        return toJava(env, errorJson("The RR3 career writer failed unexpectedly. The original and editable text are unchanged."));
    }
}


namespace {
bool rr3NativeSafePath(const std::string& path) {
    if (path.empty() || path[0] == '/' || path.find('\\') != std::string::npos) return false;
    std::stringstream parts(path);
    std::string part;
    while (std::getline(parts, part, '/')) {
        if (part.empty() || part == "." || part == "..") return false;
    }
    return true;
}

bool rr3NativeLoadAssetPaths(JNIEnv* env, jobjectArray array, std::vector<std::string>& assets) {
    if (!array) return false;
    const jsize count = env->GetArrayLength(array);
    if (count <= 0 || count > 250000) return false;
    assets.reserve(static_cast<size_t>(count));
    for (jsize i = 0; i < count; ++i) {
        auto item = static_cast<jstring>(env->GetObjectArrayElement(array, i));
        if (!item) continue;
        std::string path = fromJava(env, item);
        env->DeleteLocalRef(item);
        std::replace(path.begin(), path.end(), '\\', '/');
        if (!rr3NativeSafePath(path)) continue;
        assets.push_back(std::move(path));
    }
    return !assets.empty();
}

bool rr3NativeReadAsset(const std::string& root, const std::string& relativePath,
                        nfsnl::Bytes& output) {
    if (!rr3NativeSafePath(relativePath)) return false;
    const std::filesystem::path file = std::filesystem::path(root) / relativePath;
    std::ifstream input(file, std::ios::binary);
    if (!input) return false;
    input.seekg(0, std::ios::end);
    const std::streamoff size = input.tellg();
    if (size < 0 || static_cast<uint64_t>(size) > (uint64_t(1) << 31)) return false;
    input.seekg(0, std::ios::beg);
    output.resize(static_cast<size_t>(size));
    if (size && !input.read(reinterpret_cast<char*>(output.data()), size)) return false;
    return true;
}

bool rr3NativeWriteOutputs(const std::string& root,
                           const std::vector<nfsnl::Rr3CarOutput>& outputs,
                           std::string& why) {
    if (root.empty() || outputs.empty()) {
        why = "The RR3 package has no output files or working directory.";
        return false;
    }
    std::set<std::string> written;
    for (const auto& output : outputs) {
        std::string relative = output.path;
        std::replace(relative.begin(), relative.end(), '\\', '/');
        if (!rr3NativeSafePath(relative)) {
            why = "The native RR3 writer returned an unsafe depot path: " + output.path;
            return false;
        }
        std::string key = relative;
        std::transform(key.begin(), key.end(), key.begin(),
            [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
        if (!written.insert(key).second) {
            why = "The native RR3 writer returned the same depot path more than once: " + relative;
            return false;
        }
        const std::filesystem::path target = std::filesystem::path(root) / relative;
        std::error_code ec;
        std::filesystem::create_directories(target.parent_path(), ec);
        if (ec) {
            why = "Could not create the output directory for " + relative + ": " + ec.message();
            return false;
        }
        std::ofstream file(target, std::ios::binary | std::ios::trunc);
        if (!file) {
            why = "Could not create the staged output file " + relative + ".";
            return false;
        }
        if (!output.data.empty()) {
            file.write(reinterpret_cast<const char*>(output.data.data()),
                       static_cast<std::streamsize>(output.data.size()));
        }
        file.flush();
        if (!file) {
            why = "Could not write the complete staged output file " + relative + ".";
            return false;
        }
    }
    return true;
}

std::string rr3NativePackageJson(size_t fileCount, const std::string& report,
                                 int32_t madeId = -1) {
    std::ostringstream out;
    out << "{\"ok\":true,\"files\":" << fileCount;
    if (madeId >= 0) out << ",\"id\":" << madeId;
    out << ",\"report\":" << jsonString(report) << '}';
    return out.str();
}

struct Rr3NativeTrackRecord {
    std::vector<std::pair<uint32_t, std::string>> fields;
};

bool rr3NativeReadTrackRecord(const nfsnl::Bytes& bytes, Rr3NativeTrackRecord& record) {
    record.fields.clear();
    size_t at = 0;
    while (at < bytes.size()) {
        if (bytes.size() - at < 8) return false;
        const uint32_t hash =
            static_cast<uint32_t>(bytes[at]) |
            (static_cast<uint32_t>(bytes[at + 1]) << 8) |
            (static_cast<uint32_t>(bytes[at + 2]) << 16) |
            (static_cast<uint32_t>(bytes[at + 3]) << 24);
        const uint32_t length =
            static_cast<uint32_t>(bytes[at + 4]) |
            (static_cast<uint32_t>(bytes[at + 5]) << 8) |
            (static_cast<uint32_t>(bytes[at + 6]) << 16) |
            (static_cast<uint32_t>(bytes[at + 7]) << 24);
        at += 8;
        if (length > bytes.size() - at) return false;
        record.fields.push_back({
            hash,
            std::string(reinterpret_cast<const char*>(bytes.data() + at), length)
        });
        at += length;
    }
    return !record.fields.empty();
}

nfsnl::Bytes rr3NativeWriteTrackRecord(const Rr3NativeTrackRecord& record) {
    nfsnl::Bytes out;
    for (const auto& field : record.fields) {
        const uint32_t values[] = {
            field.first, static_cast<uint32_t>(field.second.size())
        };
        for (uint32_t value : values)
            for (int byte = 0; byte < 4; ++byte)
                out.push_back(static_cast<uint8_t>(value >> (byte * 8)));
        out.insert(out.end(), field.second.begin(), field.second.end());
    }
    return out;
}

bool rr3ResolveCareerTextPath(const std::vector<std::string>& assets,
                              std::string& relativePath, std::string& why) {
    if (relativePath.find('/') != std::string::npos ||
        relativePath.find('\\') != std::string::npos) return true;
    auto lower = [](std::string value) {
        std::transform(value.begin(), value.end(), value.begin(),
            [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
        return value;
    };
    const std::string wanted = lower(relativePath);
    std::vector<std::string> matches;
    for (const auto& asset : assets) {
        const size_t slash = asset.find_last_of("/\\");
        const std::string leaf = slash == std::string::npos ? asset : asset.substr(slash + 1);
        if (lower(leaf) == wanted) matches.push_back(asset);
    }
    std::sort(matches.begin(), matches.end());
    matches.erase(std::unique(matches.begin(), matches.end()), matches.end());
    if (matches.size() == 1) {
        relativePath = matches.front();
        return true;
    }
    if (matches.empty()) {
        why = "The changed localized text file " + relativePath +
            " could not be matched to an indexed depot path.";
    } else {
        why = "More than one indexed depot file is named " + relativePath +
            "; refusing to write localized text to an ambiguous path.";
    }
    return false;
}

std::string rr3NativeSlug(const std::string& value) {
    std::string slug;
    for (unsigned char ch : value) {
        if ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') ||
            (ch >= '0' && ch <= '9')) {
            slug.push_back(static_cast<char>(std::toupper(ch)));
        } else if (!slug.empty() && slug.back() != '_') {
            slug.push_back('_');
        }
    }
    while (!slug.empty() && slug.back() == '_') slug.pop_back();
    return slug;
}
} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeBuildRr3CarEditorPackage(
    JNIEnv* env, jobject /* thiz */, jstring assetRootText,
    jobjectArray assetPathsArray, jbyteArray inputArray, jstring carPathText,
    jobjectArray fieldKeysArray, jobjectArray fieldValuesArray,
    jstring outputRootText) {
    const std::string assetRoot = fromJava(env, assetRootText);
    const std::string outputRoot = fromJava(env, outputRootText);
    const std::string carPath = fromJava(env, carPathText);
    if (assetRoot.empty() || outputRoot.empty() || carPath.empty() || !inputArray)
        return toJava(env, errorJson("The indexed car asset, source data or output folder is missing."));

    std::vector<std::string> assets;
    if (!rr3NativeLoadAssetPaths(env, assetPathsArray, assets))
        return toJava(env, errorJson("The indexed RR3 asset list is missing or invalid."));
    const auto pathIt = std::find_if(assets.begin(), assets.end(), [&](const std::string& path) {
        return path == carPath;
    });
    if (pathIt == assets.end())
        return toJava(env, errorJson("The selected car file is no longer in the indexed RR3 depot. Re-index and reopen it."));

    const jsize inputLength = env->GetArrayLength(inputArray);
    if (inputLength <= 0)
        return toJava(env, errorJson("The selected car data file is empty."));
    jbyte* inputBytes = env->GetByteArrayElements(inputArray, nullptr);
    if (!inputBytes)
        return toJava(env, errorJson("Could not read the selected car data."));
    nfsnl::Bytes original(
        reinterpret_cast<const uint8_t*>(inputBytes),
        reinterpret_cast<const uint8_t*>(inputBytes) + inputLength);
    env->ReleaseByteArrayElements(inputArray, inputBytes, JNI_ABORT);

    const jsize keyCount = fieldKeysArray ? env->GetArrayLength(fieldKeysArray) : 0;
    const jsize valueCount = fieldValuesArray ? env->GetArrayLength(fieldValuesArray) : 0;
    if (keyCount <= 0 || keyCount != valueCount || keyCount > 128)
        return toJava(env, errorJson("Select at least one valid car field to update."));

    auto read = [&](const std::string& path, nfsnl::Bytes& bytes) -> bool {
        return rr3NativeReadAsset(assetRoot, path, bytes);
    };
    try {
        nfsnl::Bytes indexedOriginal;
        if (!read(carPath, indexedOriginal) || indexedOriginal != original)
            return toJava(env, errorJson(
                "The car file changed after it was opened. Reopen it and reapply your edits; the newer depot file was not overwritten."));

        nfsnl::Rr3Car car;
        if (!nfsnl::rr3CarRead(original.data(), original.size(), car))
            return toJava(env, errorJson(car.why.empty()
                ? "The selected file is not a valid RR3 car-data file." : car.why));

        std::set<std::string> changedFields;
        for (jsize i = 0; i < keyCount; ++i) {
            auto keyObject = static_cast<jstring>(env->GetObjectArrayElement(fieldKeysArray, i));
            auto valueObject = static_cast<jstring>(env->GetObjectArrayElement(fieldValuesArray, i));
            if (!keyObject || !valueObject) {
                if (keyObject) env->DeleteLocalRef(keyObject);
                if (valueObject) env->DeleteLocalRef(valueObject);
                return toJava(env, errorJson("A changed car field was missing its key or value."));
            }
            const std::string key = fromJava(env, keyObject);
            const std::string value = fromJava(env, valueObject);
            env->DeleteLocalRef(keyObject);
            env->DeleteLocalRef(valueObject);
            if (key.empty()) return toJava(env, errorJson("A changed car field has an empty key."));
            std::string why;
            if (!nfsnl::rr3CarSet(car, key, value, why))
                return toJava(env, errorJson(why.empty() ? "Could not update car field " + key + "." : why));
            changedFields.insert(key);
        }

        std::map<std::string, std::string> values;
        for (const auto& field : nfsnl::rr3CarFields(car))
            values[field.key] = field.value;
        const std::string nameKey = values["name_key"];
        const std::string makeKey = values["make_key"];
        const std::string modelName = values["model"];
        const std::string makeName = values["make"];

        nfsnl::Rr3Texts texts;
        if (!texts.load(assets, read) || texts.english < 0)
            return toJava(env, errorJson(
                "The English text table (text_en.txt) and gametext.txt must both be indexed to update car-name translations."));

        auto hasTextKey = [&](const std::string& key) {
            if (key.empty()) return false;
            return texts.keyLine.find(rr3NormaliseGameTextKey(key)) != texts.keyLine.end();
        };
        if (changedFields.count("name_key") || changedFields.count("model")) {
            if (!nameKey.empty()) {
                if (nameKey.rfind("CAR_NAME_", 0) != 0)
                    return toJava(env, errorJson(
                        "Name text keys must start with CAR_NAME_ (for example CAR_NAME_RB12); do not include the GAMETEXT_ prefix."));
                // The key field was deliberately changed: write the current model
                // as its English display value, even if an orphaned row already
                // exists with a stale or misaligned translation.
                texts.set(nameKey, modelName.empty() ? nameKey.substr(9) : modelName);
            }
        }
        if (changedFields.count("make_key") || changedFields.count("make")) {
            if (!makeKey.empty()) {
                if (makeKey.rfind("CAR_MANUFACTURER_", 0) != 0)
                    return toJava(env, errorJson(
                        "Make text keys must start with CAR_MANUFACTURER_; do not include the GAMETEXT_ prefix."));
                // Keep the make label paired with the make key for the same reason.
                texts.set(makeKey, makeName.empty() ? makeKey.substr(17) : makeName);
            }
        }

        nfsnl::Bytes updatedCar;
        std::string why;
        if (!nfsnl::rr3CarWrite(car, updatedCar, why) || updatedCar.empty())
            return toJava(env, errorJson(why.empty() ? "The updated car file could not be encoded." : why));
        nfsnl::Rr3Car verifiedCar;
        if (!nfsnl::rr3CarRead(updatedCar.data(), updatedCar.size(), verifiedCar))
            return toJava(env, errorJson("The rebuilt car file failed read-back verification."));

        std::vector<nfsnl::Rr3CarOutput> outputs;
        outputs.push_back({carPath, updatedCar, "car"});
        std::vector<std::string> removedTextPaths;
        for (const auto& textFile : texts.changedFiles()) {
            std::string resolvedPath = textFile.first;
            if (!rr3ResolveCareerTextPath(assets, resolvedPath, why))
                return toJava(env, errorJson(why));
            if (resolvedPath != textFile.first) removedTextPaths.push_back(textFile.first);
            outputs.push_back({resolvedPath, textFile.second, "text"});
        }
        if (!rr3EnsureTextOutputTerminators(outputs, why))
            return toJava(env, errorJson(why));

        std::string assetListPath;
        for (const auto& path : assets) {
            std::string lower = path;
            std::transform(lower.begin(), lower.end(), lower.begin(),
                [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
            const std::string suffix = "asset_list_base.txtcache.txt";
            if (lower.size() >= suffix.size() &&
                lower.compare(lower.size() - suffix.size(), suffix.size(), suffix) == 0) {
                assetListPath = path;
                break;
            }
        }
        nfsnl::Bytes assetRaw;
        if (assetListPath.empty() || !read(assetListPath, assetRaw))
            return toJava(env, errorJson("The RR3 asset list could not be read. No car files were written."));
        std::vector<std::pair<std::string, nfsnl::Bytes>> changed;
        changed.reserve(outputs.size());
        for (const auto& output : outputs)
            changed.emplace_back(output.path, output.data);
        outputs.push_back({
            assetListPath,
            rr3RemoveAssetListEntries(assetRaw, removedTextPaths, changed),
            "asset list"
        });
        if (!rr3NativeWriteOutputs(outputRoot, outputs, why))
            return toJava(env, errorJson(why));
        const std::string report =
            "Updated the car data and its matching GAMETEXT name/make translations. "
            "Verified " + std::to_string(outputs.size()) + " depot file(s).";
        return toJava(env, rr3NativePackageJson(outputs.size(), report));
    } catch (const std::bad_alloc&) {
        return toJava(env, errorJson("Android ran out of native memory while rebuilding the car package. No depot files were changed."));
    } catch (const std::exception& error) {
        return toJava(env, errorJson(std::string("The car package could not be built: ") + error.what()));
    } catch (...) {
        return toJava(env, errorJson("The car package failed unexpectedly. No depot files were changed."));
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeBuildRr3SeriesPackage(
    JNIEnv* env, jobject /* thiz */, jstring assetRootText, jobjectArray assetPathsArray,
    jint seriesId, jint templateId, jstring titleText, jstring descriptionText,
    jstring outputRootText) {
    const std::string assetRoot = fromJava(env, assetRootText);
    const std::string outputRoot = fromJava(env, outputRootText);
    nfsnl::Rr3SeriesJob job;
    job.seriesId = static_cast<int32_t>(seriesId);
    job.templateId = static_cast<int32_t>(templateId);
    job.title = fromJava(env, titleText);
    job.description = fromJava(env, descriptionText);
    if (assetRoot.empty() || outputRoot.empty())
        return toJava(env, errorJson("The indexed asset or output folder is missing."));
    if (job.title.empty() && job.description.empty())
        return toJava(env, errorJson("Enter a series title or description to save."));

    std::vector<std::string> assets;
    if (!rr3NativeLoadAssetPaths(env, assetPathsArray, assets))
        return toJava(env, errorJson("The indexed RR3 asset list is missing or invalid."));
    auto read = [&](const std::string& path, nfsnl::Bytes& bytes) -> bool {
        return rr3NativeReadAsset(assetRoot, path, bytes);
    };
    std::vector<nfsnl::Rr3Tier> templateTiers;
    std::string templateEventsPath;
    // Snapshot the source series before the builder runs. A create operation
    // must append exactly one new series; it must never reuse an existing ID.
    std::map<int32_t, std::pair<std::string, std::string>> originalSeriesKeys;
    int32_t originalMaxSeriesId = -1;
    size_t originalSeriesCount = 0;

    try {
        if (job.seriesId < 0) {
            if (job.title.empty())
                return toJava(env, errorJson("A new career series needs a display name."));
            for (const auto& path : assets) {
                std::string lower = path;
                std::transform(lower.begin(), lower.end(), lower.begin(),
                    [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
                const std::string eventsSuffix = "data/events.dat.nct";
                if (lower.size() >= eventsSuffix.size() &&
                    lower.compare(lower.size() - eventsSuffix.size(), eventsSuffix.size(), eventsSuffix) == 0) {
                    templateEventsPath = path;
                    break;
                }
            }
            nfsnl::Bytes raw, plain;
            if (templateEventsPath.empty() || !read(templateEventsPath, raw) ||
                !nfsnl::nctTransform(raw.data(), raw.size(), plain, nullptr))
                return toJava(env, errorJson("The indexed data/events.dat.nct file could not be decoded."));
            nfsnl::Rr3Career career;
            std::string why;
            if (!nfsnl::rr3CareerRead(plain.data(), plain.size(), career, why))
                return toJava(env, errorJson("Could not read the template career series: " + why));
            nfsnl::Rr3Texts languageTables;
            if (!languageTables.load(assets, read) || languageTables.english < 0)
                return toJava(env, errorJson(
                    "The English text table (text_en.txt) and gametext.txt must both be indexed. "
                    "Re-index the RR3 depot before creating a series so its title and description do not appear as raw keys."));
            originalSeriesCount = career.series.size();
            for (const auto& series : career.series) {
                originalMaxSeriesId = std::max(originalMaxSeriesId, series.id());
                if (!originalSeriesKeys.emplace(
                        series.id(), std::make_pair(series.titleKey(), series.descKey())).second) {
                    return toJava(env, errorJson(
                        "The source career file contains duplicate series IDs; refusing to create a series."));
                }
            }
            if (originalMaxSeriesId == std::numeric_limits<int32_t>::max())
                return toJava(env, errorJson(
                    "The highest series ID is already at the numeric limit; no new ID can be allocated."));
            bool templateFound = false;
            for (const auto& series : career.series)
                if (series.id() == job.templateId) templateFound = true;
            if (!templateFound)
                return toJava(env, errorJson("The selected template series no longer exists in events.dat."));
            for (const auto& tier : career.tiers) {
                if (tier.seriesId() == job.templateId) templateTiers.push_back(tier);
            }
            std::sort(templateTiers.begin(), templateTiers.end(),
                [](const nfsnl::Rr3Tier& a, const nfsnl::Rr3Tier& b) {
                    return a.indexInSeries() < b.indexInSeries();
                });
            for (size_t tierIndex = 0; tierIndex < templateTiers.size(); ++tierIndex) {
                const auto& tier = templateTiers[tierIndex];
                if (tier.indexInSeries() != static_cast<int32_t>(tierIndex))
                    return toJava(env, errorJson("The selected template series has non-contiguous tier indexes; its tier mapping cannot be copied safely."));
                for (const auto& event : tier.events) {
                    if (event.a.size() < 9)
                        return toJava(env, errorJson("The selected template contains an unsupported event record."));
                    job.events.push_back({
                        event.track(), event.type(), event.laps(), event.fame(),
                        event.reward(), tier.indexInSeries()
                    });
                }
            }
            if (job.events.empty())
                return toJava(env, errorJson("The selected template series has no events to copy."));
            job.group = "STREAM_GROUP_AMATEUR";
        }

        std::vector<nfsnl::Rr3CarOutput> outputs;
        std::string report;
        int32_t madeId = -1;
        if (!nfsnl::rr3SeriesBuild(job, assets, read, outputs, report,
                                   job.seriesId < 0 ? &madeId : nullptr))
            return toJava(env, errorJson(report.empty() ? "The career series could not be built." : report));
        std::vector<std::string> removedTextPaths;
        std::string textPathError;
        for (auto& output : outputs) {
            if (output.note != "text") continue;
            const std::string originalPath = output.path;
            if (!rr3ResolveCareerTextPath(assets, output.path, textPathError))
                return toJava(env, errorJson(textPathError));
            if (output.path != originalPath) removedTextPaths.push_back(originalPath);
        }
        if (!rr3EnsureTextOutputTerminators(outputs, textPathError))
            return toJava(env, errorJson(textPathError));
        if (job.seriesId < 0) {
            auto endsWith = [](const std::string& value, const std::string& suffix) {
                return value.size() >= suffix.size() &&
                    value.compare(value.size() - suffix.size(), suffix.size(), suffix) == 0;
            };
            nfsnl::Rr3CarOutput* eventsOutput = nullptr;
            nfsnl::Rr3CarOutput* assetListOutput = nullptr;
            for (auto& output : outputs) {
                std::string lower = output.path;
                std::transform(lower.begin(), lower.end(), lower.begin(),
                    [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
                if (endsWith(lower, "data/events.dat.nct")) eventsOutput = &output;
                if (endsWith(lower, "asset_list_base.txtcache.txt")) assetListOutput = &output;
            }
            if (!eventsOutput || templateTiers.empty())
                return toJava(env, errorJson("The generated career package is missing its tier data or events.dat output."));
            nfsnl::Bytes generatedPlain;
            if (!nfsnl::nctTransform(eventsOutput->data.data(), eventsOutput->data.size(), generatedPlain, nullptr))
                return toJava(env, errorJson("The generated career events.dat could not be decoded for tier verification."));
            nfsnl::Rr3Career generatedCareer;
            std::string why;
            if (!nfsnl::rr3CareerRead(generatedPlain.data(), generatedPlain.size(), generatedCareer, why))
                return toJava(env, errorJson("The generated career events.dat could not be parsed: " + why));

            // The upstream builder is expected to allocate max(series ID) + 1
            // and append one record. Verify this before any package is written.
            auto verifyNewSeriesAppend = [&](const nfsnl::Rr3Career& candidate,
                                             std::string& validationError) -> bool {
                if (madeId != originalMaxSeriesId + 1) {
                    validationError = "Series creation returned ID " + std::to_string(madeId) +
                        ", but the next unused ID is " + std::to_string(originalMaxSeriesId + 1) +
                        ". Existing series were not accepted as a creation target.";
                    return false;
                }
                if (candidate.series.size() != originalSeriesCount + 1) {
                    validationError = "Series creation did not append exactly one record " +
                        "(expected " + std::to_string(originalSeriesCount + 1) +
                        ", found " + std::to_string(candidate.series.size()) + ").";
                    return false;
                }
                size_t newIdCount = 0;
                std::map<int32_t, const nfsnl::Rr3Series*> byId;
                for (const auto& series : candidate.series) {
                    if (!byId.emplace(series.id(), &series).second) {
                        validationError = "The generated career file contains duplicate series IDs.";
                        return false;
                    }
                    if (series.id() == madeId) ++newIdCount;
                }
                if (newIdCount != 1) {
                    validationError = "The newly created series ID is missing or duplicated in the generated career file.";
                    return false;
                }
                for (const auto& original : originalSeriesKeys) {
                    auto found = byId.find(original.first);
                    if (found == byId.end() ||
                        found->second->titleKey() != original.second.first ||
                        found->second->descKey() != original.second.second) {
                        validationError = "Creating the new series changed or removed existing series " +
                            std::to_string(original.first) + ". The package was rejected.";
                        return false;
                    }
                }
                return true;
            };
            if (!verifyNewSeriesAppend(generatedCareer, why))
                return toJava(env, errorJson(why));

            // rr3SeriesBuild adds new series to its default Amateur menu page.
            // This workflow links the new series to a chosen season separately,
            // so remove the default page references before the explicit link.
            std::function<void(nfsnl::Rr3GroupNode&)> removeDefaultSeriesLinks =
                [&](nfsnl::Rr3GroupNode& node) {
                    for (auto& page : node.pages)
                        page.erase(std::remove(page.begin(), page.end(), madeId), page.end());
                    node.pages.erase(std::remove_if(node.pages.begin(), node.pages.end(),
                        [](const std::vector<int32_t>& page) { return page.empty(); }),
                        node.pages.end());
                    for (auto& child : node.children) removeDefaultSeriesLinks(child);
                };
            for (auto& group : generatedCareer.superGroups)
                for (auto& node : group.groups) removeDefaultSeriesLinks(node);

            std::vector<nfsnl::Rr3Tier*> generatedTiers;
            for (auto& tier : generatedCareer.tiers)
                if (tier.seriesId() == madeId) generatedTiers.push_back(&tier);
            std::sort(generatedTiers.begin(), generatedTiers.end(),
                [](const nfsnl::Rr3Tier* a, const nfsnl::Rr3Tier* b) {
                    return a->indexInSeries() < b->indexInSeries();
                });
            if (generatedTiers.size() != templateTiers.size())
                return toJava(env, errorJson("The generated series tier count does not match the selected template."));
            for (size_t tierIndex = 0; tierIndex < generatedTiers.size(); ++tierIndex) {
                auto& targetTier = *generatedTiers[tierIndex];
                const auto& sourceTier = templateTiers[tierIndex];
                if (targetTier.indexInSeries() != sourceTier.indexInSeries() ||
                    targetTier.events.size() != sourceTier.events.size())
                    return toJava(env, errorJson("A generated tier does not match its selected template tier."));
                // rr3SeriesApply assigns generic numbered tier keys to every new tier.
                // Restore the source tier's own title/name keys without copying its
                // tier ID, index or owning series ID.
                targetTier.head[0].s = sourceTier.head[0].s;
                targetTier.head[1].s = sourceTier.head[1].s;
                targetTier.cars = sourceTier.cars;
                targetTier.banners = sourceTier.banners;
                for (size_t eventIndex = 0; eventIndex < targetTier.events.size(); ++eventIndex) {
                    auto generatedEvent = targetTier.events[eventIndex];
                    auto copiedEvent = sourceTier.events[eventIndex];
                    if (generatedEvent.a.size() < 9 || copiedEvent.a.size() < 9)
                        return toJava(env, errorJson("A template event has an unsupported binary record layout."));
                    copiedEvent.a[0].u = generatedEvent.a[0].u;
                    copiedEvent.a[1].u = generatedEvent.a[1].u;
                    copiedEvent.a[2].s = generatedEvent.a[2].s;
                    copiedEvent.a[3].u = generatedEvent.a[3].u;
                    copiedEvent.a[7].u = generatedEvent.a[7].u;
                    copiedEvent.a[8].u = generatedEvent.a[8].u;
                    targetTier.events[eventIndex] = std::move(copiedEvent);
                }
            }
            if (!rr3CareerSanitizeCustomHubPromotions(generatedCareer, nullptr, why))
                return toJava(env, errorJson(why.empty()
                    ? "Could not remove inherited promotions from custom season hubs." : why));
            const nfsnl::Bytes rebuilt = nfsnl::rr3CareerWrite(generatedCareer);
            nfsnl::Rr3Career verified;
            if (rebuilt.empty() || !nfsnl::rr3CareerRead(rebuilt.data(), rebuilt.size(), verified, why))
                return toJava(env, errorJson("The tier-corrected career file failed read-back verification: " + why));
            if (!verifyNewSeriesAppend(verified, why))
                return toJava(env, errorJson("The final serialized career file failed series integrity verification: " + why));
            if (rr3CareerHasCustomHubPromotions(verified, nullptr))
                return toJava(env, errorJson(
                    "The generated career still contains inherited promotion data in a custom season hub."));
            const nfsnl::Bytes encoded = rr3EncodeNct(rebuilt, "events.dat");
            nfsnl::Bytes decodedAgain;
            if (!nfsnl::nctTransform(encoded.data(), encoded.size(), decodedAgain, nullptr) || decodedAgain != rebuilt)
                return toJava(env, errorJson("The tier-corrected career file failed its NCT round-trip check."));
            const std::string eventsOutputPath = eventsOutput->path;
            eventsOutput->data = encoded;
            std::string assetListPath;
            for (const auto& path : assets) {
                std::string lower = path;
                std::transform(lower.begin(), lower.end(), lower.begin(),
                    [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
                if (endsWith(lower, "asset_list_base.txtcache.txt")) { assetListPath = path; break; }
            }
            nfsnl::Bytes assetRaw;
            if (assetListPath.empty() || !read(assetListPath, assetRaw))
                return toJava(env, errorJson("The asset list could not be read to update the generated career checksum."));
            if (!assetListOutput) {
                outputs.push_back({assetListPath, {}, "asset list"});
                assetListOutput = &outputs.back();
            } else {
                assetListOutput->path = assetListPath;
            }
            std::vector<std::pair<std::string, nfsnl::Bytes>> changedFiles;
            changedFiles.reserve(outputs.size() - 1);
            for (const auto& output : outputs) {
                if (output.note == "asset list") continue;
                changedFiles.emplace_back(output.path, output.data);
            }
            assetListOutput->data = rr3RemoveAssetListEntries(assetRaw, removedTextPaths, changedFiles);
            report += " Preserved the matching source tier, allowed cars and event records for every copied tier.";
        }

        auto outputPathEndsWith = [](const std::string& value, const std::string& suffix) {
            if (value.size() < suffix.size()) return false;
            std::string lower = value;
            std::transform(lower.begin(), lower.end(), lower.begin(),
                [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
            return lower.compare(lower.size() - suffix.size(), suffix.size(), suffix) == 0;
        };
        size_t eventsOutputIndex = outputs.size();
        for (size_t i = 0; i < outputs.size(); ++i) {
            if (outputPathEndsWith(outputs[i].path, "data/events.dat.nct")) {
                eventsOutputIndex = i;
                break;
            }
        }
        if (eventsOutputIndex == outputs.size())
            return toJava(env, errorJson("The generated Career package has no events.dat output to verify."));
        nfsnl::Bytes seriesPlain;
        if (!nfsnl::nctTransform(outputs[eventsOutputIndex].data.data(),
                                 outputs[eventsOutputIndex].data.size(), seriesPlain, nullptr))
            return toJava(env, errorJson("The generated events.dat could not be decoded for promotion verification."));
        nfsnl::Rr3Career seriesCareer;
        std::string promotionWhy;
        if (!nfsnl::rr3CareerRead(seriesPlain.data(), seriesPlain.size(), seriesCareer, promotionWhy))
            return toJava(env, errorJson("The generated events.dat could not be parsed for promotion verification: " + promotionWhy));
        const bool hadCustomPromotion = rr3CareerHasCustomHubPromotions(seriesCareer, nullptr);
        if (!rr3CareerSanitizeCustomHubPromotions(seriesCareer, nullptr, promotionWhy))
            return toJava(env, errorJson(promotionWhy.empty()
                ? "Could not remove inherited promotions from custom season hubs." : promotionWhy));
        if (hadCustomPromotion) {
            const nfsnl::Bytes cleanedPlain = nfsnl::rr3CareerWrite(seriesCareer);
            nfsnl::Rr3Career cleanedVerify;
            if (cleanedPlain.empty() ||
                !nfsnl::rr3CareerRead(cleanedPlain.data(), cleanedPlain.size(), cleanedVerify, promotionWhy))
                return toJava(env, errorJson("The cleaned Career package failed read-back verification: " + promotionWhy));
            if (rr3CareerHasCustomHubPromotions(cleanedVerify, nullptr))
                return toJava(env, errorJson(
                    "The Career package still contains inherited promotion data after cleanup."));
            const nfsnl::Bytes cleanedEncoded = rr3EncodeNct(cleanedPlain, "events.dat");
            nfsnl::Bytes decodedAgain;
            if (!nfsnl::nctTransform(cleanedEncoded.data(), cleanedEncoded.size(), decodedAgain, nullptr) ||
                decodedAgain != cleanedPlain)
                return toJava(env, errorJson("The cleaned Career package failed its NCT round-trip check."));
            outputs[eventsOutputIndex].data = cleanedEncoded;

            std::string assetListPath;
            for (const auto& path : assets) {
                if (outputPathEndsWith(path, "asset_list_base.txtcache.txt")) {
                    assetListPath = path;
                    break;
                }
            }
            nfsnl::Bytes assetRaw;
            if (assetListPath.empty() || !read(assetListPath, assetRaw))
                return toJava(env, errorJson(
                    "The asset list could not be read to invalidate the cleaned events.dat checksum."));
            size_t assetListOutputIndex = outputs.size();
            for (size_t i = 0; i < outputs.size(); ++i) {
                if (outputs[i].note == "asset list" ||
                    outputPathEndsWith(outputs[i].path, "asset_list_base.txtcache.txt")) {
                    assetListOutputIndex = i;
                    break;
                }
            }
            std::vector<std::pair<std::string, nfsnl::Bytes>> changedFiles;
            changedFiles.reserve(outputs.size());
            for (const auto& output : outputs) {
                if (output.note == "asset list" ||
                    outputPathEndsWith(output.path, "asset_list_base.txtcache.txt")) continue;
                changedFiles.emplace_back(output.path, output.data);
            }
            nfsnl::Bytes updatedAssetList =
                rr3RemoveAssetListEntries(assetRaw, removedTextPaths, changedFiles);
            if (assetListOutputIndex == outputs.size())
                outputs.push_back({assetListPath, std::move(updatedAssetList), "asset list"});
            else {
                outputs[assetListOutputIndex].path = assetListPath;
                outputs[assetListOutputIndex].data = std::move(updatedAssetList);
                outputs[assetListOutputIndex].note = "asset list";
            }
            report += " Removed inherited promotion data from custom season hubs.";
        }

        std::string why;
        if (!rr3NativeWriteOutputs(outputRoot, outputs, why))
            return toJava(env, errorJson(why));
        return toJava(env, rr3NativePackageJson(outputs.size(), report, madeId));
    } catch (const std::bad_alloc&) {
        return toJava(env, errorJson("Android ran out of native memory while building the career series. No depot files were changed."));
    } catch (const std::exception& error) {
        return toJava(env, errorJson(std::string("The career series builder failed: ") + error.what()));
    } catch (...) {
        return toJava(env, errorJson("The career series builder failed unexpectedly. No depot files were changed."));
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeHideRr3SeriesPackage(
    JNIEnv* env, jobject /* thiz */, jstring assetRootText, jobjectArray assetPathsArray,
    jint seriesId, jstring outputRootText) {
    const std::string assetRoot = fromJava(env, assetRootText);
    const std::string outputRoot = fromJava(env, outputRootText);
    if (assetRoot.empty() || outputRoot.empty() || seriesId < 0)
        return toJava(env, errorJson("The indexed assets, output folder or series ID is invalid."));
    std::vector<std::string> assets;
    if (!rr3NativeLoadAssetPaths(env, assetPathsArray, assets))
        return toJava(env, errorJson("The indexed RR3 asset list is missing or invalid."));
    auto read = [&](const std::string& path, nfsnl::Bytes& bytes) -> bool {
        return rr3NativeReadAsset(assetRoot, path, bytes);
    };
    try {
        std::string eventsPath, assetListPath;
        for (const auto& path : assets) {
            std::string lower = path;
            std::transform(lower.begin(), lower.end(), lower.begin(),
                [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
            const std::string eventsSuffix = "data/events.dat.nct";
            const std::string assetListSuffix = "asset_list_base.txtcache.txt";
            if (lower.size() >= eventsSuffix.size() &&
                lower.compare(lower.size() - eventsSuffix.size(), eventsSuffix.size(), eventsSuffix) == 0)
                eventsPath = path;
            if (lower.size() >= assetListSuffix.size() &&
                lower.compare(lower.size() - assetListSuffix.size(), assetListSuffix.size(), assetListSuffix) == 0)
                assetListPath = path;
        }
        nfsnl::Bytes raw, plain;
        if (eventsPath.empty() || !read(eventsPath, raw) ||
            !nfsnl::nctTransform(raw.data(), raw.size(), plain, nullptr))
            return toJava(env, errorJson("The indexed data/events.dat.nct file could not be decoded."));
        nfsnl::Rr3Career career;
        std::string why;
        if (!nfsnl::rr3CareerRead(plain.data(), plain.size(), career, why))
            return toJava(env, errorJson("Could not parse events.dat: " + why));
        bool found = false;
        for (const auto& series : career.series)
            if (series.id() == seriesId) found = true;
        if (!found) return toJava(env, errorJson("That career series no longer exists in events.dat."));

        bool removed = false;
        auto groups = nfsnl::rr3CareerGroups(career);
        for (auto& group : groups) {
            if (!group.node) continue;
            for (auto& page : group.node->pages) {
                const size_t before = page.size();
                page.erase(std::remove(page.begin(), page.end(), static_cast<int32_t>(seriesId)), page.end());
                removed = removed || page.size() != before;
            }
            auto& pages = group.node->pages;
            pages.erase(std::remove_if(pages.begin(), pages.end(),
                [](const std::vector<int32_t>& page) { return page.empty(); }), pages.end());
        }
        if (!removed)
            return toJava(env, errorJson("This series is not listed in a standard career menu. No files were changed."));
        if (!rr3CareerSanitizeCustomHubPromotions(career, nullptr, why))
            return toJava(env, errorJson(why.empty()
                ? "Could not remove inherited promotions from custom season hubs." : why));

        nfsnl::Bytes rebuilt = nfsnl::rr3CareerWrite(career);
        nfsnl::Rr3Career check;
        if (!nfsnl::rr3CareerRead(rebuilt.data(), rebuilt.size(), check, why))
            return toJava(env, errorJson("The updated career file failed its read-back check: " + why));
        if (rr3CareerHasCustomHubPromotions(check, nullptr))
            return toJava(env, errorJson(
                "The updated career still contains inherited promotion data in a custom season hub."));
        nfsnl::Bytes encoded = rr3EncodeNct(rebuilt, "events.dat");
        std::vector<std::pair<std::string, nfsnl::Bytes>> changed = {{eventsPath, encoded}};
        std::vector<nfsnl::Rr3CarOutput> outputs = {{eventsPath, encoded, "career"}};
        if (!assetListPath.empty()) {
            nfsnl::Bytes assetRaw;
            if (!read(assetListPath, assetRaw))
                return toJava(env, errorJson("The asset list could not be read; no career files were changed."));
            outputs.push_back({
                assetListPath,
                rr3RemoveAssetListEntries(assetRaw, {}, changed),
                "asset list"
            });
        } else {
            return toJava(env, errorJson("The asset list is not indexed. Re-index the depot before removing a series."));
        }
        if (!rr3NativeWriteOutputs(outputRoot, outputs, why))
            return toJava(env, errorJson(why));
        return toJava(env, rr3NativePackageJson(outputs.size(),
            "Removed series " + std::to_string(seriesId) +
            " from the standard career menu. Its underlying records and IDs were retained."));
    } catch (const std::bad_alloc&) {
        return toJava(env, errorJson("Android ran out of native memory while removing the series from its menu."));
    } catch (const std::exception& error) {
        return toJava(env, errorJson(std::string("Could not remove the career series: ") + error.what()));
    } catch (...) {
        return toJava(env, errorJson("Could not remove the career series from its menu."));
    }
}


namespace {

struct Rr3CareerHubCard {
    int32_t seriesId = -1;
    std::array<std::string, 5> fields{};
    int32_t flags = 0;
    std::string tail;
};

struct Rr3CareerHubData {
    int32_t seriesId = -1;
    std::array<std::vector<int32_t>, 3> seriesLists;
    int32_t unknownA = 0;
    std::array<std::string, 5> headerStrings{};
    uint8_t enabled = 0;
    int32_t unknownB = 0;
    std::array<std::string, 14> footerStrings{};
    std::vector<Rr3CareerHubCard> cards;
};

bool rr3CareerHubRead(const nfsnl::Bytes& bytes, Rr3CareerHubData& hub) {
    size_t at = 0;
    bool ok = true;
    auto readU32 = [&]() -> uint32_t {
        if (!ok || at + 4 > bytes.size()) { ok = false; return 0; }
        uint32_t v = static_cast<uint32_t>(bytes[at]) |
            (static_cast<uint32_t>(bytes[at + 1]) << 8) |
            (static_cast<uint32_t>(bytes[at + 2]) << 16) |
            (static_cast<uint32_t>(bytes[at + 3]) << 24);
        at += 4;
        return v;
    };
    auto readI32 = [&]() -> int32_t { return static_cast<int32_t>(readU32()); };
    auto readU8 = [&]() -> uint8_t {
        if (!ok || at >= bytes.size()) { ok = false; return 0; }
        return bytes[at++];
    };
    auto readCount = [&]() -> uint32_t {
        const int32_t value = readI32();
        if (!ok || value < 0 || value > 1000000) { ok = false; return 0; }
        return static_cast<uint32_t>(value);
    };
    auto readString = [&]() -> std::string {
        const uint32_t length = readU32();
        if (!ok || length > 0x800 || length > bytes.size() - at) {
            ok = false;
            return {};
        }
        std::string value(reinterpret_cast<const char*>(bytes.data() + at), length);
        at += length;
        return value;
    };

    hub = Rr3CareerHubData{};
    hub.seriesId = readI32();
    for (auto& list : hub.seriesLists) {
        const uint32_t count = readCount();
        list.reserve(count);
        for (uint32_t i = 0; i < count && ok; ++i) list.push_back(readI32());
    }
    hub.unknownA = readI32();
    for (auto& value : hub.headerStrings) value = readString();
    hub.enabled = readU8();
    hub.unknownB = readI32();
    for (auto& value : hub.footerStrings) value = readString();
    const uint32_t cardCount = readCount();
    hub.cards.reserve(cardCount);
    for (uint32_t i = 0; i < cardCount && ok; ++i) {
        Rr3CareerHubCard card;
        card.seriesId = readI32();
        for (auto& value : card.fields) value = readString();
        card.flags = readI32();
        card.tail = readString();
        hub.cards.push_back(std::move(card));
    }
    return ok && at == bytes.size();
}

nfsnl::Bytes rr3CareerHubWrite(const Rr3CareerHubData& hub) {
    nfsnl::Bytes out;
    auto putU32 = [&](uint32_t value) {
        for (int i = 0; i < 4; ++i) out.push_back(static_cast<uint8_t>(value >> (i * 8)));
    };
    auto putI32 = [&](int32_t value) { putU32(static_cast<uint32_t>(value)); };
    auto putString = [&](const std::string& value) {
        putU32(static_cast<uint32_t>(value.size()));
        out.insert(out.end(), value.begin(), value.end());
    };
    putI32(hub.seriesId);
    for (const auto& list : hub.seriesLists) {
        putI32(static_cast<int32_t>(list.size()));
        for (int32_t id : list) putI32(id);
    }
    putI32(hub.unknownA);
    for (const auto& value : hub.headerStrings) putString(value);
    out.push_back(hub.enabled);
    putI32(hub.unknownB);
    for (const auto& value : hub.footerStrings) putString(value);
    putI32(static_cast<int32_t>(hub.cards.size()));
    for (const auto& card : hub.cards) {
        putI32(card.seriesId);
        for (const auto& value : card.fields) putString(value);
        putI32(card.flags);
        putString(card.tail);
    }
    return out;
}

bool rr3CareerParseNodePath(const std::string& value, std::vector<size_t>& path) {
    path.clear();
    if (value.empty()) return true;
    std::stringstream input(value);
    std::string part;
    while (std::getline(input, part, '/')) {
        if (part.empty() || part.size() > 8) return false;
        size_t index = 0;
        for (char ch : part) {
            if (ch < '0' || ch > '9') return false;
            index = index * 10 + static_cast<size_t>(ch - '0');
            if (index > 100000) return false;
        }
        path.push_back(index);
    }
    return !path.empty();
}

nfsnl::Rr3GroupNode* rr3CareerNodeAt(
    nfsnl::Rr3SuperGroup& group, const std::vector<size_t>& path) {
    if (path.empty() || path[0] >= group.groups.size()) return nullptr;
    nfsnl::Rr3GroupNode* node = &group.groups[path[0]];
    for (size_t depth = 1; depth < path.size(); ++depth) {
        if (path[depth] >= node->children.size()) return nullptr;
        node = &node->children[path[depth]];
    }
    return node;
}

bool rr3CareerHubIsSpecialEventsPromotionField(
    const std::string& field, const nfsnl::Rr3Texts* texts = nullptr) {
    if (field.empty()) return false;
    std::string upper = field;
    std::transform(upper.begin(), upper.end(), upper.begin(),
        [](unsigned char c) { return static_cast<char>(std::toupper(c)); });

    // F1 2024's promotional card does not always retain a SPECIAL_EVENTS
    // suffix. In particular, its generic season-card blurb key can survive
    // after the title, artwork and screen label have already been cleared.
    if (upper.find("SPECIAL_EVENTS") != std::string::npos ||
        upper.find("EXHIBITION") != std::string::npos ||
        upper == "GAMETEXT_F1_HUB_2024_SEASON_CARD_TITLE" ||
        upper == "GAMETEXT_F1_HUB_2024_SEASON_CARD_BLURB" ||
        upper == "GAMETEXT_F1_HUB_2024_SEASON_SCREEN_NAME") return true;

    if (texts) {
        std::string resolved = texts->get(field);
        std::transform(resolved.begin(), resolved.end(), resolved.begin(),
            [](unsigned char c) { return static_cast<char>(std::toupper(c)); });
        if (resolved.find("SPECIAL EVENTS") != std::string::npos ||
            resolved.find("EXHIBITION") != std::string::npos) return true;
    }
    return false;
}

bool rr3CareerHubHasSpecialEventsPromotion(
    const Rr3CareerHubData& hub, const nfsnl::Rr3Texts* texts = nullptr) {
    // Header slot 0 is the required season-screen heading. Never treat it
    // as a promotion marker; inspect only the optional block after it.
    // Slot 3 is artwork, not proof that the neighbouring title/description
    // strings are still the stock promotion. Custom hubs can keep their own
    // localized season labels while replacing only the inherited artwork.
    for (size_t i : { size_t(1), size_t(2), size_t(4) }) {
        if (rr3CareerHubIsSpecialEventsPromotionField(hub.headerStrings[i], texts))
            return true;
    }
    return false;
}

bool rr3CareerHubHasSeasonCardFields(
    const Rr3CareerHubData& hub, const nfsnl::Rr3Texts* texts = nullptr) {
    // A real season card needs its complete title/description/screen-name
    // set, including valid English rows when a text table is available.
    const auto hasLocalizedField = [&](const std::string& field) {
        return !field.empty() && (!texts || !texts->get(field).empty());
    };
    const bool headerFields = !rr3CareerHubHasSpecialEventsPromotion(hub, texts) &&
        hasLocalizedField(hub.headerStrings[1]) &&
        hasLocalizedField(hub.headerStrings[2]) &&
        hasLocalizedField(hub.headerStrings[4]);
    const bool footerFields =
        hasLocalizedField(hub.footerStrings[1]) &&
        hasLocalizedField(hub.footerStrings[2]) &&
        hasLocalizedField(hub.footerStrings[4]);
    return headerFields || footerFields;
}

bool rr3CareerHubClearSpecialEventsPromotion(
    Rr3CareerHubData& hub, const nfsnl::Rr3Texts* texts = nullptr) {
    // In the 2024-generation hub, header[1..4] is one complete optional
    // Special Events promotion card: title, description, artwork and screen
    // label. Treat the block atomically, including a lone surviving generic
    // 2024 blurb key. header[0] is the required heading and stays intact.
    bool hasPromotionText = false;
    for (size_t i : { size_t(1), size_t(2), size_t(4) }) {
        if (rr3CareerHubIsSpecialEventsPromotionField(hub.headerStrings[i], texts)) {
            hasPromotionText = true;
            break;
        }
    }
    const bool hasPromotionArtwork =
        rr3CareerHubIsSpecialEventsPromotionField(hub.headerStrings[3], texts);
    if (!hasPromotionText && !hasPromotionArtwork) return false;

    bool changed = false;
    if (hasPromotionText) {
        // The stock 2024 promotion has its own title, description, artwork
        // and screen-name keys. Remove that complete block atomically.
        for (size_t i = 1; i < hub.headerStrings.size(); ++i) {
            if (!hub.headerStrings[i].empty()) {
                hub.headerStrings[i].clear();
                changed = true;
            }
        }
    } else if (!hub.headerStrings[3].empty()) {
        // A custom season may already have its own title and description
        // while still carrying the donor's Special Events image. Remove
        // only that image; do not erase the custom season's localized text.
        hub.headerStrings[3].clear();
        changed = true;
    }
    return changed;
}

bool rr3CareerRepairCustomHubPromotions(
    std::vector<nfsnl::Rr3GroupNode>& nodes,
    const nfsnl::Rr3Texts* texts) {
    bool changed = false;
    for (auto& node : nodes) {
        const bool customHub = node.type == 2 && !node.base.empty() &&
            (node.base[0].s.rfind("STREAM_GROUP_CUSTOM_", 0) == 0 ||
             node.base[0].s.rfind("STREAM_GROUP_RR3_CUSTOM_", 0) == 0);
        if (customHub && !node.type2.empty()) {
            Rr3CareerHubData hub;
            if (rr3CareerHubRead(node.type2, hub) &&
                rr3CareerHubClearSpecialEventsPromotion(hub, texts)) {
                node.type2 = rr3CareerHubWrite(hub);
                changed = true;
            }
        }
        if (rr3CareerRepairCustomHubPromotions(node.children, texts))
            changed = true;
    }
    return changed;
}

bool rr3CareerHasCustomHubPromotionsInNodes(
    const std::vector<nfsnl::Rr3GroupNode>& nodes,
    const nfsnl::Rr3Texts* texts) {
    for (const auto& node : nodes) {
        const bool customHub = node.type == 2 && !node.base.empty() &&
            (node.base[0].s.rfind("STREAM_GROUP_CUSTOM_", 0) == 0 ||
             node.base[0].s.rfind("STREAM_GROUP_RR3_CUSTOM_", 0) == 0);
        if (customHub) {
            Rr3CareerHubData hub;
            if (node.type2.empty() || !rr3CareerHubRead(node.type2, hub))
                return true;
            if (rr3CareerHubHasSpecialEventsPromotion(hub, texts) ||
                rr3CareerHubIsSpecialEventsPromotionField(hub.headerStrings[3], texts))
                return true;
        }
        if (rr3CareerHasCustomHubPromotionsInNodes(node.children, texts))
            return true;
    }
    return false;
}

bool rr3CareerHasCustomHubPromotions(
    const nfsnl::Rr3Career& career, const nfsnl::Rr3Texts* texts) {
    for (const auto& group : career.superGroups) {
        if (rr3CareerHasCustomHubPromotionsInNodes(group.groups, texts))
            return true;
    }
    return false;
}

bool rr3CareerSanitizeCustomHubPromotions(
    nfsnl::Rr3Career& career, const nfsnl::Rr3Texts* texts, std::string& why) {
    why.clear();
    for (auto& group : career.superGroups)
        rr3CareerRepairCustomHubPromotions(group.groups, texts);
    if (rr3CareerHasCustomHubPromotions(career, texts)) {
        why = "A custom season hub still contains inherited Special Events/Exhibition promotion data, or its hub payload could not be inspected.";
        return false;
    }
    return true;
}

bool rr3CareerClearCustomCareerLockMetadata(
    std::vector<nfsnl::Rr3GroupNode>& nodes) {
    bool changed = false;
    for (auto& node : nodes) {
        const bool customPrefix = !node.base.empty() &&
            (node.base[0].s.rfind("STREAM_GROUP_CUSTOM_", 0) == 0 ||
             node.base[0].s.rfind("STREAM_GROUP_RR3_CUSTOM_", 0) == 0);
        const bool customCareerNode = (node.type == 0 || node.type == 1) && customPrefix;
        const bool customSeasonHub = node.type == 2 && customPrefix;
        if (customCareerNode) {
            // base2 is the locked-message field followed by five related
            // lock-card strings. Custom Career groups created by this editor
            // are intended to be selectable, so inherited values are stale.
            for (auto& value : node.base2) {
                if (value.t == 's' && !value.s.empty()) {
                    value.s.clear();
                    changed = true;
                }
            }
        } else if (customSeasonHub && node.base2.size() >= 6) {
            // F1 custom-season base2[4..5] are owned/unowned lock messages.
            // Never copy placeholder unlock requirements onto a custom season.
            for (size_t i = 4; i <= 5; ++i) {
                if (node.base2[i].t == 's' && !node.base2[i].s.empty()) {
                    node.base2[i].s.clear();
                    changed = true;
                }
            }
        }
        if (rr3CareerClearCustomCareerLockMetadata(node.children))
            changed = true;
    }
    return changed;
}

const nfsnl::Rr3GroupNode* rr3CareerFindHubTemplate(
    const std::vector<nfsnl::Rr3GroupNode>& nodes,
    const nfsnl::Rr3Texts* texts = nullptr) {
    const nfsnl::Rr3GroupNode* fallback = nullptr;
    for (const auto& node : nodes) {
        // Search descendants first: the first hub in a category can be the
        // top-level container, while a season hub carries its own card title,
        // blurb and season-screen label.
        if (const auto* nested = rr3CareerFindHubTemplate(node.children, texts)) return nested;
        if (node.type != 2 || node.type2.empty()) continue;
        if (!fallback) fallback = &node;
        Rr3CareerHubData hub;
        if (rr3CareerHubRead(node.type2, hub) &&
            rr3CareerHubHasSeasonCardFields(hub, texts)) {
            return &node;
        }
    }
    return fallback;
}

const nfsnl::Rr3GroupNode* rr3CareerFindDirectHubTemplate(
    const std::vector<nfsnl::Rr3GroupNode>& nodes,
    const nfsnl::Rr3Texts* texts = nullptr) {
    for (const auto& node : nodes) {
        if (node.type != 2 || node.type2.empty()) continue;
        Rr3CareerHubData hub;
        if (rr3CareerHubRead(node.type2, hub) &&
            rr3CareerHubHasSeasonCardFields(hub, texts))
            return &node;
    }
    return nullptr;
}
std::vector<nfsnl::Rr3GroupNode>* rr3CareerNodeListAt(
    nfsnl::Rr3SuperGroup& group, const std::vector<size_t>& parentPath) {
    if (parentPath.empty()) return &group.groups;
    nfsnl::Rr3GroupNode* parent = rr3CareerNodeAt(group, parentPath);
    return parent ? &parent->children : nullptr;
}

std::string rr3CareerUniqueTextKey(
    const nfsnl::Rr3Texts& texts, const std::string& prefix,
    const std::string& slug, int32_t id, int field = 0) {
    std::string key = prefix + slug + "_" + std::to_string(id);
    if (field) key += "_" + std::to_string(field);
    for (int suffix = 2; texts.keyLine.find(key) != texts.keyLine.end() && suffix < 10000; ++suffix)
        key = prefix + slug + "_" + std::to_string(id) + "_" +
            std::to_string(field) + "_" + std::to_string(suffix);
    return key;
}

// Menu label keys normally need no generated numeric suffix. Only fall back
// to an ID-derived key when the user's actual label already has a key in the
// language table; this keeps generated menu labels from displaying a trailing
// node index when a game build cannot resolve the newly-added text entry.
std::string rr3CareerUniqueMenuTextKey(
    const nfsnl::Rr3Texts& texts, const std::string& prefix,
    const std::string& slug, int32_t id, int field = 0) {
    std::string base = prefix + slug;
    if (field) base += "_FIELD_" + std::to_string(field);
    const std::string lookupKey = base.rfind("GAMETEXT_", 0) == 0
        ? base : "GAMETEXT_" + base;
    if (texts.keyLine.find(lookupKey) == texts.keyLine.end()) return base;

    for (int attempt = 0; attempt < 10000; ++attempt) {
        std::string candidate = base + "_CUSTOM_" + std::to_string(std::max(0, id));
        if (attempt) candidate += "_" + std::to_string(attempt + 1);
        const std::string candidateLookup = candidate.rfind("GAMETEXT_", 0) == 0
            ? candidate : "GAMETEXT_" + candidate;
        if (texts.keyLine.find(candidateLookup) == texts.keyLine.end()) return candidate;
    }
    return rr3CareerUniqueTextKey(texts, prefix, slug, id, field);
}

std::string rr3CareerStableMenuTextKey(
    const nfsnl::Rr3Texts& texts, const std::string& currentKey,
    const std::string& prefix, const std::string& slug,
    int32_t id, int field = 0);

bool rr3CareerSetNodeLabels(
    nfsnl::Rr3GroupNode& node, nfsnl::Rr3Texts& texts,
    const std::string& name, const std::string& flavour,
    int32_t id, std::string& why) {
    if (node.base.size() < 4) {
        why = "The selected menu node has an incomplete RR3 label record.";
        return false;
    }
    if (name.empty() || name.size() > 128 || flavour.size() > 256) {
        why = "Enter a name up to 128 characters and flavour text up to 256 characters.";
        return false;
    }
    const std::string slug = rr3NativeSlug(name);
    if (slug.empty()) {
        why = "The menu name needs at least one letter or number.";
        return false;
    }
    const std::string nameKey = rr3CareerStableMenuTextKey(
        texts, node.base[0].s, "STREAM_GROUP_CUSTOM_", slug, id);
    const std::string flavourKey = rr3CareerStableMenuTextKey(
        texts, node.base[1].s, "GAMETEXT_RR3_CUSTOM_GROUP_FLAVOUR_", slug, id);
    node.base[0].s = nameKey;
    node.base[1].s = flavourKey;
    texts.set(nameKey, name);
    texts.set(flavourKey, flavour.empty() ? name : flavour);
    return true;
}

std::string rr3CareerFindYear(const std::string& value) {
    for (size_t at = 0; at + 4 <= value.size(); ++at) {
        if (at > 0 && std::isdigit(static_cast<unsigned char>(value[at - 1]))) continue;
        if (at + 4 < value.size() && std::isdigit(static_cast<unsigned char>(value[at + 4]))) continue;
        bool digits = true;
        for (size_t i = 0; i < 4; ++i)
            digits = digits && std::isdigit(static_cast<unsigned char>(value[at + i]));
        if (!digits) continue;
        const int year = (value[at] - '0') * 1000 + (value[at + 1] - '0') * 100 +
            (value[at + 2] - '0') * 10 + (value[at + 3] - '0');
        if (year >= 1900 && year <= 2099) return value.substr(at, 4);
    }
    return {};
}

std::string rr3CareerReplaceTemplateYear(
    const std::string& templateText, const std::string& newYear,
    const std::string& fallback) {
    if (templateText.empty()) return fallback;
    if (newYear.empty()) return templateText;
    const std::string oldYear = rr3CareerFindYear(templateText);
    if (oldYear.empty()) return templateText;
    std::string result = templateText;
    const size_t at = result.find(oldYear);
    if (at == std::string::npos) return fallback;
    result.replace(at, oldYear.size(), newYear);
    return result;
}

std::string rr3CareerStableMenuTextKey(
    const nfsnl::Rr3Texts& texts, const std::string& currentKey,
    const std::string& prefix, const std::string& slug,
    int32_t id, int field) {
    if (!currentKey.empty() && currentKey.rfind(prefix, 0) == 0) {
        const std::string lookupKey = currentKey.rfind("GAMETEXT_", 0) == 0
            ? currentKey : "GAMETEXT_" + currentKey;
        if (texts.keyLine.find(lookupKey) != texts.keyLine.end()) return currentKey;
    }
    return rr3CareerUniqueMenuTextKey(texts, prefix, slug, id, field);
}

// Resolve only known stock F1 template keys and keys created by this writer.
// Custom localisation files may have mismatched trailing rows; never infer
// an offset and accidentally borrow a neighbouring translation.
std::string rr3CareerSeasonTemplateText(
    const nfsnl::Rr3Texts& texts,
    const std::string& key,
    const std::string& fallbackKey) {
    const bool trustedKey =
        key.rfind("GAMETEXT_F1_HUB_", 0) == 0 ||
        key.rfind("GAMETEXT_RR3_CUSTOM_HUB_", 0) == 0 ||
        key.rfind("GAMETEXT_RR3_CUSTOM_SEASON_CARD_", 0) == 0;
    if (trustedKey) {
        const std::string value = texts.get(key);
        if (!value.empty()) return value;
    }
    return fallbackKey.empty() ? std::string() : texts.get(fallbackKey);
}

bool rr3CareerSetHubLabels(
    nfsnl::Rr3GroupNode& node, nfsnl::Rr3Texts& texts,
    const std::vector<std::string>& assets,
    const std::function<bool(const std::string&, nfsnl::Bytes&)>& read,
    const std::string& name, const std::string& flavour,
    int32_t id, std::string& why) {
    (void)assets;
    (void)read;
    if (node.type != 2 || node.type2.empty()) {
        why = "The selected menu entry is not a supported season hub.";
        return false;
    }
    if (node.base2.size() < 6) {
        why = "The selected season is missing its parent-card label record.";
        return false;
    }

    Rr3CareerHubData hub;
    if (!rr3CareerHubRead(node.type2, hub)) {
        why = "The season hub has an unsupported field layout.";
        return false;
    }

    const bool customSeasonNode = !node.base.empty() &&
        (node.base[0].s.rfind("STREAM_GROUP_CUSTOM_", 0) == 0 ||
         node.base[0].s.rfind("STREAM_GROUP_RR3_CUSTOM_", 0) == 0);
    if (customSeasonNode)
        rr3CareerHubClearSpecialEventsPromotion(hub, &texts);

    // F1 2024 stores a standalone Special Events promotion in header[1..4].
    // Once that promo has been removed, the actual season card is still
    // represented by the parent node's base2 strings. Older F1 seasons (2023)
    // keep their real season title in footer[1..4].
    const bool specialEventsPromo = rr3CareerHubHasSpecialEventsPromotion(hub, &texts);
    const bool headerSeasonFields = !specialEventsPromo &&
        !hub.headerStrings[1].empty() && !hub.headerStrings[2].empty() &&
        !hub.headerStrings[4].empty();
    const bool footerSeasonFields =
        !hub.footerStrings[1].empty() && !hub.footerStrings[2].empty() &&
        !hub.footerStrings[4].empty();
    const bool hasSeasonFields = headerSeasonFields || footerSeasonFields;
    const bool useFooterSeasonFields = !headerSeasonFields && footerSeasonFields;
    const bool hasParentCardFields = node.base2.size() >= 4 &&
        !node.base2[1].s.empty() && !node.base2[2].s.empty() &&
        !node.base2[3].s.empty();
    if (!hasSeasonFields && !hasParentCardFields) {
        why = "The copied hub does not contain recognised season or parent-card title fields.";
        return false;
    }
    auto seasonField = [&](size_t index) -> std::string& {
        return useFooterSeasonFields ? hub.footerStrings[index] : hub.headerStrings[index];
    };
    if (hub.headerStrings[0].empty()) {
        why = "The copied hub is missing its required screen heading.";
        return false;
    }

    (void)flavour; // Menu flavour is node.base[1], not the in-hub description.
    const std::string slug = rr3NativeSlug(name);
    const std::string year = rr3CareerFindYear(name);

    const bool genericCareerSeason = node.base.size() > 3 &&
        node.base[3].s.find("events/career/") != std::string::npos;
    const std::string titleTemplate = hasSeasonFields
        ? rr3CareerSeasonTemplateText(texts, seasonField(1), "")
        : std::string();
    const std::string descriptionTemplate = hasSeasonFields
        ? rr3CareerSeasonTemplateText(texts, seasonField(2), "")
        : std::string();
    const std::string screenTemplate = hasSeasonFields
        ? rr3CareerSeasonTemplateText(texts, seasonField(4), "")
        : std::string();
    const std::string genericSeasonTitle =
        year.empty() ? name : year + " SEASON";
    const std::string genericSeasonDescription =
        "Compete throughout the " + name + " season.";

    const std::string cardTitle = genericCareerSeason
        ? genericSeasonTitle
        : rr3CareerReplaceTemplateYear(titleTemplate, year, genericSeasonTitle);
    const std::string cardDescription = genericCareerSeason
        ? genericSeasonDescription
        : rr3CareerReplaceTemplateYear(descriptionTemplate, year, genericSeasonDescription);
    const std::string screenName = genericCareerSeason
        ? name
        : rr3CareerReplaceTemplateYear(screenTemplate, year, name);

    auto setHubTextField = [&](std::string& field, const std::string& value,
                               int keyField) {
        if (field.empty()) return false;
        const std::string key = rr3CareerStableMenuTextKey(
            texts, field, "GAMETEXT_RR3_CUSTOM_HUB_", slug, id, keyField);
        texts.set(key, value);
        field = key;
        return true;
    };

    if (!setHubTextField(hub.headerStrings[0], name, 1)) {
        why = "The copied hub is missing its required localized screen heading.";
        return false;
    }
    // Only rewrite the in-hub season card when the selected RR3 generation
    // actually stores one there. The modern 2024 Special Events block is
    // removed, not repurposed as the new season's title.
    if (hasSeasonFields &&
        (!setHubTextField(seasonField(1), cardTitle, 2) ||
         !setHubTextField(seasonField(2), cardDescription, 3) ||
         !setHubTextField(seasonField(4), screenName, 5))) {
        why = "The copied hub has incomplete localized season title fields.";
        return false;
    }

    // The visible "2024 SEASON" outer card is in node.base2, not in the
    // hub's header/footer record. Give every populated parent-card string its
    // own key so the new season cannot continue pointing at the donor season.
    static const char* const kParentFallbackKeys[6] = {
        "",
        "GAMETEXT_F1_HUB_2024_PREVIOUS_GROUP_CARD_TITLE",
        "GAMETEXT_F1_HUB_2024_PREVIOUS_GROUP_CARD_TITLE_ONE_LINE",
        "GAMETEXT_F1_HUB_2024_PREVIOUS_GROUP_CARD_BLURB",
        "GAMETEXT_F1_HUB_2024_PREVIOUS_GROUP_SERIES_LOCKED_OWNED",
        "GAMETEXT_F1_HUB_204_PREVIOUS_GROUP_SERIES_LOCKED_UNOWNED"
    };
    const std::string parentTitleTemplate = rr3CareerSeasonTemplateText(
        texts, node.base2[1].s, kParentFallbackKeys[1]);
    const std::string parentOneLineTemplate = rr3CareerSeasonTemplateText(
        texts, node.base2[2].s, kParentFallbackKeys[2]);
    const std::string parentBlurbTemplate = rr3CareerSeasonTemplateText(
        texts, node.base2[3].s, kParentFallbackKeys[3]);
    const std::string parentOwnedTemplate = rr3CareerSeasonTemplateText(
        texts, node.base2[4].s, kParentFallbackKeys[4]);
    const std::string parentUnownedTemplate = rr3CareerSeasonTemplateText(
        texts, node.base2[5].s, kParentFallbackKeys[5]);

    const std::string parentTitle = genericCareerSeason
        ? genericSeasonTitle
        : rr3CareerReplaceTemplateYear(
            parentTitleTemplate, year, year.empty() ? name : year + " SEASON");
    const std::string parentOneLine = genericCareerSeason
        ? genericSeasonTitle
        : rr3CareerReplaceTemplateYear(
            parentOneLineTemplate, year, year.empty() ? name : year + " SEASON");
    const std::string parentBlurb = genericCareerSeason
        ? "Compete throughout the " + name + " season."
        : rr3CareerReplaceTemplateYear(
            parentBlurbTemplate, year,
            year.empty() ? name : "Take on the " + year + " Season of Formula 1®");
    const std::string parentOwned = parentOwnedTemplate.empty()
        ? "PLACEHOLDER UNLOCK REQUIREMENTS" : parentOwnedTemplate;
    const std::string parentUnowned = parentUnownedTemplate.empty()
        ? "PLACEHOLDER UNLOCK REQUIREMENTS" : parentUnownedTemplate;

    auto setParentCardTextField = [&](size_t index, const std::string& value) {
        if (index >= node.base2.size() || node.base2[index].s.empty()) return false;
        const std::string key = rr3CareerStableMenuTextKey(
            texts, node.base2[index].s, "GAMETEXT_RR3_CUSTOM_SEASON_CARD_",
            slug, id, static_cast<int>(index));
        texts.set(key, value);
        node.base2[index].s = key;
        return true;
    };

    if (!setParentCardTextField(1, parentTitle) ||
        !setParentCardTextField(2, parentOneLine) ||
        !setParentCardTextField(3, parentBlurb)) {
        why = "The copied season is missing one or more required parent-card text fields.";
        return false;
    }
    if (customSeasonNode) {
        // A custom season is open by default. The stock donor's owned/unowned
        // requirements (or placeholder text) must not make the new card locked.
        node.base2[4].s.clear();
        node.base2[5].s.clear();
    } else {
        if (!node.base2[4].s.empty()) setParentCardTextField(4, parentOwned);
        if (!node.base2[5].s.empty()) setParentCardTextField(5, parentUnowned);
    }

    node.type2 = rr3CareerHubWrite(hub);
    return true;
}

bool rr3CareerNormalizeCareerNode(
    nfsnl::Rr3GroupNode& node,
    int32_t targetType,
    const std::array<std::string, 6>& styleBase,
    const std::vector<std::string>& styleLogos,
    const std::vector<std::string>& stylePacks,
    std::string& why) {
    if (targetType != 0 && targetType != 1) {
        why = "The selected Career parent is not a selectable group node.";
        return false;
    }

    if (node.type == 2) {
        Rr3CareerHubData hub;
        if (node.type2.empty() || !rr3CareerHubRead(node.type2, hub)) {
            why = "A nested Career entry contains an unsupported copied hub record.";
            return false;
        }
        std::vector<int32_t> linked;
        const auto addUnique = [&](int32_t id) {
            if (id >= 0 && std::find(linked.begin(), linked.end(), id) == linked.end())
                linked.push_back(id);
        };
        addUnique(hub.seriesId);
        for (const auto& list : hub.seriesLists)
            for (int32_t id : list) addUnique(id);
        for (const auto& card : hub.cards) addUnique(card.seriesId);

        node.type = targetType;
        node.type2.clear();
        node.pages.clear();
        if (!linked.empty()) node.pages.push_back(std::move(linked));
    } else if (node.type != 0 && node.type != 1) {
        why = "A nested Career entry has an unsupported menu-node type.";
        return false;
    }

    for (size_t i = 2; i < node.base.size() && i < styleBase.size(); ++i)
        node.base[i].s = styleBase[i];
    for (auto& value : node.base2)
        if (value.t == 's') value.s.clear();
    node.logos = styleLogos;
    node.packs = stylePacks;

    for (auto& child : node.children) {
        if (!rr3CareerNormalizeCareerNode(
                child, targetType, styleBase, styleLogos, stylePacks, why))
            return false;
    }
    return true;
}

bool rr3CareerClearNodeContent(
    nfsnl::Rr3GroupNode& node, const nfsnl::Rr3Texts* texts, std::string& why) {
    node.children.clear();
    node.pages.clear();
    if (node.type == 2) {
        Rr3CareerHubData hub;
        if (node.type2.empty() || !rr3CareerHubRead(node.type2, hub)) {
            why = "The season template has an unsupported hub record; its content was not copied.";
            return false;
        }
        hub.seriesId = -1;
        for (auto& list : hub.seriesLists) list.clear();
        // These counters mirror the second and third menu lists in RR3's hub.
        // Leaving their template values behind creates phantom trailing nodes.
        hub.unknownA = 0;
        hub.unknownB = 0;
        hub.cards.clear();
        // The footer layout varies between RR3 season generations. Older
        // hubs can store their primary season-card title, description, image
        // and screen name in footer slots 1-4, so those must survive cloning.
        // Slot 0 is a donor-specific LTS reference; slots 5-13 describe the
        // optional invitational/secondary list and must be cleared with it.
        hub.footerStrings[0].clear();
        for (size_t i = 5; i < hub.footerStrings.size(); ++i)
            hub.footerStrings[i].clear();

        // Some newer F1 hubs use header slot 3 for an optional Special
        // Events promotion rather than the season-card artwork. The 2024
        // template carries this image, and copying it into a new year creates
        // an additional blank 10/10 card. Do not clear normal season-group
        // artwork from older templates.
        rr3CareerHubClearSpecialEventsPromotion(hub, texts);

        node.type2 = rr3CareerHubWrite(hub);
    }
    return true;
}

bool rr3CareerWritePackage(
    const std::string& assetRoot,
    const std::vector<std::string>& assets,
    const std::function<bool(const std::string&, nfsnl::Bytes&)>& read,
    const std::string& outputRoot,
    const std::string& eventsPath,
    const std::string& assetListPath,
    nfsnl::Rr3Career& career,
    const std::vector<std::pair<std::string, nfsnl::Bytes>>& textFiles,
    const std::string& report,
    std::string& why) {
    (void)assetRoot;
    (void)assets;
    // Central migration: every operation that writes events.dat also removes
    // inherited Special Events promotions from custom F1 hubs and stale lock
    // strings from custom Career groups. This must not depend on which editor
    // entry point happened to save the package.
    if (!rr3CareerSanitizeCustomHubPromotions(career, nullptr, why))
        return false;
    for (auto& group : career.superGroups) {
        // Custom selectable nodes must never retain donor season lock text.
        // Walk every category rather than relying on the category kind: a
        // copied custom Career node can be moved or nested without changing
        // its custom key prefix.
        rr3CareerClearCustomCareerLockMetadata(group.groups);
    }
    nfsnl::Bytes rebuilt = nfsnl::rr3CareerWrite(career);
    nfsnl::Rr3Career verify;
    if (rebuilt.empty() ||
        !nfsnl::rr3CareerRead(rebuilt.data(), rebuilt.size(), verify, why))
        return false;
    if (rr3CareerHasCustomHubPromotions(verify, nullptr)) {
        why = "The rebuilt events.dat still contains inherited promotion data in a custom season hub.";
        return false;
    }
    std::function<bool(const nfsnl::Rr3GroupNode&)> validateHubNodes =
        [&](const nfsnl::Rr3GroupNode& node) -> bool {
            if (node.type == 2) {
                Rr3CareerHubData hub;
                if (node.type2.empty() || !rr3CareerHubRead(node.type2, hub)) {
                    why = "A season hub failed its internal field-layout validation; no Career files were written.";
                    return false;
                }
            }
            for (const auto& child : node.children) {
                if (!validateHubNodes(child)) return false;
            }
            return true;
        };
    for (const auto& group : verify.superGroups) {
        for (const auto& node : group.groups) {
            if (!validateHubNodes(node)) return false;
        }
    }
    nfsnl::Bytes encoded = rr3EncodeNct(rebuilt, "events.dat");
    nfsnl::Bytes decodedAgain;
    if (!nfsnl::nctTransform(encoded.data(), encoded.size(), decodedAgain, nullptr) ||
        decodedAgain != rebuilt) {
        why = "The updated events.dat failed its NCT round-trip check.";
        return false;
    }
    std::vector<std::pair<std::string, nfsnl::Bytes>> resolvedTextFiles = textFiles;
    std::vector<std::string> removedTextPaths;
    for (auto& item : resolvedTextFiles) {
        const std::string originalPath = item.first;
        if (!rr3ResolveCareerTextPath(assets, item.first, why)) return false;
        if (item.first != originalPath) removedTextPaths.push_back(originalPath);
    }
    std::vector<nfsnl::Rr3CarOutput> outputs;
    outputs.push_back({eventsPath, encoded, "career"});
    for (const auto& item : resolvedTextFiles)
        outputs.push_back({item.first, item.second, "text"});
    if (!rr3EnsureTextOutputTerminators(outputs, why)) return false;
    std::vector<std::pair<std::string, nfsnl::Bytes>> changed;
    changed.reserve(outputs.size());
    for (const auto& output : outputs)
        changed.emplace_back(output.path, output.data);
    nfsnl::Bytes assetRaw;
    if (assetListPath.empty() || !read(assetListPath, assetRaw)) {
        why = "The asset list could not be read; no Career changes were written.";
        return false;
    }
    outputs.push_back({
        assetListPath,
        rr3RemoveAssetListEntries(assetRaw, removedTextPaths, changed),
        "asset list"
    });
    return rr3NativeWriteOutputs(outputRoot, outputs, why);
}

} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeEditRr3CareerTierPackage(
    JNIEnv* env, jobject /* thiz */, jstring assetRootText,
    jobjectArray assetPathsArray, jint seriesId, jint tierId, jint templateTierId,
    jstring operationText, jstring nameText, jstring displayText, jstring outputRootText) {
    const std::string assetRoot = fromJava(env, assetRootText);
    const std::string outputRoot = fromJava(env, outputRootText);
    const std::string operation = fromJava(env, operationText);
    const std::string name = fromJava(env, nameText);
    const std::string display = fromJava(env, displayText);
    if (assetRoot.empty() || outputRoot.empty() || seriesId < 0)
        return toJava(env, errorJson("The indexed assets, output folder or series ID is invalid."));
    if (operation != "add" && operation != "rename" &&
        operation != "remove" && operation != "set_cars")
        return toJava(env, errorJson("Unknown Career tier operation."));
    std::vector<std::string> assets;
    if (!rr3NativeLoadAssetPaths(env, assetPathsArray, assets))
        return toJava(env, errorJson("The indexed RR3 asset list is missing or invalid."));
    auto read = [&](const std::string& path, nfsnl::Bytes& bytes) -> bool {
        return rr3NativeReadAsset(assetRoot, path, bytes);
    };
    try {
        std::string eventsPath, assetListPath;
        for (const auto& path : assets) {
            std::string lower = path;
            std::transform(lower.begin(), lower.end(), lower.begin(),
                [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
            const std::string eventsSuffix = "data/events.dat.nct";
            const std::string assetListSuffix = "asset_list_base.txtcache.txt";
            if (lower.size() >= eventsSuffix.size() &&
                lower.compare(lower.size() - eventsSuffix.size(), eventsSuffix.size(), eventsSuffix) == 0)
                eventsPath = path;
            if (lower.size() >= assetListSuffix.size() &&
                lower.compare(lower.size() - assetListSuffix.size(), assetListSuffix.size(), assetListSuffix) == 0)
                assetListPath = path;
        }
        nfsnl::Bytes raw, plain;
        if (eventsPath.empty() || !read(eventsPath, raw) ||
            !nfsnl::nctTransform(raw.data(), raw.size(), plain, nullptr))
            return toJava(env, errorJson("The indexed data/events.dat.nct file could not be decoded."));
        nfsnl::Rr3Career career;
        std::string why;
        if (!nfsnl::rr3CareerRead(plain.data(), plain.size(), career, why))
            return toJava(env, errorJson("Could not parse events.dat: " + why));
        auto series = std::find_if(career.series.begin(), career.series.end(),
            [&](const nfsnl::Rr3Series& item) { return item.id() == seriesId; });
        if (series == career.series.end())
            return toJava(env, errorJson("The selected Career series no longer exists."));
        auto tier = career.tiers.end();
        if (operation != "add") {
            tier = std::find_if(career.tiers.begin(), career.tiers.end(),
                [&](const nfsnl::Rr3Tier& item) {
                    return item.id() == tierId && item.seriesId() == seriesId;
                });
            if (tier == career.tiers.end())
                return toJava(env, errorJson("The selected tier no longer belongs to this series."));
        }
        nfsnl::Rr3Texts texts;
        if (!texts.load(assets, read))
            return toJava(env, errorJson("Could not load the indexed Career language files."));
        std::string report;
        int32_t resultTierId = tierId;
        if (operation == "add") {
            auto templateTier = std::find_if(career.tiers.begin(), career.tiers.end(),
                [&](const nfsnl::Rr3Tier& item) {
                    return item.id() == templateTierId && item.seriesId() == seriesId;
                });
            if (templateTier == career.tiers.end())
                return toJava(env, errorJson("Choose an existing tier in this series as the new tier template."));
            int32_t maxTierId = -1;
            int32_t maxPosition = -1;
            int32_t maxEventId = -1;
            for (const auto& item : career.tiers) {
                maxTierId = std::max(maxTierId, item.id());
                if (item.seriesId() == seriesId) maxPosition = std::max(maxPosition, item.indexInSeries());
                for (const auto& event : item.events) maxEventId = std::max(maxEventId, event.id());
            }
            if (maxTierId == std::numeric_limits<int32_t>::max() ||
                maxPosition == std::numeric_limits<int32_t>::max())
                return toJava(env, errorJson("No unused Career tier ID or position remains."));
            nfsnl::Rr3Tier added = *templateTier;
            resultTierId = maxTierId + 1;
            added.head[2].u = static_cast<uint32_t>(maxPosition + 1);
            added.head[3].u = static_cast<uint32_t>(resultTierId);
            added.head[4].u = static_cast<uint32_t>(seriesId);
            // Event IDs are global in events.dat, not scoped to a tier. A tier
            // copy therefore needs fresh IDs even though the record templates
            // and all their unknown fields are retained.
            for (auto& event : added.events) {
                if (event.a.size() < 2 || maxEventId == std::numeric_limits<int32_t>::max())
                    return toJava(env, errorJson("The template tier contains an unsupported event ID layout."));
                event.a[1].u = static_cast<uint32_t>(++maxEventId);
            }
            if (!name.empty()) {
                const std::string nameKey = rr3CareerUniqueTextKey(
                    texts, "GAMETEXT_RR3_TIER_NAME_", rr3NativeSlug(name), resultTierId);
                const std::string displayKey = rr3CareerUniqueTextKey(
                    texts, "GAMETEXT_RR3_TIER_DISPLAY_", rr3NativeSlug(display.empty() ? name : display), resultTierId);
                added.head[0].s = nameKey;
                added.head[1].s = displayKey;
                texts.set(nameKey, name);
                texts.set(displayKey, display.empty() ? name : display);
            }
            career.tiers.push_back(std::move(added));
            report = "Added tier " + std::to_string(resultTierId) +
                " to series " + std::to_string(seriesId) +
                " by copying tier " + std::to_string(templateTierId) + ".";
        } else if (operation == "set_cars") {
            std::map<int32_t, uint8_t> previousFlags;
            for (const auto& item : tier->cars) previousFlags[item.first] = item.second;
            std::set<int32_t> seenIds;
            std::vector<std::pair<int32_t, uint8_t>> selectedCars;
            std::stringstream input(name);
            std::string token;
            while (std::getline(input, token, ',')) {
                const size_t first = token.find_first_not_of(" \t\r\n");
                if (first == std::string::npos) continue;
                const size_t last = token.find_last_not_of(" \t\r\n");
                token = token.substr(first, last - first + 1);
                std::stringstream valueStream(token);
                int64_t parsed = -1;
                valueStream >> parsed;
                if (!valueStream || !valueStream.eof() || parsed < 0 ||
                    parsed > std::numeric_limits<int32_t>::max())
                    return toJava(env, errorJson("Allowed car IDs must be non-negative whole numbers."));
                const int32_t carId = static_cast<int32_t>(parsed);
                if (!seenIds.insert(carId).second)
                    return toJava(env, errorJson("The allowed-car list contains a duplicate ID."));
                const auto old = previousFlags.find(carId);
                selectedCars.emplace_back(carId, old == previousFlags.end() ? uint8_t(3) : old->second);
            }
            tier->cars = std::move(selectedCars);
            report = "Updated the allowed-car list for tier " + std::to_string(tierId) + ".";
        } else if (operation == "rename") {
            if (name.empty())
                return toJava(env, errorJson("Enter a name for the tier."));
            const std::string nameKey = rr3CareerUniqueTextKey(
                texts, "GAMETEXT_RR3_TIER_NAME_", rr3NativeSlug(name), tierId);
            const std::string displayKey = rr3CareerUniqueTextKey(
                texts, "GAMETEXT_RR3_TIER_DISPLAY_", rr3NativeSlug(display.empty() ? name : display), tierId);
            tier->head[0].s = nameKey;
            tier->head[1].s = displayKey;
            texts.set(nameKey, name);
            texts.set(displayKey, display.empty() ? name : display);
            report = "Updated the display name for tier " + std::to_string(tierId) + ".";
        } else {
            size_t sameSeries = 0;
            for (const auto& item : career.tiers) if (item.seriesId() == seriesId) ++sameSeries;
            if (sameSeries <= 1)
                return toJava(env, errorJson("A series must retain at least one tier. Remove the series from its menu instead."));
            career.tiers.erase(tier);
            std::vector<nfsnl::Rr3Tier*> remaining;
            for (auto& item : career.tiers) if (item.seriesId() == seriesId) remaining.push_back(&item);
            std::sort(remaining.begin(), remaining.end(), [](const auto* a, const auto* b) {
                return a->indexInSeries() < b->indexInSeries();
            });
            for (size_t i = 0; i < remaining.size(); ++i)
                remaining[i]->head[2].u = static_cast<uint32_t>(i);
            report = "Removed tier " + std::to_string(tierId) +
                " from series " + std::to_string(seriesId) + ".";
            resultTierId = -1;
        }
        std::string whyWrite;
        const auto changedTexts = texts.changedFiles();
        if (!rr3CareerWritePackage(assetRoot, assets, read, outputRoot,
                                   eventsPath, assetListPath, career,
                                   changedTexts, report, whyWrite))
            return toJava(env, errorJson(whyWrite.empty() ? "The Career tier package failed verification." : whyWrite));
        return toJava(env, rr3NativePackageJson(2 + changedTexts.size(), report, resultTierId));
    } catch (const std::bad_alloc&) {
        return toJava(env, errorJson("Android ran out of memory while editing Career tiers. No depot files were changed."));
    } catch (const std::exception& error) {
        return toJava(env, errorJson(std::string("Could not edit Career tiers: ") + error.what()));
    } catch (...) {
        return toJava(env, errorJson("The Career tier operation failed unexpectedly. No depot files were changed."));
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeEditRr3CareerMenuNodePackage(
    JNIEnv* env, jobject /* thiz */, jstring assetRootText, jobjectArray assetPathsArray,
    jint superGroupIndex, jstring nodePathText, jstring templateNodePathText,
    jstring operationText, jstring nameText, jstring flavourText, jstring outputRootText) {
    const std::string assetRoot = fromJava(env, assetRootText);
    const std::string outputRoot = fromJava(env, outputRootText);
    const std::string nodePathTextValue = fromJava(env, nodePathText);
    const std::string templateNodePathValue = fromJava(env, templateNodePathText);
    const std::string operation = fromJava(env, operationText);
    const std::string name = fromJava(env, nameText);
    const std::string flavour = fromJava(env, flavourText);
    if (assetRoot.empty() || outputRoot.empty() || superGroupIndex < 0)
        return toJava(env, errorJson("The indexed assets, output folder or category is invalid."));
    const bool addClass = operation == "add_class";
    const bool addVariant = operation == "add_variant";
    const bool renameNode = operation == "rename_class" || operation == "rename_variant";
    const bool removeNode = operation == "remove_class" || operation == "remove_variant";
    if (!addClass && !addVariant && !renameNode && !removeNode)
        return toJava(env, errorJson("Unknown Career class or season/variant operation."));
    if ((addClass && !nodePathTextValue.empty()) || (addVariant && nodePathTextValue.empty()) ||
        ((renameNode || removeNode) && nodePathTextValue.empty()))
        return toJava(env, errorJson("The menu selection path is missing or invalid."));
    std::vector<size_t> pathParts;
    std::vector<size_t> templatePathParts;
    if (!rr3CareerParseNodePath(nodePathTextValue, pathParts))
        return toJava(env, errorJson("The selected menu path is invalid."));
    if (addVariant && !templateNodePathValue.empty() &&
        !rr3CareerParseNodePath(templateNodePathValue, templatePathParts))
        return toJava(env, errorJson("The selected season template path is invalid."));
    std::vector<std::string> assets;
    if (!rr3NativeLoadAssetPaths(env, assetPathsArray, assets))
        return toJava(env, errorJson("The indexed RR3 asset list is missing or invalid."));
    auto read = [&](const std::string& path, nfsnl::Bytes& bytes) -> bool {
        return rr3NativeReadAsset(assetRoot, path, bytes);
    };
    try {
        std::string eventsPath, assetListPath;
        for (const auto& path : assets) {
            std::string lower = path;
            std::transform(lower.begin(), lower.end(), lower.begin(),
                [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
            const std::string eventsSuffix = "data/events.dat.nct";
            const std::string assetListSuffix = "asset_list_base.txtcache.txt";
            if (lower.size() >= eventsSuffix.size() &&
                lower.compare(lower.size() - eventsSuffix.size(), eventsSuffix.size(), eventsSuffix) == 0)
                eventsPath = path;
            if (lower.size() >= assetListSuffix.size() &&
                lower.compare(lower.size() - assetListSuffix.size(), assetListSuffix.size(), assetListSuffix) == 0)
                assetListPath = path;
        }
        nfsnl::Bytes raw, plain;
        if (eventsPath.empty() || !read(eventsPath, raw) ||
            !nfsnl::nctTransform(raw.data(), raw.size(), plain, nullptr))
            return toJava(env, errorJson("The indexed data/events.dat.nct file could not be decoded."));
        nfsnl::Rr3Career career;
        std::string why;
        if (!nfsnl::rr3CareerRead(plain.data(), plain.size(), career, why))
            return toJava(env, errorJson("Could not parse events.dat: " + why));
        if (static_cast<size_t>(superGroupIndex) >= career.superGroups.size())
            return toJava(env, errorJson("The selected Career category no longer exists."));
        auto& superGroup = career.superGroups[static_cast<size_t>(superGroupIndex)];
        int32_t madeId = -1;
        nfsnl::Rr3Texts texts;
        if (!texts.load(assets, read) || texts.english < 0)
            return toJava(env, errorJson(
                "The English text table (text_en.txt) and gametext.txt must both be indexed before editing a Career class or season."));
        if (addVariant && pathParts.size() != 1)
            return toJava(env, errorJson("Choose a class selection before adding a season/variant."));

        std::string report;
        if (addClass) {
            auto& roots = superGroup.groups;
            // Prefer a normal class-selection template. Career roots are
            // ordered with Season 5 first, but those season nodes carry a
            // season-specific card image and locked-card message. Copying the
            // first type-0 node makes a new class look and behave like Season 5.
            auto templateNode = std::find_if(roots.begin(), roots.end(),
                [](const nfsnl::Rr3GroupNode& item) {
                    if (item.type != 0 && item.type != 1) return false;
                    const bool seasonNode = !item.base.empty() &&
                        item.base[0].s.rfind("STREAM_GROUP_SEASON_", 0) == 0;
                    const bool lockedSeasonCard = !item.base2.empty() &&
                        !item.base2[0].s.empty();
                    return !seasonNode && !lockedSeasonCard;
                });
            if (templateNode == roots.end()) {
                templateNode = std::find_if(roots.begin(), roots.end(),
                    [](const nfsnl::Rr3GroupNode& item) {
                        return item.type == 0 || item.type == 1;
                    });
            }
            if (templateNode == roots.end())
                return toJava(env, errorJson("This category has no compatible class selection to use as a template."));
            int32_t madeId = static_cast<int32_t>(roots.size());
            nfsnl::Rr3GroupNode added = *templateNode;
            added.type = 0;
            // A new class is not a locked Career season. Do not inherit any
            // donor unlock/lock strings even if a season was the only fallback.
            for (auto& value : added.base2) {
                if (value.t == 's') value.s.clear();
            }
            if (!rr3CareerClearNodeContent(added, &texts, why))
                return toJava(env, errorJson(why));
            if (!rr3CareerSetNodeLabels(added, texts, name, flavour, madeId, why))
                return toJava(env, errorJson(why));
            roots.push_back(std::move(added));
            madeId = static_cast<int32_t>(roots.size() - 1);
            report = "Added class selection \"" + name + "\" to " + superGroup.name + ".";
        } else if (addVariant && superGroup.kind == 0) {
            nfsnl::Rr3GroupNode* parent = rr3CareerNodeAt(superGroup, pathParts);
            if (!parent)
                return toJava(env, errorJson("The selected Career parent menu node no longer exists."));

            // The Career tree uses ordinary selectable nodes (types 0/1).
            // Older builds borrowed an F1 type-2 hub for Career variants,
            // which made those entries act like malformed Formula 1 seasons.
            // Repair the top-level custom class first, even when the user is
            // adding beneath one of its already-created children.
            std::vector<size_t> classPath{pathParts.front()};
            nfsnl::Rr3GroupNode* classNode = rr3CareerNodeAt(superGroup, classPath);
            if (!classNode || (classNode->type != 0 && classNode->type != 1))
                return toJava(env, errorJson("The selected Career class is not a selectable group node."));

            const bool customClass = !classNode->base.empty() &&
                (classNode->base[0].s.rfind("STREAM_GROUP_CUSTOM_", 0) == 0 ||
                 classNode->base[0].s.rfind("STREAM_GROUP_RR3_CUSTOM_", 0) == 0);
            if (customClass) {
                const auto neutral = std::find_if(
                    superGroup.groups.begin(), superGroup.groups.end(),
                    [&](const nfsnl::Rr3GroupNode& candidate) {
                        if (&candidate == classNode || (candidate.type != 0 && candidate.type != 1) ||
                            candidate.base2.empty() || !candidate.base2[0].s.empty())
                            return false;
                        return !candidate.base.empty() &&
                            candidate.base[0].s.rfind("STREAM_GROUP_SEASON_", 0) != 0 &&
                            candidate.base.size() > 3 && !candidate.base[3].s.empty();
                    });
                if (neutral != superGroup.groups.end()) {
                    for (size_t i = 2; i < classNode->base.size(); ++i)
                        classNode->base[i] = neutral->base[i];
                    classNode->logos = neutral->logos;
                    classNode->packs = neutral->packs;
                }
            }

            const int32_t careerNodeType = classNode->type;
            std::array<std::string, 6> styleBase{};
            if (classNode->base.size() >= styleBase.size()) {
                for (size_t i = 0; i < styleBase.size(); ++i)
                    styleBase[i] = classNode->base[i].s;
            }
            const std::vector<std::string> styleLogos = classNode->logos;
            const std::vector<std::string> stylePacks = classNode->packs;
            if (!rr3CareerNormalizeCareerNode(
                    *classNode, careerNodeType, styleBase, styleLogos, stylePacks, why))
                return toJava(env, errorJson(why));

            parent = rr3CareerNodeAt(superGroup, pathParts);
            if (!parent)
                return toJava(env, errorJson("The selected nested Career parent could not be restored."));
            nfsnl::Rr3GroupNode added = *parent;
            if (!rr3CareerClearNodeContent(added, &texts, why))
                return toJava(env, errorJson(why));
            for (auto& value : added.base2)
                if (value.t == 's') value.s.clear();
            if (!rr3CareerSetNodeLabels(added, texts, name, flavour,
                                        static_cast<int32_t>(parent->children.size()), why))
                return toJava(env, errorJson(why));
            // Final guard after every template/label operation: a Career
            // season is a normal selectable menu node, never a locked donor
            // season card. Clear the complete six-string lock record.
            for (auto& value : added.base2) {
                if (value.t == 's') value.s.clear();
            }
            parent->children.push_back(std::move(added));
            madeId = static_cast<int32_t>(parent->children.size() - 1);
            report = "Added nested Career selection \"" + name + "\" under " +
                (parent->base.empty() ? superGroup.name : parent->base[0].s) +
                " as an empty Career menu entry. Link or create a series before expecting it to contain playable content.";
        } else if (addVariant) {
            nfsnl::Rr3GroupNode* parent = rr3CareerNodeAt(superGroup, pathParts);
            if (!parent)
                return toJava(env, errorJson("The selected class or parent menu node no longer exists."));
            if (pathParts.size() != 1)
                return toJava(env, errorJson("A new season/variant must be added directly under a class, not inside another season."));
            const nfsnl::Rr3GroupNode* templateNode = nullptr;
            bool templateFromOtherCategory = false;
            if (!templatePathParts.empty()) {
                if (templatePathParts.size() != 2 ||
                    templatePathParts.front() != pathParts.front()) {
                    return toJava(env, errorJson(
                        "Choose a season/variant directly under the selected class."));
                }
                templateNode = rr3CareerNodeAt(superGroup, templatePathParts);
                if (!templateNode || templateNode->type != 2 || templateNode->type2.empty()) {
                    return toJava(env, errorJson(
                        "The selected season template is no longer a supported RR3 hub."));
                }
            } else {
                templateNode = rr3CareerFindDirectHubTemplate(parent->children, &texts);
                if (!templateNode) templateNode = rr3CareerFindHubTemplate(parent->children, &texts);
                if (!templateNode) {
                    templateNode = rr3CareerFindHubTemplate(superGroup.groups, &texts);
                    if (templateNode) templateFromOtherCategory = true;
                }
                if (!templateNode) {
                    for (size_t sourceIndex = 0;
                         sourceIndex < career.superGroups.size(); ++sourceIndex) {
                        if (sourceIndex == static_cast<size_t>(superGroupIndex)) continue;
                        templateNode = rr3CareerFindHubTemplate(
                            career.superGroups[sourceIndex].groups, &texts);
                        if (templateNode) {
                            templateFromOtherCategory = true;
                            break;
                        }
                    }
                }
            }
            if (!templateNode)
                return toJava(env, errorJson(
                    "No compatible season-hub template exists anywhere in events.dat. "
                    "No menu entries or event records were changed."));
            nfsnl::Rr3GroupNode added = *templateNode;
            if (templateFromOtherCategory) {
                // A hub borrowed from another class/category supplies the
                // binary structure only. Keep the selected class's artwork,
                // logo and loading-screen references.
                if (parent->base.size() > 3 && added.base.size() > 3)
                    added.base[3] = parent->base[3];
                if (parent->base.size() > 4 && added.base.size() > 4)
                    added.base[4] = parent->base[4];
                if (parent->base.size() > 5 && added.base.size() > 5)
                    added.base[5] = parent->base[5];
            }
            if (!rr3CareerClearNodeContent(added, &texts, why))
                return toJava(env, errorJson(why));
            if (!rr3CareerSetNodeLabels(added, texts, name, flavour,
                                        static_cast<int32_t>(parent->children.size()), why))
                return toJava(env, errorJson(why));
            if (!rr3CareerSetHubLabels(added, texts, assets, read, name, flavour,
                                       static_cast<int32_t>(parent->children.size()), why))
                return toJava(env, errorJson(why));
            parent->children.push_back(std::move(added));
            madeId = static_cast<int32_t>(parent->children.size() - 1);
            report = "Added season/variant \"" + name + "\" under " +
                (parent->base.empty() ? superGroup.name : parent->base[0].s) + ".";
        } else {
            nfsnl::Rr3GroupNode* target = rr3CareerNodeAt(superGroup, pathParts);
            if (!target)
                return toJava(env, errorJson("The selected class or season/variant no longer exists."));
            if (renameNode) {
                if (!rr3CareerSetNodeLabels(*target, texts, name, flavour,
                                            static_cast<int32_t>(pathParts.back()), why))
                    return toJava(env, errorJson(why));
                // Ordinary Career class/variant nodes have no type-2 hub.
                // Only Motorsport season hubs need their separate localized
                // header/footer and parent-card labels rewritten.
                if (target->type == 2 &&
                    !rr3CareerSetHubLabels(*target, texts, assets, read, name, flavour,
                                           static_cast<int32_t>(pathParts.back()), why))
                    return toJava(env, errorJson(why));
                report = "Updated the menu selection name to \"" + name + "\".";
            } else {
                std::vector<size_t> parentPath(pathParts.begin(), pathParts.end() - 1);
                auto* siblings = rr3CareerNodeListAt(superGroup, parentPath);
                if (!siblings || pathParts.back() >= siblings->size())
                    return toJava(env, errorJson("The selected menu node could not be removed."));
                const bool hasChildren = !target->children.empty();
                siblings->erase(siblings->begin() + static_cast<std::ptrdiff_t>(pathParts.back()));
                report = "Removed the menu selection. Its linked series, tiers and event records were retained.";
                if (hasChildren)
                    report += " All nested season/variant selections were removed with it.";
            }
        }
        const auto changedTexts = texts.changedFiles();
        std::string whyWrite;
        if (!rr3CareerWritePackage(assetRoot, assets, read, outputRoot,
                                   eventsPath, assetListPath, career,
                                   changedTexts, report, whyWrite))
            return toJava(env, errorJson(whyWrite.empty() ? "The Career menu package failed verification." : whyWrite));
        return toJava(env, rr3NativePackageJson(2 + changedTexts.size(), report, madeId));
    } catch (const std::bad_alloc&) {
        return toJava(env, errorJson("Android ran out of memory while editing Career menu selections. No depot files were changed."));
    } catch (const std::exception& error) {
        return toJava(env, errorJson(std::string("Could not edit Career menu selections: ") + error.what()));
    } catch (...) {
        return toJava(env, errorJson("The Career menu edit failed unexpectedly. No depot files were changed."));
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeEditRr3CareerHubFieldPackage(
    JNIEnv* env, jobject /* thiz */, jstring assetRootText, jobjectArray assetPathsArray,
    jint superGroupIndex, jstring nodePathText, jint section, jint fieldIndex,
    jstring valueText, jstring outputRootText) {
    const std::string assetRoot = fromJava(env, assetRootText);
    const std::string outputRoot = fromJava(env, outputRootText);
    const std::string nodePath = fromJava(env, nodePathText);
    const std::string value = fromJava(env, valueText);
    if (assetRoot.empty() || outputRoot.empty() || superGroupIndex < 0 ||
        value.size() > 256)
        return toJava(env, errorJson("The indexed assets, hub selection, field value or output folder is invalid."));
    if (section < 0 || section > 3)
        return toJava(env, errorJson("Choose a valid season hub, parent-card or series-card field."));
    if ((section == 0 && (fieldIndex < 0 || fieldIndex >= 5 || fieldIndex == 3)) ||
        (section == 1 && (fieldIndex < 0 || fieldIndex >= 14)) ||
        (section == 2 && (fieldIndex < 1 || fieldIndex >= 6)) ||
        (section == 3 && (fieldIndex < 0 || fieldIndex >= 2000000)))
        return toJava(env, errorJson("That season hub field is reserved or outside the supported range."));
    if ((section == 0 || (section == 2 && fieldIndex <= 3) ||
         (section == 3 && (fieldIndex % 2) == 0)) && value.empty())
        return toJava(env, errorJson("Required hub, parent-card and series-card titles cannot be cleared."));
    std::vector<size_t> pathParts;
    if (!rr3CareerParseNodePath(nodePath, pathParts))
        return toJava(env, errorJson("Choose a season/variant hub before editing its fields."));
    std::vector<std::string> assets;
    if (!rr3NativeLoadAssetPaths(env, assetPathsArray, assets))
        return toJava(env, errorJson("The indexed RR3 asset list is missing or invalid."));
    auto read = [&](const std::string& path, nfsnl::Bytes& bytes) -> bool {
        return rr3NativeReadAsset(assetRoot, path, bytes);
    };
    try {
        std::string eventsPath, assetListPath;
        for (const auto& path : assets) {
            std::string lower = path;
            std::transform(lower.begin(), lower.end(), lower.begin(),
                [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
            const std::string eventsSuffix = "data/events.dat.nct";
            const std::string assetListSuffix = "asset_list_base.txtcache.txt";
            if (lower.size() >= eventsSuffix.size() &&
                lower.compare(lower.size() - eventsSuffix.size(), eventsSuffix.size(), eventsSuffix) == 0)
                eventsPath = path;
            if (lower.size() >= assetListSuffix.size() &&
                lower.compare(lower.size() - assetListSuffix.size(), assetListSuffix.size(), assetListSuffix) == 0)
                assetListPath = path;
        }
        nfsnl::Bytes raw, plain;
        if (eventsPath.empty() || !read(eventsPath, raw) ||
            !nfsnl::nctTransform(raw.data(), raw.size(), plain, nullptr))
            return toJava(env, errorJson("The indexed data/events.dat.nct file could not be decoded."));
        nfsnl::Rr3Career career;
        std::string why;
        if (!nfsnl::rr3CareerRead(plain.data(), plain.size(), career, why))
            return toJava(env, errorJson("Could not parse events.dat: " + why));
        if (static_cast<size_t>(superGroupIndex) >= career.superGroups.size())
            return toJava(env, errorJson("The selected Career category no longer exists."));
        auto* node = rr3CareerNodeAt(career.superGroups[static_cast<size_t>(superGroupIndex)], pathParts);
        if (!node || node->type != 2 || node->type2.empty())
            return toJava(env, errorJson("The selected menu entry is not a supported season hub."));
        Rr3CareerHubData hub;
        if (!rr3CareerHubRead(node->type2, hub))
            return toJava(env, errorJson("The selected season hub has an unsupported field layout."));
        const size_t hubCardIndex = section == 3
            ? static_cast<size_t>(fieldIndex / 2) : 0;
        if (section == 2 && static_cast<size_t>(fieldIndex) >= node->base2.size())
            return toJava(env, errorJson("The selected season is missing its parent-card text fields."));
        if (section == 3 && hubCardIndex >= hub.cards.size())
            return toJava(env, errorJson("The selected series card no longer exists in this season hub."));
        std::string* oldValuePointer = nullptr;
        if (section == 0) oldValuePointer = &hub.headerStrings[static_cast<size_t>(fieldIndex)];
        else if (section == 1) oldValuePointer = &hub.footerStrings[static_cast<size_t>(fieldIndex)];
        else if (section == 2) oldValuePointer = &node->base2[static_cast<size_t>(fieldIndex)].s;
        else oldValuePointer = &hub.cards[hubCardIndex].fields[
            static_cast<size_t>(1 + (fieldIndex % 2))];
        std::string& oldValue = *oldValuePointer;
        if (section != 0 && !oldValue.empty()) {
            const bool keyLike = std::all_of(oldValue.begin(), oldValue.end(),
                [](unsigned char c) { return std::isalnum(c) || c == '_'; });
            if (!keyLike)
                return toJava(env, errorJson("This footer slot is not a localized text key and is read-only."));
        }
        nfsnl::Rr3Texts texts;
        if (!texts.load(assets, read) || texts.english < 0)
            return toJava(env, errorJson("The English text table and gametext.txt must both be indexed before editing hub labels."));
        if (value.empty()) {
            oldValue.clear();
        } else {
            const bool isSeriesCardField = section == 3;
            const std::string prefix = isSeriesCardField
                ? "GAMETEXT_RR3_CUSTOM_HUB_CARD_"
                : (section == 2
                    ? "GAMETEXT_RR3_CUSTOM_SEASON_CARD_"
                    : "GAMETEXT_RR3_CUSTOM_HUB_");
            const std::string slug = rr3NativeSlug(value);
            if (isSeriesCardField && slug.empty())
                return toJava(env, errorJson("The series-card text needs at least one letter or number."));
            const int keyField = isSeriesCardField
                ? (fieldIndex % 2) + 1 : fieldIndex;
            const int32_t keyId = isSeriesCardField
                ? hub.cards[hubCardIndex].seriesId
                : static_cast<int32_t>(pathParts.back());
            const std::string key = rr3CareerStableMenuTextKey(
                texts, oldValue, prefix, slug, keyId, keyField);
            oldValue = key;
            texts.set(key, value);
        }
        node->type2 = rr3CareerHubWrite(hub);
        const auto changedTexts = texts.changedFiles();
        const std::string fieldKind = section == 3
            ? (((fieldIndex % 2) == 0) ? "series-card title" : "series-card description")
            : (section == 2 ? "parent-card" :
                (section == 0 ? "season hub header" : "season hub footer"));
        std::string report = value.empty()
            ? "Cleared optional " + fieldKind + " text."
            : "Updated " + fieldKind + " field " + std::to_string(fieldIndex + 1) + ".";
        std::string whyWrite;
        if (!rr3CareerWritePackage(assetRoot, assets, read, outputRoot,
                                   eventsPath, assetListPath, career,
                                   changedTexts, report, whyWrite))
            return toJava(env, errorJson(whyWrite.empty() ? "The season hub field update failed." : whyWrite));
        return toJava(env, rr3NativePackageJson(2 + changedTexts.size(), report));
    } catch (const std::bad_alloc&) {
        return toJava(env, errorJson("Android ran out of memory while editing the season hub fields. No depot files were changed."));
    } catch (const std::exception& error) {
        return toJava(env, errorJson(std::string("Could not edit season hub fields: ") + error.what()));
    } catch (...) {
        return toJava(env, errorJson("The season hub field update failed unexpectedly. No depot files were changed."));
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeLinkRr3CareerSeriesMenuPackage(
    JNIEnv* env, jobject /* thiz */, jstring assetRootText, jobjectArray assetPathsArray,
    jint superGroupIndex, jstring nodePathText, jint seriesId, jint hubListIndex,
    jint cardTemplateSeriesId, jboolean replaceHubContent, jstring outputRootText) {
    const std::string assetRoot = fromJava(env, assetRootText);
    const std::string outputRoot = fromJava(env, outputRootText);
    const std::string pathText = fromJava(env, nodePathText);
    if (assetRoot.empty() || outputRoot.empty() || superGroupIndex < 0 || seriesId < 0)
        return toJava(env, errorJson("The indexed assets, category, series or output folder is invalid."));
    std::vector<size_t> pathParts;
    if (!rr3CareerParseNodePath(pathText, pathParts))
        return toJava(env, errorJson("Choose a class or season/variant before linking a series."));
    std::vector<std::string> assets;
    if (!rr3NativeLoadAssetPaths(env, assetPathsArray, assets))
        return toJava(env, errorJson("The indexed RR3 asset list is missing or invalid."));
    auto read = [&](const std::string& path, nfsnl::Bytes& bytes) -> bool {
        return rr3NativeReadAsset(assetRoot, path, bytes);
    };
    try {
        std::string eventsPath, assetListPath;
        for (const auto& path : assets) {
            std::string lower = path;
            std::transform(lower.begin(), lower.end(), lower.begin(),
                [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
            const std::string eventsSuffix = "data/events.dat.nct";
            const std::string assetListSuffix = "asset_list_base.txtcache.txt";
            if (lower.size() >= eventsSuffix.size() &&
                lower.compare(lower.size() - eventsSuffix.size(), eventsSuffix.size(), eventsSuffix) == 0)
                eventsPath = path;
            if (lower.size() >= assetListSuffix.size() &&
                lower.compare(lower.size() - assetListSuffix.size(), assetListSuffix.size(), assetListSuffix) == 0)
                assetListPath = path;
        }
        nfsnl::Bytes raw, plain;
        if (eventsPath.empty() || !read(eventsPath, raw) ||
            !nfsnl::nctTransform(raw.data(), raw.size(), plain, nullptr))
            return toJava(env, errorJson("The indexed data/events.dat.nct file could not be decoded."));
        nfsnl::Rr3Career career;
        std::string why;
        if (!nfsnl::rr3CareerRead(plain.data(), plain.size(), career, why))
            return toJava(env, errorJson("Could not parse events.dat: " + why));
        if (static_cast<size_t>(superGroupIndex) >= career.superGroups.size())
            return toJava(env, errorJson("The selected Career category no longer exists."));
        auto& selectedSuperGroup = career.superGroups[static_cast<size_t>(superGroupIndex)];
        auto* node = rr3CareerNodeAt(selectedSuperGroup, pathParts);
        if (!node)
            return toJava(env, errorJson("The selected class or season/variant no longer exists."));
        auto series = std::find_if(career.series.begin(), career.series.end(),
            [&](const nfsnl::Rr3Series& item) { return item.id() == seriesId; });
        if (series == career.series.end())
            return toJava(env, errorJson("The selected series no longer exists in events.dat."));
        bool added = false;
        nfsnl::Rr3Texts hubTexts;
        if (node->type == 0 || node->type == 1) {
            for (const auto& page : node->pages)
                if (std::find(page.begin(), page.end(), seriesId) != page.end()) added = true;
            if (!added) {
                if (node->pages.empty()) node->pages.push_back({});
                node->pages.back().push_back(seriesId);
                added = true;
            }
        } else if (node->type == 2) {
            Rr3CareerHubData hub;
            if (!rr3CareerHubRead(node->type2, hub))
                return toJava(env, errorJson("The selected season/variant has an unsupported hub record layout."));
            if (hubListIndex < 0 ||
                static_cast<size_t>(hubListIndex) >= hub.seriesLists.size())
                return toJava(env, errorJson("Choose one of the available groups in this season hub."));
            if (!hubTexts.load(assets, read) || hubTexts.english < 0)
                return toJava(env, errorJson("The English text table and gametext.txt must both be indexed before linking a season card."));

            const auto cardTextKey = [](std::string key) {
                if (!key.empty() && key.rfind("GAMETEXT_", 0) != 0)
                    key.insert(0, "GAMETEXT_");
                return key;
            };
            const size_t selectedList = static_cast<size_t>(hubListIndex);
            // Older custom variants may still carry the copied 2024 F1
            // Special Events promotion. Remove it only from custom season
            // nodes; never strip a stock season's own promotion while linking.
            const bool customSeasonNode = !node->base.empty() &&
                (node->base[0].s.rfind("STREAM_GROUP_CUSTOM_", 0) == 0 ||
                 node->base[0].s.rfind("STREAM_GROUP_RR3_CUSTOM_", 0) == 0);
            bool hubChanged = customSeasonNode
                ? rr3CareerHubClearSpecialEventsPromotion(hub, &hubTexts)
                : false;

            // A custom hub can contain references to generated title,
            // description and screen-name keys that were written to
            // events.dat without corresponding rows in gametext/text_en.
            // Recover those missing rows from the already-localized outer
            // season card instead of allowing RR3 to render empty labels.
            if (customSeasonNode && node->base2.size() >= 4) {
                const auto ensureHeaderText = [&](size_t headerIndex, size_t parentIndex) {
                    if (headerIndex >= hub.headerStrings.size() ||
                        parentIndex >= node->base2.size()) return;
                    const std::string key = cardTextKey(hub.headerStrings[headerIndex]);
                    if (key.empty()) return;
                    if (!hubTexts.get(key).empty()) return;
                    const std::string fallback = hubTexts.get(node->base2[parentIndex].s);
                    if (!fallback.empty()) hubTexts.set(key, fallback);
                };
                ensureHeaderText(1, 1);
                ensureHeaderText(2, 3);
                ensureHeaderText(4, 2);
            }

            const auto hasUsableCardArtwork = [](const Rr3CareerHubCard& item) {
                std::string image = item.fields[0];
                std::transform(image.begin(), image.end(), image.begin(),
                    [](unsigned char c) { return static_cast<char>(std::toupper(c)); });
                return !image.empty() &&
                    image.find("EXHIBITION") == std::string::npos &&
                    image.find("SPECIAL_EVENTS") == std::string::npos;
            };

            Rr3CareerHubCard categoryCardTemplate;
            bool hasCategoryCardTemplate = false;
            bool hasExactTemplateCard = false;
            Rr3CareerHubCard fallbackCardTemplate;
            bool hasFallbackCardTemplate = false;

            // A newly-created season starts with an intentionally empty hub,
            // so its own card list cannot supply a layout. Use the exact series
            // selected as the event template and recover its card definition
            // from a sibling season before trying any local fallback.
            const bool hasInvalidCardArtwork = customSeasonNode && std::any_of(
                hub.cards.begin(), hub.cards.end(),
                [&](const Rr3CareerHubCard& item) { return !hasUsableCardArtwork(item); });
            if (cardTemplateSeriesId >= 0 || hub.cards.empty() || hasInvalidCardArtwork) {
                std::vector<size_t> parentPath(pathParts.begin(), pathParts.end() - 1);
                const auto* parentNode = rr3CareerNodeAt(selectedSuperGroup, parentPath);
                std::function<bool(const nfsnl::Rr3GroupNode&)> findTemplateCard =
                    [&](const nfsnl::Rr3GroupNode& candidate) -> bool {
                        if (candidate.type == 2 && !candidate.type2.empty()) {
                            Rr3CareerHubData candidateHub;
                            if (rr3CareerHubRead(candidate.type2, candidateHub)) {
                                const auto found = std::find_if(
                                    candidateHub.cards.begin(), candidateHub.cards.end(),
                                    [&](const Rr3CareerHubCard& item) {
                                        return item.seriesId == cardTemplateSeriesId &&
                                            (!customSeasonNode || hasUsableCardArtwork(item));
                                    });
                                if (found != candidateHub.cards.end()) {
                                    categoryCardTemplate = *found;
                                    hasCategoryCardTemplate = true;
                                    hasExactTemplateCard = true;
                                    return true;
                                }
                                if (!hasFallbackCardTemplate) {
                                    const auto artCard = std::find_if(
                                        candidateHub.cards.begin(), candidateHub.cards.end(),
                                        hasUsableCardArtwork);
                                    if (artCard != candidateHub.cards.end()) {
                                        fallbackCardTemplate = *artCard;
                                        hasFallbackCardTemplate = true;
                                    }
                                }
                            }
                        }
                        for (const auto& child : candidate.children)
                            if (findTemplateCard(child)) return true;
                        return false;
                    };
                if (parentNode) {
                    // Include the selected class hub itself as a possible donor
                    // (for example, a series card stored on the Formula 1 root),
                    // then search its sibling season hubs recursively.
                    findTemplateCard(*parentNode);
                }
                if (!hasCategoryCardTemplate) {
                    for (const auto& root : selectedSuperGroup.groups)
                        if (findTemplateCard(root)) break;
                }
                if (!hasExactTemplateCard) {
                    for (size_t sourceIndex = 0;
                         sourceIndex < career.superGroups.size(); ++sourceIndex) {
                        if (sourceIndex == static_cast<size_t>(superGroupIndex)) continue;
                        for (const auto& root : career.superGroups[sourceIndex].groups)
                            if (findTemplateCard(root)) break;
                        if (hasExactTemplateCard) break;
                    }
                }
                if (!hasExactTemplateCard && hasFallbackCardTemplate) {
                    categoryCardTemplate = fallbackCardTemplate;
                    hasCategoryCardTemplate = true;
                }
            }

            // The local destination may already have a suitable card template
            // (for example when linking into an established season). Prefer
            // it only when the exact event-template card was not found.
            if (!hasCategoryCardTemplate) {
                const auto& selectedExistingList = hub.seriesLists[selectedList];
                for (auto idIt = selectedExistingList.rbegin();
                     idIt != selectedExistingList.rend(); ++idIt) {
                    const auto existingCard = std::find_if(
                        hub.cards.begin(), hub.cards.end(),
                        [&](const Rr3CareerHubCard& item) {
                            return item.seriesId == *idIt;
                        });
                    if (existingCard != hub.cards.end() &&
                        (!customSeasonNode || hasUsableCardArtwork(*existingCard))) {
                        categoryCardTemplate = *existingCard;
                        hasCategoryCardTemplate = true;
                        break;
                    }
                }
            }
            // A hub may have no card record in the selected group. Use its
            // last local card only as a final fallback.
            if (!hasCategoryCardTemplate && !hub.cards.empty()) {
                if (!customSeasonNode) {
                    categoryCardTemplate = hub.cards.back();
                    hasCategoryCardTemplate = true;
                } else {
                    for (auto it = hub.cards.rbegin(); it != hub.cards.rend(); ++it) {
                        if (!hasUsableCardArtwork(*it)) continue;
                        categoryCardTemplate = *it;
                        hasCategoryCardTemplate = true;
                        break;
                    }
                }
            }

            if (replaceHubContent == JNI_TRUE) {
                // These legacy references sit outside the three series lists and
                // individual-card vector. Clear them too, otherwise a donor's
                // featured series / LTS card can remain visible beside the new card.
                if (hub.seriesId != -1) {
                    hub.seriesId = -1;
                    hubChanged = true;
                }
                if (!hub.footerStrings[0].empty()) {
                    hub.footerStrings[0].clear();
                    hubChanged = true;
                }

                // This operation edits only the selected season hub. Its parent
                // Formula 1 hub may contain preinstalled cards such as F1 Exhibition;
                // those cards are independent and must never be removed here.

                for (auto& list : hub.seriesLists) {
                    if (!list.empty()) {
                        list.clear();
                        hubChanged = true;
                    }
                }
                if (!hub.cards.empty()) {
                    hub.cards.clear();
                    hubChanged = true;
                }
                // The Invitational/secondary card is encoded in footer slots
                // 5-13 rather than in the individual-card vector. Keep that
                // block only when Invitational is the selected category.
                if (selectedList != 0) {
                    for (size_t i = 5; i < hub.footerStrings.size(); ++i) {
                        if (!hub.footerStrings[i].empty()) {
                            hub.footerStrings[i].clear();
                            hubChanged = true;
                        }
                    }
                }
            }

            // Repair every pre-existing orphaned/blank-art card while a
            // valid donor is available. Repairing only the series being linked
            // leaves an older blank card visible beside the newly-added one.
            if (replaceHubContent != JNI_TRUE && hasCategoryCardTemplate) {
                for (auto& existingCard : hub.cards) {
                    if (!customSeasonNode || hasUsableCardArtwork(existingCard)) continue;
                    const Rr3CareerHubCard previous = existingCard;
                    existingCard = categoryCardTemplate;
                    existingCard.seriesId = previous.seriesId;
                    for (size_t field = 1; field < existingCard.fields.size(); ++field) {
                        if (!previous.fields[field].empty())
                            existingCard.fields[field] = previous.fields[field];
                    }
                    existingCard.flags = previous.flags;
                    existingCard.tail = previous.tail;
                    hubChanged = true;
                }
            }

            auto& targetList = hub.seriesLists[selectedList];

            // Repair previous links too: earlier builds stored bare SERIES_*
            // values in hub-card fields, whereas RR3 expects GAMETEXT_* keys.
            for (size_t listIndex = 0; listIndex < hub.seriesLists.size(); ++listIndex) {
                if (listIndex == selectedList) continue;
                auto& list = hub.seriesLists[listIndex];
                const size_t before = list.size();
                list.erase(std::remove(list.begin(), list.end(), seriesId), list.end());
                hubChanged = hubChanged || list.size() != before;
            }
            if (std::find(targetList.begin(), targetList.end(), seriesId) == targetList.end()) {
                targetList.push_back(seriesId);
                hubChanged = true;
            }

            auto card = std::find_if(hub.cards.begin(), hub.cards.end(),
                [&](const Rr3CareerHubCard& item) { return item.seriesId == seriesId; });
            if (card == hub.cards.end()) {
                Rr3CareerHubCard created;
                if (hasCategoryCardTemplate)
                    created = categoryCardTemplate;
                else if (!hub.cards.empty())
                    created = hub.cards.back();
                if (created.fields[0].empty() ||
                    (customSeasonNode && !hasUsableCardArtwork(created))) {
                    return toJava(env, errorJson(
                        "No usable series-card artwork template could be found. "
                        "The series was not linked, so a blank card was not written."));
                }
                created.seriesId = seriesId;
                hub.cards.push_back(std::move(created));
                card = std::prev(hub.cards.end());
                hubChanged = true;
            } else if (customSeasonNode && !hasUsableCardArtwork(*card) && hasCategoryCardTemplate) {
                // Repair blank cards left by earlier builds while preserving the
                // destination series ID and all of its own localized title text.
                const int32_t destinationSeriesId = card->seriesId;
                *card = categoryCardTemplate;
                card->seriesId = destinationSeriesId;
                hubChanged = true;
            }
            if (card->fields[0].empty() ||
                (customSeasonNode && !hasUsableCardArtwork(*card))) {
                return toJava(env, errorJson(
                    "The existing series card has no artwork and no valid donor was found. "
                    "No blank card was saved."));
            }

            const std::string cardTitleKey = cardTextKey(series->titleKey());
            const std::string cardDescriptionKey = cardTextKey(series->descKey());
            if (hubTexts.get(cardTitleKey).empty()) {
                // A series record can survive a partial/mismatched language
                // package with its title key intact but no English row. New
                // series titles are encoded in their generated key slug, so
                // recover a readable label rather than leaving a blank card.
                std::string fallbackTitle = series->titleKey();
                const std::string titlePrefix = "SERIES_TITLE_";
                if (fallbackTitle.rfind(titlePrefix, 0) == 0)
                    fallbackTitle.erase(0, titlePrefix.size());
                const std::string idSuffix = "_" + std::to_string(seriesId);
                if (fallbackTitle.size() >= idSuffix.size() &&
                    fallbackTitle.compare(fallbackTitle.size() - idSuffix.size(),
                                          idSuffix.size(), idSuffix) == 0)
                    fallbackTitle.resize(fallbackTitle.size() - idSuffix.size());
                for (char& ch : fallbackTitle) {
                    if (ch == '_') ch = ' ';
                    else ch = static_cast<char>(std::tolower(static_cast<unsigned char>(ch)));
                }
                bool wordStart = true;
                for (char& ch : fallbackTitle) {
                    if (ch == ' ') wordStart = true;
                    else {
                        if (wordStart)
                            ch = static_cast<char>(std::toupper(static_cast<unsigned char>(ch)));
                        wordStart = false;
                    }
                }
                if (!fallbackTitle.empty()) hubTexts.set(series->titleKey(), fallbackTitle);
            }
            if (card->fields[1] != cardTitleKey) {
                card->fields[1] = cardTitleKey;
                hubChanged = true;
            }
            if (card->fields[2] != cardDescriptionKey) {
                card->fields[2] = cardDescriptionKey;
                hubChanged = true;
            }

            // Create a real, empty localization row when a series has no
            // description. Otherwise RR3 renders the SERIES_DESC_* key.
            if (!cardDescriptionKey.empty() &&
                hubTexts.keyLine.find(cardDescriptionKey) == hubTexts.keyLine.end()) {
                hubTexts.set(series->descKey(), "");
            }

            // A copied custom season can carry a stale card that is not linked
            // to any series in its hub. RR3 still renders that orphan as a blank
            // tile (generic background/artwork). First finish linking the new
            // series above, then prune only cards that have no corresponding
            // listed, real series. This preserves the newly-added card and all
            // legitimate cards in every hub list.
            if (customSeasonNode) {
                const auto isListedInHub = [&](int32_t candidateId) {
                    for (const auto& list : hub.seriesLists) {
                        if (std::find(list.begin(), list.end(), candidateId) != list.end())
                            return true;
                    }
                    return false;
                };
                const auto isRealSeries = [&](int32_t candidateId) {
                    return std::find_if(career.series.begin(), career.series.end(),
                        [&](const nfsnl::Rr3Series& item) {
                            return item.id() == candidateId;
                        }) != career.series.end();
                };
                const size_t cardsBeforeCleanup = hub.cards.size();
                hub.cards.erase(std::remove_if(hub.cards.begin(), hub.cards.end(),
                    [&](const Rr3CareerHubCard& candidate) {
                        return !isListedInHub(candidate.seriesId) ||
                               !isRealSeries(candidate.seriesId);
                    }), hub.cards.end());
                if (hub.cards.size() != cardsBeforeCleanup)
                    hubChanged = true;
            }

            const int32_t secondCount = static_cast<int32_t>(hub.seriesLists[1].size());
            const int32_t thirdCount = static_cast<int32_t>(hub.seriesLists[2].size());
            if (hub.unknownA != secondCount || hub.unknownB != thirdCount)
                hubChanged = true;
            hub.unknownA = secondCount;
            hub.unknownB = thirdCount;

            if (!hubChanged && hubTexts.changedFiles().empty())
                return toJava(env, errorJson("That series is already linked to the selected season group and its card keys are correct."));
            node->type2 = rr3CareerHubWrite(hub);
            added = true;
        } else {
            return toJava(env, errorJson("The selected menu node type cannot contain series."));
        }
        if (!added)
            return toJava(env, errorJson("That series is already linked to this class or season/variant."));
        std::string report = "Linked series " + std::to_string(seriesId) +
            " to " + (node->base.empty() ? std::string("the selected menu node") : node->base[0].s) + ".";
        if (node->type == 2 && replaceHubContent == JNI_TRUE) {
            report += " Replaced only the selected hub's existing series entries and cards; the parent menu and its preinstalled cards were left untouched.";
        }
        std::string whyWrite;
        const auto changedHubTexts = hubTexts.changedFiles();
        if (!rr3CareerWritePackage(assetRoot, assets, read, outputRoot,
                                   eventsPath, assetListPath, career, changedHubTexts, report, whyWrite))
            return toJava(env, errorJson(whyWrite.empty() ? "The Career series link failed verification." : whyWrite));
        return toJava(env, rr3NativePackageJson(2, report));
    } catch (const std::bad_alloc&) {
        return toJava(env, errorJson("Android ran out of memory while linking the series. No depot files were changed."));
    } catch (const std::exception& error) {
        return toJava(env, errorJson(std::string("Could not link the Career series: ") + error.what()));
    } catch (...) {
        return toJava(env, errorJson("The Career series link failed unexpectedly. No depot files were changed."));
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeDeleteRr3CareerSeriesPackage(
    JNIEnv* env, jobject /* thiz */, jstring assetRootText,
    jobjectArray assetPathsArray, jint seriesId, jstring outputRootText) {
    const std::string assetRoot = fromJava(env, assetRootText);
    const std::string outputRoot = fromJava(env, outputRootText);
    if (assetRoot.empty() || outputRoot.empty() || seriesId < 0)
        return toJava(env, errorJson("The indexed assets, series ID or output folder is invalid."));
    std::vector<std::string> assets;
    if (!rr3NativeLoadAssetPaths(env, assetPathsArray, assets))
        return toJava(env, errorJson("The indexed RR3 asset list is missing or invalid."));
    auto read = [&](const std::string& path, nfsnl::Bytes& bytes) -> bool {
        return rr3NativeReadAsset(assetRoot, path, bytes);
    };
    try {
        std::string eventsPath, assetListPath;
        for (const auto& path : assets) {
            std::string lower = path;
            std::transform(lower.begin(), lower.end(), lower.begin(),
                [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
            const std::string eventsSuffix = "data/events.dat.nct";
            const std::string assetListSuffix = "asset_list_base.txtcache.txt";
            if (lower.size() >= eventsSuffix.size() &&
                lower.compare(lower.size() - eventsSuffix.size(), eventsSuffix.size(), eventsSuffix) == 0)
                eventsPath = path;
            if (lower.size() >= assetListSuffix.size() &&
                lower.compare(lower.size() - assetListSuffix.size(), assetListSuffix.size(), assetListSuffix) == 0)
                assetListPath = path;
        }
        nfsnl::Bytes raw, plain;
        if (eventsPath.empty() || !read(eventsPath, raw) ||
            !nfsnl::nctTransform(raw.data(), raw.size(), plain, nullptr))
            return toJava(env, errorJson("The indexed data/events.dat.nct file could not be decoded."));
        nfsnl::Rr3Career career;
        std::string why;
        if (!nfsnl::rr3CareerRead(plain.data(), plain.size(), career, why))
            return toJava(env, errorJson("Could not parse events.dat: " + why));
        const auto series = std::find_if(career.series.begin(), career.series.end(),
            [&](const nfsnl::Rr3Series& item) { return item.id() == seriesId; });
        if (series == career.series.end())
            return toJava(env, errorJson("The selected Career series no longer exists."));

        std::function<bool(nfsnl::Rr3GroupNode&)> removeLinks =
            [&](nfsnl::Rr3GroupNode& node) -> bool {
                bool changed = false;
                for (auto& page : node.pages) {
                    const size_t before = page.size();
                    page.erase(std::remove(page.begin(), page.end(), static_cast<int32_t>(seriesId)), page.end());
                    changed = changed || page.size() != before;
                }
                const size_t oldPageCount = node.pages.size();
                node.pages.erase(std::remove_if(node.pages.begin(), node.pages.end(),
                    [](const std::vector<int32_t>& page) { return page.empty(); }), node.pages.end());
                changed = changed || node.pages.size() != oldPageCount;
                if (node.type == 2 && !node.type2.empty()) {
                    Rr3CareerHubData hub;
                    if (!rr3CareerHubRead(node.type2, hub))
                        throw std::runtime_error("A Career hub has an unsupported layout; no series records were deleted.");
                    if (hub.seriesId == seriesId) {
                        hub.seriesId = -1;
                        changed = true;
                    }
                    for (auto& list : hub.seriesLists) {
                        const size_t before = list.size();
                        list.erase(std::remove(list.begin(), list.end(), static_cast<int32_t>(seriesId)), list.end());
                        changed = changed || list.size() != before;
                    }
                    hub.unknownA = static_cast<int32_t>(hub.seriesLists[1].size());
                    hub.unknownB = static_cast<int32_t>(hub.seriesLists[2].size());
                    const size_t beforeCards = hub.cards.size();
                    hub.cards.erase(std::remove_if(hub.cards.begin(), hub.cards.end(),
                        [&](const Rr3CareerHubCard& card) { return card.seriesId == seriesId; }), hub.cards.end());
                    changed = changed || hub.cards.size() != beforeCards;
                    if (changed) node.type2 = rr3CareerHubWrite(hub);
                }
                for (auto& child : node.children) changed = removeLinks(child) || changed;
                return changed;
            };

        bool menuChanged = false;
        for (auto& group : career.superGroups)
            for (auto& node : group.groups)
                menuChanged = removeLinks(node) || menuChanged;

        const size_t oldTierCount = career.tiers.size();
        career.tiers.erase(std::remove_if(career.tiers.begin(), career.tiers.end(),
            [&](const nfsnl::Rr3Tier& tier) { return tier.seriesId() == seriesId; }), career.tiers.end());
        const size_t removedTierCount = oldTierCount - career.tiers.size();
        career.series.erase(std::remove_if(career.series.begin(), career.series.end(),
            [&](const nfsnl::Rr3Series& item) { return item.id() == seriesId; }), career.series.end());

        const std::string report =
            "Deleted series " + std::to_string(seriesId) + ", " +
            std::to_string(removedTierCount) + " tier record(s), and all menu links" +
            (menuChanged ? "." : " (none were present).");
        std::string whyWrite;
        if (!rr3CareerWritePackage(assetRoot, assets, read, outputRoot,
                                   eventsPath, assetListPath, career, {}, report, whyWrite))
            return toJava(env, errorJson(whyWrite.empty() ? "The Career series deletion failed verification." : whyWrite));
        return toJava(env, rr3NativePackageJson(2, report));
    } catch (const std::bad_alloc&) {
        return toJava(env, errorJson("Android ran out of memory while deleting the Career series. No depot files were changed."));
    } catch (const std::exception& error) {
        return toJava(env, errorJson(std::string("Could not delete the Career series: ") + error.what()));
    } catch (...) {
        return toJava(env, errorJson("The Career series deletion failed unexpectedly."));
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeEditRr3CareerEventPackage(
    JNIEnv* env, jobject /* thiz */, jstring assetRootText, jobjectArray assetPathsArray,
    jint seriesId, jint tierId, jint eventId, jint eventType, jstring trackText,
    jint laps, jint fame, jint reward, jstring outputRootText) {
    const std::string assetRoot = fromJava(env, assetRootText);
    const std::string outputRoot = fromJava(env, outputRootText);
    const std::string trackName = fromJava(env, trackText);
    if (assetRoot.empty() || outputRoot.empty() || seriesId < 0 || tierId < 0)
        return toJava(env, errorJson("The indexed assets, output folder, series ID or tier ID is invalid."));

    std::vector<std::string> assets;
    if (!rr3NativeLoadAssetPaths(env, assetPathsArray, assets))
        return toJava(env, errorJson("The indexed RR3 asset list is missing or invalid."));
    auto read = [&](const std::string& path, nfsnl::Bytes& bytes) -> bool {
        return rr3NativeReadAsset(assetRoot, path, bytes);
    };

    try {
        std::string eventsPath, assetListPath;
        for (const auto& path : assets) {
            std::string lower = path;
            std::transform(lower.begin(), lower.end(), lower.begin(),
                [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
            const std::string eventsSuffix = "data/events.dat.nct";
            const std::string assetListSuffix = "asset_list_base.txtcache.txt";
            if (lower.size() >= eventsSuffix.size() &&
                lower.compare(lower.size() - eventsSuffix.size(), eventsSuffix.size(), eventsSuffix) == 0)
                eventsPath = path;
            if (lower.size() >= assetListSuffix.size() &&
                lower.compare(lower.size() - assetListSuffix.size(), assetListSuffix.size(), assetListSuffix) == 0)
                assetListPath = path;
        }
        if (eventsPath.empty())
            return toJava(env, errorJson("The indexed data/events.dat.nct file is missing."));
        if (assetListPath.empty())
            return toJava(env, errorJson("The asset list is not indexed. Re-index the depot before editing events."));

        nfsnl::Bytes raw, plain;
        if (!read(eventsPath, raw) ||
            !nfsnl::nctTransform(raw.data(), raw.size(), plain, nullptr))
            return toJava(env, errorJson("The indexed data/events.dat.nct file could not be decoded."));
        nfsnl::Rr3Career career;
        std::string why;
        if (!nfsnl::rr3CareerRead(plain.data(), plain.size(), career, why))
            return toJava(env, errorJson("Could not parse events.dat: " + why));

        bool seriesFound = false;
        for (const auto& series : career.series)
            if (series.id() == seriesId) { seriesFound = true; break; }
        if (!seriesFound)
            return toJava(env, errorJson("The selected Career series no longer exists in events.dat."));

        auto tier = std::find_if(career.tiers.begin(), career.tiers.end(),
            [&](const nfsnl::Rr3Tier& item) {
                return item.id() == tierId && item.seriesId() == seriesId;
            });
        if (tier == career.tiers.end())
            return toJava(env, errorJson("The selected tier no longer belongs to this series."));

        int32_t createdEventId = -1;
        std::string report;
        if (eventId >= 0) {
            auto found = std::find_if(tier->events.begin(), tier->events.end(),
                [&](const nfsnl::Rr3Event& item) { return item.id() == eventId; });
            if (found == tier->events.end())
                return toJava(env, errorJson("The selected event was not found in this tier. Nothing was changed."));
            if (trackName.empty()) {
                tier->events.erase(found);
                report = "Removed event " + std::to_string(eventId) +
                    " from tier " + std::to_string(tierId) + ".";
            } else {
                if (found->a.size() < 9)
                    return toJava(env, errorJson("The selected event has an unsupported record layout; nothing was changed."));
                const bool knownTrack = std::any_of(career.tracks.begin(), career.tracks.end(),
                    [&](const nfsnl::Rr3Fields& item) {
                        return !item.empty() && item[0].s == trackName;
                    });
                if (!knownTrack)
                    return toJava(env, errorJson("The selected track is not in the events.dat track list."));
                found->a[0].u = static_cast<uint32_t>(eventType);
                found->a[2].s = trackName;
                if (laps > 0) found->a[3].u = static_cast<uint32_t>(laps);
                if (fame >= 0) found->a[7].u = static_cast<uint32_t>(fame);
                if (reward >= 0) found->a[8].u = static_cast<uint32_t>(reward);
                report = "Updated event " + std::to_string(eventId) +
                    " in tier " + std::to_string(tierId) + ".";
            }
        } else {
            if (trackName.empty())
                return toJava(env, errorJson("Choose the track for the new event."));
            const bool knownTrack = std::any_of(career.tracks.begin(), career.tracks.end(),
                [&](const nfsnl::Rr3Fields& item) {
                    return !item.empty() && item[0].s == trackName;
                });
            if (!knownTrack)
                return toJava(env, errorJson("The selected track is not in the events.dat track list."));

            const nfsnl::Rr3Event* templateEvent = nullptr;
            for (const auto& existing : tier->events) {
                if (existing.type() == eventType && existing.a.size() >= 9) {
                    templateEvent = &existing;
                    break;
                }
            }
            if (!templateEvent) {
                for (const auto& candidateTier : career.tiers) {
                    for (const auto& existing : candidateTier.events) {
                        if (existing.type() == eventType && existing.a.size() >= 9) {
                            templateEvent = &existing;
                            break;
                        }
                    }
                    if (templateEvent) break;
                }
            }
            if (!templateEvent)
                return toJava(env, errorJson("No compatible event template of the selected type exists in this career database."));

            int32_t maxEventId = -1;
            for (const auto& candidateTier : career.tiers)
                for (const auto& existing : candidateTier.events)
                    maxEventId = std::max(maxEventId, existing.id());
            if (maxEventId == std::numeric_limits<int32_t>::max())
                return toJava(env, errorJson("There are no unused event IDs remaining."));

            nfsnl::Rr3Event added = *templateEvent;
            createdEventId = maxEventId + 1;
            added.a[0].u = static_cast<uint32_t>(eventType);
            added.a[1].u = static_cast<uint32_t>(createdEventId);
            added.a[2].s = trackName;
            if (laps > 0) added.a[3].u = static_cast<uint32_t>(laps);
            if (fame >= 0) added.a[7].u = static_cast<uint32_t>(fame);
            if (reward >= 0) added.a[8].u = static_cast<uint32_t>(reward);
            tier->events.push_back(std::move(added));
            report = "Added event " + std::to_string(createdEventId) + " to tier " +
                std::to_string(tierId) + " using an existing RR3 event of type " +
                std::to_string(eventType) + " as its format template.";
        }

        if (!rr3CareerSanitizeCustomHubPromotions(career, nullptr, why))
            return toJava(env, errorJson(why.empty()
                ? "Could not remove inherited promotions from custom season hubs." : why));
        const nfsnl::Bytes rebuilt = nfsnl::rr3CareerWrite(career);
        nfsnl::Rr3Career verified;
        if (rebuilt.empty() || !nfsnl::rr3CareerRead(rebuilt.data(), rebuilt.size(), verified, why))
            return toJava(env, errorJson("The updated career database failed its read-back check: " + why));
        if (rr3CareerHasCustomHubPromotions(verified, nullptr))
            return toJava(env, errorJson(
                "The updated career still contains inherited promotion data in a custom season hub."));
        const auto verifiedTier = std::find_if(verified.tiers.begin(), verified.tiers.end(),
            [&](const nfsnl::Rr3Tier& item) {
                return item.id() == tierId && item.seriesId() == seriesId;
            });
        if (verifiedTier == verified.tiers.end())
            return toJava(env, errorJson("The updated tier was missing after read-back verification."));
        if (eventId >= 0 && trackName.empty()) {
            if (std::any_of(verifiedTier->events.begin(), verifiedTier->events.end(),
                    [&](const nfsnl::Rr3Event& item) { return item.id() == eventId; }))
                return toJava(env, errorJson("The removed event was still present after read-back verification."));
        } else if (eventId >= 0) {
            if (std::none_of(verifiedTier->events.begin(), verifiedTier->events.end(),
                    [&](const nfsnl::Rr3Event& item) {
                        return item.id() == eventId && item.type() == eventType &&
                            item.a.size() >= 3 && item.a[2].s == trackName;
                    }))
                return toJava(env, errorJson("The modified event did not pass read-back verification."));
        } else if (std::none_of(verifiedTier->events.begin(), verifiedTier->events.end(),
                       [&](const nfsnl::Rr3Event& item) { return item.id() == createdEventId; })) {
            return toJava(env, errorJson("The new event was missing after read-back verification."));
        }

        const nfsnl::Bytes encoded = rr3EncodeNct(rebuilt, "events.dat");
        nfsnl::Bytes decodedAgain;
        if (!nfsnl::nctTransform(encoded.data(), encoded.size(), decodedAgain, nullptr) ||
            decodedAgain != rebuilt)
            return toJava(env, errorJson("The updated events.dat failed its NCT round-trip check."));
        const std::vector<std::pair<std::string, nfsnl::Bytes>> changed = {{eventsPath, encoded}};
        nfsnl::Bytes assetRaw;
        if (!read(assetListPath, assetRaw))
            return toJava(env, errorJson("The asset list could not be read; no event changes were written."));
        const nfsnl::Bytes updatedAssetList = rr3RemoveAssetListEntries(assetRaw, {}, changed);
        std::vector<nfsnl::Rr3CarOutput> outputs = {
            {eventsPath, encoded, "career event"},
            {assetListPath, updatedAssetList, "asset list"}
        };
        if (!rr3NativeWriteOutputs(outputRoot, outputs, why))
            return toJava(env, errorJson(why));
        return toJava(env, rr3NativePackageJson(outputs.size(), report, createdEventId));
    } catch (const std::bad_alloc&) {
        return toJava(env, errorJson("Android ran out of memory while editing the Career event. No depot files were changed."));
    } catch (const std::exception& error) {
        return toJava(env, errorJson(std::string("Could not edit the Career event: ") + error.what()));
    } catch (...) {
        return toJava(env, errorJson("The Career event edit failed unexpectedly. No depot files were changed."));
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeBuildRr3TrackPackage(
    JNIEnv* env, jobject /* thiz */, jstring assetRootText, jobjectArray assetPathsArray,
    jstring donorText, jstring nameText, jstring locationText, jstring countryText,
    jstring timeText, jstring outputRootText) {
    const std::string assetRoot = fromJava(env, assetRootText);
    const std::string outputRoot = fromJava(env, outputRootText);
    nfsnl::Rr3NewTrackJob job;
    job.donor = fromJava(env, donorText);
    job.name = fromJava(env, nameText);
    job.location = fromJava(env, locationText);
    job.country = fromJava(env, countryText);
    job.timeLabel = fromJava(env, timeText);
    if (assetRoot.empty() || outputRoot.empty() || job.donor.empty() || job.name.empty())
        return toJava(env, errorJson("Choose a donor track and enter a new in-game track name."));
    std::vector<std::string> assets;
    if (!rr3NativeLoadAssetPaths(env, assetPathsArray, assets))
        return toJava(env, errorJson("The indexed RR3 asset list is missing or invalid."));
    auto read = [&](const std::string& path, nfsnl::Bytes& bytes) -> bool {
        return rr3NativeReadAsset(assetRoot, path, bytes);
    };
    try {
        std::vector<nfsnl::Rr3CarOutput> outputs;
        std::string report;
        if (!nfsnl::rr3AddTrack(job, assets, read, outputs, report))
            return toJava(env, errorJson(report.empty() ? "RR3 could not create the new track." : report));
        std::string why;
        if (!rr3NativeWriteOutputs(outputRoot, outputs, why))
            return toJava(env, errorJson(why));
        return toJava(env, rr3NativePackageJson(outputs.size(), report));
    } catch (const std::bad_alloc&) {
        return toJava(env, errorJson("Android ran out of native memory while building the new track. No depot files were changed."));
    } catch (const std::exception& error) {
        return toJava(env, errorJson(std::string("The new track builder failed: ") + error.what()));
    } catch (...) {
        return toJava(env, errorJson("The new track builder failed unexpectedly. No depot files were changed."));
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeRenameRr3TrackPackage(
    JNIEnv* env, jobject /* thiz */, jstring assetRootText, jobjectArray assetPathsArray,
    jstring trackPathText, jstring nameText, jstring outputRootText) {
    const std::string assetRoot = fromJava(env, assetRootText);
    const std::string outputRoot = fromJava(env, outputRootText);
    std::string trackPath = fromJava(env, trackPathText);
    const std::string newName = fromJava(env, nameText);
    std::replace(trackPath.begin(), trackPath.end(), '\\', '/');
    if (assetRoot.empty() || outputRoot.empty() || !rr3NativeSafePath(trackPath) ||
        newName.empty() || newName.size() > 160)
        return toJava(env, errorJson("The track path or new display name is invalid."));
    std::vector<std::string> assets;
    if (!rr3NativeLoadAssetPaths(env, assetPathsArray, assets))
        return toJava(env, errorJson("The indexed RR3 asset list is missing or invalid."));
    auto read = [&](const std::string& path, nfsnl::Bytes& bytes) -> bool {
        return rr3NativeReadAsset(assetRoot, path, bytes);
    };

    try {
        nfsnl::Bytes raw, plain;
        if (!read(trackPath, raw) ||
            !nfsnl::nctTransform(raw.data(), raw.size(), plain, nullptr))
            return toJava(env, errorJson("The indexed track data file could not be decoded."));
        Rr3NativeTrackRecord track;
        if (!rr3NativeReadTrackRecord(plain, track))
            return toJava(env, errorJson("The selected file is not a supported RR3 track-data record."));
        constexpr uint32_t kTrackId = 0x9acfeddd;
        constexpr uint32_t kTrackName = 0x99d35de4;
        constexpr uint32_t kTrackNameKey = 0xd4533915;
        std::string* idValue = nullptr;
        std::string* nameValue = nullptr;
        std::string* nameKeyValue = nullptr;
        for (auto& field : track.fields) {
            if (field.first == kTrackId) idValue = &field.second;
            if (field.first == kTrackName) nameValue = &field.second;
            if (field.first == kTrackNameKey) nameKeyValue = &field.second;
        }
        if (!idValue || !nameValue)
            return toJava(env, errorJson("The RR3 track record has no ID or display-name field."));
        const int trackId = std::atoi(idValue->c_str());
        if (trackId <= 0)
            return toJava(env, errorJson("The RR3 track record has an invalid ID."));
        nfsnl::Rr3Texts texts;
        if (!texts.load(assets, read))
            return toJava(env, errorJson("Could not load gametext.txt and the indexed language files. No track files were changed."));
        std::string key = nameKeyValue ? *nameKeyValue : "";
        if (key.empty()) {
            key = "GAMETEXT_TRACK_NAME_" + rr3NativeSlug(newName) + "_" + std::to_string(trackId);
            for (int suffix = 2; texts.keyLine.find(key) != texts.keyLine.end() && suffix < 1000; ++suffix)
                key = "GAMETEXT_TRACK_NAME_" + rr3NativeSlug(newName) + "_" +
                      std::to_string(trackId) + "_" + std::to_string(suffix);
            if (nameKeyValue) *nameKeyValue = key;
            else track.fields.push_back({kTrackNameKey, key});
        }
        *nameValue = newName;
        texts.set(key, newName);

        nfsnl::Bytes rebuiltPlain = rr3NativeWriteTrackRecord(track);
        nfsnl::Bytes encoded = rr3EncodeNct(rebuiltPlain, "track data");
        nfsnl::Bytes decodedAgain;
        if (!nfsnl::nctTransform(encoded.data(), encoded.size(), decodedAgain, nullptr) ||
            decodedAgain != rebuiltPlain)
            return toJava(env, errorJson("The renamed track data failed its NCT round-trip check."));

        std::vector<nfsnl::Rr3CarOutput> outputs;
        outputs.push_back({trackPath, encoded, "track"});
        std::vector<std::pair<std::string, nfsnl::Bytes>> changed = {{trackPath, encoded}};
        for (const auto& item : texts.changedFiles()) {
            outputs.push_back({item.first, item.second, "text"});
            changed.push_back(item);
        }
        std::string assetListPath;
        for (const auto& path : assets) {
            std::string lower = path;
            std::transform(lower.begin(), lower.end(), lower.begin(),
                [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
            const std::string assetListSuffix = "asset_list_base.txtcache.txt";
            if (lower.size() >= assetListSuffix.size() &&
                lower.compare(lower.size() - assetListSuffix.size(), assetListSuffix.size(), assetListSuffix) == 0) {
                assetListPath = path;
                break;
            }
        }
        if (assetListPath.empty())
            return toJava(env, errorJson("The asset list is not indexed. Re-index the depot before renaming a track."));
        nfsnl::Bytes assetRaw;
        if (!read(assetListPath, assetRaw))
            return toJava(env, errorJson("The asset list could not be read. No track files were changed."));
        outputs.push_back({
            assetListPath,
            rr3RemoveAssetListEntries(assetRaw, {}, changed),
            "asset list"
        });

        std::string why;
        if (!rr3NativeWriteOutputs(outputRoot, outputs, why))
            return toJava(env, errorJson(why));
        return toJava(env, rr3NativePackageJson(outputs.size(),
            "Updated the track record and its in-game English name key across the indexed language files."));
    } catch (const std::bad_alloc&) {
        return toJava(env, errorJson("Android ran out of native memory while renaming the track."));
    } catch (const std::exception& error) {
        return toJava(env, errorJson(std::string("Could not rename the track: ") + error.what()));
    } catch (...) {
        return toJava(env, errorJson("Could not rename the track. No depot files were changed."));
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeInspectRr3Track(
    JNIEnv* env, jobject /* thiz */, jbyteArray input) {
    if (!input) return toJava(env, errorJson("No track data was supplied."));
    const jsize length = env->GetArrayLength(input);
    if (length <= 0) return toJava(env, errorJson("The track data file is empty."));
    jbyte* bytes = env->GetByteArrayElements(input, nullptr);
    if (!bytes) return toJava(env, errorJson("Could not read the track data buffer."));

    const std::vector<std::string> assets = {
        "Tracks/data/rr3tool-track-circuit-day-1.bin.nct"
    };
    const nfsnl::Bytes source(
        reinterpret_cast<const uint8_t*>(bytes),
        reinterpret_cast<const uint8_t*>(bytes) + length);
    env->ReleaseByteArrayElements(input, bytes, JNI_ABORT);

    auto read = [&](const std::string& path, nfsnl::Bytes& output) -> bool {
        if (path != assets[0]) return false;
        output = source;
        return true;
    };

    std::vector<nfsnl::Rr3TrackInfo> tracks;
    try {
        tracks = nfsnl::rr3ListTracks(assets, read);
    } catch (const std::bad_alloc&) {
        return toJava(env, errorJson("Not enough memory to inspect this track data file."));
    } catch (...) {
        return toJava(env, errorJson("The native track parser failed unexpectedly."));
    }
    if (tracks.empty())
        return toJava(env, errorJson("This file does not match the RR3 track-data format."));

    const auto& track = tracks.front();
    std::ostringstream out;
    out << "{\"ok\":true,\"id\":" << track.id
        << ",\"file\":" << jsonString(track.file)
        << ",\"name\":" << jsonString(track.name)
        << ",\"folder\":" << jsonString(track.folder)
        << ",\"time\":" << jsonString(track.time)
        << ",\"layout\":" << jsonString(track.layout)
        << ",\"country\":" << jsonString(track.country) << '}';
    return toJava(env, out.str());
}


extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeDecodeRr3TrackAi(
    JNIEnv* env, jobject /* thiz */, jbyteArray input) {
    if (!input) return nullptr;
    const jsize length = env->GetArrayLength(input);
    if (length < 16 || length > 32 * 1024 * 1024) return nullptr;

    try {
        nfsnl::Bytes source(static_cast<size_t>(length));
        env->GetByteArrayRegion(
            input, 0, length, reinterpret_cast<jbyte*>(source.data()));
        if (env->ExceptionCheck()) return nullptr;

        auto readU32 = [](const nfsnl::Bytes& bytes, size_t offset) -> uint32_t {
            if (offset + 4 > bytes.size()) return 0;
            return static_cast<uint32_t>(bytes[offset]) |
                (static_cast<uint32_t>(bytes[offset + 1]) << 8) |
                (static_cast<uint32_t>(bytes[offset + 2]) << 16) |
                (static_cast<uint32_t>(bytes[offset + 3]) << 24);
        };

        nfsnl::Bytes decoded = source;
        if (readU32(decoded, 0) != 6) {
            // RR3 .rr_ai uses the same RC4-drop[133] container as .nct data.
            android_nct::Stream stream;
            for (uint8_t& value : decoded) value ^= stream.next();
        }

        if (readU32(decoded, 0) != 6) return nullptr;
        const uint32_t nameLength = readU32(decoded, 4);
        if (nameLength == 0 || nameLength > 256 ||
            static_cast<size_t>(8) + nameLength + 8 > decoded.size()) {
            return nullptr;
        }
        const std::string trackName(
            reinterpret_cast<const char*>(decoded.data() + 8),
            static_cast<size_t>(nameLength));
        if (trackName.empty() || trackName.find('\0') != std::string::npos)
            return nullptr;
        const size_t countsOffset = 8 + static_cast<size_t>(nameLength);
        const uint32_t primaryCount = readU32(decoded, countsOffset);
        const uint32_t secondaryCount = readU32(decoded, countsOffset + 4);
        if (primaryCount > 100000 || secondaryCount > 100000) return nullptr;

        jbyteArray result = env->NewByteArray(length);
        if (!result) return nullptr;
        env->SetByteArrayRegion(
            result, 0, length, reinterpret_cast<const jbyte*>(decoded.data()));
        if (env->ExceptionCheck()) return nullptr;
        return result;
    } catch (const std::bad_alloc&) {
        return nullptr;
    } catch (...) {
        return nullptr;
    }
}


extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeRenderRr3TrackMinimap(
    JNIEnv* env, jobject /* thiz */, jbyteArray input, jint width, jint height) {
    if (!input || width < 96 || height < 96 || width > 1024 || height > 1024) return nullptr;
    const jsize length = env->GetArrayLength(input);
    if (length <= 0 || length > 64 * 1024 * 1024) return nullptr;
    jbyte* bytes = env->GetByteArrayElements(input, nullptr);
    if (!bytes) return nullptr;

    try {
        const auto* begin = reinterpret_cast<const uint8_t*>(bytes);
        nfsnl::Model model = nfsnl::loadM3g(begin, static_cast<size_t>(length));
        env->ReleaseByteArrayElements(input, bytes, JNI_ABORT);
        bytes = nullptr;
        if (!model.valid || model.meshes.empty()) return nullptr;

        nfsnl::RenderView view;
        nfsnl::frameModel(model, view);
        // The minimap is a track model, so a near-vertical camera reveals its
        // plan view. The preview intentionally omits materials and lighting:
        // it is a legible layout reference, not a photorealistic track render.
        view.yaw = 0.0f;
        view.pitch = 1.52f;
        view.textured = true;
        view.twoSided = true;
        view.hideGlow = true;
        view.sky = false;
        view.floor = false;
        view.shadow = false;
        view.background[0] = 18.0f;
        view.background[1] = 22.0f;
        view.background[2] = 28.0f;

        // Some minimap cards are one textured quad with the actual circuit
        // image embedded in the M3G's Image2D objects. Bind those local images
        // back to their mesh by the reader's "#img:<index>" texture reference.
        std::vector<const nfsnl::Image*> textures(model.meshes.size(), nullptr);
        for (size_t i = 0; i < model.meshes.size(); ++i) {
            const std::string& texture = model.meshes[i].texture;
            if (texture.compare(0, 5, "#img:") != 0) continue;
            const int imageIndex = std::atoi(texture.c_str() + 5);
            if (imageIndex >= 0 && static_cast<size_t>(imageIndex) < model.images.size())
                textures[i] = &model.images[static_cast<size_t>(imageIndex)];
        }
        nfsnl::Image rendered;
        nfsnl::renderModel(model, view, &textures, width, height, rendered);
        if (!rendered.ok()) return nullptr;
        nfsnl::Bytes png = nfsnl::encodePng(rendered);
        if (png.empty() || png.size() > static_cast<size_t>(std::numeric_limits<jsize>::max()))
            return nullptr;
        jbyteArray output = env->NewByteArray(static_cast<jsize>(png.size()));
        if (!output) return nullptr;
        env->SetByteArrayRegion(
            output, 0, static_cast<jsize>(png.size()),
            reinterpret_cast<const jbyte*>(png.data()));
        if (env->ExceptionCheck()) return nullptr;
        return output;
    } catch (const std::bad_alloc&) {
        if (bytes) env->ReleaseByteArrayElements(input, bytes, JNI_ABORT);
        return nullptr;
    } catch (...) {
        if (bytes) env->ReleaseByteArrayElements(input, bytes, JNI_ABORT);
        return nullptr;
    }
}


extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeInspectRr3M3g(
    JNIEnv* env, jobject /* thiz */, jbyteArray input) {
    if (!input) return toJava(env, errorJson("No M3G model was supplied."));
    const jsize length = env->GetArrayLength(input);
    if (length < 16 || length > 64 * 1024 * 1024)
        return toJava(env, errorJson("The M3G file is empty, truncated, or larger than 64 MB."));

    try {
        nfsnl::Bytes source(static_cast<size_t>(length));
        env->GetByteArrayRegion(
            input, 0, length, reinterpret_cast<jbyte*>(source.data()));
        if (env->ExceptionCheck()) return toJava(env, errorJson("Could not read the M3G buffer."));

        const bool jsr184 = nfsnl::isJsr184(source.data(), source.size());
        nfsnl::Model model = nfsnl::loadM3g(source.data(), source.size());
        if (!model.valid && jsr184)
            model = nfsnl::loadJsr184Scene(source.data(), source.size());
        if (!model.valid || model.meshes.empty())
            return toJava(env, errorJson("Monkey Tool could not decode this M3G scene."));

        size_t vertexCount = 0;
        size_t triangleCount = 0;
        size_t uvMeshCount = 0;
        size_t texturedMeshCount = 0;
        std::ostringstream out;
        out << "{\"ok\":true"
            << ",\"format\":" << jsonString(jsr184 ? "JSR-184" : "M3G")
            << ",\"meshes\":" << model.meshes.size()
            << ",\"materials\":" << model.materials.size()
            << ",\"embeddedImages\":" << model.images.size();
        for (const nfsnl::Mesh& mesh : model.meshes) {
            vertexCount += mesh.positions.size() / 3;
            triangleCount += mesh.indices.size() / 3;
            if (!mesh.uvs.empty() || !mesh.uvs2.empty()) ++uvMeshCount;
            if (!mesh.texture.empty()) ++texturedMeshCount;
        }
        out << ",\"vertices\":" << vertexCount
            << ",\"triangles\":" << triangleCount
            << ",\"uvMeshes\":" << uvMeshCount
            << ",\"texturedMeshes\":" << texturedMeshCount
            << ",\"meshNames\":[";
        for (size_t i = 0; i < model.meshes.size(); ++i) {
            if (i) out << ',';
            out << jsonString(model.meshes[i].name);
        }
        out << "]}";
        return toJava(env, out.str());
    } catch (const std::bad_alloc&) {
        return toJava(env, errorJson("Not enough memory to inspect this M3G model."));
    } catch (...) {
        return toJava(env, errorJson("The native M3G inspector failed unexpectedly."));
    }
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeRenderRr3M3gPreview(
    JNIEnv* env, jobject /* thiz */, jbyteArray input, jbyteArray uvInput,
    jint width, jint height) {
    if (!input || width < 96 || height < 96 || width > 1280 || height > 1280)
        return nullptr;
    const jsize length = env->GetArrayLength(input);
    if (length < 16 || length > 64 * 1024 * 1024) return nullptr;

    try {
        nfsnl::Bytes source(static_cast<size_t>(length));
        env->GetByteArrayRegion(
            input, 0, length, reinterpret_cast<jbyte*>(source.data()));
        if (env->ExceptionCheck()) return nullptr;

        nfsnl::Model model = nfsnl::loadM3g(source.data(), source.size());
        if (!model.valid && nfsnl::isJsr184(source.data(), source.size()))
            model = nfsnl::loadJsr184Scene(source.data(), source.size());
        if (!model.valid || model.meshes.empty()) return nullptr;

        nfsnl::Image wireframe;
        bool hasWireframe = false;
        if (uvInput) {
            const jsize uvLength = env->GetArrayLength(uvInput);
            if (uvLength > 0 && uvLength <= 24 * 1024 * 1024) {
                nfsnl::Bytes uvBytes(static_cast<size_t>(uvLength));
                env->GetByteArrayRegion(
                    uvInput, 0, uvLength, reinterpret_cast<jbyte*>(uvBytes.data()));
                if (env->ExceptionCheck()) return nullptr;
                hasWireframe = nfsnl::decodeImageFile(
                    uvBytes.data(), uvBytes.size(), wireframe);
                if (!hasWireframe)
                    hasWireframe = nfsnl::decodePng(
                        uvBytes.data(), uvBytes.size(), wireframe);
                if (hasWireframe) {
                    wireframe = nfsnl::toRgba(wireframe);
                    if (wireframe.width > 2048 || wireframe.height > 2048) {
                        const float scale = std::min(
                            2048.0f / static_cast<float>(wireframe.width),
                            2048.0f / static_cast<float>(wireframe.height));
                        const int resizedWidth = std::max(
                            1, static_cast<int>(std::round(wireframe.width * scale)));
                        const int resizedHeight = std::max(
                            1, static_cast<int>(std::round(wireframe.height * scale)));
                        wireframe = nfsnl::resizeRgba(
                            wireframe, resizedWidth, resizedHeight);
                    }
                    hasWireframe = wireframe.ok();
                }
            }
        }

        nfsnl::RenderView view;
        nfsnl::frameModel(model, view);
        view.yaw = 0.72f;
        view.pitch = 0.20f;
        view.distance *= 1.30f;
        view.fovY = 0.82f;
        view.kit = "all";
        view.textured = true;
        view.vertexColors = true;
        view.twoSided = true;
        view.hideGlow = true;
        view.sky = false;
        view.floor = false;
        view.shadow = false;
        view.background[0] = 18.0f;
        view.background[1] = 22.0f;
        view.background[2] = 28.0f;

        std::string bestLod;
        for (const nfsnl::Mesh& mesh : model.meshes) {
            if (mesh.lod.compare(0, 3, "LOD") == 0 &&
                (bestLod.empty() || mesh.lod < bestLod)) bestLod = mesh.lod;
        }
        if (!bestLod.empty()) view.lodFilter = bestLod;

        std::vector<const nfsnl::Image*> textures(model.meshes.size(), nullptr);
        for (size_t i = 0; i < model.meshes.size(); ++i) {
            const nfsnl::Mesh& mesh = model.meshes[i];
            if (hasWireframe && !mesh.uvs.empty()) {
                textures[i] = &wireframe;
                continue;
            }
            const std::string& texture = mesh.texture;
            if (texture.compare(0, 5, "#img:") != 0) continue;
            const int imageIndex = std::atoi(texture.c_str() + 5);
            if (imageIndex >= 0 &&
                static_cast<size_t>(imageIndex) < model.images.size() &&
                model.images[static_cast<size_t>(imageIndex)].ok()) {
                textures[i] = &model.images[static_cast<size_t>(imageIndex)];
            }
        }

        nfsnl::Image rendered;
        nfsnl::renderModel(model, view, &textures, width, height, rendered);
        if (!rendered.ok()) return nullptr;
        nfsnl::Bytes png = nfsnl::encodePng(rendered);
        if (png.empty() ||
            png.size() > static_cast<size_t>(std::numeric_limits<jsize>::max()))
            return nullptr;
        jbyteArray output = env->NewByteArray(static_cast<jsize>(png.size()));
        if (!output) return nullptr;
        env->SetByteArrayRegion(
            output, 0, static_cast<jsize>(png.size()),
            reinterpret_cast<const jbyte*>(png.data()));
        if (env->ExceptionCheck()) return nullptr;
        return output;
    } catch (const std::bad_alloc&) {
        return nullptr;
    } catch (...) {
        return nullptr;
    }
}


extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeRenderRr3M3gUvAtlas(
    JNIEnv* env, jobject /* thiz */, jbyteArray input, jint width, jint height) {
    if (!input || width < 128 || height < 128 ||
        width > 1024 || height > 1024 ||
        static_cast<int64_t>(width) * static_cast<int64_t>(height) > 1048576LL)
        return nullptr;
    const jsize length = env->GetArrayLength(input);
    if (length < 16 || length > 64 * 1024 * 1024) return nullptr;

    try {
        nfsnl::Bytes source(static_cast<size_t>(length));
        env->GetByteArrayRegion(
            input, 0, length, reinterpret_cast<jbyte*>(source.data()));
        if (env->ExceptionCheck()) return nullptr;

        nfsnl::Model model = nfsnl::loadM3g(source.data(), source.size());
        if (!model.valid && nfsnl::isJsr184(source.data(), source.size()))
            model = nfsnl::loadJsr184Scene(source.data(), source.size());
        if (!model.valid || model.meshes.empty()) return nullptr;

        // RR3's JSR-184 reader puts part/material identity (for example
        // LOD_A_BODY_mm_ext) in Mesh::name, not Mesh::lod / Mesh::part.
        // The earlier checks read those empty fields, merging every texture
        // category and damaged-state overlay into one dense UV image.
        auto meshIdentity = [](const nfsnl::Mesh& mesh) {
            // RR3 sometimes stores the livery atlas label in the material or
            // texture reference rather than the mesh's own name.
            std::string identity = mesh.name + " " + mesh.lod + " " + mesh.part +
                " " + mesh.material + " " + mesh.texture;
            for (char& ch : identity) {
                if (ch >= 'a' && ch <= 'z') ch = static_cast<char>(ch - 'a' + 'A');
            }
            return identity;
        };
        auto meshLod = [](const nfsnl::Mesh& mesh) {
            auto tokenFrom = [](const std::string& value) {
                std::string name = value;
                for (char& ch : name) {
                    if (ch >= 'a' && ch <= 'z')
                        ch = static_cast<char>(ch - 'a' + 'A');
                }
                const size_t at = name.find("LOD");
                if (at == std::string::npos) return std::string();
                size_t end = at + 3;
                if (end < name.size() && (name[end] == '_' || name[end] == '-')) ++end;
                const size_t tokenStart = end;
                while (end < name.size() &&
                       std::isalnum(static_cast<unsigned char>(name[end]))) ++end;
                if (end == tokenStart) return std::string();
                return name.substr(at, end - at);
            };
            // Prefer a material/texture's explicit A/B livery LOD over a
            // generic numeric detail label such as LOD00 in mesh.lod.
            const std::string labels[] = {
                mesh.name, mesh.part, mesh.material, mesh.texture, mesh.lod
            };
            std::string fallback;
            for (const std::string& label : labels) {
                const std::string token = tokenFrom(label);
                if (token.empty()) continue;
                if (token == "LODA" || token == "LODB" || token == "LODC")
                    return token;
                if (fallback.empty()) fallback = token;
            }
            return fallback;
        };
        auto isExteriorAtlasMesh = [&](const nfsnl::Mesh& mesh) {
            const std::string identity = meshIdentity(mesh);
            // Stock RR3 M3Gs commonly use *_MM_EXT; the A-body livery
            // variant also appears as A_LODA_EXT / LOD_A_EXT.
            return identity.find("_MM_EXT") != std::string::npos ||
                   identity.find("LODA_EXT") != std::string::npos ||
                   identity.find("LOD_A_EXT") != std::string::npos;
        };

        // RR3's exterior livery texture is the _mm_ext atlas. When the model
        // exposes those labels, omit misc/chassis/glass maps from the same UV
        // image. Other M3G files without material labels retain all valid meshes.
        const bool hasExteriorAtlasMeshes = std::any_of(
            model.meshes.begin(), model.meshes.end(), isExteriorAtlasMesh);

        std::string bestLod;
        for (const nfsnl::Mesh& mesh : model.meshes) {
            if (hasExteriorAtlasMeshes && !isExteriorAtlasMesh(mesh)) continue;
            const std::string lod = meshLod(mesh);
            if (lod.compare(0, 3, "LOD") == 0 &&
                (bestLod.empty() || lod < bestLod))
                bestLod = lod;
        }

        auto includeAtlasMesh = [&](const nfsnl::Mesh& mesh) {
            const std::string identity = meshIdentity(mesh);
            if (identity.find("DAMAGE") != std::string::npos ||
                identity.find("HELPER") != std::string::npos ||
                identity.find("BONNETCAM") != std::string::npos ||
                identity.find("INTCAM") != std::string::npos ||
                identity.find("CAMERA") != std::string::npos ||
                identity.find("COLLISION") != std::string::npos)
                return false;
            if (hasExteriorAtlasMeshes && !isExteriorAtlasMesh(mesh))
                return false;
            const std::string lod = meshLod(mesh);
            if (!bestLod.empty() && lod.compare(0, 3, "LOD") == 0 && lod != bestLod)
                return false;
            return true;
        };

        struct UvTriangle { float u[3]; float v[3]; };
        struct UvSegment { float u0, v0, u1, v1; };
        std::vector<UvTriangle> triangles;
        std::vector<UvSegment> segments;
        size_t estimatedEntries = 0;
        for (const nfsnl::Mesh& mesh : model.meshes) {
            if (!includeAtlasMesh(mesh)) continue;
            // RR3 exterior paint UVs use the primary mesh channel.
            const std::vector<float>& uv = mesh.uvs;
            estimatedEntries += mesh.indices.empty()
                ? uv.size() / 2
                : mesh.indices.size();
        }
        triangles.reserve(std::min<size_t>(estimatedEntries / 3, 1000000));
        segments.reserve(std::min<size_t>(estimatedEntries, 2000000));

        double minU = std::numeric_limits<double>::max();
        double minV = std::numeric_limits<double>::max();
        double maxU = std::numeric_limits<double>::lowest();
        double maxV = std::numeric_limits<double>::lowest();

        for (const nfsnl::Mesh& mesh : model.meshes) {
            if (!includeAtlasMesh(mesh)) continue;

            // RR3 exterior paint UVs use the primary mesh channel.
            const std::vector<float>& uv = mesh.uvs;
            const size_t vertexCount = uv.size() / 2;
            if (vertexCount < 3) continue;

            // Shared triangle edges need to be drawn only once. This also cuts
            // line overdraw on densely tessellated body panels.
            std::unordered_set<uint64_t> emittedEdges;
            if (!mesh.indices.empty()) emittedEdges.reserve(mesh.indices.size());

            auto validUv = [&](uint32_t index) {
                if (index >= vertexCount) return false;
                const size_t offset = static_cast<size_t>(index) * 2;
                return std::isfinite(uv[offset]) && std::isfinite(uv[offset + 1]) &&
                    std::abs(uv[offset]) <= 10000.0f &&
                    std::abs(uv[offset + 1]) <= 10000.0f;
            };
            auto addEdge = [&](uint32_t ia, uint32_t ib) {
                if (!validUv(ia) || !validUv(ib) || ia == ib) return;
                const uint32_t lo = std::min(ia, ib);
                const uint32_t hi = std::max(ia, ib);
                const uint64_t key = (static_cast<uint64_t>(lo) << 32) | hi;
                if (!emittedEdges.insert(key).second) return;
                const size_t a = static_cast<size_t>(ia) * 2;
                const size_t b = static_cast<size_t>(ib) * 2;
                segments.push_back({uv[a] * 0.25f, -uv[a + 1] * 0.25f,
                                    uv[b] * 0.25f, -uv[b + 1] * 0.25f});
            };
            auto addTriangle = [&](uint32_t ia, uint32_t ib, uint32_t ic) {
                if (!validUv(ia) || !validUv(ib) || !validUv(ic)) return;
                const uint32_t ids[3] = {ia, ib, ic};
                UvTriangle triangle{};
                for (int corner = 0; corner < 3; ++corner) {
                    const size_t offset = static_cast<size_t>(ids[corner]) * 2;
                    // RR3 exterior livery coordinates are stored at 4x
                    // scale with the vertical axis inverted relative to the
                    // texture atlas convention used by the livery tools.
                    triangle.u[corner] = uv[offset] * 0.25f;
                    triangle.v[corner] = -uv[offset + 1] * 0.25f;
                    minU = std::min(minU, static_cast<double>(triangle.u[corner]));
                    minV = std::min(minV, static_cast<double>(triangle.v[corner]));
                    maxU = std::max(maxU, static_cast<double>(triangle.u[corner]));
                    maxV = std::max(maxV, static_cast<double>(triangle.v[corner]));
                }
                triangles.push_back(triangle);
                addEdge(ia, ib);
                addEdge(ib, ic);
                addEdge(ic, ia);
            };

            if (mesh.indices.size() >= 3) {
                const size_t count = mesh.indices.size() - (mesh.indices.size() % 3);
                for (size_t i = 0; i < count; i += 3)
                    addTriangle(mesh.indices[i], mesh.indices[i + 1], mesh.indices[i + 2]);
            } else {
                for (size_t i = 0; i + 2 < vertexCount; i += 3)
                    addTriangle(static_cast<uint32_t>(i),
                                static_cast<uint32_t>(i + 1),
                                static_cast<uint32_t>(i + 2));
            }
        }

        if (triangles.empty() || segments.empty() ||
            !std::isfinite(minU) || !std::isfinite(minV) ||
            !std::isfinite(maxU) || !std::isfinite(maxV))
            return nullptr;
        const double spanU = maxU - minU;
        const double spanV = maxV - minV;
        if (spanU < 1e-7 || spanV < 1e-7) return nullptr;

        const size_t pixelCount = static_cast<size_t>(width) * static_cast<size_t>(height);
        const float padding = std::max(2.0f, static_cast<float>(
            std::round(std::min(width, height) * 0.025)));
        const float drawWidth = std::max(1.0f, width - padding * 2.0f);
        const float drawHeight = std::max(1.0f, height - padding * 2.0f);
        auto projectUv = [&](float u, float v) -> std::pair<int, int> {
            const double nx = (static_cast<double>(u) - minU) / spanU;
            const double ny = (static_cast<double>(v) - minV) / spanV;
            return {
                std::clamp(static_cast<int>(std::lround(padding + nx * drawWidth)), 0, width - 1),
                std::clamp(static_cast<int>(std::lround(padding + ny * drawHeight)), 0, height - 1)
            };
        };

        // A UV wireframe contains only triangle boundaries: do not rasterise
        // triangle interiors, which would turn each island into a solid shape.
        std::vector<uint8_t> mask(pixelCount, 0);

        // Edges are unique per mesh, so drawing them once after the parallel
        // fill avoids repeated line rasterisation while preserving the atlas.
        auto drawLine = [&](const UvSegment& segment) {
            const auto a = projectUv(segment.u0, segment.v0);
            const auto b = projectUv(segment.u1, segment.v1);
            int x = a.first, y = a.second;
            const int dx = std::abs(b.first - x);
            const int sx = x < b.first ? 1 : -1;
            const int dy = -std::abs(b.second - y);
            const int sy = y < b.second ? 1 : -1;
            int error = dx + dy;
            for (;;) {
                mask[static_cast<size_t>(y) * static_cast<size_t>(width) +
                     static_cast<size_t>(x)] = 1;
                if (x == b.first && y == b.second) break;
                const int twice = error * 2;
                if (twice >= dy) { error += dy; x += sx; }
                if (twice <= dx) { error += dx; y += sy; }
            }
        };
        for (const UvSegment& segment : segments) drawLine(segment);

        nfsnl::Image atlas;
        atlas.width = width;
        atlas.height = height;
        atlas.channels = 4;
        atlas.pixels.resize(pixelCount * 4);
        for (size_t pixel = 0; pixel < pixelCount; ++pixel) {
            const uint8_t value = mask[pixel] ? 245 : 0;
            const size_t offset = pixel * 4;
            atlas.pixels[offset] = value;
            atlas.pixels[offset + 1] = value;
            atlas.pixels[offset + 2] = value;
            atlas.pixels[offset + 3] = 255;
        }

        nfsnl::Bytes png = nfsnl::encodePng(atlas);
        if (png.empty() ||
            png.size() > static_cast<size_t>(std::numeric_limits<jsize>::max()))
            return nullptr;
        jbyteArray output = env->NewByteArray(static_cast<jsize>(png.size()));
        if (!output) return nullptr;
        env->SetByteArrayRegion(
            output, 0, static_cast<jsize>(png.size()),
            reinterpret_cast<const jbyte*>(png.data()));
        if (env->ExceptionCheck()) return nullptr;
        return output;
    } catch (const std::bad_alloc&) {
        return nullptr;
    } catch (...) {
        return nullptr;
    }
}
