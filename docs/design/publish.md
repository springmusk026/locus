# Publish to your own host

Status: designed and built 2026-11-23. Unit-tested; *not yet tried on the phone*. Idea #13 of the [November feature research](../research/feature-opportunities-2026-11.md) (Cursor's shareable canvases and live apps, Amp's shared threads), without any Locus server.

Code:
- `core/integrations/.../SitePublish.kt`: `PublishHost`, `SitePublisher` (deploy and unpublish through the existing integration code).
- `core/integrations/.../Netlify.kt`, `Vercel.kt`, `CloudflareStatic.kt`: the deploy tools' bodies moved into `netlifyDeployFolder`, `vercelDeployFolder` and `CloudflareDeployStatic.deploy`, which the tools and `SitePublisher` both call.
- `core/integrations/.../publish/PublishPage.kt`: escaping, the HTML allowlist, the page template, the counting scrubber and the vault-value guard.
- `core/data/.../publish/PublishedPages.kt`: `PublishService` and the published-pages file.
- `feature/chat`: `ChatPage.kt` (a chat as HTML), `PublishFlow.kt` (`PublishViewModel`, `PublishPolicy`), `PublishSheet.kt` (the sheet), `ShareChat.kt` (the entry in Share chat), `ChatScreen.kt` (wiring).
- `core/markdown/.../artifact/ArtifactCard.kt`: `ArtifactHost.publish` and the card's and full screen's Publish button.

Tests: `PublishPageTest`, `SitePublisherTest` (core/integrations), `PublishedPagesTest` (core/data), `ChatPageTest`, `PublishFlowTest` (feature/chat). Renders: `sheet-publish-destination`, `-destination-update`, `-no-integration`, `-preview`, `-preview-blocked`, `-confirm`, `-publishing`, `-done`, `-error`, `-error-network`, `sheet-share-chat-publish`, `artifact-card-publish`.

## What the user sees

Two ways in, both a tap by the user (not an agent tool):

- **An artifact**: the globe button on an HTML or SVG artifact card, or in its full-screen view (which closes first).
- **A chat**: Share chat → **Web page** → **Publish…**.

The sheet then walks through:

1. **Destination.** The deploy integrations that have a key (Netlify, Cloudflare, Vercel), each with the shape of its address (`locus-….netlify.app`). None set up: "Nowhere to publish yet", and a link to Settings → Integrations. If this chat or artifact was published before on the chosen host: **Update** that page (same address) or **Publish a new page**. For a chat, **Include tool results** (off by default), and a line saying what is never published. Under it, **Published pages**: every page published from this phone, newest first.
2. **Building** (a spinner), then **Preview**: the page in the artifact sandbox, "Sandboxed · no network". If scrubbing removed anything, a caution banner says how many ("2 secrets removed"). If the page would still hold a vault value, a critical banner says it can't be published and **Next** is disabled.
3. **Confirm**: "Public page: anyone with the link can see it", the host, the address (new or the one being updated), what is published, and the size. **Publish**. In a locked chat Android's own prompt asks first, every time.
4. **Publishing** (a spinner), then **Done**: the address, **Copy link**, **Share**, **Open**, and "a new address can take a minute to start answering". Or **Couldn't publish**: the host's message (with "Open Integrations" when it names that page) or a generic one, and **Try again** back to Confirm. While it publishes the sheet stays open. The deploy runs in the app, not in the screen, so it goes on when the user leaves Locus; if Android closes Locus meanwhile, the page stays listed as not finished. Netlify and Vercel may take the files and still be processing them: Locus looks up to 15 times, 2 seconds apart (a look takes at most 10 seconds), then says **Almost there**, and the page reads "not finished" until Locus, which looks again each time the sheet opens, finds it online. The list has the deploy before the first look, so this also goes on after Android closed Locus. A deploy that's gone from the host counts as failed.

A published page opens a small sheet: its address, Copy, Share, Open, **Unpublish** (asks first, critical) and **Remove from list** (only forgets it here). A page is listed from the moment its site is made; until its publish ends (also while it still runs, or when Locus was closed during it) it reads "not finished" and its sheet says that it may or may not be online. Try again, or publishing the same thing again, finishes it on the same site instead of making another. If unpublishing fails, the sheet says how to remove it on the provider's site.

## Decisions

