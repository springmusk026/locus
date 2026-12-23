### Added
- **Coding agents run on any of your SSH machines, without a project.** Starting an agent asks where it runs the first time: this phone or a machine, and which folder there. After that it starts in the same place, and tapping the place on its row changes it. In a project linked to a machine, that machine stays the default. (#920)
- **Set up a coding agent on a machine from the phone.** The agent's sheet lists your machines with its state on each. Locus shows the documented install command, runs it there when you press Install, and signs in with the same link and code as on the phone. With commands on SSH machines set to Deny it runs nothing and shows the commands instead. (#920)

### Fixed
- **Cancel in a chat's install sheet stops the install.** It did nothing there before. (#920)
