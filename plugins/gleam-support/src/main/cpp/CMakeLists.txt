cmake_minimum_required(VERSION 3.22.1)

project(gleam_treesitter LANGUAGES C)

add_library(gleam_treesitter SHARED
        jni/gleam_tree_sitter_jni.c
        tree_sitter_gleam/parser.c
        tree_sitter_gleam/scanner.c
)

target_include_directories(gleam_treesitter PRIVATE
        tree_sitter_gleam
)

target_compile_options(gleam_treesitter PRIVATE
        -Wall
        -Wextra
        -Wno-unused-parameter
)
