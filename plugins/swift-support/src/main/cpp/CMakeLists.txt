cmake_minimum_required(VERSION 3.22.1)

project(swift_treesitter LANGUAGES C)

add_library(swift_treesitter SHARED
        jni/swift_tree_sitter_jni.c
        tree_sitter_swift/parser.c
        tree_sitter_swift/scanner.c
)

target_include_directories(swift_treesitter PRIVATE
        tree_sitter_swift
)

target_compile_options(swift_treesitter PRIVATE
        -Wall
        -Wextra
        -Wno-unused-parameter
)
