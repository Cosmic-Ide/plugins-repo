cmake_minimum_required(VERSION 3.22.1)

project(java_treesitter LANGUAGES C)

add_library(java_treesitter SHARED
        jni/java_tree_sitter_jni.c
        tree_sitter_java/parser.c
)

target_include_directories(java_treesitter PRIVATE
        tree_sitter_java
)

target_compile_options(java_treesitter PRIVATE
        -Wall
        -Wextra
        -Wno-unused-parameter
)
