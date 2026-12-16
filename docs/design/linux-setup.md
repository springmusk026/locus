# Linux setup in the Workspace

Status: shipped in 0.1.5, device check pending. Item W2 in the wiring audit (WP-5a).

Code:

- `core/data/.../linux/LinuxSetup.kt`: the use case, with `LinuxPackage`, `PackageState` and `LinuxSetupState`.
- `LinuxSetupWorker.kt`: the job.
- `LinuxPanel.kt`: the card's state machine and the install estimate.
- `core/linux/.../LinuxEnvironment.kt`: progress, cancel, `repair()`, `diskUsage()` and the `androidKill` notice.
- `feature/workspace/.../linux/`: `LinuxCard` and `LinuxViewModel`.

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

**Card states** (`linuxPanel`, pure and tested):

| State | Shows |
|---|---|
| Unavailable | Why this phone can't run it. Nothing to tap. |
| Not installed | The third-party notice, tool chips, an estimate, and Install |
| Working | The step, a `Meter` (determinate while downloading, unpacking or adding packages), and Cancel for installs |
| Installed | <ul><li>Version, space used and running services, each with Stop</li><li>Add tools</li><li>Open terminal and Repair</li><li>Reinstall and Remove, each behind a `ConfirmSheet`</li><li>An `onOpenHealth` slot for the Linux health screen</li></ul> |
| Failed | `ErrorState` with the reason and Try again |
| Killed by Android | A caution `Banner` on the Installed state, with `AndroidKill.REASON` and `.FIX` from #113 and a link to the guide. Commands, services and terminal tabs all record kills. |

A running operation takes precedence over the status, so a reinstall that passes through "not installed" stays "Reinstalling". Unavailable takes precedence over everything.

**Estimates.** Alpine 3.24.3's minirootfs is 4.0 MB (`Content-Length` from dl-cdn.alpinelinux.org) and 8.5 MB unpacked. Package sizes come from pkgs.alpinelinux.org (v3.24, aarch64, 2026-11-02), rounded up for dependencies. The time assumes about 1 MB/s, plus proot's slower unpack and apk: 20 s for the base, 30 s per package and 15 s for `apk update`. It says "about" because it's rough.

**Repair** rewrites what Locus manages inside Linux (resolv.conf, hosts and the fake /proc files), re-creates its folders and re-links proot's libraries, then runs `cat /etc/alpine-release`. It keeps packages and the workspace. If BusyBox or the release file is gone, it says to reinstall. It doesn't empty /tmp, because running services and terminals use it.

**Reinstall** removes Linux and installs it again with the offered tools that were installed. **Remove** stops services and closes terminal tabs first. Neither touches the workspace.

**Paths to the card.**

- `LINUX_INSTALL_PATH` is now "Home → Files → Linux", and the button is `LINUX_INSTALL_ACTION` ("Install Linux"). The agent's not-installed tool result, `LinuxNotInstalledException`, local-connector errors and onboarding all quote them.
- The terminal's empty state offers "Set up Linux", which goes back to the Workspace instead of opening onboarding.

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
