; Selectors & Rules
(tag_name) @tag
(class_name) @type
(id_name) @constant
(pseudo_class_selector) @function
(pseudo_element_selector) @function
(at_keyword) @keyword.directive

; Properties & Values
(property_name) @property
(plain_value) @string
(color_value) @constant
(integer_value) @number
(float_value) @number
(unit) @type.builtin

; Functions
(function_name) @function

; Comments
(comment) @comment

; Strings
(string_value) @string

; Operators & Delimiters
[ ":" ";" "," ] @punctuation.delimiter
[ "{" "}" "(" ")" "[" "]" ] @punctuation.bracket
[ ">" "+" "~" "*" "=" "~=" "|=" "^=" "$=" "*=" ] @operator
