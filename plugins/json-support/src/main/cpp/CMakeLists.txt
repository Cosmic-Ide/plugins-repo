cmake_minimum_required(VERSION 3.22.1)

project(json_treesitter LANGUAGES C)

add_library(json_treesitter SHARED
        jni/json_tree_sitter_jni.c
        tree_sitter_json/parser.c
)

target_include_directories(json_treesitter PRIVATE
        tree_sitter_json
)

target_compile_options(json_treesitter PRIVATE
        -Wall
        -Wextra
        -Wno-unused-parameter
)
