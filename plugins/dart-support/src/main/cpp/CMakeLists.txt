cmake_minimum_required(VERSION 3.22.1)

project(dart_treesitter LANGUAGES C)

add_library(dart_treesitter SHARED
        jni/dart_tree_sitter_jni.c
        tree_sitter_dart/parser.c
        tree_sitter_dart/scanner.c
)

target_include_directories(dart_treesitter PRIVATE
        tree_sitter_dart
)

target_compile_options(dart_treesitter PRIVATE
        -Wall
        -Wextra
        -Wno-unused-parameter
)
