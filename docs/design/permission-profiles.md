# Permission profiles

Status: built in the onboarding privacy step (0.1.x); made to follow what each tool reaches on 2026-12-17 (#574). Not yet tried on the phone.

Code: `feature/onboarding/.../PermissionProfile.kt` (the profiles), `ToolReach` in `core/model/.../Tools.kt` and `Tool.reach` in `core/agent/.../Tool.kt` (where a tool's work goes), `RemoteRouting` in `core/model/.../Project.kt` and `ToolCatalog.policy` (a linked project's commands, see [remote execution](remote-execution.md#rules)). Tests: `PermissionProfileTest` (fakes and the app's real tools), `RemoteCommandPolicyTest`.

Onboarding's privacy step offers three starting points for the approval policies: **Careful**, **Balanced** (the defaults) and **Autonomous**. Picking one writes per-tool overrides once, and turns Auto on (Autonomous) or off (the others); every tool can still be changed in Settings → Permissions. Only differences from a tool's own default are stored, so tools added later keep their defaults, and a tool denied by default stays denied.

## What each profile promises, and how the code keeps it

The summaries on screen are the contract:

| Profile | Summary (English) | Rule |
|---|---|---|
| Careful | Asks before anything that writes, runs a command or reaches a website, a service or another machine, reading mail included. Only reading what's on this phone, like your workspace, memory and chats, happens on its own. | A tool keeps its default only if it is `ToolRisk.READ` **and** `ToolReach.PHONE`; everything else is Ask. |
| Balanced | The defaults. | No overrides. |
| Autonomous | Runs almost everything without asking. Auto is on: a second AI model checks commands and anything that leaves the phone, and blocks what could do real harm. Payments and saved logins still ask, and deleted files go to the trash. | Everything is Allow except tools with `ToolReach.MACHINE`, which keep their defaults, and [Auto](auto-mode.md) is on (`PermissionProfile.auto`). Sensitive clicks, commands on the user's machines and a linked project's commands, which ask whatever the policy, are then the reviewer's. |

### Where a tool's work goes (`ToolReach`)

Risk alone said too little: several tools only *read* but reach outside the phone, so Careful let them run unasked (#574). `Tool.reach` says where a call's work goes besides the chat's own model:

- `PHONE`: the workspace, memory, chats, skills, Linux on the phone, other apps Locus hands things to.
- `INTERNET`: a website or an online service. The default for every `ToolRisk.NETWORK` tool. Reads that reach out say so themselves: `email_list` and `email_read` (IMAP), `mcp_list_tools` and `mcp_read_resource` (ask the servers), `browser_back` (loads the previous page again).
- `MACHINE`: the user's own machines over SSH: `ssh_exec`, `ssh_job_start`, `ssh_job_status`, `ssh_job_stop`, `sftp_download`, `sftp_upload`. `ssh_hosts` only lists the saved machines, so it stays `PHONE`.

The rule is by what a tool reaches, not by its name: before, Autonomous kept anything named `ssh_*` or `sftp_*` at its default and nothing else.

A new read tool that contacts anything must override `reach`. `PermissionProfileTest` builds the app's real tool list and checks that under Careful everything that still runs on its own is a phone-only read, and that every SSH and SFTP tool keeps its default under Autonomous.

### A project linked to a machine

A profile is a one-off set of overrides, so it can't know about projects linked later. Routed calls are covered where the policy is read instead: in a linked project, `run_command` and the service tools are also held to the SSH tool they stand for, and the stricter policy wins ([remote execution](remote-execution.md#rules)). So Autonomous's Allow for `run_command` covers the phone, not the machine: there Auto's check decides, and without Auto it asks.

The same goes for a skill that an MCP server provides: `skill_use` and `skill_read_file` are reads on the phone, but for such a skill they ask the server, so that call is also held to `mcp_list_tools` ([Skills from servers](mcp-connectors.md#skills-from-servers-775)).

The project editor's permissions list (`ProjectEditorViewModel.refreshPermissions`) shows what applies in the project's chats, this included, and for a routed tool in a linked project says which SSH tool it also follows.

## Not done

- Someone who picked Autonomous before it turned Auto on keeps what they had. Running the setup again shows that as "Keep my current permissions".
- A profile isn't remembered: Settings → Permissions shows the policies, not which profile set them. So the 2026-12-17 change applies to profiles picked from then on; someone who picked Careful earlier keeps Allow on the reads that reach out (`email_list`, `email_read`, `mcp_list_tools`, `ssh_job_status`, `browser_back`) until they change them in Settings → Permissions. A migration would need to know the profile, which isn't stored.
- `browser_scroll`, `browser_wait` and `browser_snapshot` are `PHONE`: they don't load anything themselves, though a page may load more as it scrolls.
