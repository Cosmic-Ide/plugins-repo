; Keywords
[
  "abstract"
  "as"
  "async"
  "await"
  "break"
  "case"
  "catch"
  "class"
  "const"
  "continue"
  "debugger"
  "declare"
  "default"
  "delete"
  "do"
  "else"
  "enum"
  "export"
  "extends"
  "finally"
  "for"
  "from"
  "function"
  "get"
  "if"
  "implements"
  "import"
  "in"
  "infer"
  "instanceof"
  "interface"
  "is"
  "keyof"
  "let"
  "module"
  "namespace"
  "never"
  "new"
  "of"
  "override"
  "package"
  "private"
  "protected"
  "public"
  "readonly"
  "return"
  "satisfies"
  "set"
  "static"
  "super"
  "switch"
  "target"
  "this"
  "throw"
  "try"
  "type"
  "typeof"
  "unknown"
  "var"
  "void"
  "while"
  "with"
  "yield"
] @keyword

[
  "true"
  "false"
  "null"
  "undefined"
  "NaN"
  "Infinity"
] @constant.builtin

; Types
(type_identifier) @type
(predefined_type) @type.builtin

; Functions & Methods
(function_declaration name: (identifier) @function)
(method_definition name: (property_identifier) @function.method)
(call_expression function: (identifier) @function.call)
(call_expression function: (member_expression property: (property_identifier) @function.call))

; Properties & Parameters
(formal_parameters (identifier) @variable.parameter)
(formal_parameters (required_parameter (identifier) @variable.parameter))
(formal_parameters (optional_parameter (identifier) @variable.parameter))
(property_identifier) @property
(property_signature name: (property_identifier) @property)

; Comments
(comment) @comment

; Strings & Templates
(string) @string
(template_string) @string
(escape_sequence) @string.escape
(regex) @string.regex

; Numbers
(number) @number

; JSX
(jsx_element (jsx_opening_element name: (_) @tag))
(jsx_closing_element name: (_) @tag)
(jsx_self_closing_element name: (_) @tag)
(jsx_attribute (property_identifier) @attribute)

; Operators
[
  "+" "-" "*" "/" "%" "**" "=" "+=" "-=" "*=" "/=" "%="
  "==" "!=" "===" "!==" "<" "<=" ">" ">=" "&&" "||" "!" "~" "&" "|" "^"
  "<<" ">>" ">>>" "++" "--" "=>" "?." "??"
] @operator

; Delimiters
[ ";" "," ":" "." ] @punctuation.delimiter
[ "(" ")" "[" "]" "{" "}" ] @punctuation.bracket
