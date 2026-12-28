cmake_minimum_required(VERSION 3.22.1)

project(vue_treesitter LANGUAGES C)

add_library(vue_treesitter SHARED
        jni/vue_tree_sitter_jni.c
        tree_sitter_vue/parser.c
        tree_sitter_vue/scanner.c
)

target_include_directories(vue_treesitter PRIVATE
        tree_sitter_vue
)

target_compile_options(vue_treesitter PRIVATE
        -Wall
        -Wextra
        -Wno-unused-parameter
)
