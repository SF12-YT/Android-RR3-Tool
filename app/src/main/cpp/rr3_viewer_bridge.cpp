#include <jni.h>

#include <algorithm>
#include <cctype>
#include <cstdint>
#include <cstdlib>
#include <memory>
#include <map>
#include <set>
#include <sstream>
#include <string>
#include <utility>
#include <vector>

#include "nfsnl.h"

namespace {

using nfsnl::Bytes;
using nfsnl::Image;
using nfsnl::Model;

thread_local std::string gViewerError;

struct ViewerSession {
    Model model;
    nfsnl::RenderView view;
    std::string modelPath;
    std::string modelRoot;
    std::vector<std::string> assetPaths;
    std::vector<std::string> texturePaths;
    std::map<std::string, Image> textureImages;
    float framedDistance = 5.0f;
};

std::string javaString(JNIEnv* env, jstring value) {
    if (!value) return {};
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (!chars) return {};
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

bool javaBytes(JNIEnv* env, jbyteArray value, Bytes& out) {
    out.clear();
    if (!value) return true;
    const jsize size = env->GetArrayLength(value);
    if (size <= 0) return true;
    out.resize(static_cast<size_t>(size));
    env->GetByteArrayRegion(value, 0, size, reinterpret_cast<jbyte*>(out.data()));
    return !env->ExceptionCheck();
}

std::vector<std::string> javaStrings(JNIEnv* env, jobjectArray values) {
    std::vector<std::string> result;
    if (!values) return result;
    const jsize count = env->GetArrayLength(values);
    result.reserve(static_cast<size_t>(count));
    for (jsize i = 0; i < count; ++i) {
        auto value = static_cast<jstring>(env->GetObjectArrayElement(values, i));
        result.push_back(javaString(env, value));
        if (value) env->DeleteLocalRef(value);
    }
    return result;
}

jobjectArray toJavaStrings(JNIEnv* env, const std::vector<std::string>& values) {
    jclass stringClass = env->FindClass("java/lang/String");
    if (!stringClass) return nullptr;
    jobjectArray result = env->NewObjectArray(static_cast<jsize>(values.size()), stringClass, nullptr);
    if (!result) {
        env->DeleteLocalRef(stringClass);
        return nullptr;
    }
    for (size_t i = 0; i < values.size(); ++i) {
        jstring value = env->NewStringUTF(values[i].c_str());
        env->SetObjectArrayElement(result, static_cast<jsize>(i), value);
        env->DeleteLocalRef(value);
    }
    env->DeleteLocalRef(stringClass);
    return result;
}

jbyteArray toJavaBytes(JNIEnv* env, const Bytes& bytes) {
    if (bytes.empty()) return env->NewByteArray(0);
    jbyteArray result = env->NewByteArray(static_cast<jsize>(bytes.size()));
    if (!result) return nullptr;
    env->SetByteArrayRegion(result, 0, static_cast<jsize>(bytes.size()),
                            reinterpret_cast<const jbyte*>(bytes.data()));
    return result;
}

std::string lower(std::string value) {
    for (char& c : value)
        c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    return value;
}

std::string cleanPath(const std::string& input) {
    std::string value = input;
    std::replace(value.begin(), value.end(), '\\', '/');
    std::vector<std::string> parts;
    size_t start = 0;
    while (start <= value.size()) {
        size_t end = value.find('/', start);
        if (end == std::string::npos) end = value.size();
        const std::string part = value.substr(start, end - start);
        if (part.empty() || part == ".") {
        } else if (part == "..") {
            if (!parts.empty() && parts.back() != "..") parts.pop_back();
            else parts.push_back(part);
        } else {
            parts.push_back(part);
        }
        if (end == value.size()) break;
        start = end + 1;
    }
    std::string result;
    for (const auto& part : parts) {
        if (!result.empty()) result += '/';
        result += part;
    }
    return result;
}

std::string parentDir(const std::string& path) {
    const size_t slash = path.find_last_of('/');
    return slash == std::string::npos ? std::string() : path.substr(0, slash + 1);
}

std::string leafName(const std::string& path) {
    const size_t slash = path.find_last_of('/');
    return slash == std::string::npos ? path : path.substr(slash + 1);
}

std::string extensionOf(const std::string& path) {
    const std::string leaf = leafName(path);
    const size_t dot = leaf.find_last_of('.');
    return dot == std::string::npos ? std::string() : lower(leaf.substr(dot + 1));
}

std::string stemOfTexture(const std::string& leaf) {
    const size_t dot = leaf.find('.');
    return lower(leaf.substr(0, dot == std::string::npos ? leaf.size() : dot));
}

bool isTextureFile(const std::string& path) {
    std::string leaf = lower(leafName(path));
    if (leaf.size() > 2 && leaf.compare(leaf.size() - 2, 2, ".z") == 0)
        leaf.erase(leaf.size() - 2);
    const size_t dot = leaf.find_last_of('.');
    if (dot == std::string::npos) return false;
    const std::string ext = leaf.substr(dot + 1);
    return ext == "dds" || ext == "pvr" || ext == "png" || ext == "ktx";
}

bool hasPrefix(const std::string& value, const std::string& prefix) {
    return value.size() >= prefix.size() && value.compare(0, prefix.size(), prefix) == 0;
}

std::string absoluteAssetPath(const ViewerSession& session, const std::string& relative) {
    return cleanPath(session.modelRoot + relative);
}

bool hasAsset(const ViewerSession& session, const std::string& path) {
    const std::string wanted = lower(cleanPath(path));
    for (const std::string& candidate : session.assetPaths)
        if (lower(cleanPath(candidate)) == wanted) return true;
    return false;
}

std::string findActualAsset(const ViewerSession& session, const std::string& path) {
    const std::string wanted = lower(cleanPath(path));
    for (const std::string& candidate : session.assetPaths)
        if (lower(cleanPath(candidate)) == wanted) return cleanPath(candidate);
    return {};
}

std::vector<std::string> makeRelatedPaths(const std::string& modelPath) {
    std::vector<std::string> out;
    out.push_back(nfsnl::rr3PointsNameFor(modelPath));
    out.push_back(nfsnl::rr3InteriorPointsNameFor(modelPath));
    out.push_back(nfsnl::rr3SharedNameFor(modelPath));
    out.push_back(nfsnl::rr3InteriorModelNameFor(modelPath));
    out.push_back(nfsnl::rr3DriverAnimNameFor(modelPath));

    std::string points = nfsnl::rr3PointsNameFor(modelPath);
    const size_t dot = points.find_last_of('.');
    if (dot != std::string::npos) points.erase(dot);
    out.push_back(points + "_wing.banim");
    out.push_back(nfsnl::rr3CarNameFor(modelPath) + ".liveries.bin");
    return out;
}

void collectTextures(ViewerSession& session) {
    std::set<std::string> unique;
    for (const nfsnl::Mesh& mesh : session.model.meshes) {
        const std::string& texture = mesh.texture;
        if (texture.empty() || texture[0] == '#') continue;
        const std::string full = absoluteAssetPath(session, texture);
        const std::string actual = findActualAsset(session, full);
        if (!actual.empty()) unique.insert(actual);

        if (!actual.empty()) {
            for (const std::string& companion : nfsnl::alphaCompanions(actual)) {
                const std::string fullCompanion = cleanPath(companion);
                const std::string found = findActualAsset(session, fullCompanion);
                if (!found.empty()) unique.insert(found);
            }
        }
    }
    session.texturePaths.assign(unique.begin(), unique.end());
}

void assignRr3Textures(ViewerSession& session, const Bytes& liveryBytes) {
    const std::string root = session.modelRoot;
    const std::string parent = parentDir(root.empty() ? std::string() : root.substr(0, root.size() - 1));
    const std::string commonDir = cleanPath(parent + "common");
    std::vector<std::pair<std::string, std::string>> common;
    std::map<std::string, std::string> deep;
    std::multimap<std::string, std::string> byFolder;

    for (const std::string& fullPath : session.assetPaths) {
        const std::string path = cleanPath(fullPath);
        if (!isTextureFile(path)) continue;
        const std::string leaf = leafName(path);
        const std::string parentPath = parentDir(path);
        if (lower(parentPath) == lower(commonDir + "/")) {
            common.push_back({stemOfTexture(leaf), "../common/" + leaf});
        }

        if (hasPrefix(lower(path), lower(root))) {
            const std::string relative = path.substr(root.size());
            const size_t depth = static_cast<size_t>(std::count(relative.begin(), relative.end(), '/'));
            if (depth <= 6) {
                const std::string stem = stemOfTexture(leaf);
                auto found = deep.find(stem);
                if (found == deep.end() ||
                    (lower(leaf).find(".etc.") != std::string::npos &&
                     lower(found->second).find(".etc.") == std::string::npos)) {
                    deep[stem] = relative;
                }
                byFolder.emplace(nfsnl::rr3FolderKey(relative), relative);
            }
        }
    }

    std::sort(common.begin(), common.end());

    static const char* const extensions[] = {
        ".etc.dds", ".etc.dds.z", ".atc.dds", ".atc.dds.z",
        ".pvr", ".pvr.z", ".ptc.pvr.z", ".dxt.dds", ".dxt.dds.z",
        ".dds", ".dds.z", ".png"
    };

    auto directFiles = [&](const std::string& sub) {
        std::vector<std::string> found;
        const std::string wantedParent = lower(cleanPath(root + sub)) + "/";
        for (const std::string& fullPath : session.assetPaths) {
            if (!isTextureFile(fullPath)) continue;
            if (lower(parentDir(cleanPath(fullPath))) == wantedParent)
                found.push_back(leafName(fullPath));
        }
        std::sort(found.begin(), found.end(), [](const std::string& a, const std::string& b) {
            return lower(a) < lower(b);
        });
        return found;
    };

    auto find = [&](const std::string& requested) -> std::string {
        const std::string stem = lower(requested);
        auto deepFound = deep.find(stem);
        if (deepFound != deep.end()) return deepFound->second;

        const bool prefix = !stem.empty() && stem.back() == '*';
        const std::string wanted = prefix ? stem.substr(0, stem.size() - 1) : stem;
        const char* subdirs[] = {"", "livery/", "../common/"};

        for (const char* sub : subdirs) {
            if (!prefix) {
                for (const char* ext : extensions) {
                    const std::string candidate = std::string(sub) + wanted + ext;
                    if (hasAsset(session, root + candidate)) {
                        return candidate;
                    }
                }
                continue;
            }

            std::string pick;
            for (const std::string& leaf : directFiles(sub)) {
                const std::string candidateStem = stemOfTexture(leaf);
                if (hasPrefix(candidateStem, wanted) &&
                    candidateStem.find("shadow") == std::string::npos &&
                    (pick.empty() || lower(leaf) < lower(pick))) {
                    pick = leaf;
                }
            }
            if (!pick.empty()) return std::string(sub) + pick;
        }
        return prefix ? std::string() : nfsnl::rr3FolderTexture(wanted, byFolder);
    };

    nfsnl::NctLiveries liveries;
    const nfsnl::NctLiveries* liveriesPtr = nullptr;
    if (!liveryBytes.empty()) {
        Bytes plain;
        if (nfsnl::nctTransform(liveryBytes.data(), liveryBytes.size(), plain, nullptr)) {
            liveries = nfsnl::nctReadLiveries(plain.data(), plain.size());
            if (liveries.ok) liveriesPtr = &liveries;
        }
    }

    std::string report;
    nfsnl::rr3AssignTextures(session.model, session.modelPath, find, common, liveriesPtr, &report);
    collectTextures(session);
    if (!report.empty()) {
        session.model.warnings.push_back(report);
    }
}

ViewerSession* sessionFrom(jlong handle) {
    return reinterpret_cast<ViewerSession*>(static_cast<intptr_t>(handle));
}

} // namespace

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeRr3ViewerRelatedPaths(
    JNIEnv* env, jobject /* thiz */, jstring modelPath) {
    const std::string path = javaString(env, modelPath);
    return toJavaStrings(env, makeRelatedPaths(path));
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeRr3ViewerLastError(
    JNIEnv* env, jobject /* thiz */) {
    return env->NewStringUTF(gViewerError.c_str());
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeCreateRr3ViewerModel(
    JNIEnv* env, jobject /* thiz */,
    jstring modelPath,
    jbyteArray modelData,
    jbyteArray pointsData,
    jbyteArray interiorPointsData,
    jbyteArray sharedModelData,
    jbyteArray interiorModelData,
    jbyteArray driverAnimData,
    jbyteArray wingAnimData,
    jbyteArray liveryData,
    jobjectArray assetPaths) {
    gViewerError.clear();

    Bytes modelBytes, pointsBytes, interiorPointsBytes, sharedBytes, interiorModelBytes;
    Bytes driverAnimBytes, wingAnimBytes, liveryBytes;
    if (!javaBytes(env, modelData, modelBytes) ||
        !javaBytes(env, pointsData, pointsBytes) ||
        !javaBytes(env, interiorPointsData, interiorPointsBytes) ||
        !javaBytes(env, sharedModelData, sharedBytes) ||
        !javaBytes(env, interiorModelData, interiorModelBytes) ||
        !javaBytes(env, driverAnimData, driverAnimBytes) ||
        !javaBytes(env, wingAnimData, wingAnimBytes) ||
        !javaBytes(env, liveryData, liveryBytes)) {
        gViewerError = "Could not read the selected model assets from Android.";
        return 0;
    }

    if (modelBytes.empty()) {
        gViewerError = "The selected M3G model is empty.";
        return 0;
    }

    auto session = std::make_unique<ViewerSession>();
    session->modelPath = cleanPath(javaString(env, modelPath));
    session->modelRoot = parentDir(session->modelPath);
    session->assetPaths = javaStrings(env, assetPaths);
    std::sort(session->assetPaths.begin(), session->assetPaths.end(),
              [](const std::string& a, const std::string& b) { return lower(a) < lower(b); });

    session->model = nfsnl::loadModel(modelBytes.data(), modelBytes.size());
    if (!session->model.valid) {
        gViewerError = session->model.warnings.empty()
            ? "The selected file did not contain a readable RR3 M3G model."
            : session->model.warnings.front();
        return 0;
    }

    std::vector<nfsnl::Hardpoint> points;
    if (!pointsBytes.empty()) {
        points = nfsnl::rr3ReadPoints(pointsBytes.data(), pointsBytes.size());
    }

    std::vector<nfsnl::Hardpoint> interiorPoints;
    if (!interiorPointsBytes.empty()) {
        interiorPoints = nfsnl::rr3ReadPoints(interiorPointsBytes.data(), interiorPointsBytes.size());
    }

    if (!points.empty() && !interiorPoints.empty())
        nfsnl::rr3MergeCockpitPoints(points, interiorPoints);
    if (!points.empty())
        nfsnl::rr3PlaceParts(session->model, points);

    if (!interiorModelBytes.empty() && !interiorPoints.empty()) {
        float centre[3] = {0, 0, 0};
        if (nfsnl::rr3CockpitWheelCentre(interiorModelBytes.data(), interiorModelBytes.size(),
                                         interiorPoints, centre)) {
            nfsnl::rr3AlignSteering(session->model, centre);
        }
    }

    if (!sharedBytes.empty() && !points.empty()) {
        Model wheel = nfsnl::loadModel(sharedBytes.data(), sharedBytes.size());
        if (wheel.valid)
            nfsnl::rr3AttachWheels(session->model, wheel, points);
    }

    if (!driverAnimBytes.empty())
        nfsnl::rr3PoseDriver(session->model, driverAnimBytes.data(), driverAnimBytes.size());
    if (!wingAnimBytes.empty())
        nfsnl::rr3PlaceAnimated(session->model, wingAnimBytes.data(), wingAnimBytes.size(), "wing");

    assignRr3Textures(*session, liveryBytes);

    session->view = nfsnl::RenderView();
    session->view.sky = true;
    session->view.floor = true;
    session->view.shadow = true;
    session->view.twoSided = true;
    session->view.textured = true;
    session->view.hideGlow = true;
    session->view.kit = "stock";
    nfsnl::frameModel(session->model, session->view);
    session->framedDistance = session->view.distance;

    return static_cast<jlong>(reinterpret_cast<intptr_t>(session.release()));
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeGetRr3ViewerTextures(
    JNIEnv* env, jobject /* thiz */, jlong handle) {
    ViewerSession* session = sessionFrom(handle);
    if (!session) return toJavaStrings(env, {});
    return toJavaStrings(env, session->texturePaths);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeSetRr3ViewerTexture(
    JNIEnv* env, jobject /* thiz */, jlong handle, jstring path, jbyteArray data) {
    ViewerSession* session = sessionFrom(handle);
    if (!session) return JNI_FALSE;

    Bytes bytes;
    if (!javaBytes(env, data, bytes) || bytes.empty()) return JNI_FALSE;

    const std::string assetPath = cleanPath(javaString(env, path));
    if (extensionOf(assetPath) == "z" || nfsnl::rr3IsContainer(assetPath, bytes.data(), bytes.size())) {
        Bytes unwrapped;
        if (nfsnl::rr3Unwrap(assetPath, bytes.data(), bytes.size(), unwrapped, nullptr, nullptr) &&
            !unwrapped.empty()) {
            bytes.swap(unwrapped);
        }
    }

    Image image;
    if (!nfsnl::decodeTextureFile(bytes.data(), bytes.size(), image) || !image.ok())
        return JNI_FALSE;

    session->textureImages[lower(assetPath)] = std::move(image);
    return JNI_TRUE;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeRenderRr3Viewer(
    JNIEnv* env, jobject /* thiz */, jlong handle,
    jint width, jint height, jfloat yaw, jfloat pitch,
    jfloat distanceScale, jfloat panX, jfloat panY,
    jstring kit, jboolean textured) {
    ViewerSession* session = sessionFrom(handle);
    if (!session) return nullptr;

    const int w = std::max(240, std::min(2048, static_cast<int>(width)));
    const int h = std::max(160, std::min(2048, static_cast<int>(height)));

    nfsnl::RenderView view = session->view;
    view.yaw = yaw;
    view.pitch = std::max(-1.30f, std::min(1.30f, pitch));
    const float scale = std::max(0.28f, std::min(4.0f, distanceScale));
    view.distance = session->framedDistance * scale;
    view.pan[0] = panX * std::max(0.1f, view.modelSize);
    view.pan[1] = panY * std::max(0.1f, view.modelSize);
    view.textured = textured == JNI_TRUE;

    const std::string selectedKit = javaString(env, kit);
    if (!selectedKit.empty()) view.kit = selectedKit;

    std::vector<const Image*> perMesh(session->model.meshes.size(), nullptr);
    for (size_t i = 0; i < session->model.meshes.size(); ++i) {
        const std::string& texture = session->model.meshes[i].texture;
        if (texture.empty()) continue;

        if (texture.compare(0, 5, "#img:") == 0) {
            const size_t index = static_cast<size_t>(std::strtoul(texture.c_str() + 5, nullptr, 10));
            if (index < session->model.images.size())
                perMesh[i] = &session->model.images[index];
            continue;
        }

        if (texture[0] == '#') continue;
        const std::string full = lower(cleanPath(absoluteAssetPath(*session, texture)));
        auto found = session->textureImages.find(full);
        if (found == session->textureImages.end()) continue;

        // The renderer samples the same decoded diffuse maps as the upstream
        // viewer; alpha sidecars are merged only when the model's texture has
        // a matching companion.
        Image& diffuse = found->second;
        for (const std::string& companion : nfsnl::alphaCompanions(cleanPath(absoluteAssetPath(*session, texture)))) {
            auto alpha = session->textureImages.find(lower(cleanPath(companion)));
            if (alpha != session->textureImages.end()) {
                Image merged = diffuse;
                if (nfsnl::applyEtcAlpha(merged, alpha->second)) {
                    session->textureImages[full] = std::move(merged);
                }
                break;
            }
        }
        perMesh[i] = &session->textureImages[full];
    }

    Image frame;
    nfsnl::renderModel(session->model, view, &perMesh, w, h, frame);
    if (!frame.ok()) return nullptr;
    return toJavaBytes(env, nfsnl::encodePng(frame));
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeGetRr3ViewerInfo(
    JNIEnv* env, jobject /* thiz */, jlong handle) {
    ViewerSession* session = sessionFrom(handle);
    if (!session) return env->NewStringUTF("No model is loaded.");

    size_t triangles = 0;
    for (const nfsnl::Mesh& mesh : session->model.meshes)
        triangles += mesh.indices.size() / 3;

    std::ostringstream out;
    out << session->model.meshes.size() << " meshes  ·  "
        << triangles << " triangles  ·  "
        << session->texturePaths.size() << " texture files";
    if (!session->model.warnings.empty())
        out << "  ·  " << session->model.warnings.front();
    return env->NewStringUTF(out.str().c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_sf12_rr3tool_NativeBridge_nativeDestroyRr3ViewerModel(
    JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    delete sessionFrom(handle);
}
