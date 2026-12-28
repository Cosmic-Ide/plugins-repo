cmake_minimum_required(VERSION 3.22.1)

project(lua_treesitter LANGUAGES C)

add_library(lua_treesitter SHARED
        jni/lua_tree_sitter_jni.c
        tree_sitter_lua/parser.c
        tree_sitter_lua/scanner.c
)

target_include_directories(lua_treesitter PRIVATE
        tree_sitter_lua
)

target_compile_options(lua_treesitter PRIVATE
        -Wall
        -Wextra
        -Wno-unused-parameter
)
