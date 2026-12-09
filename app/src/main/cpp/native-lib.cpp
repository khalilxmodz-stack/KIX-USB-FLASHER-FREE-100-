#include <jni.h>
#include <cstring>

extern "C"
JNIEXPORT jboolean JNICALL
Java_com_kix_usbflasher_NativeVerifier_sameBytes(
        JNIEnv* env,
        jobject,
        jbyteArray first,
        jbyteArray second) {
    if (first == nullptr || second == nullptr) {
        return JNI_FALSE;
    }

    const jsize firstLength = env->GetArrayLength(first);
    const jsize secondLength = env->GetArrayLength(second);
    if (firstLength != secondLength) {
        return JNI_FALSE;
    }

    jbyte* firstBytes = env->GetByteArrayElements(first, nullptr);
    if (firstBytes == nullptr) {
        return JNI_FALSE;
    }

    jbyte* secondBytes = env->GetByteArrayElements(second, nullptr);
    if (secondBytes == nullptr) {
        env->ReleaseByteArrayElements(first, firstBytes, JNI_ABORT);
        return JNI_FALSE;
    }

    const bool equal = std::memcmp(firstBytes, secondBytes,
                                   static_cast<size_t>(firstLength)) == 0;

    env->ReleaseByteArrayElements(first, firstBytes, JNI_ABORT);
    env->ReleaseByteArrayElements(second, secondBytes, JNI_ABORT);
    return equal ? JNI_TRUE : JNI_FALSE;
}
