cmake_minimum_required(VERSION 3.22.1)

project(clangd_treesitter LANGUAGES C)

add_library(clangd_treesitter SHARED
        jni/clangd_tree_sitter_jni.c
        tree_sitter_c/parser.c
        tree_sitter_cpp/parser.c
        tree_sitter_cpp/scanner.c
)

target_include_directories(clangd_treesitter PRIVATE
        tree_sitter_c
        tree_sitter_cpp
)

target_compile_options(clangd_treesitter PRIVATE
        -Wall
        -Wextra
        -Wno-unused-parameter
)
