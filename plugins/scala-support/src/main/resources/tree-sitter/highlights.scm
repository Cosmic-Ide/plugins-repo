; Keywords
[
  "abstract"
  "case"
  "catch"
  "class"
  "def"
  "do"
  "else"
  "enum"
  "export"
  "extends"
  "extension"
  "final"
  "finally"
  "for"
  "forSome"
  "given"
  "if"
  "implicit"
  "import"
  "infix"
  "inline"
  "lazy"
  "match"
  "new"
  "object"
  "opaque"
  "open"
  "override"
  "package"
  "private"
  "protected"
  "return"
  "sealed"
  "then"
  "throw"
  "trait"
  "transparent"
  "try"
  "type"
  "val"
  "var"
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

; Annotations
(annotation (identifier) @annotation)

; Functions & Calls
(function_definition name: (identifier) @function)
(call_expression function: (identifier) @function.call)
(call_expression function: (field_expression field: (identifier) @function.call))

; Comments
(comment) @comment

; Strings & Characters
(string) @string
(character) @character
(interpolated_string) @string

; Numbers
[
  (integer_literal)
  (floating_point_literal)
] @number

; Parameters & Properties
(parameter name: (identifier) @variable.parameter)
(field_expression field: (identifier) @property)

; Operators
[
  "=" "+=" "-=" "*=" "/=" "%="
  "==" "!=" "<" "<=" ">" ">="
  "&&" "||" "!" "~" "&" "|" "^" "<<" ">>"
  "++" "--" "=>" "<-" "->" "@"
] @operator

; Delimiters
[ ";" "," "." ":" ] @punctuation.delimiter
[ "(" ")" "[" "]" "{" "}" ] @punctuation.bracket
