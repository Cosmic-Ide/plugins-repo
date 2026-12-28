#include <jni.h>
#include <stdint.h>

#include "tree_sitter/parser.h"

const TSLanguage *tree_sitter_javascript(void);
const TSLanguage *tree_sitter_typescript(void);
const TSLanguage *tree_sitter_tsx(void);
const TSLanguage *tree_sitter_html(void);
const TSLanguage *tree_sitter_css(void);

JNIEXPORT jlong JNICALL
Java_org_cosmicide_plugins_web_WebTreeSitterNative_javaScriptLanguagePointer(
        JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    return (jlong) (uintptr_t) tree_sitter_javascript();
}

JNIEXPORT jlong JNICALL
Java_org_cosmicide_plugins_web_WebTreeSitterNative_typeScriptLanguagePointer(
        JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    return (jlong) (uintptr_t) tree_sitter_typescript();
}

JNIEXPORT jlong JNICALL
Java_org_cosmicide_plugins_web_WebTreeSitterNative_tsxLanguagePointer(
        JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    return (jlong) (uintptr_t) tree_sitter_tsx();
}

JNIEXPORT jlong JNICALL
Java_org_cosmicide_plugins_web_WebTreeSitterNative_htmlLanguagePointer(
        JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    return (jlong) (uintptr_t) tree_sitter_html();
}

JNIEXPORT jlong JNICALL
Java_org_cosmicide_plugins_web_WebTreeSitterNative_cssLanguagePointer(
        JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    return (jlong) (uintptr_t) tree_sitter_css();
}
