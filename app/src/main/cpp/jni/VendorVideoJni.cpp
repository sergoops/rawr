#include <jni.h>
#include <sys/system_properties.h>

#include <string>

#include "vendor_video/VendorVideoProfileJson.h"

namespace {
std::string systemProperty(const std::string& name) {
    char value[PROP_VALUE_MAX] = {};
    __system_property_get(name.c_str(), value);
    return std::string(value);
}
}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_rawr_camera_integration_NativePreviewEngine_vendorVideoProfileJson(JNIEnv* env, jobject) {
    std::string error;
    const std::string json = rawrcam::vendor_video::deviceVendorVideoProfileJson(systemProperty, &error);
    if (!error.empty()) {
        jclass logClass = env->FindClass("android/util/Log");
        if (logClass) {
            jmethodID warn = env->GetStaticMethodID(logClass, "w", "(Ljava/lang/String;Ljava/lang/String;)I");
            if (warn) {
                jstring tag = env->NewStringUTF("RawrVendorVideo");
                jstring message = env->NewStringUTF(error.c_str());
                env->CallStaticIntMethod(logClass, warn, tag, message);
                env->DeleteLocalRef(tag);
                env->DeleteLocalRef(message);
                if (env->ExceptionCheck()) env->ExceptionClear();
            }
            env->DeleteLocalRef(logClass);
        }
    }
    return env->NewStringUTF(json.c_str());
}
