#include <jni.h>
#include <stdint.h>
#include <stddef.h>
#include <stdlib.h>
#include <math.h>
#include "framedial_blood.h"

// Like the existing Rust JNI entry, perform one bounded copy of Java pixels.
// All image memory is caller-owned or freed before return.
JNIEXPORT jdouble JNICALL
Java_com_darkmodestudio_framedial_engine_BloodSharpnessLab_scoreNative(
    JNIEnv *env, jclass cls, jintArray pixels, jint width, jint height,
    jint left, jint top, jint right, jint bottom) {
    (void)cls;
    if (!pixels || width < 8 || height < 8) return 0.0;
    jsize n = (*env)->GetArrayLength(env, pixels);
    if (n <= 0 || (uint64_t)width * (uint64_t)height > (uint64_t)n) return 0.0;
    if ((size_t)n > SIZE_MAX / sizeof(int32_t)) return NAN;
    jint *buf = malloc((size_t)n * sizeof(jint));
    if (!buf) return NAN;
    (*env)->GetIntArrayRegion(env, pixels, 0, n, buf);
    if ((*env)->ExceptionCheck(env)) { free(buf); return NAN; }
    double score = framedial_blood_tenengrad((const int32_t *)buf, (size_t)n,
                                            width, height, left, top, right, bottom);
    int32_t trap = blood_last_trap_code();
    free(buf);
    return trap ? NAN : score;
}
