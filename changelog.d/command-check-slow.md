### Fixed
- **A very long, strange `find` command no longer holds up the agent.** Before a command runs, Locus reads it to see whether it reaches the network. One with thousands of `-exec find …` parts could keep that reading busy for minutes. It now takes a fraction of a second, with the same answer.
