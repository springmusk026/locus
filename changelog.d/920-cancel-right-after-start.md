### Fixed
- **Cancel right after the start stops the installer on your computer.** Cancelling an agent's setup or sign-in on an SSH machine in its first moments could leave the installer or the sign-in running there. Locus now waits up to 10 seconds for the computer to say which program it started, then stops it with everything it started. (#920)
