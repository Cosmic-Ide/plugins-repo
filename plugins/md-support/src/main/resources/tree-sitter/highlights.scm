; Headings
[
  (atx_h1_marker)
  (atx_h2_marker)
  (atx_h3_marker)
  (atx_h4_marker)
  (atx_h5_marker)
  (atx_h6_marker)
] @keyword

(heading_content) @function

; Code blocks & inline code
(fenced_code_block (info_string) @property)
(fenced_code_block (code_fence_content) @string)
(code_span) @string

; Links
(link_text) @function.call
(link_destination) @string.special

; Formatting & Quotes
[
  (block_quote_marker)
  (list_marker_minus)
  (list_marker_plus)
  (list_marker_star)
  (list_marker_dot)
] @punctuation.delimiter

; Delimiters
[ "[" "]" "(" ")" ] @punctuation.bracket
