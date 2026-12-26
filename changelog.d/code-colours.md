### Changed
- **More languages have colours in chat.** Code blocks in JSON, YAML, HTML, XML, CSS, SQL, TOML, Lua, diffs and others were plain; now they're coloured, as in Files, and so are their changes on the changes card. Large files are coloured in Files too (the limit was 150,000 characters). Code colours that were hard to read, most of all comments and the light theme's, are stronger.

### Fixed
- **Code is coloured correctly.** A `#` made the rest of its line a comment in every language, so a link like `href="#top"` turned the colours around for the rest of the file. Text in backticks in JavaScript wasn't a string, and an apostrophe in text could do the same damage. Locus now reads each language by its own rules, and a mistake can't spread past its line where a string can't.
- **Code lines up on Samsung phones with a font of your own.** With another font chosen in the phone's settings, code, figures and the terminal could show in a font that isn't fixed-width. Locus now loads the phone's own fixed-width font. Not yet tried on a phone.
