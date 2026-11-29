; Keywords
[
  "abstract"
  "as"
  "assert"
  "async"
  "await"
  "base"
  "break"
  "case"
  "catch"
  "class"
  "const"
  "continue"
  "covariant"
  "default"
  "deferred"
  "do"
  "dynamic"
  "else"
  "enum"
  "export"
  "extends"
  "extension"
  "external"
  "factory"
  "final"
  "finally"
  "for"
  "get"
  "hide"
  "if"
  "implements"
  "import"
  "in"
  "interface"
  "is"
  "late"
  "library"
  "mixin"
  "new"
  "of"
  "on"
  "operator"
  "part"
  "required"
  "rethrow"
  "return"
  "sealed"
  "set"
  "show"
  "static"
  "super"
  "switch"
  "sync"
  "this"
  "throw"
  "try"
  "typedef"
  "var"
  "void"
  "while"
  "with"
  "yield"
] @keyword

[
  "true"
  "false"
] @boolean

"null" @constant.builtin

; Types
(type_identifier) @type
(builtin_type) @type.builtin

; Annotations
(annotation name: (identifier) @annotation)

; Functions & Methods
(function_signature name: (identifier) @function)
(method_signature name: (identifier) @function.method)
(method_invocation name: (identifier) @function.call)
(function_expression_invocation function: (identifier) @function.call)

; Comments
[
  (comment)
  (documentation_comment)
] @comment

; Strings
[
  (string_literal)
  (raw_string_literal)
] @string
(escape_sequence) @string.escape
(string_interpolation) @string.special

; Numbers
[
  (decimal_integer_literal)
  (hex_integer_literal)
  (decimal_floating_point_literal)
] @number

; Parameters & Properties
(formal_parameter name: (identifier) @variable.parameter)
(unconditional_assignable_selector (identifier) @property)

; Operators
[
  "+" "-" "*" "/" "~/" "%"
  "==" "!=" ">" ">=" "<" "<="
  "&&" "||" "!" "??=" "??" "?."
  "=" "+=" "-=" "*=" "/=" "~/=" "%="
  "++" "--" ".." "..." "=>"
] @operator

; Delimiters
[ ";" "," "." ":" ] @punctuation.delimiter
[ "(" ")" "[" "]" "{" "}" ] @punctuation.bracket
