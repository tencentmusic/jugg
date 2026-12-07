#include <jni.h>

extern "C" JNIEXPORT jstring JNICALL
Java_com_sickworm_jugg_demo_testcase_e2e_E2eNativeProbe_getNativeValue(
        JNIEnv* env,
        jclass /* clazz */) {
    return env->NewStringUTF("native_v1");
}
