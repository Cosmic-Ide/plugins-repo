cmake_minimum_required(VERSION 3.22.1)

project(go_treesitter LANGUAGES C)

add_library(go_treesitter SHARED
        jni/go_tree_sitter_jni.c
        tree_sitter_go/parser.c
)

target_include_directories(go_treesitter PRIVATE
        tree_sitter_go
)

target_compile_options(go_treesitter PRIVATE
        -Wall
        -Wextra
        -Wno-unused-parameter
)
