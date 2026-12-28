cmake_minimum_required(VERSION 3.22.1)

project(kotlin_treesitter LANGUAGES C)

add_library(kotlin_treesitter SHARED
        jni/kotlin_tree_sitter_jni.c
        tree_sitter_kotlin/parser.c
        tree_sitter_kotlin/scanner.c
)

target_include_directories(kotlin_treesitter PRIVATE
        tree_sitter_kotlin
)

target_compile_options(kotlin_treesitter PRIVATE
        -Wall
        -Wextra
        -Wno-unused-parameter
)
