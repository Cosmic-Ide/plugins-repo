(comment) @comment
(string) @string
(integer) @number
(float) @number

[
  "def"
  "class"
  "if"
  "elif"
  "else"
  "for"
  "while"
  "return"
  "yield"
  "import"
  "from"
  "as"
  "try"
  "except"
  "finally"
  "raise"
  "with"
  "pass"
  "break"
  "continue"
  "lambda"
  "global"
  "nonlocal"
  "assert"
  "del"
  "async"
  "await"
] @keyword

[
  "True"
  "False"
  "None"
] @constant.builtin

(function_definition
  name: (identifier) @function)

(call
  function: (identifier) @function.call)

(call
  function: (attribute
    attribute: (identifier) @function.method))

(class_definition
  name: (identifier) @type)

(decorator) @decorator
(parameters (identifier) @variable.parameter)
(attribute attribute: (identifier) @property)
