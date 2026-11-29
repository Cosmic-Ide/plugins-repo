; Keywords
[
  "abstract"
  "assert"
  "break"
  "case"
  "catch"
  "class"
  "continue"
  "default"
  "do"
  "else"
  "enum"
  "extends"
  "final"
  "finally"
  "for"
  "if"
  "implements"
  "import"
  "instanceof"
  "interface"
  "native"
  "new"
  "package"
  "private"
  "protected"
  "public"
  "record"
  "return"
  "static"
  "strictfp"
  "super"
  "switch"
  "synchronized"
  "this"
  "throw"
  "throws"
  "transient"
  "try"
  "volatile"
  "while"
  "yield"
  "permits"
  "sealed"
  "non-sealed"
] @keyword

[
  "true"
  "false"
] @boolean

"null" @constant.builtin

; Types
[
  (integral_type)
  (floating_point_type)
  (boolean_type)
  (void_type)
] @type.builtin

(type_identifier) @type

; Annotations
(annotation name: (identifier) @annotation)
(marker_annotation name: (identifier) @annotation)

; Methods & Calls
(method_declaration name: (identifier) @function)
(constructor_declaration name: (identifier) @function)
(method_invocation name: (identifier) @function.call)

; Comments
[
  (line_comment)
  (block_comment)
] @comment

; Strings & Chars
(string_literal) @string
(character_literal) @character

; Numbers
[
  (decimal_integer_literal)
  (hex_integer_literal)
  (octal_integer_literal)
  (binary_integer_literal)
  (decimal_floating_point_literal)
  (hex_floating_point_literal)
] @number

; Parameters & Fields
(formal_parameter name: (identifier) @variable.parameter)
(field_access field: (identifier) @property)

; Operators
[
  "=" "+=" "-=" "*=" "/=" "%=" "&=" "^=" "|=" "<<=" ">>=" ">>>="
  "+" "-" "*" "/" "%" "++" "--"
  "==" "!=" ">" ">=" "<" "<="
  "&&" "||" "!" "~" "&" "|" "^" "<<" ">>" ">>>"
  "?" ":"
] @operator

; Delimiters
[ ";" "," "." "::" ] @punctuation.delimiter
[ "(" ")" "[" "]" "{" "}" ] @punctuation.bracket
