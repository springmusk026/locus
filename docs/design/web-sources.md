# Sources under a reply

Status: built, not yet tried on a phone (#667). Exports and published pages don't show sources yet; that part of the issue is left for later.

Code:

- `core/model/.../WebSources.kt`: `WebSource` and `WebSources.of`, the pure rule below. Tests: `WebSourcesTest`.
- `feature/chat/.../ChatViewModel.kt`: `turnItems` collects each call of the turn with its result and puts `WebSources.of` on the reply (`ChatItem.Assistant.sources`). Tests: `WebSourceItemsTest`.
- `feature/chat/.../SourcesUi.kt`: `SourcesRow`, drawn by `AssistantText` between the reply's text and its actions. Tests: `SourcesRowUiTest`, `SourcesScreenshots`.
- `LinkContext.openWebPage` (`LinkGuardUi.kt`), `ChatGateNavigation.onOpenWebPage` and `BrowserRoute(standalone = true, url = …)` (app): opening a source in Locus's browser. Test: `BrowserOpenOnceTest`.

## Problem

To check an answer that used the web, the user had to open the turn's steps and read the tool rows one by one.

## Design

**What the row lists.** Only what the turn already stored: each `Part.ToolCall`'s arguments and its `Part.ToolResult`'s text. Nothing is fetched again, nothing new is saved, and the database is unchanged. The rule (`WebSources`):

- **Pages opened come first**, in the order the turn first saw them:
  - `fetch_url` GETs: the call's `url`. The title is the `# ` line that `htmlToText` starts an HTML page with, read only when the result's `HTTP …` line says HTML. A POST, PUT, PATCH or DELETE is an API call rather than a page read, so it isn't listed.
  - `web_read`: the call's `url`, and the title from Firecrawl's `# ` line.
  - Any `browser_*` result that shows a page: its `Page: <title>` line with `URL: <address>` under it (`SnapshotFormat.header`). This includes a click or Back that went to another page. A result with no page, such as a download, adds nothing.
- **Then search results**: each hit of `web_search`, with its numbered title and the address under it. "No results." adds nothing.
- **Left out**: calls that failed (`isError`, which includes an HTTP status of 400 or more), calls that were refused, blocked, proposed or had invalid input, and calls with no result. Addresses that aren't http(s) are left out, and so are addresses whose host isn't written plainly (user info, a missing `//`), since the row shows the host as where the link goes.
- **Once per page.** Two addresses are the same page when they have the same host (ignoring `www.`), the same port (a scheme's default port counts as none), the same path (ignoring a trailing `/`) and the same query. Scheme and fragment don't count. The first sighting keeps its place. A later one only fills in a title the first lacked, such as a search result's title for a page later fetched as plain text.
- **At most 20.** Every page opened is kept before any search result. Titles are cut at 200 characters.
- A tool called through `call_tool` counts as the tool it ran (`DiscoveryTools.unwrap`, as the steps show it).

The rows are worked out with the rest of the transcript, off the main thread, and carried on the reply item. Compose gets the same instances while nothing changes (`InstanceKeeper`).

**When it shows.**

- No sources: no row.
- Only on the turn's reply, the text after its last tool call. Text before a later call is narration and never gets a row. While a turn streams, its text is the live turn rather than a saved reply, so the row appears when the reply is saved. That happens once the run's last step ends with text and no call, so the list doesn't change after it appears.
- 1 to 3 sources: a "Sources" header and every page.
- More than 3: folded to "N sources" with a chevron; a tap opens and closes the list. Whether it's open survives scrolling away and rotation.

**Each page** shows its title (two lines at most, then an ellipsis) over its host. A page without a title shows its address without the scheme, `www.` or trailing `/` (`example.com/docs/intro`). At 200% font the rows grow and nothing overlaps. In RTL the row mirrors; the header's "5 sources" is laid out by its words, so the count doesn't jump to the other side.

**TalkBack.** The header is one heading node, "Sources, 3 pages" (a plural). When the list folds, the header is a button that says Expanded or Collapsed, with "Show sources" or "Hide sources" as its action. Each page is one stop and one button, "Open <title>, <host>", or "Open <address>, <host>" for a page without a title.

**Opening a source.** A tap goes through `LinkGuard`, as a link in the reply does (docs/design/taint.md, "Links in replies"), with the same `LinkContext`. A reply with sources was written after the chat read outside content, so a page on a site the user didn't name or set up asks first in the same sheet, and so does any address with a long query. After the check, the page opens in Locus's own browser: `BrowserRoute(standalone = true, url = …)`, the user's own browsing. The chat's agent session isn't used, so the agent's tabs stay as they were, and an address opened this way never counts as one the user named in that chat. The browser opens the page as if it had been typed in the address bar (`AddressInput`), once per screen (`BrowserViewModel.openOnce`), so coming back to the screen or rotating it doesn't reload the page. Where the app gives no navigation (previews), the system's link handler opens it.

## Not done

- Chat exports and published pages don't list sources yet.
- Pages a subagent read stay in its own chat; the parent's row lists only the parent turn's calls.
