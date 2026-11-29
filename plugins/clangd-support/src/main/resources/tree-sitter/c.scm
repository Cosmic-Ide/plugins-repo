; Keywords
[
  "auto"
  "break"
  "case"
  "const"
  "continue"
  "default"
  "do"
  "else"
  "enum"
  "extern"
  "for"
  "goto"
  "if"
  "inline"
  "register"
  "restrict"
  "return"
  "sizeof"
  "static"
  "struct"
  "switch"
  "typedef"
  "union"
  "volatile"
  "while"
  "_Alignas"
  "_Alignof"
  "_Atomic"
  "_Bool"
  "_Complex"
  "_Generic"
  "_Imaginary"
  "_Noreturn"
  "_Static_assert"
  "_Thread_local"
] @keyword

[
  "NULL"
  "true"
  "false"
] @constant.builtin

; Types
(primitive_type) @type.builtin
(type_identifier) @type
(sized_type_specifier) @type.builtin

; Preprocessor
(preproc_directive) @keyword.control
(preproc_include) @include
(preproc_def name: (identifier) @constant.macro)
(preproc_function_def name: (identifier) @function.macro)

; Functions
(function_declarator declarator: (identifier) @function)
(call_expression function: (identifier) @function.call)

; Comments
(comment) @comment

; Strings & Chars
[
  (string_literal)
  (system_lib_string)
] @string
(char_literal) @character
(escape_sequence) @string.escape

; Numbers
(number_literal) @number

; Parameters & Fields
(parameter_declaration declarator: (identifier) @variable.parameter)
(field_identifier) @property

; Operators
[
  "+" "-" "*" "/" "%" "=" "+=" "-=" "*=" "/=" "%="
  "==" "!=" "<" "<=" ">" ">=" "&&" "||" "!" "~" "&" "|" "^" "<<" ">>"
  "++" "--" "->" "."
] @operator

; Delimiters
[ ";" "," ":" ] @punctuation.delimiter
[ "(" ")" "[" "]" "{" "}" ] @punctuation.bracket
