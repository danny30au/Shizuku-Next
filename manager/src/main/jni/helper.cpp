#include <cassert>
#include <cstring>
#include <iterator>
#include <jni.h>
#include "selinux.h"

#define LOG_TAG "ShizukuServer"

#include "logging.h"

static jint setcontext(JNIEnv *env, jobject /*thiz*/, jstring jName) {
    if (jName == nullptr || se::setcon == nullptr) {
        return -1;
    }

    const char *name = env->GetStringUTFChars(jName, nullptr);
    if (name == nullptr) {
        return -1;
    }

    const int res = se::setcon(name);
    if (res == -1) PLOGE("setcon %s", name);

    env->ReleaseStringUTFChars(jName, name);

    return res;
}

static const JNINativeMethod gMethods[] = {
        {"setSELinuxContext", "(Ljava/lang/String;)I", reinterpret_cast<void *>(setcontext)},
};

static jboolean registerNativeMethods(JNIEnv *env, const char *className,
                                      const JNINativeMethod *methods, jint numMethods) {
    jclass clazz = env->FindClass(className);
    if (clazz == nullptr) {
        return JNI_FALSE;
    }

    const jint res = env->RegisterNatives(clazz, methods, numMethods);
    env->DeleteLocalRef(clazz);
    return res < 0 ? JNI_FALSE : JNI_TRUE;
}

static jboolean registerNatives(JNIEnv *env) {
    return registerNativeMethods(env, "moe/shizuku/server/utils/NativeHelper", gMethods,
                                 static_cast<jint>(std::size(gMethods)));
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void * /*reserved*/) {
    JNIEnv *env = nullptr;

    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
        return -1;
    }

    assert(env != nullptr);

    se::init();

    if (!registerNatives(env)) {
        LOGE("registerNatives NativeHelper");
        return -1;
    }

    return JNI_VERSION_1_6;
}
