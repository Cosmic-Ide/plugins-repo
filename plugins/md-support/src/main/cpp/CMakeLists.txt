cmake_minimum_required(VERSION 3.22.1)

project(md_treesitter LANGUAGES C)

add_library(md_treesitter SHARED
        jni/md_tree_sitter_jni.c
        tree_sitter_markdown/parser.c
        tree_sitter_markdown/scanner.c
)

target_include_directories(md_treesitter PRIVATE
        tree_sitter_markdown
)

target_compile_options(md_treesitter PRIVATE
        -Wall
        -Wextra
        -Wno-unused-parameter
)
