cmake_minimum_required(VERSION 3.22.1)

project(rust_treesitter LANGUAGES C)

add_library(rust_treesitter SHARED
        jni/rust_tree_sitter_jni.c
        tree_sitter_rust/parser.c
        tree_sitter_rust/scanner.c
)

target_include_directories(rust_treesitter PRIVATE
        tree_sitter_rust
)

target_compile_options(rust_treesitter PRIVATE
        -Wall
        -Wextra
        -Wno-unused-parameter
)
