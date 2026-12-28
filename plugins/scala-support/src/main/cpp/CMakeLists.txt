cmake_minimum_required(VERSION 3.22.1)

project(scala_treesitter LANGUAGES C)

add_library(scala_treesitter SHARED
        jni/scala_tree_sitter_jni.c
        tree_sitter_scala/parser.c
        tree_sitter_scala/scanner.c
)

target_include_directories(scala_treesitter PRIVATE
        tree_sitter_scala
)

target_compile_options(scala_treesitter PRIVATE
        -Wall
        -Wextra
        -Wno-unused-parameter
)
