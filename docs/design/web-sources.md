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
  - `fetch_url` GETs that returned HTML or text, read from the result's `HTTP 200 · text/html · … · from <address>` line. An API's JSON or any other type isn't a page read, and neither is a POST, PUT, PATCH or DELETE. After a redirect, the page is listed at the address it ended on (the `from` part), since that is the page the title belongs to. The title is the `# ` line that `htmlToText` starts an HTML page with; plain text has none.
  - `web_read`: Firecrawl's `# ` title on the result's first line and the address under it (the call's `url` when there is none). A heading further down the page isn't taken as the title.
  - Results of the browser tools that show a page (`WebSources.BROWSER_PAGE_TOOLS`; core:browser's `BrowserPages.SHOWS_PAGE` is the same set): the `Page: <title>` and `URL: <address>` lines that open the page block (`SnapshotFormat.header`). They must come right after the untrusted marker, or after the `Event:` lines and the blank line that ends them. This includes a click or Back that went to another page. `browser_read` returns page text with no header, so it never adds a source. A `Page:` line further down, written by the page, doesn't count, and a result with no page, such as a download, adds nothing.
- **Then search results**: the hits of `web_search`, read only as its own blocks. A `Results from <service>:` line comes first, then blocks of `N. <title>`, `   <address>` and `   <snippet>`, numbered from 1, with one blank line between them. Reading stops at the first line that doesn't fit. With `read_pages`, each hit is followed by that page's text, which could imitate more hits, so only the first hit counts. At most 16,000 characters of a result are read. "No results." adds nothing.
- **Left out**: calls that failed (`isError`, which includes an HTTP status of 400 or more), calls that were refused, blocked, proposed or had invalid input, and calls with no result. Also left out are addresses that aren't http(s), addresses whose host isn't written plainly (user info, a missing `//`), since the row shows the host as where the link goes, and pages on this phone or the local network (`LocalNetwork.isLoopback` and `isLocalHost`: localhost, 127/8, 10/8, 192.168/16, `.local`, single-label names and so on).
- **Once per page.** Two addresses are the same page when they have the same host (ignoring `www.`), the same port (a scheme's default port counts as none), the same path (ignoring a trailing `/`) and the same query. Scheme and fragment don't count. The first sighting keeps its place. A later one only fills in a title the first lacked, such as a search result's title for a page later fetched as plain text, or an `https://` address where the first was `http://`.
- **At most 20.** Every page opened is kept before any search result. Titles are cut at 200 characters.
- A tool called through `call_tool` counts as the tool it ran (`DiscoveryTools.unwrap`, as the steps show it).

The rows are worked out with the rest of the transcript, off the main thread, and carried on the reply item. Compose gets the same instances while nothing changes (`InstanceKeeper`).

**When it shows.**

- No sources: no row.
- Only on the turn's reply, the text after its last tool call. Text before a later call is narration and never gets a row. While a turn streams, its text is the live turn rather than a saved reply, so the row appears when the reply is saved. That happens once the run's last step ends with text and no call, so the list doesn't change after it appears.
- 1 to 3 sources: a "Sources" header and every page.
- More than 3: folded to "N sources" with a chevron; a tap opens and closes the list. Whether it's open survives scrolling away and rotation.

**Each page** shows its title (two lines at most, then an ellipsis) over its host. A page without a title shows its address without the scheme, `www.`, query, fragment or trailing `/` (`example.com/docs/intro`). A query can carry data, so it is never shown in the label. At 200% font the rows grow and nothing overlaps. In RTL the row mirrors; the header's "5 sources" is laid out by its words, so the count doesn't jump to the other side.

**TalkBack.** The header is one heading node, "Sources, 3 pages" (a plural). When the list folds, the header is a button that says Expanded or Collapsed, with "Show sources" or "Hide sources" as its action. Each page is one stop and one button, "Open <title>, <host>", or "Open <address>, <host>" for a page without a title.

**Opening a source.** A tap goes through `LinkGuard`, as a link in the reply does (docs/design/taint.md, "Links in replies"), with the same `LinkContext`. A reply with sources was written after the chat read outside content, so a page on a site the user didn't name or set up asks first in the same sheet, and so does any address with a long query. After the check, the page opens in Locus's own browser: `BrowserRoute(standalone = true, url = …)`, the user's own browsing. The chat's agent session isn't used, so the agent's tabs stay as they were, and an address opened this way never counts as one the user named in that chat. The usual rules of the user's own browsing apply there, downloads included: what the user downloads from such a page is saved as in Workspace → Browser (docs/design/browser.md). The browser opens the page as if it had been typed in the address bar (`AddressInput`), once per screen (`BrowserViewModel.openOnce`), so coming back to the screen or rotating it doesn't reload the page. Where the app gives no navigation (previews), the system's link handler opens it.

## Not done

- Chat exports and published pages don't list sources yet.
- Pages a subagent read stay in its own chat; the parent's row lists only the parent turn's calls.
