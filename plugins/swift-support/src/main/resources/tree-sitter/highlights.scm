; Keywords
[
  "actor"
  "any"
  "as"
  "async"
  "await"
  "break"
  "case"
  "catch"
  "class"
  "continue"
  "default"
  "defer"
  "deinit"
  "do"
  "else"
  "enum"
  "extension"
  "fallthrough"
  "fileprivate"
  "final"
  "for"
  "func"
  "get"
  "guard"
  "if"
  "import"
  "in"
  "indirect"
  "infix"
  "init"
  "inout"
  "internal"
  "is"
  "isolated"
  "lazy"
  "let"
  "mutating"
  "nonisolated"
  "nonmutating"
  "open"
  "operator"
  "optional"
  "override"
  "postfix"
  "prefix"
  "private"
  "protocol"
  "public"
  "repeat"
  "required"
  "rethrows"
  "return"
  "self"
  "Self"
  "set"
  "some"
  "static"
  "struct"
  "subscript"
  "super"
  "switch"
  "throws"
  "try"
  "typealias"
  "unowned"
  "var"
  "weak"
  "where"
  "while"
  "willSet"
  "didSet"
] @keyword

[
  "true"
  "false"
] @boolean

"nil" @constant.builtin

; Types
(type_identifier) @type
(user_type (type_identifier) @type)

; Annotations / Attributes
(attribute (user_type (type_identifier) @annotation))

; Functions & Calls
(function_declaration (simple_identifier) @function)
(call_expression (simple_identifier) @function.call)
(call_expression (navigation_expression (simple_identifier) @function.call))

; Comments
[
  (comment)
  (multiline_comment)
] @comment

; Strings
[
  (line_string_literal)
  (multi_line_string_literal)
] @string
(string_interpolation) @string.special

; Numbers
[
  (integer_literal)
  (real_literal)
  (hex_literal)
  (octal_literal)
  (binary_literal)
] @number

; Parameters & Properties
(parameter (simple_identifier) @variable.parameter)
(navigation_expression (simple_identifier) @property)

; Operators
[
  "+" "-" "*" "/" "%" "=" "+=" "-=" "*=" "/="
  "==" "!=" "<" "<=" ">" ">=" "&&" "||" "!"
  "..." "..<" "->" "??" "?" ":"
] @operator

; Delimiters
[ ";" "," "." ] @punctuation.delimiter
[ "(" ")" "[" "]" "{" "}" ] @punctuation.bracket
