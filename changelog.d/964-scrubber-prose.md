### Fixed
- **Ordinary words after "basic" and "bearer" stay as they are.** "A basic understanding" became "A basic [secret]" in chat exports, shared replies and "What was sent". Now words stay and credentials still go. In nested settings (YAML, JSON), a hidden password's own name stays too, so you can see which setting it was. Not yet tried on a phone. (#964)
