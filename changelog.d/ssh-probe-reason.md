### Fixed
- **Adding an SSH machine says why its host key could not be read.** When the connection breaks before the machine shows its key, the message names the problem, as it does for later connections, instead of "The server did not present a host key". (#988)