- **A user action, not a tool.** No tool is added, changed or removed, and no chat's prompt changes, so every chat's cached prefix holds. The agent can already deploy a folder with the deploy tools (with approval); publishing is the user's own choice about their own content, made in the UI.
- **No Locus server, no telemetry.** The page goes straight from the phone to the user's own account, with the key already in the vault, through the same Ktor client.
- **Reuse, not a copy.** The three deploy tools' bodies were moved into functions (`netlifyDeployFolder`, `vercelDeployFolder`, `CloudflareDeployStatic.deploy`); the tools call them and format the same text as before (their tests are unchanged), and `SitePublisher` calls them too. Files are collected by the same `collectSiteFiles`, with its limits and symlink checks, from a fresh folder under `cache/publish/`.
- **Each page gets its own site.** `locus-<title>-<6 random>`: readable, never an existing site of the user's, and valid on all three hosts. So unpublishing can delete the whole site, Worker or project without touching anything else.
  - **Netlify**: a production deploy (not a draft) to a new site, created by name (`POST /sites`), `https://NAME.netlify.app`. Unpublish: `DELETE /sites/{id}`.
  - **Cloudflare**: a static-assets Worker tagged `locus-static`, `https://NAME.SUBDOMAIN.workers.dev`. Unpublish: `DELETE /accounts/{account}/workers/scripts/{name}`, only for a Worker that still carries the tag (otherwise Locus refuses and says how to remove it by hand).
  - **Vercel**: a production deployment with `framework: null` of a new project, and the URL is the project's production domain from `GET /v9/projects/{name}/domains?production=true` (the `*.vercel.app` one). Vercel's default Standard Protection "protects all domains except production domains" ([deployment protection](https://vercel.com/docs/deployment-protection), read 2026-11-23), so the generated deployment URL would ask visitors to sign in to Vercel; the production domain doesn't. Unpublish: `DELETE /v9/projects/{idOrName}` ([delete a project](https://vercel.com/docs/rest-api/projects/delete-a-project): 204). If Vercel hasn't assigned a domain yet, Done says to look in the Vercel dashboard; Locus never makes up an address. If Android closes Locus while a new page is still building, the page is found online later but has no address in the list until it's published again.
  - A site already gone (404) counts as unpublished.
  - A Netlify deploy that ends in the state `error` is a failed publish, with Netlify's reason; the `netlify_deploy` tool reports it as an error too. Only `ready` is done: any other state is still processing (`PublishedSite.pending`, the deploy's id, kept with the page).
  - **Vercel's states.** Vercel answers as soon as it has made the deployment, and builds it afterwards, so Locus looks at `GET /v13/deployments/{id}` ([get a deployment by ID or URL](https://vercel.com/docs/rest-api/deployments/get-a-deployment-by-id-or-url), read 2026-12-26). `readyState` is one of `BLOCKED`, `BUILDING`, `CANCELED`, `ERROR`, `INITIALIZING`, `QUEUED`, `READY`. The page says: "`READY` shows that the build is ready. `READY` does not show that production serves the deployment. A new production deployment starts to serve production traffic when `readySubstate` changes to `PROMOTED`." So `READY` is done unless `readySubstate` is `STAGED` ("production does not serve the deployment"). `ERROR`, `CANCELED` and `BLOCKED` are a failed publish, with `errorMessage`, else `readyStateReason` (the page doesn't say what `BLOCKED` means; its `seatBlock` codes are about someone's missing access, which waiting doesn't solve). A 404 ("The deployment was not found") counts as failed too; any other failed look says nothing. The rest is still processing. The agent's `vercel_deploy` tool doesn't wait: it says that the build goes on.
  - The page is listed before the first request that may make its site or project: with files Vercel has already, that's the first one. When Vercel refuses it, or a file can't be uploaded for it, nothing was made and the page goes from the list; without an answer it stays.
- **Update** deploys to the recorded site again (Netlify by ID, Cloudflare and Vercel by name); the address stays.
- **The list is a small file**, `files/published-pages.json` (host, site, URL, title, kind, source key, when, whether its publish is unfinished, and the deploy its host was still processing), not Room and not the settings: no schema to migrate. At most 200 entries; an unreadable file counts as empty. It holds no secrets.

## The chat page

`ChatPage.build` turns the rows the chat shows (the active branch) into one `index.html`:

