package dev.locus.core.markdown.code

import dev.locus.core.markdown.files.extensionOf

/**
 * The languages Locus colours. [label] is the language's own name for a header or a status line; null where the file's
 * or fence's own word says it better (`plist`, `svg`). [tags] are the words that mean it, as a file extension or
 * after a Markdown fence's backticks, lower-case.
 */
enum class CodeLanguage(val label: String?, tags: String) {
    C("C", "c h"),
    CPP("C++", "cpp cc cxx c++ hpp hh hxx ino m mm objc objective-c cuda"),
    CSHARP("C#", "cs csx csharp c#"),
    COFFEESCRIPT("CoffeeScript", "coffee coffeescript"),
    DART("Dart", "dart"),
    GO("Go", "go golang"),
    GROOVY("Groovy", "groovy gradle"),
    JAVA("Java", "java"),
    JAVASCRIPT("JavaScript", "js jsx mjs cjs javascript node"),
    JSON("JSON", "json jsonc json5 geojson ipynb webmanifest jsonl"),
    KOTLIN("Kotlin", "kt kts kotlin"),
    PERL("Perl", "pl pm t perl"),
    PHP("PHP", "php"),
    PYTHON("Python", "py pyw pyi bzl star python py3 python3 starlark"),
    RUBY("Ruby", "rb rake gemspec ruby"),
    RUST("Rust", "rs rust"),
    SCALA("Scala", "scala sc"),
    SHELL("Shell", "sh bash zsh ksh fish command shell"),

    /** A terminal's transcript: a shell's commands among output, where a lone apostrophe is just text. */
    CONSOLE("Shell", "console shellsession"),
    SWIFT("Swift", "swift"),
    TYPESCRIPT("TypeScript", "ts mts cts typescript"),
    TSX("TypeScript", "tsx"),
    DOCKERFILE("Dockerfile", "dockerfile"),
    MAKEFILE("Makefile", "mk mak make makefile"),
    CMAKE("CMake", "cmake"),
    CSS("CSS", "css"),
    SCSS(null, "scss sass less"),
    HTML("HTML", "html htm xhtml"),
    XML(null, "xml xsd xsl plist svg"),
    VUE("Vue", "vue"),
    SVELTE("Svelte", "svelte"),
    ERB("ERB", "erb"),
    YAML("YAML", "yaml yml"),
    TOML("TOML", "toml"),
    INI(null, "ini cfg conf properties"),
    ENV(null, "env dotenv"),
    HCL(null, "tf hcl terraform"),
    SQL("SQL", "sql mysql postgresql sqlite"),
    GRAPHQL("GraphQL", "graphql gql"),
    PROTO("Protobuf", "proto protobuf"),
    LUA("Lua", "lua"),
    R("R", "r"),
    HASKELL("Haskell", "hs haskell"),
    ELIXIR("Elixir", "ex exs elixir"),
    CLOJURE("Clojure", "clj clojure"),
    ZIG("Zig", "zig"),
    NIM("Nim", "nim"),
    JULIA("Julia", "jl julia"),
    ELM("Elm", "elm"),
    OCAML("OCaml", "ml ocaml"),
    FSHARP("F#", "fs fsharp f#"),
    SOLIDITY("Solidity", "sol solidity"),
    BATCH("Batch", "bat cmd batch"),
    POWERSHELL("PowerShell", "ps1 powershell pwsh"),
    VISUAL_BASIC("Visual Basic", "vb vbnet"),
    FORTRAN("Fortran", "f90 fortran"),
    ASSEMBLY("Assembly", "asm s assembly nasm"),
    DIFF("Diff", "diff patch"),
    ;

    private val tags: List<String> = tags.split(' ')

    companion object {
        private val byTag: Map<String, CodeLanguage> = buildMap { CodeLanguage.entries.forEach { language -> language.tags.forEach { put(it, language) } } }

        private val byFileName: Map<String, CodeLanguage> = mapOf(
            "dockerfile" to DOCKERFILE, "containerfile" to DOCKERFILE,
            "makefile" to MAKEFILE, "gnumakefile" to MAKEFILE,
            "cmakelists.txt" to CMAKE,
            ".bashrc" to SHELL, ".zshrc" to SHELL, ".profile" to SHELL, ".bash_profile" to SHELL,
            "gemfile" to RUBY, "rakefile" to RUBY,
            // Bazel's, written in Starlark.
            "build" to PYTHON, "workspace" to PYTHON,
        )

        /** The language of a fence's word or a file extension, in any case; null for one that isn't coloured. */
        fun forTag(tag: String): CodeLanguage? = byTag[tag.lowercase()]

        /** The language of the file called [path] (its last segment counts): by its whole name, else its extension. */
        fun forFile(path: String): CodeLanguage? {
            val name = path.substringAfterLast('/').lowercase()
            return byFileName[name] ?: if (name.startsWith("dockerfile.")) DOCKERFILE else byTag[extensionOf(name)]
        }
    }
}
