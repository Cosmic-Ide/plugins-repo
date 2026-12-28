#include <jni.h>
#include <stdint.h>

#include "tree_sitter/parser.h"

const TSLanguage *tree_sitter_scala(void);

JNIEXPORT jlong JNICALL
Java_org_cosmicide_plugins_scala_ScalaTreeSitterNative_languagePointer(
        JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    return (jlong) (uintptr_t) tree_sitter_scala();
}
