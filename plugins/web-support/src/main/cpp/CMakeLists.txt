cmake_minimum_required(VERSION 3.22.1)

project(web_treesitter LANGUAGES C)

add_library(web_treesitter SHARED
        jni/web_tree_sitter_jni.c
        tree_sitter_javascript/parser.c
        tree_sitter_javascript/scanner.c
        tree_sitter_typescript/typescript/src/parser.c
        tree_sitter_typescript/typescript/src/scanner.c
        tree_sitter_typescript/tsx/src/parser.c
        tree_sitter_typescript/tsx/src/scanner.c
        tree_sitter_html/parser.c
        tree_sitter_html/scanner.c
        tree_sitter_css/parser.c
        tree_sitter_css/scanner.c
)

target_include_directories(web_treesitter PRIVATE
        tree_sitter_javascript
        tree_sitter_typescript
        tree_sitter_typescript/typescript/src
        tree_sitter_typescript/tsx/src
        tree_sitter_html
        tree_sitter_css
)

target_compile_options(web_treesitter PRIVATE
        -Wall
        -Wextra
        -Wno-unused-parameter
)
