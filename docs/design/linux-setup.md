# Linux setup in the Workspace

Status: shipped in 0.1.5, device check pending. Item W2 in the wiring audit (WP-5a).

Code:

- `core/data/.../linux/LinuxSetup.kt`: the use case, with `LinuxPackage`, `PackageState` and `LinuxSetupState`.
- `LinuxSetupWorker.kt`: the job.
- `LinuxPanel.kt`: the page's state machine and the install estimate.
- `core/linux/.../LinuxEnvironment.kt`: progress, cancel, `repair()`, `diskUsage()` and the `androidKill` notice.
- `feature/workspace/.../linux/`: `LinuxRow` (Workspace's one row about Linux), `LinuxPage` with `LinuxNotices` and `LinuxUpdateViews`, and `LinuxViewModel`.

Tests: `LinuxSetupTest` and `LinuxPanelTest` (core/data), `TarTest` (core/linux).

## Problem

Linux could only be installed from onboarding's Workspace step ("Settings → About & privacy → Run setup again → Workspace"). The install ran in `OnboardingViewModel.viewModelScope`, so two things went wrong:

- Leaving setup cancelled it halfway. `ensureInstalled` then caught the cancellation as a failure.
- Nothing else could start it. The Workspace screen, which the home door calls "Workspace files and Linux", showed no Linux status at all.

## Design

**One use case.** `LinuxSetup` (a singleton in core/data) owns installing Linux and the offered packages, plus repair, reinstall and removal, and the state the screens read. Onboarding and the Workspace card both call it. Neither holds install logic.

**Where the install runs.** Install and Reinstall download for seconds to minutes: 4 MB for Alpine, and up to about 40 MB more with tools. They run as a WorkManager job, `LinuxSetupWorker`. The job is expedited (`RUN_AS_NON_EXPEDITED_WORK_REQUEST` when out of quota) and runs in the foreground with a `dataSync` notification that shows progress and has a Cancel action.

- The job calls `LinuxSetup.execute`. That updates the same in-process `StateFlow` the card and onboarding collect, so the screens need no `WorkInfo` plumbing.
- Repair and Remove take a second or two and touch only local files, so they run in the application scope.
- One operation runs at a time.

Why a worker and not the alternatives:

- **The application scope alone.** That survives leaving the screen, but not leaving the app. Android may kill a cached process, and on Android 12+ the phantom-process killer stops CPU-heavy children of background apps. `apk add` under proot is exactly that.
- **A dedicated foreground service.** It would work, but would duplicate what WorkManager gives for free: a unique-work name so a second tap can't start a second install, cancellation, and restart after process death. `ModelDownloadWorker` already takes this route for model downloads, and the `dataSync` service type is already declared in core/ondevice's manifest.
- **Data sync is the right type.** Android's [foreground service types](https://developer.android.com/develop/background-work/services/fgs/service-types#data-sync) list "downloading files" under `dataSync`. WorkManager's [long-running workers guide](https://developer.android.com/develop/background-work/background-tasks/persistent/how-to/long-running) is the documented way to run one from a worker. If Android refuses the foreground start (the app went to the background first), the work still runs as ordinary expedited work.
- **No automatic retry.** A failure says why on the card, and the user decides to try again. The download is third-party software that F-Droid hasn't checked, so it must stay opt-in (see `LinuxEnvironment.ensureInstalled`).

**Cancel.**

- `LinuxEnvironment` checks for cancellation between download chunks and around unpacking. On a cancel it deletes the archive and the partial root filesystem and goes back to "not installed".
- A cancelled `run()` (for example during `apk add`) now stops its proot process instead of leaving it running.
- Cancelling a job that hasn't started yet resets the card at once.

**Never stuck on "Starting".** The card shows the run as soon as Install is tapped, before the job
exists, so every way the job can fail to run resets it:

- WorkManager refuses the enqueue, at once (it throws) or later (the `Operation` fails): the card
  says the setup couldn't start, and Install works again.
- The job ends before it reaches `execute` (cancelled from the notification while it waited, or
  stopped by Android): the worker calls `LinuxSetup.jobEnded`, which resets the card. Each run has
  an id, passed to the job in its work data; an earlier job that ends after the user cancelled it
  and started another names the old id and changes nothing.
- An inline run, or Repair or Remove, whose coroutine is cancelled before its body starts resets too.

**Unpacking.** `Tar` unpacks the checksum-pinned minirootfs into `files/linux/alpine`:

- Nothing is written outside it. An entry with an absolute name, a `..` part or no name is
  refused. Links unpacked earlier are followed the way Linux (proot) will see them, with the system's
  folder as `/` (`TarPaths.resolve`): an absolute target starts again from that folder and `..` stops
  at it, so `lib -> /usr/lib` puts `lib/x` in `usr/lib/x`, and no path can reach the phone's own
  files. (Canonical paths would follow absolute links to the phone's `/` instead.) A link at the
  entry's own name is replaced, never written through: a file, a folder (whose chmod would otherwise
  change what the link points at) or a hard-link copy, dangling links included.
- A relative symlink that climbs above the system's `/` is refused; absolute ones are kept. Hard
  links become copies, made after every other entry, and both ends are resolved again then, so a
  link unpacked later can't redirect one; the source must be a regular file inside the system.
- An archive that stops partway (in a header, a file or its padding) is a `TarTruncatedException`,
  never a finished-looking system; a stream that answers 0 bytes falls back to single-byte reads,
  so it can't spin. A GNU long name or long link over 64 KiB, or a damaged number field, is a
  `TarException`. The card says the download is damaged and to install again.
- Cancelling is checked before every entry and every 64 KiB written or skipped, so a cancel stops
  unpacking at once. The status shows unpacking progress by how much of the archive has been read.
- Any failure deletes the archive and the partial system, so the next try starts clean.

**Workspace → Linux.** The terminal is in the bar at the top of Workspace only while there is a Linux to open it in (`LinuxPanel.isInstalled`). In the joined look (chosen by the owner from pictures, 2026-12-30) the workspace's files come first, so Linux is one row above them that opens its own page; it used to be a card holding all of this over the files. The row says the state in words (`linuxStateLine`): "Not installed", the running operation and its step with a small `Meter`, "Ready" with how many programs run or the update on offer, and, on amber or red, only what needs the person: an update to finish, a kill by Android, an operation that failed. Where the text below says "the card", it means the row and its page.

**Page states** (`linuxPanel`, pure and tested), each one filled `StateSurface`:

| State | Shows |
|---|---|
| Unavailable | Why this phone can't run it. Nothing to tap. |
| Not installed | What it adds, an estimate and Install; under it the tools to add with a checkbox each, and the third-party notice |
| Working | The step, a `Meter` (determinate while downloading, unpacking or adding packages), and Cancel for installs |
| Installed | <ul><li>Version, space used and Open terminal</li><li>Running programs, each with Stop</li><li>Add tools</li><li>Manage Linux: Health & details, Repair, and Reinstall and Remove, each behind a `ConfirmSheet`</li></ul> |
| Failed | On red: the reason, Try again and "Fix with …" |
| Killed by Android | An amber surface above the Installed state (which turns neutral, so one surface has the colour), with `AndroidKill.REASON` and `.FIX` from #113 and a link to the guide. Commands, services and terminal tabs all record kills. |

A running operation takes precedence over the status, so a reinstall that passes through "not installed" stays "Reinstalling". Unavailable takes precedence over everything.

**Estimates.** Alpine 3.24.3's minirootfs is 4.0 MB (`Content-Length` from dl-cdn.alpinelinux.org) and 8.5 MB unpacked. Package sizes come from pkgs.alpinelinux.org (v3.24, aarch64, 2026-11-02), rounded up for dependencies. The time assumes about 1 MB/s, plus proot's slower unpack and apk: 20 s for the base, 30 s per package and 15 s for `apk update`. It says "about" because it's rough.

**Repair** rewrites what Locus manages inside Linux (resolv.conf, hosts and the fake /proc files), re-creates its folders and re-links proot's libraries, then runs `cat /etc/alpine-release`. It keeps packages and the workspace. If BusyBox or the release file is gone, it says to reinstall. It doesn't empty /tmp, because running services and terminals use it.

**Reinstall** puts a fresh copy of this build's Alpine in place, keeping the home folder and installing the user's packages again (below). **Remove** stops services and closes terminal tabs first, then deletes everything in Linux, the home folder included. Neither touches the workspace.

**Paths to the page.**

- `LINUX_INSTALL_PATH` is now "Home → Workspace → Linux" (Home's tile is named Workspace, like the screen it opens, #556), and the button is `LINUX_INSTALL_ACTION` ("Install Linux"). The agent's not-installed tool result, `LinuxNotInstalledException`, local-connector errors and onboarding all quote them.
- The Linux page is a destination of its own, `LinuxRoute` in the app module, with no parameters (2026-12-30). Every link to install Linux opens it directly: a project's rules, the model picker, coding agents, and the "Set up Linux" of the terminal, Linux health and packages (`ScreenMoves.toLinux`). Back leads to the screen the person came from; the empty screens about Linux in between are closed. Onboarding and Home's Workspace tile still open the Workspace.

### Updates keep your home

Code: `SystemCarry` (core/linux: the swap and the journal), `CarryFiles` (no-follow file work), `ApkWorld` (the world diff), `SystemFiles` (markers, base world, trash), `SystemReplace` (the replace and its recovery), `LinuxEnvironment.planUpdate` and `replaceSystem`, `LinuxUpdater` and `LinuxUpdateReport` (core/data `LinuxUpdate.kt`), `CatalogAgentRecipes` (core/data acp), `PackageInstaller` (the apk update and apk add steps both use), `MissingPackages` and `MissingReinstaller` (core/data `MissingPackages.kt`), `MeteredGate` and `NetworkMetering` (core/data), `LinuxUpdateViews.kt`, `MeteredSheet.kt` and `MissingPackagesSection.kt` (feature/workspace). Tests: `SystemCarryTest`, `SystemReplaceTest` (the whole replace with the download, the unpack and what runs in Linux faked: a failure or a cancel before the swap keeps the old system, one after it started finishes the swap, a home with no marker is carried over), `AlpineFetchTest` (only an image with the pinned SHA-256 is kept), `LinuxSetupTest` (also the packages screen's Reinstall: all back, some failed with why and recorded in the journal, apk update unreachable), `MissingPackagesTest`, `MeteredGateTest`, `LinuxMeteredTest` (the ViewModels ask on a metered network, go straight on when unmetered, and Not now runs nothing), `LinuxUpdateViewsScreenshots`, `LinuxMissingScreenshots`. core/linux has its own coverage floor (docs/design/ci.md, "Coverage bound").

**What happened before.** Reinstall ran `uninstall()`, which deleted all of `files/linux`. That included `/root` and `/home` (files, shell settings, git config, coding agents' sign-ins and their downloaded builds in `~/.locus-agents`), every package added with apk, pip or npm globals in `/usr` and `/usr/local`, and any change to `/etc`. Only the offered tools (Python, Git, Node.js, curl) came back. The install marker named the Alpine release (`.installed-3.24.3`), so a Locus release with a newer Alpine would have shown Linux as not installed. Its Install would then have unpacked over the old system, with the same loss. Only Repair kept everything.

**What happens now.** Reinstall, and Update when this build ships a newer release than the installed one (`LinuxEnvironment.updateAvailable`; the old marker still counts as installed, so the old system keeps working until the user updates), go through the same steps. Each is recorded in `files/linux/update.json` before it starts.

1. **Plan** (`PLANNED`). The packages to install again are the old system's `/etc/apk/world`, less the image's own. That's the world the image had when it was unpacked (`files/linux/base-world`, recorded from now on) plus `LinuxInventory.BASE_SYSTEM`. Version pins and `@tag`s are dropped, since the new release has its own versions and its repositories file has no tags. Conflicts (`!x`) and virtual packages (`.build-deps`) are skipped, and only names apk could have written are kept. The offered tools that were installed are added, in case world can't be read. Locus's coding agents are found with `command -v`, as the Agents list does. world is read only as a plain file in plain folders: a link there could name any file on the phone.
2. **Download and unpack** the checksum-pinned image into `alpine.new`, beside the old system, with the same `Tar` safety as an install. First the status leaves Ready, so nothing new starts in the old system. Then services, piped programs and running commands stop, and terminals close. A failure or cancel here deletes `alpine.new` and the journal. The old system was never touched.
3. **Swap** (`SWAPPING`), renames only, so nothing the user owns is copied, read or followed. `alpine` becomes `alpine.old`, and `alpine.new` becomes `alpine`. `/root`, `/home` and `/locus-backup` (if any) move into the new system, replacing its empty ones. The old `/etc`, `/usr/local`, `/opt`, `/srv` and `/var/lib` move to `/root/locus-backup/<date>-<random>`, flat (`etc`, `usr-local`, `var-lib`). Each is a single rename into a folder made for this update: no folder is created below it, and a rename doesn't follow a link at its destination. The random part means no program can make the folder ahead of time. The backup folder is in the kept home, so the next update keeps it too. If `/root` was replaced by a link, nothing is created through it, and the backup goes to `/locus-backup/<date>` instead. A backed-up folder whose parent is a link (`/usr -> /somewhere`) is left alone, so a link can't make the update move a folder outside Linux. Links and hard links in home move as they are. Then the rest of the old system is renamed to `alpine.trash-<n>` and deleted off the calling thread (`FileTrees.delete`, links removed as links). A delete that fails can't block the next update. Locus's managed files are written, and the new release's marker replaces the old one.
4. **Install again** (`REINSTALLING`). `apk update`, then one `apk add` with every package. If that fails, each package is installed on its own, so the summary can say which one: "no such package" means renamed or removed upstream. Then each agent is installed with its own catalog recipe; Antigravity is first linked again to the copy the home kept, and downloaded only without one ([external-agents.md](external-agents.md#antigravity-on-the-phone)). Its programs aren't copied across releases, which may have different musl and Node. Every result goes into the journal as it happens. Then `DONE`.

**Old `/etc` isn't copied back.** Its files were written for the old release (apk's repositories, keys, and what packages install there). The backup is there to copy from, and the sheet and the summary say where.

**Interrupted.** At start-up (`LinuxEnvironment` init, before anything runs in Linux), and before any install, `SystemCarry.recover` looks at the journal. `PLANNED` means the old system was never touched: `alpine.new` goes. `SWAPPING` is finished from wherever it stopped, since every step checks what's already there, so it can be run again. If the new system went missing too, the old one is moved back. `REINSTALLING` is left for the user: the card shows what's still to install, with **Finish**. If a swap can't be finished, the status is Failed ("stopped partway"), and Try again retries it. A new update refuses to write over a `PLANNED` or `SWAPPING` journal. `ensureInstalled` never unpacks over a system that has a marker. A system with no marker but something in `/root` or `/home` (`CarryFiles.hasUserData`) is carried into the new one like an update, never unpacked over.

**Offline or cancelled after the swap.** The new system stays, the home folder is in it, and the card says what's still to install. **Finish** (through the install notice, since it downloads) retries everything not installed yet, failed ones included.

**The card.** It shows "Alpine X is available" when an update is. Update, and Reinstall under Manage Linux, open a sheet before anything downloads. The sheet lists what's kept (the home folder and the workspace), what's installed again (the packages by name and the agents; it needs the internet) and what's backed up. Afterwards a banner gives the summary: what came back, what didn't and why, and where the backup is. It can be dismissed once everything was tried. Strings are in every language.

**Missing packages.** The Packages screen lists, above the installed ones, the packages recorded as the user's own that aren't installed now (`MissingPackages.of`). They come from the current `/etc/apk/world` less the image's own (`ApkWorld.added`, as an update reads it), since an `apk add` that stopped or an edited world leaves a name with no package, and from the update journal's packages still pending or failed (`REINSTALLING` or `DONE`; agents' `agent:` keys aren't packages). What's installed is subtracted: package names and what they provide (the `p:` lines of `/lib/apk/db/installed`), since `apk add pkgconfig` installs pkgconf and world keeps `pkgconfig`. A package this session's reinstall put back is never listed. A prefixed provide (`so:`, `cmd:`, `pc:`) is missing only when the journal says so, never from world alone. The reason shown is the journal's, which every run updates, else this session's last try. Each row shows why the last try failed, in the summary's words: not in this Alpine release, took too long, or apk's last line. **Reinstall** (one package) and **Reinstall all** run as their own operation (`LinuxOperation.Packages`, `LinuxSetup.reinstallPackages`, the same foreground job, cancellable), through `PackageInstaller`, the steps an update uses: one `apk update`, one `apk add` with all of them, one by one when that fails. While it runs, the screen shows the step ("Putting back ripgrep (2 of 5)…") and a busy row for each package still to go. Those that came back leave the list, and failed ones stay with their reason, to retry. If a journal exists, each result for one of its packages goes into it, and the update becomes `DONE` once nothing is left to try, so the card's summary agrees. When `apk update` fails (offline, unreachable), nothing is tried: a banner says why, the rows stay, and Try again retries.

apk takes one command at a time, so on the Packages screen a reinstall, an uninstall and the update check exclude each other: the controls are disabled and the ViewModel refuses a second one. An apk "Unable to lock database" (another apk running, a terminal's say) says nothing about the package, so it's shown ("apk was busy") but never written to a journal; the package stays to install. The card shows the operation as "Installing packages". The notification says "Packages installed again" or "2 packages couldn't be installed" (`linuxEndTitle`). A partial failure is no error on the card, only a note, since the Packages screen's rows explain it; an `apk update` that failed is, and its "Fix with …" names the packages. A cancel says packages already back stay installed. The outcome of the last reinstall (and its offline banner) is cleared when any other Linux operation starts.

**Dismissed summaries.** Dismissing the card's summary deletes the journal, as before, but first keeps a finished one as `files/linux/update-kept.json` (`SystemCarry.Journal.writeKept`). The banner doesn't come back, but the packages it couldn't put back still show as missing, and a reinstall from the Packages screen records into it. The next update or reinstall replaces it. The delete, the kept copy and each result written by a reinstall all happen under `LinuxSetup`'s lock.

**Try again.** A finished summary with failed packages has **Try again** beside Dismiss. It installs only those packages again (`LinuxUpdateReport.failedPackages`), through the same path. Failed agents aren't retried there.

**Metered connections.** Before anything downloads packages again (the card's Update, Reinstall, Finish and Try again, and the Packages screen's Reinstall and Reinstall all), `MeteredGate` asks `NetworkMetering`: `ConnectivityManager.isActiveNetworkMetered`, which also counts a temporarily unmetered network as unmetered. Offline counts as unmetered, since apk update then fails and says so. If metered, a sheet says what comes over the connection (Alpine's image size for an update or reinstall, and how many packages and coding agents, counted apart), with **Continue** and **Not now**. Not now downloads nothing. Continue goes on to the install notice (`LinuxConsentGate`) as before. Linux health's Reinstall asks too. The setup job's WorkManager constraints are unchanged.

**Downgrades.** A Locus build from before this change only knows its own release's marker. After an update to a newer Alpine, such a build would see Linux as not installed, and its Install would unpack over the system, home included. Locus can't fix old builds. The first Alpine version bump should wait until most installs run a build with this change.

**Not done.** pip and npm packages installed outside apk aren't installed again. `pip install --user` and npm's per-user folders live in the kept home, so they stay. Global `npm -g` lives in `/usr/local`, so it's in the backup. Packages pip put into the system Python (`/usr/lib/python3.*`) go with the old system. Their programs may not run on a new release, so they aren't copied either. Services set to start with Locus keep their settings but are started again only when Locus next opens. A real update can only be proven on a phone. The JVM tests use fake trees.

### Consent

Before Linux is downloaded, every build shows the install notice (`LinuxConsentSheet` in core/designsystem), Google Play's [prominent-disclosure](https://support.google.com/googleplay/android-developer/answer/10144311) pattern (docs/research/google-play.md §6, §9):

- **What's downloaded:** Alpine Linux and the picked tools from alpinelinux.org mirrors; later, packages the user or the agent installs, and npm or PyPI packages for local MCP servers.
- **Nobody reviews it:** neither Google Play, F-Droid nor Locus. Locus only checks the Alpine image's checksum.
- **It runs as Locus:** inside Locus's app sandbox with Locus's own permissions, as SECURITY.md ("Linux commands and the app's uid") says; install only what you trust.
- **Size:** the install's `InstallEstimate`.

**I understand, install** stores `AppSettings.linuxConsentVersion` and starts the install that asked; **Not now** downloads nothing. The notice is versioned (`LinuxConsent.VERSION`): raise it when the text changes and everyone is asked again.

`LinuxConsentGate` (core/data) is the one gate. Every path that downloads Linux goes through it: the Linux card's Install, Try again and Reinstall (`LinuxViewModel`), Linux health's Reinstall (`LinuxHealthViewModel`) and onboarding's Linux step (`OnboardingViewModel.setUpLinux`). The other "Set up Linux" buttons (terminal, health, packages, the agent picker, coding agents, project rules) only open the Linux card, so they reach the same gate. A coding agent's install (`ExternalAgents.install`, from Agents, the model sheet, a chat's dock or a `/` word) downloads its npm package and dependencies, so it goes through the same gate too, with the agent named in **What's downloaded** (`AgentInstallConsentSheet`, shown app-wide from `MainActivity`). Since the accepted version is shared, someone who set Linux up before the notice existed reads it before their first agent install. Tests: `LinuxConsentGateTest`, `LinuxConsentEntryPointsTest`, `AgentInstallConsentTest` and `OnboardingViewModelTest`.

## Not done

- The chat doesn't turn the agent's "install Linux" message into a link. `ChatScreen` belongs to another work package. The message names the path instead.
- Stats beyond version, space used and services (package inventory, RAM, proot and DNS checks) belong to the Linux health screen, which opens from `onOpenHealth`.
- The notification has no "Open Linux" deep link. Tapping it opens the app.
