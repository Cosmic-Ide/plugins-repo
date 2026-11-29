; JSON & JSONC Tree-sitter highlighting queries

; Literals
[
  "true"
  "false"
] @boolean

"null" @constant.builtin

; Object keys
(pair key: (string) @property)

; Strings
(string) @string
(escape_sequence) @string.escape

; Numbers
(number) @number

; Comments (JSONC / JSON5)
(comment) @comment

; Punctuation
[
  "{"
  "}"
  "["
  "]"
] @punctuation.bracket

[
  ":"
  ","
] @punctuation.delimiter
