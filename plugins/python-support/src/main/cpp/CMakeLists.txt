cmake_minimum_required(VERSION 3.22.1)

project(python_treesitter LANGUAGES C)

add_library(python_treesitter SHARED
        jni/python_tree_sitter_jni.c
        tree_sitter_python/parser.c
        tree_sitter_python/scanner.c
)

target_include_directories(python_treesitter PRIVATE
        tree_sitter_python
)

target_compile_options(python_treesitter PRIVATE
        -Wall
        -Wextra
        -Wno-unused-parameter
)
