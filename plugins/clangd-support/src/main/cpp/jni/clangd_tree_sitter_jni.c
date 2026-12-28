#include <jni.h>
#include <stdint.h>

#include "tree_sitter/parser.h"

const TSLanguage *tree_sitter_c(void);
const TSLanguage *tree_sitter_cpp(void);

JNIEXPORT jlong JNICALL
Java_org_cosmicide_plugins_clangd_ClangdTreeSitterNative_cLanguagePointer(
        JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    return (jlong) (uintptr_t) tree_sitter_c();
}

JNIEXPORT jlong JNICALL
Java_org_cosmicide_plugins_clangd_ClangdTreeSitterNative_cppLanguagePointer(
        JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    return (jlong) (uintptr_t) tree_sitter_cpp();
}
