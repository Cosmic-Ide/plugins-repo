; Tags
(tag_name) @tag
(start_tag (tag_name) @tag)
(end_tag (tag_name) @tag)

; Attributes & Directives
(attribute_name) @tag.attribute
(directive_name) @keyword
(directive_argument) @property
(directive_modifier) @property

; Values
(attribute_value) @string
(quoted_attribute_value) @string

; Comments
(comment) @comment

; Delimiters
[
  "<"
  "</"
  ">"
  "/>"
  "="
] @operator

[
  "{{"
  "}}"
] @punctuation.bracket
