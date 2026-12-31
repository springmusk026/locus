# Remote execution: a project's commands on your own machine

Status: designed and built 2026-11-01 (v1). Roadmap: "Optional remote execution" (P2) under "Recommended next (Nov 2026)". Code: `core/data/.../remote/` (`RemoteExecution`), `core/remote` (`RemoteSync`, `SyncRules`, `RemoteFs`), `core/agent/.../tools/RemoteBackend.kt` and `RemoteJobs.kt`, the routing in `core/linux/.../LinuxTools.kt` and `CodingTools.kt`, and the UI in `feature/chat/.../RemoteUi.kt`.

The phone is a poor place for a Gradle build or a test suite that runs for ten minutes. Many users have a PC or a server they can reach over SSH, and Locus already has SSH machines (`ssh_exec`, `ssh_job_*`, keyless login since #50). This feature lets a project run its commands on one of those machines:

- the project folder is synced there;
- `run_command`, services and logs, and verification run there (the syntax check after an edit doesn't run on the phone for such a project, #454);
- the phone keeps control, approvals and results.

It's opt-in per project, because the project's files and commands leave the phone. There is no Locus server in between: the phone talks to the user's machine over SSH, and nothing else.

## What others do (checked 2026-11-01)

| | Where files live | What runs remotely | Getting there, getting back | Disconnects |
|---|---|---|---|---|
| **VS Code Remote-SSH** [1] | On the host only; not synced. Local tools need SSHFS or rsync | VS Code Server, most extensions, terminals, debugging. UI extensions stay local | A server installed per connection in `~/.vscode-server`, through the local OpenSSH client and `~/.ssh/config`. Host needs glibc ≥ 2.28; Alpine/musl isn't supported [2] | Not documented; the documented fix is "Kill VS Code Server on Host" |
| **Zed remote development** [3] | On the host. UI, LLM calls, highlighting and unsaved buffers stay local | Language servers, tasks, terminals, on a headless server in `~/.zed_server` | One ControlMaster per project; server version must match the client | Each reconnect starts the daemon or reattaches to it, so work survives a dropped connection; unsaved changes are restored locally |
| **OpenAI Codex cloud** [4] | A container that checks out the repo at a branch or SHA | Setup script, then the agent; internet off by default in the agent phase [5] | Clone in; results as a diff to review, then a commit or PR [6] | Containers cached up to 12 h |
| **Claude Code on the web** [7] | A VM that clones the GitHub remote (or an uploaded git bundle, credential-like files left out) | Everything | Clone in; a branch, a diff view, a PR, or `--teleport` back to the local checkout | Conversation restored; running shell commands aren't |
| **Claude Code Desktop over SSH** [8] | On the host | Claude Code itself, under `~/.claude/remote/`; needs SFTP on the host | Host keys confirmed by fingerprint | The task keeps running under a helper on the host; approvals wait there with no time limit until a client reconnects |
| **Claude Code Remote Control** [9] | On your own machine | Everything; the phone steers | Outbound HTTPS only, through Anthropic's API | Reconnects on its own; docs say to run it in tmux or screen over SSH |
| **Dev Containers** [10][11] | Bind-mounted, or cloned into a volume on a remote Docker host (a remote host can't bind-mount local files) | The container; lifecycle commands (`postCreateCommand` …) | Remote Docker over SSH (`DOCKER_HOST=ssh://…`); for local access, SSHFS (slow) or rsync | n/a |

Sync tools:

- **rsync** sends only differences and checks size and mtime, but it "must be installed on both the source and destination machines" [12].
- **Mutagen** does a three-way merge against the last agreed state. Its default "two-way-safe" mode resolves a conflict on its own only when nothing is lost [13]. It installs an agent binary on the remote over SSH [14], and it advises against syncing `.git`, keeping the VCS folder on one side only [15].

Keeping jobs alive:

- `nohup` ignores hangups [16]. A tmux session survives disconnection [17], but tmux isn't always installed.
- `systemd-run --user` makes a transient unit [18]. Without `loginctl enable-linger`, user units can die at logout [19], and macOS has no systemd.

Android: the Doze page lists "Suspends network access" with no foreground-service exception [20]. The power-details table says a foreground service has no network restrictions, but its own Doze row says "restricted" [21]. So Locus can't count on keeping a connection open while the phone sleeps.

Sources:

- [1] https://code.visualstudio.com/docs/remote/ssh
- [2] https://code.visualstudio.com/docs/remote/linux
- [3] https://zed.dev/docs/remote-development
- [4] https://learn.chatgpt.com/docs/environments/cloud-environment (developers.openai.com/codex now redirects here)
- [5] https://learn.chatgpt.com/docs/cloud/internet-access
- [6] https://learn.chatgpt.com/docs/cloud
- [7] https://code.claude.com/docs/en/claude-code-on-the-web
- [8] https://code.claude.com/docs/en/desktop
- [9] https://code.claude.com/docs/en/remote-control
- [10] https://containers.dev/implementors/json_reference/
- [11] https://code.visualstudio.com/remote/advancedcontainers/develop-remote-host
- [12] https://download.samba.org/pub/rsync/rsync.1
- [13] https://mutagen.io/documentation/synchronization
- [14] https://mutagen.io/documentation/transports/ssh
- [15] https://mutagen.io/documentation/synchronization/version-control-systems
- [16] https://man7.org/linux/man-pages/man1/nohup.1.html
- [17] https://man7.org/linux/man-pages/man1/tmux.1.html
- [18] https://www.freedesktop.org/software/systemd/man/latest/systemd-run.html
- [19] https://www.freedesktop.org/software/systemd/man/latest/loginctl.html
- [20] https://developer.android.com/training/monitoring-device-state/doze-standby
- [21] https://developer.android.com/topic/performance/power/power-details

What Locus takes from this:

1. **Sync instead of "files live remotely".** VS Code and Zed keep the files on the host, because their whole editor runs against them. Locus's file tools, change tracking, undo, the Workspace screen and the Files app all work on the phone's workspace. So the files stay on the phone, and a copy is kept in sync on the machine. That's the devcontainer-on-a-remote-host shape (code on the host, synced) with Mutagen's safety rules.
2. **A detached job on the host that the client reattaches to.** This is how Zed, Claude Desktop SSH and tmux all survive a dropped connection. Locus already had one in `RemoteJobs` (nohup, `~/.locus-jobs`), so remote commands run as jobs and Locus follows them.
3. **Approvals stay on the client.** In Claude Desktop SSH and Remote Control, the decision waits for the user's device. Here the approval happens on the phone before anything is copied or started.
4. **Nothing installed on the host.** VS Code, Zed, Mutagen and Claude Desktop all install a server or agent binary. Locus needs only sshd with SFTP (which Claude Desktop SSH also requires) and a POSIX `sh`. musl, macOS and old glibc hosts all work.
5. **Git stays on one side.** Mutagen's advice: `.git` isn't synced.

## The design

### Per-project execution backend

Each project has a backend: **This phone (Linux)**, the default, or **Run on \<SSH machine\>** with a folder on it. The setting is `AppSettings.projectRemotes[projectId] = ProjectRemote(hostId, folder, linkedAt)`.

It lives in the sealed settings, next to the project's permissions (docs/design/projects.md, "Sealing"):

- Anything that could write Locus's files outside Locus could otherwise point a project at a machine and send its files off the phone.
- The seal covers it, and it enters the sealed payload only when one exists, so older seals still match.
- A broken seal drops every remote (`PolicySeal.restricted`), and the project runs on the phone again.

Deleting a project, or switching it back to the phone, removes the setting. Files on the machine stay there.

### Choosing sync: SFTP with a three-way state on the phone

| Option | For | Against |
|---|---|---|
| rsync over SSH | Delta transfers, mature | Needs rsync on **both** ends [12]. On the phone that means Alpine's rsync inside proot, driving `ssh` from Linux. That would hand the user's SSH key to Linux, which Locus keeps out of its reach (docs/design/linux-isolation.md), and it would bypass the host-key pinning in `SshService`. It also needs Linux installed, which remote execution doesn't. |
| git-based (commit, push or bundle, pull) | Codex and Claude Code cloud do this | Needs the project to be a git repository, and makes commits in the user's repository or a shadow one. Most Locus workspaces aren't repositories, and change tracking already chose not to use git (docs/design/change-tracking.md). |
| **SFTP, incremental, three-way** | Pure Kotlin over the existing sshlib connection: the same host-key pinning, and key, password and keyless login. Works on any host with sshd's SFTP subsystem | Whole-file transfers, no deltas. Fine for source trees; large outputs stay on the machine (below). |

**Choice: SFTP.** `RemoteSync` keeps the last agreed state per project on the phone (`files/remote-sync/<hash>.json`). For each file it records the content hash, the phone's size and mtime, and the machine's size and mtime. That is Mutagen's "last agreed state" [13]:

- **Up**, before each command. A file whose phone stamps changed is hashed. If its hash differs from the agreed one, it's uploaded: written to a temporary name, given its executable bit, then renamed into place. A file deleted on the phone is deleted on the machine, but only if Locus copied it there and it hasn't changed there since.
- **Up never overwrites a file the state doesn't know (#741).** A path with no entry in the state is uploaded only when the machine has nothing there (`RemoteSync.onMachine`). Up to 64 such paths (`STAT_ONE_BY_ONE`) are looked up with a `stat` each, several at once. More take one listing of the machine (`scanRemote`), and every path the listing doesn't show is then looked up with a `stat` as well, because the listing leaves out files over 100 MB, links and other kinds, and rule-skipped names; so both ways give the same answer. `SftpFs.stat` returns null only for "no such file"; any other failure (permission, I/O, protocol) throws, and the sync fails there rather than read it as "missing": nothing is uploaded over it and the delete loop deletes nothing. A machine folder that doesn't exist yet means nothing is there. If the machine has a file at a path, both copies are left, and `SyncReport.keptOnMachine` names it. The sync back then sees the machine's file as changed, downloads it, and writes it on the phone through the workspace, which first moves the phone's copy to the trash (`RemoteExecution.syncDown` calls `workspace.backup`), so neither version is lost; a file with the same content on both sides just becomes agreed. This is what makes an empty state safe, and an empty state is what the phone has after a restore (a restore that replaces the workspace deletes `files/remote-sync`, docs/design/backup.md, "Applying a restore"), after the project is linked to another machine or folder, and on a first link to a folder that already has files. A deletion needs a state entry, so an empty state deletes nothing.
- **Down**, after each command. The machine's folder is listed over SFTP. A file whose remote stamps changed is downloaded and hashed. A changed or new file is written on the phone, and the old version goes to the workspace trash first. A file deleted on the machine is moved to the trash on the phone, unless the phone's copy changed since.
- **Both sides changed** (rare, since the phone syncs right before each command): the machine's version is kept, the phone's is in the trash, and the result names the file. Nothing is lost, which is the guarantee of Mutagen's two-way-safe mode.
- **Never outside the project folder** (`RemoteSync.local`). The machine is not trusted to name files. A listed name that is empty, `.`, `..`, or holds a `/` or NUL is refused. Before any file on the phone is hashed, written, backed up or deleted, its path is checked again:
  - it must be relative, with no `..`;
  - no part of it may be a link (the sync never follows links in either direction);
  - it must resolve inside the project folder, and the project folder must resolve inside the workspace.

  Refused files stay where they are, and the tool result names them. Files on the phone are read with `O_NOFOLLOW`, so a file swapped for a link after the scan isn't uploaded. A download replaces the file itself rather than writing through a link. Paths stored by an older version that contain `..` are forgotten, not deleted on the machine.
- **Downloads wait in a folder of their own** per sync (`cache/remote-sync/pull-*`), so two projects syncing at once don't delete each other's files. A folder left by a sync that died is removed after six hours.
- **Transfers are pipelined.** Every chunk used to wait for its reply, which caps speed at 32 KB per round trip. `SftpTransfer` keeps up to 64 reads or writes of 32 KB in flight, OpenSSH's default; sshlib matches replies to requests by id and gives SFTP channels an 8 MB window. A read past the size the file had when it was opened goes one chunk at a time, so a growing log or a `/proc` file is still read to its end. A sync uploads and downloads 4 files at once, and lists the remote tree level by level with 8 listings in flight. Applying the pulled changes on the phone stays sequential.
- **Replacing a file on the machine never leaves it missing.** sshlib has no `posix-rename@openssh.com`, and an SFTP v3 rename refuses an existing target. So `SftpFs.upload`:
  1. writes `.locus-part-<name>`;
  2. renames it into place if nothing is there;
  3. otherwise moves the old file to `.locus-old-<name>`, renames the new one into place, then deletes the backup.

  If the second rename fails, the old file goes back. If even that fails, the error says where the old file is. The sync skips `.locus-part-` and `.locus-old-` files.

### Interrupted syncs (#808)

Before #808 the new state was saved only when a whole sync went through. A sync cut off after copying `a.txt` left it unknown to the state, so the next up kept the machine's old copy (#741), the command ran on it, and the sync back put the phone's edit in the trash.

**Journal.** `SyncStore` keeps the state (`<hash>.json`) and a journal next to it (`<hash>.journal`, JSON lines). Loading is the state plus a replay of the journal. Saving writes the whole state to a temporary file, fsyncs, renames it into place, fsyncs the folder and then deletes the journal. The folder is fsynced after creating a journal too. Every save raises `gen`. The journal's first line names the gen, machine and folder it was written against; a journal for another state is ignored (a crash between the rename and the delete, another machine). With no state file yet, gen 0 for the journal's machine and folder is used, so a first link that is cut off can still be replayed. A torn or unreadable line ends the replay, and the next write cuts it off first.

A sync appends: an intent batch before it changes anything (fsynced before any change on the machine), then `agreed`, `forgotten` or `settled` per file. A journal write that fails stops the sync before the change it describes.

**Settling.** Both up and down first settle the intents left by a sync that was cut off (`SyncSettle`). A lookup that fails throws and keeps them.

| Cut off after … | The next sync |
|---|---|
| a rename in case only on the machine | Settled first, one by one. Only the first rename made (nothing at the new name, the `.locus-old-case-` name there): the second is made. Then, if the machine spells the new name exactly, every known file at or under the old name moves to the new one (to be hashed again on the phone); otherwise the entries stay and the next up tries again. |
| an upload intent, nothing placed | `recover` puts back a file a replace had moved aside only when it is the file the upload replaced: the intent records its stamps (`existed`, `remoteSize`, `remoteMtime`), and the backup's content must have the known hash (#830). A backup newer than the file replaced goes back too: it was edited there just before the rename, and is then seen as changed on both sides. Any other backup moves to a free `.locus-old-<n>-` name, never deleted, and an upload that expected nothing never restores one. The part file is removed. The machine's file isn't the intent's content: intent dropped, the usual rules apply. |
| an upload placed, not yet agreed | The machine's file has the intent's size and hash: agreed, with the phone's stamps from the intent, and unsure. The old file it replaced goes if it is still aside. Known stamps alone don't decide it (SFTP mtimes are in seconds). When another known path has the same name but for case, it is agreed only if the machine spells this one exactly. |
| an upload, and the machine's file is gone | Intent and known entry are forgotten, so the phone's file is uploaded as new rather than read as "deleted on the machine". |
| an upload, and someone changed the machine's file since | Not the intent's hash: intent dropped, known entry kept. Up then sees both sides changed and leaves the machine's file. |
| a delete on the machine | A file only moved aside is put back first (`recover`, as for an upload). Gone, or a folder there now: forgotten. Still there: intent dropped, and the usual stamp rule decides. |
| a pull, applied | The phone's file has the pulled hash: agreed with the machine's stamps from the intent. |
| a pull, not applied | The phone's file still has the size and mtime the intent recorded (or there is still none): intent dropped, and the pull is done again. |
| a pull, and the phone's file was edited, put back or deleted since | It can't be told whether the pull was applied first, so the known entry is dropped too. A phone file that differs then counts as changed on both sides: the machine's version stays, the phone's goes to the trash, and both are named. |
| a delete on the phone | Gone: forgotten. Still there: the entry stays, and the next down deletes it again (to the trash) when its hash is the known one, and keeps it when it differs. |

**Both changed, in up.** A known file changed on the phone is also looked up on the machine (8 at once). Missing: uploaded as new. Same stamps: uploaded over exactly that file. Other stamps: hashed if the size fits; the agreed content (only touched) is uploaded, the phone's new content just becomes agreed, and anything else is left and named in `SyncReport.changedOnBoth`. The sync back then brings the machine's version and the phone's goes to the trash.

**The upload itself.** `RemoteFs.upload(…, expected)` places a file only over what was checked: nothing (`Expected.Nothing`) or a file with given stamps (`Expected.Stat`). `SftpFs` refuses a plain rename onto a file that appeared, and moves an old file back if its stamps aren't the expected ones (`RemoteChangedException`, reported as kept or changed on both). It returns the part file's stamps, taken before the renames, so a change made right after isn't recorded as agreed. A leftover backup that isn't the expected file is moved to `.locus-old-<n>-<name>`, never deleted. The renames run in `NonCancellable` within 20 s. The upload stream is hashed as it is read; if the file changed since it was hashed, the upload stops before the rename and a snapshot in private storage is checked for secrets, journaled and uploaded instead, agreed with an mtime no file has, so the phone's file is hashed again next time.

**Edits the stamps don't show (#822).** SFTP gives a size and whole seconds ([draft-ietf-secsh-filexfer-02](https://datatracker.ietf.org/doc/html/draft-ietf-secsh-filexfer-02), section 5, read 2026-12-24), and some disks keep coarser steps (FAT: 2 s). So an edit of the same size, in the second the file was written, looks like no edit: a `sed` right after an upload didn't come back, and a later phone edit overwrote it. Git has the same problem with its index and compares the content of such "racily clean" entries ([racy-git](https://git-scm.com/docs/racy-git), read 2026-12-24). The sync does the same (`SyncRecheck`):

- An entry is `unsure` in the state when the machine's file could be edited without its stamps changing: its mtime isn't older than the machine's clock was before its content was read. That clock is the time an empty file made in the project folder gets (`RemoteFs.clock`, `.locus-part-clock`, removed at once), so neither the phone's clock nor the disk's steps matter. If it can't be made, the entries stay unsure. It costs four requests, only in a sync back that reads something.
- Equal stamps don't vouch for an unsure entry. Its content is compared before the machine's file is overwritten or deleted, and before a folder holding it gives way to a phone file. Other content counts as changed on the machine: the usual rules keep it, name it and bring it back. A file that can't be read then is left alone.
- Each sync back compares up to 64 unsure files and 8 MB, the ones written last first, as those are what a command run right after the upload can hide. An entry found unchanged in a later second is sure from then on. After an ordinary command that is each file just uploaded, read once.
- A new file is dated 2 s back as its mode is set (the same request), so any edit after it has a later time and it is never unsure. A first link of 10,000 files reads none of them again. A replaced file keeps its real time: dated back, it could look older than something built from the old one a moment before, and `make` wouldn't build it again. A machine that refuses the time gets the mode alone, and the entry is unsure.

With nothing changed a sync back is still only the listing (`SyncSameSecondTest` counts requests).

The phone has the same question after a pull. A pulled file is agreed with an mtime no file has, so the next up hashes it once and an edit made right after the write is sent.

**Deletes on the machine** are journaled first. Right before its remove each file is moved to `.locus-old-<name>` and looked at there, where no program edits it by its name any more: the agreed file is deleted, another goes back. This takes no more requests than looking before and after did. An entry is forgotten only once the file is gone.

**Deleted on one side, changed on the other.** The changed file wins, and the tool result names it (`SyncReport.deletedHere`, `deletedThere`).

**Old copies left behind.** Each sync back names the `.locus-old-` files it sees in the project's folders (`SyncReport.leftovers`) until someone deletes them, as one may hold an edit made on the machine. The one an upload had replaced is removed by the next settle.

**`sftp_upload`** uses temporary names of its own (`.locus-part-<random>-<name>`), so one running during a sync, or two at once, never write into each other's file.

**Down** journals each pull or delete right before it is applied and agrees it right after. A file the state doesn't know, where the phone has different content, is a conflict too. Conflicts are written to `SyncConflicts` (`<hash>.conflicts.json`, atomic) once the phone's copy is in the trash and before the file is agreed; the intent says it is a conflict, so a sync cut off in between has it recorded by the next settle, and the banner never names a copy that isn't in the trash yet. A known path missing from the machine's listing is deleted on the phone only when a `stat` finds nothing there: one the rules skip now (a new `.locusignore` line), one over 100 MB or a link keeps its entry and the phone's file. Also, and the changes card records applied files even when the sync fails or is stopped.

**Names that differ only in case (#832).** On macOS and Windows the machine's disk usually ignores case: `Foo.kt` and `foo.kt` are one file there, and a `stat` of either finds it. Locus never probes with a file and never looks at the OS name. It first works out "suspects" on the phone alone: known, phone and too-large paths with a part spelled differently from another's with the same fold (NFC, then upper and lower case in the root locale). With none, nothing more is asked about the names both sides know (new files: see below). For suspects, `RemoteNames` lists each folder on the way: a name listed exactly is `Exact`; one listed only in another case that a `stat` still finds is an `Alias` (that folder ignores case); otherwise `Missing`. Up then, right after settling:

1. A known file or folder gone from the phone whose folder on the phone now lists one other spelling of it is renamed on the machine when the machine has it as an `Alias` under the old name. OpenSSH renames a file with link() and unlink(), which fails for a case-only rename on such a disk, so it goes through `.locus-old-case-<name>`: anything there first moves to a free name, then the intent is journaled (`RENAME_REMOTE`, under the new name), then both renames run in `NonCancellable` within 20 s; if the second fails the first is undone. A rename the machine refuses (a program holds the file, no permission) doesn't fail the sync: the entries stay and rule 2 names the file. The known entries move with no condition on stamps, so an edit on either side is then seen as usual.
2. A phone file the machine has as an `Alias` (also a new file in a folder the machine spells otherwise) isn't uploaded and is named in `SyncReport.blocked`; its known entry, if any, is forgotten so it can never lead to a delete. The exception is a change of kind as well as case (#867): a known file `Config` replaced on the phone by a folder `config/`, or a known folder `Lib/` by a file `lib`. The machine's old one goes first, with the checks of "A file that becomes a folder" below, and the new one then goes up in the same sync; when it can't go (changed there, or a file Locus doesn't know in it), the phone's files are blocked.
3. Two phone files whose paths differ only in case would share one part file on such a disk, so uploads go in rounds with no two such paths in one, and before each later round the machine is asked again: an `Alias` then is blocked. On a machine that tells case apart both go up.
4. A known suspect the machine now spells otherwise is forgotten, not deleted, and a known file a blocked or too-large phone file aliases to is left alone.

**New files under a name only the machine spells otherwise (#870).** The suspects can't show that the machine has a `Src/` neither the state nor the phone knows, so `SyncLookup` looks for it together with the check that nothing is at a new file's path (#741). A folder that holds a file both the state and the phone have is taken as spelled right. Any other folder of a new file is looked up from the top, level by level, before the files in it:

- Nothing there: nothing can be under it, so that one `lstat` answers for the folder and all its files, which aren't looked up themselves.
- Something there: the folder above is listed once. Listed exactly, the next level is looked at; listed only in another case or normalization, or under no name that matches, every new file under it is blocked (rule 2).

A new file whose own path is found is checked against its folder's listing the same way: `foo.kt` next to the machine's unknown `Foo.kt` is blocked rather than reported as kept there. With more than 64 new files the scan already made answers for the folders it listed. Requests of one up in `SyncNewFileCaseTest` (a listing counts as one here; on the wire it is an open, two or more reads and a close):

| One up, uploads included | Before | Now |
|---|---|---|
| nothing changed | 0 | 0 |
| a known file changed | 13 | 13 |
| a new file at the top | 8 | 8 |
| a new file in a known folder | 8 | 8 |
| a new file in a new folder | 10 | 10 |
| ten new files in a new folder | 73 | 64 |
| ten new files in a new folder in a new folder | 75 | 66 |
| a new file in a folder the machine has, not known | 8 | 10 |
| a new file two folders down that the machine has, not known | 8 | 12 |
| a hundred new files in ten new folders | 731 | 641 |

So the normal cases cost the same or less, and only a folder the machine has and the state doesn't know costs a listing per level. The settle of a cut-off upload also checks the folder's spelling when no known file is in it: a file that landed in `Src/` isn't agreed as `src/new.kt`, and the next up blocks it.

Down does the same on the way back: when a command renamed a file or folder in case, the new name is pulled as new and the known old one, which a `stat` still finds, counts as gone if the new one is agreed and the machine has the old one only as an `Alias`. The phone's copy goes to the trash only when it still has the known hash and is a file of its own (on a phone folder that ignores case it is the one just pulled).

**A file that becomes a folder (#831).** A folder where a file is expected is "no such file": it is never hashed, downloaded or removed as one, and a settle or delete takes the file as gone. Up: a known file deleted on the phone, with files under a folder of its name to upload, is deleted on the machine first, with a delete's checks and journal lines; if it changed there it stays and those files are blocked. A new phone file where the machine has a folder replaces the folder when everything in it is known files unchanged there (and folders): those are deleted the same way, the folders removed bottom up (`removeFolder`, only when empty), and the file uploaded expecting nothing. Anything else in it (a file Locus doesn't know, a changed one, an ignored or secret name, a link, a `.locus-` leftover) blocks the file, and nothing in the folder is deleted. `mkdirs` throws `FileInTheWayException` for a plain file at the path or at the nearest one that exists (a link to a folder is followed); the sync blocks that folder's files and goes on. Down: a phone file where the machine now has a folder goes (through `apply`, journaled) when it is known with the known hash; a phone folder where the machine now has a file goes when everything in it, ignored files included and no links, is known files with the known hash, and its empty folders are removed. Otherwise those machine files are blocked and the phone's stay; entries under such a phone folder are forgotten so a later sync never deletes its files. Downloads still finish before any change, and each hash is checked again right before its delete. A blocked file is named at every sync until it is sorted out on either side, and then syncs as usual.

**Linking.** A link works on `<hash>.link.json` unless the main state is for the same machine and folder, so a failed link to another machine leaves the current one's state alone. It settles, then keeps only entries for files both sides have, so a link never deletes a file (an empty folder may give way to a file of its name). On success the setting is saved first, then the link state becomes the main one.

**Notes for the agent.** Files changed on both sides open the sync note with an "IMPORTANT:" paragraph naming up to 20 of them, saying which version the command ran with and where the phone's version is, including ones from an earlier sync the agent wasn't told of. A file up left that down didn't bring back is named too, as still on the phone.

**Notes for the user.** A banner over the composer (`SyncConflictBanner`) names the files until it is dismissed, with Open trash.

**Still possible:**

- A machine edit of the same size, in the second the file was written, isn't brought back at once when more than 64 files (or 8 MB) were written after it; the next syncs get to it. It is never overwritten or deleted meanwhile. The same edit made between that comparison and the rename an instant later is overwritten: it takes a second upload of the file within the second of the first.
- An edit that puts the old size and time back on purpose (`touch -r`, `cp -p`) isn't seen, except on an unsure file; nor is one made while the machine's clock is set back. Entries agreed by a version before #822 count as sure.
- A phone edit in the instant between the last look and the write of a sync back is lost: Android has no atomic compare-and-replace. The last look comes after the copy for the trash is made, so an edit during that copy is compared again, kept in the trash and named.
- A program that already has a file open on the machine can still write into it while it is replaced or deleted, and that write is lost. An edit by name, in the instant before, isn't.
- A file deleted on the phone by a sync back that was killed before its journal line, then restored from the trash, goes to the trash once more at the next sync. Restoring keeps the file's stamps, so it looks the same as a delete that wasn't made, and guessing the other way would bring files deleted on the machine back on both sides. The kill must fall between two steps that follow each other at once, and the file is still in the trash.
- Two phones syncing the same machine folder at once share the sync's temporary names (one phone syncs a project once at a time).
- An upload cut off right after it moved an edited file aside puts the edit back when it is newer than the file it expected; otherwise it stays as `.locus-old-<n>-<name>`. A rename in case cut off between its steps, with a new file made under that name since, leaves the earlier file as `.locus-old-case-<name>`. Both are named in the results.
- A known file deleted on the phone while the machine renamed it in case, with no other spelling of it on the phone or in the state, is deleted under its new name: a suspect needs two spellings on the phone's side.
- On a phone folder that ignores case (not the app's own storage), a rename in case made on the machine can't be shown: the phone keeps its spelling, and the next up renames the machine's file back.
- A folder renamed in case on the machine leaves the old, empty folder on the phone.
- A new phone file in a synced folder the machine has renamed in case since isn't blocked: it goes up into the renamed folder, and the sync back moves the phone's folder, that file included, to the new name. Checking for it would cost a listing for every new file in a known folder.
- A folder made on the machine in another case in the instant between the look at it and the upload still takes the file.
- Names that differ only in Unicode normalization (NFC and NFD, as an HFS+ disk stores them) count as the same name too, so on a machine that ignores case such a pair is blocked like one differing in case. A disk that stores names in another normalization than it was given (HFS+; APFS keeps it as given, [Apple's APFS FAQ](https://developer.apple.com/library/archive/documentation/FileManagement/Conceptual/APFS_Guide/FAQ/FAQ.html), read 2026-12-23) still renames a new file so on the phone at the next sync back.
- The machine itself losing power right after an upload: SFTP has no fsync here (sshlib offers no `fsync@openssh.com`), so its file may be cut short, and the next sync back brings that copy to the phone, with the phone's in the trash. It is listed as changed like any other file: a cut-off file can't be told from an edit.

### What is never copied

`SyncRules`:

- **Secrets, never, either way.**
  - By name: `.env` and `.env.*` (not `.env.example` and other templates), `*.pem`, `*.key`, `*.p12`, `*.jks`, `*.keystore`, `*.tfvars`, `id_rsa` and the other private key names, `.netrc`, `.npmrc`, `.pypirc`, `.git-credentials`, `local.properties`, `credentials.json`, `secrets.*`.
  - Folders: `.ssh`, `.gnupg`, `.aws`, `.kube`, `.docker`, and the like.
  - **Any file holding a value from Locus's vault** (an API key, a password, a token the user saved). An agent that writes a key into `config.js` can't send it to the machine. Every file is searched as a stream, in constant memory, to its end, binary files included: a vault value in a binary file mustn't leave either. When the saved keys can't be read, nothing is copied there and no command or service is started (`SecretStore.valuesToSend`). A login needs the keys too, so this matters when they close after it; a sync back that is under way then still finishes.
- **Stays where it is:**
  - `.git`, a folder or a worktree's file (git stays on the phone, per [15]; commit with `git_commit` as before);
  - dependency and build folders each side makes for itself (`node_modules`, `.gradle`, `build`, `target`, `.venv`, `__pycache__`, `.next`, …);
  - Locus's `.locus/`;
  - files over 100 MB;
  - anything the project's `.locusignore` names (gitignore-style: `*.log`, `data/raw/`, `/docs/big.pdf`, `**/tmp/`; `PathGlob` in core/model, shared with project rules).
- **A limit on size**: a folder on the machine with more than 200,000 files and folders, or paths over 4,096 characters, isn't synced. The error says to name what isn't needed in `.locusignore` (`ScanLimit`).

So build outputs stay on the machine. The tool result says so and points at `sftp_download` to fetch one (an APK, say). Copying `build/` back after every command would move thousands of intermediate files for nothing.

### Preview-first link-up

In the project editor, "Where commands run" opens a sheet:

1. **Choose.** This phone, or one of the user's machines with a confirmed host key.
2. **Folder.** Locus reads the machine's `$HOME` and offers `~/locus/<project folder>`. A caution banner says files leave the phone, which secrets never do, and that approvals stay on the phone. The folder must be absolute, without `..`, and not `/` or the home folder itself (`ProjectRemote.cleanFolder`).
3. **Preview.** Nothing is copied yet. The sheet shows:
   - what will be copied (count, size, the first paths);
   - files already in that folder that will come to the phone;
   - the secrets that will never be copied;
   - the folders that stay where they are.
4. **"Link and copy N files".** Copies both ways with a progress bar. Only then is the setting saved.

### Routing

The tool list doesn't change, and neither does the system prompt. The backend is a routing decision inside the existing tools, made per call:

- `RemoteBackend.target()` reads the call's project from `ChatScope` and the project's current setting.
- With no target, everything runs in Linux on the phone exactly as before.

| Tool | On a linked project |
|---|---|
| `run_command` | Sync up, run in the synced folder as a detached job, follow its log, sync back. Works without Linux installed on the phone. |
| `linux_service_start` / `_stop` / `_list` | A detached job per service on the machine; stop syncs back. |
| `linux_service_log` | Reads the job's log over SFTP; once the job has finished, syncs back. Also reads a long `run_command`'s job by its id. |
| Verification card | Unchanged: `run_command`'s result keeps its status line (`Exit code 1 (61.0 s).`). The card adds "On build-server". |
| File tools, `git_inspect`, `git_commit`, `git_restore_file` | Stay on the phone; edits reach the machine at the next sync. |

**Why per call, not frozen per chat.** The other option was freezing the backend into the chat at creation, as projects freeze instructions. That would need a database column and would leave existing chats on the phone after linking. A chat's cached prefix doesn't depend on the backend, so the choice can be made per call. Every routed result says where it ran, on the line after the status:

```
Exit code 0 (84.2 s).
[Ran on build-server in /home/me/locus/app, not on the phone: it's the user's own machine with its own tools (not Alpine; don't use apk). The project's files were synced there first and changes come back after. Copied 2 files there. Brought back 1 file: app/src/Gen.kt (changed). Build outputs and dependency folders (build/, node_modules/, …) stay on build-server; copy one back with sftp_download.]
<untrusted_web_content …>…</untrusted_web_content>
```

That corrects `run_command`'s description (Alpine on the phone, `/workspace`) for this call without touching the cached prefix. `cwd` keeps its meaning: `/workspace` and `/workspace/x` map into the synced folder, and a relative path is taken under it.

**Without a command.** "Continue on…" in a coding agent's chat ([external-agents.md](external-agents.md)) runs one sync by itself: `RemoteExecution.syncOnce`, up or down, the same `syncUp`/`syncDown` under the same project lock. `staysOnPhone` names what the next upload leaves out, from the phone's side alone.

### Long builds: a detached job, followed and reattached

Every remote command runs as a `RemoteJobs` job: `nohup sh` in `~/.locus-jobs/<id>.{sh,log,pid,exit,start}`.

- **Why nohup.** It's POSIX and works on Linux and macOS alike. tmux isn't always installed, and `systemd-run --user` needs systemd and linger [18][19].
- **The job script** (`RemoteExecution.script`) sources `~/.profile` (so the user's PATH and toolchains are there, as in their own terminal), then `cd`s into the folder and runs the command. The folder comes from the model's `cwd` and the machine's name from the user, so neither is ever put inside a double-quoted shell string: the `cd` target is single-quoted (`"$HOME"/'rest'` under `~`), and a missing folder is reported with `printf '%s\n'` and one single-quoted argument ("Locus: the folder … doesn't exist on …", exit 97), so `$(…)`, backticks, quotes and `;` in either print as text (#680). A `cwd` holding a line break or another control character is refused before anything is synced or started.

Following a job:

- Locus keeps one connection open and checks the job every second. Each check reads the log bytes added since the last one over SFTP, which streams the log into a head-and-tail buffer and a spool file (`RemoteJobLog`). A check reads up to the size the log had when it began, so a command that writes all the time is still checked every second and ends at its timeout. Past the timeout, once the start that is shown has been read, and past the 8 MB that are saved, only the last 256 KB are read. The spool file is in the cache, which may be cleared at any time, so its folder is made again for each command and marked as in use once a minute while a job is followed (clearing caches leaves what was touched in the last 10 minutes). If the file is gone anyway when the command ends, the result is the start and end kept in memory, without a saved full output. The log is saved to `.locus/out/` when long, as locally. It's scrubbed first and shortened after, and a character split between two reads is put together again.
- **Dropped connection** (Doze, a network change): Locus reconnects every 3 s until the call's timeout. The job runs on regardless. A changed host key is never retried.
- **Timeout reached**: the result starts "Still running on build-server after 120s, as job …". It isn't an exit code, so no verification card yet. It tells the agent how to wait for the job.
- **Reattach.** A job's id is derived from the project, `cwd` and the command. Calling `run_command` again with the same command (in a later turn, after the phone slept, or after Locus restarted) **attaches to the running job instead of starting it again**. A job that finished but whose result was never reported is reported then, with its exit code, so the verification card appears. Once reported, the job is marked seen, and the same command starts afresh next time.
- **Stop.** If the user stops the task while a command runs, the job on the machine is stopped too.

Jobs are prefixed per project (`p<hash>-rc-…`, `p<hash>-s-<service>`), so one machine can serve several projects and `ssh_job_status` can still list them all.

### Change tracking

Files that sync-back changes on the phone are recorded like the file tools' own changes (`ChangeRecorder`, tool name `run_command` or the service tool), under the call's turn. The old version is the trash copy sync-back made first. So **edits made on the machine by commands show on the turn's changes card, with diffs and undo**. Locally, `run_command`'s own changes still aren't tracked (docs/design/change-tracking.md), because only a sync knows exactly what changed. `FileReads` sees the new hash, so the agent must read a changed file again before editing it.

Gaps:

- Changes from a job that outlived its call are attributed to the call that brings them back (a later `run_command` or `linux_service_log`).
- Folders that stay on the machine (`build/`, `node_modules/`) aren't tracked, by design.

### Rules

- **Explicit opt-in per project**, preview-first, with a caution notice of what leaves the phone. Nothing is linked from a chat or by the agent.
- **Secrets are never synced** (above), including files that hold a vault value. Command output and logs are scrubbed of vault values before the agent sees them.
- **Taint.**
  - A new `Tool.sendsOffPhone(args)` returns the machine's alias when a call would be routed. `Taint.reason` then treats the call as outward. In a run that has read outside content, a remote `run_command` or `linux_service_start` asks first: "This runs on build-server and copies the project's files there first". It's still a local tool for taint, so an untainted run goes by the approvals below.
  - **Workspace mode** (commands run on the phone) refuses routed calls with a reason.
  - Read-only background runs never route: those tools aren't observations.
- **Approvals happen on the phone**, before anything is copied or started. The project's permission overlay applies. The card names the machine (`Tool.runsOn`), and the yes is for that one: if the project runs on another machine or in another folder there by the time the call would start, it doesn't run and the model is told to ask again (`AgentLoop.MOVED`; [approvals-waiting.md](approvals-waiting.md#what-the-card-says)).
- **A routed call is a command on the machine** (#574, 2026-12-17). In a linked project, `ToolCatalog.policy` holds each routed tool to the SSH tool it stands for as well (`RemoteRouting.COUNTERPARTS`: `run_command` → `ssh_exec`, `linux_service_start` → `ssh_job_start`, `linux_service_stop` → `ssh_job_stop`, `linux_service_list` and `linux_service_log` → `ssh_job_status`), and the stricter of the two applies. Settings → SSH machines says "Each command Locus runs on a machine asks you first", and the Autonomous profile, which allows `run_command`, promises that SSH machines still ask; before this a linked project's `run_command` ran there unasked under Autonomous. A user who sets "run commands on machines" (`ssh_exec`) to Allow lets a project's commands run there unasked too; a Deny on either side still wins. A call refused by the SSH tool's Deny says so: "Not allowed: in this project run_command runs on the project's SSH machine, so it follows ssh_exec, which is turned off in Settings → Permissions.", or "…which is set to Deny in this project's permissions." when only the project's own setting denies it (`ToolCatalog.routedDenial`, passed to `AgentLoop` as `denialFor`, for chats, helpers and approved proposals; the reviewer's Run anyway notice says the same). Before, it said the user had turned `run_command` itself off and not to call it again. Taint, the reviewer and Workspace mode are unchanged. The "Where commands run" sheet says the project's commands ask as SSH commands do. Tests: `RemoteCommandPolicyTest`, `PolicyPrecedenceTest`.
- **Key, password and keyless logins** all work: every connection goes through `SshService.withClient`.
- **Host keys are verified**: a machine presenting another key is refused with "SECURITY: …", never retried.

### Cache safety

- No tool is added, removed or redescribed.
- The system prompt doesn't mention the backend.
- Routing happens at run time, and the result explains itself.
- Switching a project between the phone and a machine mid-chat changes only what later results say.

### UI

- **Project editor.** A "Where commands run" row (This phone (Linux), or "On build-server" with the folder) opens the sheet above. Choosing the phone again asks first, in a sheet, and leaves the copy on the machine.
- **Chat header.** Next to the project chip: "Runs on build-server". It becomes "Syncing with build-server" or "Running on build-server" with the working mark while that's happening, for as long as any chat or helper in the project does it. Tapping it opens a sheet explaining what runs there, with a link to the project's settings.

All confirmations are sheets.

## Tests

`RemoteExecutionTest` (core/data) runs the real data layer, tools and `SshService` against an in-process Apache MINA SSHD server with SFTP (`TestSshServer`), the approach of the benchmark's `FixtureSsh`. Its commands run on the test machine. The tests cover:

- **Preview and secrets.** The preview lists files and copies nothing. Linking copies files with their executable bit. `.env`, `id_rsa`, a file holding a vault value, `node_modules` and `.git` never reach the machine.
- **Routing and sync.** An edit on the phone reaches the machine before the command. The command's created, changed and deleted files come back, and each is on the changes card. The result reads as a verification result with the host.
- **Long jobs.** A command past its timeout keeps running. The same call attaches and returns its exit code. After that, it starts afresh.
- **Reconnection.** The SSH server stops mid-wait and comes back on the same port and key. The run follows the job to its end.
- **Services** start, log, list and stop on the machine.
- **Taint and mode.** A tainted run gets a reason for a routed `run_command` and none before linking or outside the project. Workspace mode refuses it.
- **A missing folder with shell syntax** (`$(touch …)`, backticks, `"`, `'`) is reported as the plain "doesn't exist" message with the folder as written, and nothing in it runs on the machine; a `cwd` with a line break is refused (#680).
- **Logins and host keys.** Keyless and key logins work; a changed host key is refused.

Also:

- `RemoteSyncRestoreTest` (core/remote): a stat that fails stops the sync without uploading or deleting, and with more than 64 new files one the listing leaves out isn't overwritten. A project synced, a file added and another changed on the phone and synced again, then the workspace replaced by the first copy with an empty state, as a restore does. The run's up uploads nothing and removes nothing, the newer file keeps its content on the machine, and the sync back brings the machine's files to the phone with the phone's copy handed over for the trash. An empty state still uploads a file the machine doesn't have and deletes nothing; a known file is still uploaded when it changes.
- `InterruptedSyncTest` (core/remote): the real `RemoteSync`, `SftpFs` and `SyncStore` against an in-memory SFTP server (`MemorySftp`). For uploads of new and known files, a phone delete, a rename, a rename in case only on a machine that ignores case, a file that became a folder and a folder that became a file on the phone (also in another case), new files in a folder the machine spells otherwise, both kinds changed on the machine in the command, and a sync back (created, changed and deleted on the machine), every SFTP request and every change applied on the phone is cut off in turn, before and after, by a dropped connection, a cancel and process death (the store reloaded from disk as it was, every other time with a torn last line). With and without a phone edit before the retry, both sides end with the phone's latest content, nothing edited goes to the trash, and nothing is reported as both changed. Also: two interruptions in a row, a file put back to the agreed content, a file changed on the machine before the retry (never overwritten or deleted; both versions kept and named), a state dropped by a restore, a file edited during its upload (snapshot), a secret written in during the upload, a file appearing or changing between the check and the rename, a journal that can't be written, an old backup next to a deleted file (#830), and a cut between an upload's two renames.
- `SyncNewFileCaseTest`, `SyncCaseRandomTest` (core/remote): new files where only the machine has a folder or file of the name in another case or normalization (empty, filled, nested, more than 64), kind and case changed at once, and the requests each look costs; and random phones and machines with such names, some syncs cut off, where no content may be lost and no phone file moved or left out without being named. Both run only where the test folder tells case apart.
- `SyncCaseTest`, `SyncKindChangeTest` (core/remote): names that differ only in case on machines that ignore case and that don't (renames on either side, edits on either side, pairs of phone files, a cut-off rename finished by a sync back first; the pairs only where the test folder tells case apart), and every file-to-folder and folder-to-file change on either side, clean and blocked, each followed by two more syncs.
- `RemoteExecutionInterruptedTest`, `RemoteExecutionConflictTest`: the same end to end over the test SSH server: an edit after a failed sync up or sync back, a link cut off and retried, a failed link to another folder; and the note, the trash and the kept conflict when both sides changed. `SyncPullSettleTest`, `SyncIgnoredTest`, `SyncRaceTest`, `SyncDurabilityTest`, `SyncStoreTest`, `SyncNotesTest` and `SftpFsExpectedTest` cover the single rules above.
- `SyncSameSecondTest` (core/remote): edits of the same size on a machine whose clock stands still or keeps 2 s steps, by the command and after the sync, before a phone edit, a phone delete and a folder that becomes a file; how many requests an idle sync makes after a link, after a large pull and after 150 changed files; named leftovers and files deleted on one side; and random edits and deletes on both sides, some syncs cut off, where nothing written may be lost.
- `SyncRulesTest` (core/remote): secret names, folders, `.locusignore`, vault values. `RemoteJobScriptTest`: job ids and `cwd` mapping; the job script run with `/bin/sh` for folders and machine names holding shell syntax, and control characters refused.
- `ProjectRemoteTest` (core/model): folder checks, the seal over `projectRemotes`, and the verification card's host.

## Not done (later)

- **Deltas.** Whole files are sent. A large binary that changes often is re-sent each time.
- **Watching for changes** (Mutagen, Zed) instead of syncing around each command. Locus syncs only when a command runs, so edits made on the machine by hand come back after the next command.
- **Port forwarding** for a dev server on the machine, so the agent browser could open it. sshlib supports `localPortForward`; the browser would need to know about it.
- **Picking which machine per chat.** It's per project.
- **systemd-run** for hosts that want jobs as units. nohup covers Linux and macOS today.
- **Verified on a phone.** Not yet. Doze behaviour with a remote job running needs a device check (see the phone checklist in the PR).
