#include <jni.h>
#include <stdint.h>

/* Stub until tree_sitter_kotlin/parser.c and scanner.c are populated. */
JNIEXPORT jlong JNICALL
Java_org_cosmicide_plugins_kotlin_KotlinTreeSitterNative_languagePointer(
        JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    return 0;
}
