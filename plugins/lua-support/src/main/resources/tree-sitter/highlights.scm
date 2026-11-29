; Keywords
[
  "and"
  "break"
  "do"
  "else"
  "elseif"
  "end"
  "for"
  "function"
  "goto"
  "if"
  "in"
  "local"
  "not"
  "or"
  "repeat"
  "return"
  "then"
  "until"
  "while"
] @keyword

[
  "true"
  "false"
] @boolean

"nil" @constant.builtin

; Functions and Methods
(function_declaration name: (identifier) @function)
(function_declaration name: (dot_index_expression field: (identifier) @function.method))
(function_declaration name: (method_index_expression method: (identifier) @function.method))
(function_call name: (identifier) @function.call)
(function_call name: (dot_index_expression field: (identifier) @function.call))
(function_call name: (method_index_expression method: (identifier) @function.call))

; Comments
(comment) @comment

; Strings
(string) @string
(escape_sequence) @string.escape

; Numbers
(number) @number

; Parameters & Properties
(parameters (identifier) @variable.parameter)
(field name: (identifier) @property)
(dot_index_expression field: (identifier) @property)

; Operators
[
  "+" "-" "*" "/" "//" "%" "^" "#"
  "==" "~=" "<=" ">=" "<" ">" "="
  ".." "..." "&" "~" "|" "<<" ">>"
] @operator

; Delimiters
[ ";" "," "." ":" "::" ] @punctuation.delimiter
[ "(" ")" "[" "]" "{" "}" ] @punctuation.bracket
