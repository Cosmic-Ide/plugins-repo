; Keywords
[
  "as"
  "assert"
  "auto"
  "case"
  "const"
  "echo"
  "fn"
  "if"
  "import"
  "let"
  "opaque"
  "panic"
  "pub"
  "todo"
  "type"
  "use"
] @keyword

[
  "True"
  "False"
] @boolean

"Nil" @constant.builtin

; Types & Constructors
(type_identifier) @type
(type_hole) @type
(constructor_name) @type

; Functions & Calls
(function name: (identifier) @function)
(function_call function: (identifier) @function.call)
(function_call function: (field_access label: (label) @function.call))

; Comments
[
  (comment)
  (module_comment)
  (statement_comment)
] @comment

; Strings
(string) @string
(escape_sequence) @string.escape

; Numbers
[
  (integer)
  (float)
] @number

; Parameters & Properties
(function_parameter_name (identifier) @variable.parameter)
(label) @property
(field_access label: (label) @property)
(discard) @comment

; Operators
[
  "+" "+." "-" "-." "*" "*." "/" "/." "%"
  "==" "!=" "<" "<." "<=" "<=." ">" ">." ">=" ">=."
  "&&" "||" "<>" "|>" "<-" "->" "=" ".."
] @operator

; Delimiters
[ "," "." ":" ] @punctuation.delimiter
[ "(" ")" "[" "]" "{" "}" ] @punctuation.bracket
