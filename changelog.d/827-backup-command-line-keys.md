### Security
- **Backups without keys catch more keys in a server's command.** With "Include keys and passwords" off, a backup now also leaves out keys written in quotes (`--token="Bearer …"`, `--password "three word password"`), in `--header=` and `-H` headers, in JSON options, in `-p` and in a `-u user:password`, and keys of known formats anywhere in a connector's command, address or description. A part of a command or connector file that can't be read is left out rather than copied as it is. A key given as a plain word with nothing to mark it, and anything said in a chat, can still be in a backup. Not yet tried on a phone. (#827)

### Fixed
- **Backups without keys keep options that aren't keys.** Values such as `--max-tokens 4096`, `--tokenizer cl100k`, `--api-key-file /run/k`, `--auth none` and `--session stdio` now stay in the backup. Not yet tried on a phone. (#833)
- **A restore says which connectors need details again.** After restoring a backup made without keys, Locus names the connectors that are missing part of their address or command, and Library → Connectors says so under a server's command. Not yet tried on a phone. (#833)
