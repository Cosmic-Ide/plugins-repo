; Keywords
[
  "auto"
  "break"
  "case"
  "catch"
  "class"
  "co_await"
  "co_return"
  "co_yield"
  "concept"
  "const"
  "consteval"
  "constexpr"
  "constinit"
  "continue"
  "decltype"
  "default"
  "delete"
  "do"
  "dynamic_cast"
  "else"
  "enum"
  "explicit"
  "export"
  "extern"
  "final"
  "for"
  "friend"
  "goto"
  "if"
  "inline"
  "mutable"
  "namespace"
  "new"
  "noexcept"
  "operator"
  "override"
  "private"
  "protected"
  "public"
  "register"
  "reinterpret_cast"
  "requires"
  "return"
  "sizeof"
  "static"
  "static_assert"
  "static_cast"
  "struct"
  "switch"
  "template"
  "this"
  "thread_local"
  "throw"
  "try"
  "typedef"
  "typeid"
  "typename"
  "union"
  "using"
  "virtual"
  "volatile"
  "while"
] @keyword

[
  "true"
  "false"
  "nullptr"
  "NULL"
] @constant.builtin

; Types
(primitive_type) @type.builtin
(type_identifier) @type
(template_type name: (type_identifier) @type)
(namespace_identifier) @namespace

; Preprocessor
(preproc_directive) @keyword.control
(preproc_include) @include
(preproc_def name: (identifier) @constant.macro)
(preproc_function_def name: (identifier) @function.macro)

; Functions & Methods
(function_declarator declarator: (identifier) @function)
(function_declarator declarator: (field_identifier) @function.method)
(function_declarator declarator: (destructor_name) @function.method)
(call_expression function: (identifier) @function.call)
(call_expression function: (field_expression field: (field_identifier) @function.call))
(call_expression function: (qualified_identifier name: (identifier) @function.call))

; Comments
(comment) @comment

; Strings & Chars
[
  (string_literal)
  (system_lib_string)
  (raw_string_literal)
] @string
(char_literal) @character
(escape_sequence) @string.escape

; Numbers
(number_literal) @number

; Parameters & Properties
(parameter_declaration declarator: (identifier) @variable.parameter)
(field_identifier) @property

; Operators
[
  "+" "-" "*" "/" "%" "=" "+=" "-=" "*=" "/=" "%="
  "==" "!=" "<" "<=" ">" ">=" "&&" "||" "!" "~" "&" "|" "^" "<<" ">>"
  "++" "--" "->" "." "::" "<=>"
] @operator

; Delimiters
[ ";" "," ":" ] @punctuation.delimiter
[ "(" ")" "[" "]" "{" "}" ] @punctuation.bracket