- **AI marks**: each part a model wrote is marked for machines, and a line under the title says which parts those are ([AI marks](ai-marks.md)).
- **Who said what**: "You" and "Locus" turns, the chat's title, its date and "Published from Locus". The words come from string resources, so the page is in the app's language (`lang` is set to it).
- **Steps** are one line each (the chat's own labels, `ChatExport.stepLabel`, which already blanks `password=…`-style arguments), in a muted list. With **Include tool results**, each step is a `<details>` with its result (scrubbed, escaped, cut at 4,000 characters) and any pictures it showed.
- **Never on the page**: reasoning, the system prompt, memory (a `memory_*` step reads "Used memory", without what was searched or saved, and its result says "Memory isn't published." even with tool results on), helper transcripts, receipts, provider drafts, and branch controls.
- **Pictures**: images the user attached (and, with tool results, images a tool showed) go in as `data:` URLs, PNG, JPEG, GIF or WebP up to 3 MB each. A picture in a model's own reply that is larger goes on as a scaled copy, or by name ([reply-pictures.md](reply-pictures.md)). Other attachments are listed by name.
- **Design**: neutral system fonts, greys and one link colour; light and dark through `prefers-color-scheme`; readable at phone width; no script that runs (the one script element is JSON-LD, a data block).

### Escaping and sanitising (in this order)

1. **Scrub first**: every piece of text (the title, messages, step labels, results, file names) goes through `PublishPage.Scrubber`: `SecretScrubber` with the vault's values (and their parts) and its key patterns, plus private key blocks, JWTs, AWS key IDs and `sk-`/`pk-`/`rk-` keys. Each replacement counts.
2. **Plain text is escaped** (`& < > " '`).
3. **Markdown** (the user's and the replies' text) is rendered with org.jetbrains:markdown's GFM flavour (already in the app through the chat's Markdown renderer), with its raw-HTML providers replaced so HTML blocks and inline tags are **escaped**: `<script>` in a reply shows as text, as it does in the chat. The result then goes through a jsoup allowlist (`Safelist.relaxed()` plus `del`, `s`, `hr`): no scripts, styles, frames, forms or event handlers; links keep only http, https and mailto, with `rel="nofollow noopener noreferrer"`; an `<img>` whose source isn't a `data:image/` URL becomes its alt text, so the page never fetches from elsewhere.
4. **The page's own CSP**: `default-src 'none'; img-src data:; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'`, plus `referrer no-referrer` and `robots noindex`. Even if something slipped through step 3, a browser would run no script and load nothing.

## The artifact page

The artifact's HTML goes as it is (it is the user's page, and may load its libraries from a CDN, which the published page is free to do). A fragment or an SVG gets the smallest wrapper that makes it a document: doctype, charset, viewport and title; an SVG is centred. One that a reply wrote also gets machine-readable [AI marks](ai-marks.md) in its head. Its text is scrubbed like a chat's (so a key inside its script becomes `[secret]`, and the preview says so).

## Scrub and block rules

- **Removed**: whatever step 1 above finds. The Preview says "N secrets removed" and that they were replaced with `[secret]`.
- **Blocked**: after building, `PublishPage.leaksVaultValue` looks for every vault value (and its parts, as `SecretScrubber.candidates` lists them) in the finished `index.html`, as it is, HTML-escaped and URL-encoded. Any hit blocks the page: Next and Publish do nothing, and the Preview says why. This is defence in depth: scrubbing should already have removed it.
- **Checked again at upload**: `SitePublisher.publish` takes the vault's values and collects the folder through `collectSiteFiles`, so the deploy tools' secret guard ([Cloudflare deploy, "Secret guard"](cloudflare-deploy.md#secret-guard-462)) runs on the built files right before sending: a vault value (the same `PublishPage.vaultNeedles`) or a key shape stops the publish with the file named. When the saved keys can't be read, no page is built and nothing is uploaded: the sheet says so, names Settings → About & privacy → Diagnostics, where saved keys can be reset, and Try again goes back a step (`KeysClosedException`).
- Pictures are bytes, not text, and aren't scanned. The Preview shows them.

## The preview

The page is shown through `createArtifactWebView`, the artifact sandbox ([artifacts](artifacts.md)): its own WebView profile, no storage, no bridges, a CSP with no network, and every request except the page's own two in-memory documents answered 403. It takes the single live-preview slot while it shows. Screenshot tests have no WebView and show the page's source instead.

## Locked chats

Opening a locked chat already needs authentication ([app lock](app-lock.md)). Publishing is an outward action on top: from a locked chat (and, as for every lock decision, only where the phone has a screen lock), **Publish** asks Android's prompt again right before the upload, every time (`PublishPolicy.needsUnlock`; until the lock's settings are read it asks too). A cancelled prompt publishes nothing.

## Taint

Published content is the user's own choice, so publishing has no taint implications and nothing published is read back into any chat. Tool results stay opt-in, off by default, because they hold what tools read, which may include other people's content.

## Share one reply

A reply's More menu has Share as Markdown and Share as image (both greyed for a blank reply). They are on every reply that has the menu, an imported agent's too.

- **Markdown.** The stored reply, scrubbed as Share chat scrubs (`ChatExport.redactTokens` with the vault's scrubber, `ShareCopies.forSharing`: the vault's values and every `SecretScrubber` pattern, as `[redacted]`) and trimmed, goes under a first line that says an AI wrote it to the system chooser as `text/markdown`, with a `text/plain` alternate so apps that only take plain text are listed. Nothing is sent until the user picks an app. Text the vault already scrubbed stays scrubbed.
- **Image.** A sheet previews a card: the reply, scrubbed the same way, drawn by the chat's own Markdown renderer, typography and colours, on the theme's opaque background, then a hairline and a "Written by AI, shared from Locus" footer ([ai-marks](ai-marks.md#exports)). The preview is recorded into a graphics layer as it draws, and Share writes that layer as a PNG.
- **Skipped images.** The picture never fetches anything: an image in the reply (`![](…)` or `<img>`, remote, data or file) becomes an italic "Image not included" line, with the alt text when there is one. Images inside code fences are left as written.
- **Still picture.** Code wraps instead of scrolling and has no copy button. Tables fill the card's width with tighter cells that wrap rather than end in "…". Mermaid and artifact fences show their source, since a web view can't be captured. Maths is typeset as in the chat.
- **Limits.** A reply over 12,000 characters is not composed. A card taller than 8,192 px, or over 16 million pixels (a wide tablet sheet), is dropped once laid out, and the state is kept so it doesn't flicker. Either way the sheet says so and its action becomes Share as Markdown. If the picture can't be made (out of memory, a write error) the sheet stays open, says so, and offers Share as Markdown too.
- **Files.** The PNG goes to `cache/exports` as "Locus reply yyyy-MM-dd HHmmss.png" and is shared through the exports FileProvider. A chat's copies go in a subfolder named by its id (`cache/exports/<chat id>/`; the folder itself where the chat isn't known). Files there older than an hour are deleted whenever one is written and when Locus starts. Deleting a chat deletes its copies older than two minutes; a share target may still be reading a younger one, so a second pass deletes those a few seconds after they turn two minutes old (#747). Other chats' copies stay. The whole folder is emptied when Locus locks (`ShareCopies`, shared with Share chat and Share full text; #713).

## Not done

- A page per artifact from a sent `.html` file publishes only that file, not files it links to next to it in the workspace.
- Cloudflare Pages and other hosts (GitHub Pages, S3) aren't offered; the agent's tools still deploy anywhere they support.
- No custom domains or password protection; set those up on the host.

## Phone checklist

1. No deploy integration: Share chat → Publish… says "Nowhere to publish yet" and the link opens Settings → Integrations.
2. With a Netlify token: publish a chat; the Preview shows the page in light and dark (follow the phone's theme); Done's address opens in the browser and shows the same page; the page's source has no `<script>` other than the `application/ld+json` block.
3. Paste a saved key into a message, publish: the Preview says "1 secret removed" and the page shows `[secret]`.
4. Publish again: Update keeps the address; the page changes.
5. Unpublish: the address stops answering; the site is gone from the Netlify dashboard.
6. Repeat 2 and 5 with Cloudflare (workers.dev) and Vercel (the `*.vercel.app` production domain opens without a Vercel sign-in).
7. An HTML artifact with a chart: the globe button publishes it; the full-screen view's button closes it first.
8. Lock the chat, publish: Android's prompt asks before the upload; cancel publishes nothing.
