# Cloudflare static deploy: design

Status: researched and built 2026-10-31. The code is in `core/agent/.../integrations/CloudflareStatic.kt` and the mock tests are in `DevPlatformTest`. It has not been tried against the live API yet.

## Why
A user asked the agent to put a built React site (`dist/`) on Cloudflare. The account had no Pages projects, and `cloudflare_pages_deploy` can only rebuild a Git-connected project. So the agent tried things in this order:

1. Netlify, which the reviewer blocked.
2. `wrangler` in proot, which failed.
3. The dashboard in the browser.
4. Digging up undocumented upload endpoints.
5. Asking the user to paste their API token into the chat.

That last step breaks a core rule: secrets never reach the model. Locus needs one tool that uploads a folder, and the agent needs to know never to ask for a token.

## Research (sources read 2026-10-31)

### Workers static assets: Direct Upload (documented)
Guide: https://developers.cloudflare.com/workers/static-assets/direct-upload/

**1. Upload session.** `POST /accounts/{account_id}/workers/scripts/{script_name}/assets-upload-session`
- Body: `{"manifest": {"/path": {"hash", "size"}}}`.
- Response: `result.jwt` (the upload token) and `result.buckets` (an array of arrays of the hashes Cloudflare still needs).
- The guide: "If all assets have been previously uploaded, `buckets` will be empty, and `jwt` will contain a completion token." The JWT is valid for one hour.
- API ref: https://developers.cloudflare.com/api/resources/workers/subresources/scripts/subresources/assets/subresources/upload/methods/create/

**2. Bucket upload.** `POST /accounts/{account_id}/workers/assets/upload?base64=true`
- `Authorization: Bearer <upload JWT>`, not the API token.
- The body is `multipart/form-data`, with one field per hash whose value is the base64 of the file.
- The guide: "The provided `Content-Type` header of each file part will be attached when eventually serving the file"; `application/null` sends none.
- When every file is in, the response is 201 with `result.jwt`, the completion token (valid one hour).
- API ref: https://developers.cloudflare.com/api/resources/workers/subresources/assets/subresources/upload/methods/create/

**3. Script upload.** `PUT /accounts/{account_id}/workers/scripts/{script_name}`
- Multipart, with a `metadata` part: `{"main_module", "compatibility_date", "assets": {"jwt": <completion>, "config": {...}}}`.
- `assets.config.not_found_handling` is `none`, `404-page` or `single-page-application`.
- A module is required. https://developers.cloudflare.com/workers/configuration/multipart-upload-metadata/ says: "At a minimum, the `main_module` key is required." The API ref says: "At least one module must be present."
- Metadata accepts `tags` (script uploads only).
- API ref: https://developers.cloudflare.com/api/resources/workers/subresources/scripts/methods/update/

**Hash.** The guide's programmatic example:

```js
createHash("sha256").update(fileContent.toString("base64") + extension).digest("hex").slice(0, 32)
```

- `extension` has no dot. The guide calls it "a 32 hexadecimal character hash of the file".
- Wrangler uses BLAKE3 over the same input (`packages/deploy-helpers/src/deploy/helpers/hash.ts`; that is wrangler source, not docs). So the server evidently treats the hash as an opaque content key. That is inference, not documented.
- We use the documented SHA-256 recipe: it is in `java.security.MessageDigest`, so no new dependency.

**Limits.** From https://developers.cloudflare.com/workers/platform/limits/:
- 20,000 files per version on Free and 100,000 on Paid.
- 25 MiB per file.
- No documented per-request bucket size. Cloudflare picks the buckets; a wrangler comment says up to about 50 MiB.

**workers.dev.**
- Account subdomain: `GET /accounts/{id}/workers/subdomain` returns `result.subdomain`. API ref: https://developers.cloudflare.com/api/resources/workers/subresources/subdomains/methods/get/
- Per-script route: `POST /accounts/{id}/workers/scripts/{name}/subdomain` with `{"enabled": true, "previews_enabled": false}`. API ref: https://developers.cloudflare.com/api/resources/workers/subresources/scripts/subresources/subdomain/methods/create/
- URL: `<worker>.<subdomain>.workers.dev`. Names are at most 63 characters, alphanumerics and dashes, not starting or ending with a dash. https://developers.cloudflare.com/workers/configuration/routing/workers-dev/

**Existing scripts.** `GET /accounts/{id}/workers/scripts` lists `id`, `has_assets`, `has_modules`, `handlers` and `tags`. API ref: https://developers.cloudflare.com/api/resources/workers/subresources/scripts/methods/list/

**Permission.** Account → **Workers Scripts → Edit** (shown as "Workers Scripts Write" in the API ref). It covers the session, the script PUT and both subdomain calls. The bucket upload uses the session JWT.

### Pages Direct Upload
- The guide (https://developers.cloudflare.com/pages/get-started/direct-upload/) covers only wrangler and drag-and-drop.
- The API reference now lists the endpoints:
  - `GET .../pages/projects/{name}/upload-token`
  - `POST /pages/assets/check-missing`
  - `POST /pages/assets/upload`
  - `POST /pages/assets/upsert-hashes`
  - the `manifest` field of `POST .../pages/projects/{name}/deployments`
- It does **not** document the hash those calls expect. Wrangler uses BLAKE3, which would need a new dependency on Android.

## Decision
- Build on **Workers static assets**. It is the flow Cloudflare documents end to end, hash included, and it is the platform Cloudflare recommends for new static sites.
- Leave Pages Direct Upload out, and say so in `cloudflare_pages_deploy`'s description.

## Tool: `cloudflare_deploy_static(path, name, spa?)`

**Files.**
- `collectSiteFiles` (shared with Vercel and Netlify) walks the folder inside the workspace and skips `.git`, `node_modules` and `.wrangler`.
- It runs the secret guard below before anything is sent.
- Up to 20,000 files and 500 MB in total; each file up to 25 MiB. A clear error names the offending file.
- With `spa`, the folder must have an `index.html` at the top.

**Account and existing Worker.**
- The account comes from the vault value or the token's single account, as for Pages.
- If a Worker with that name exists and has code (`has_modules` or `handlers`) without our tag `locus-static`, the tool refuses, because replacing it would delete that code.

**Upload.**
- Session, then only the requested buckets, then the script PUT with the completion JWT.
- The Worker gets `tags: ["locus-static"]`, an `ASSETS` binding and a tiny module. Files are served before the module runs, so it answers only unmatched requests and serves the site's `404.html` with status 404.
- `spa` sets `not_found_handling: single-page-application`, so navigations to unknown paths get `index.html`. Without it the setting is `404-page`.

**Publishing.**
- Reads the account's workers.dev subdomain and enables the route.
- Returns `https://<name>.<subdomain>.workers.dev` and how many files were uploaded.
- If the account has never set up a workers.dev subdomain, the tool stops and asks the user to open Workers & Pages once. Creating one would claim an account-wide name for them.

**Policy.**
- NETWORK risk, default Ask.
- `mustConfirm` always: it publishes publicly.
- Not an observation, so read-only and background runs refuse it.

**Secrets.**
- The token is used only in Authorization headers. Error text has it scrubbed and the result never contains it.
- The system prompt now tells the agent never to ask for keys in the chat and to name the missing setting instead. It only reaches new chats, because the prompt is frozen per conversation.

## Secret guard (#462)

`collectSiteFiles` serves every tool that uploads a workspace folder (`netlify_deploy`, `vercel_deploy`, `cloudflare_deploy_static`, `supabase_function_deploy`) and Publish ([publish](publish.md)). Before it returns, `SiteSafety` refuses the whole folder, so nothing is sent, when:

- **The folder is the workspace itself** (or, in a project chat, the project's folder), as `.`, `/workspace` or `site/..`. It holds notes, keys and other projects; the agent is told to deploy `dist` or `public`.
- **A file is named like credentials** (any case): `.env` and `.env.*`, `.npmrc`, `.netrc`/`_netrc`, `.pypirc`, `.git-credentials`, `credentials.json`, `id_rsa`/`id_dsa`/`id_ecdsa`/`id_ed25519`, and `*.pem`, `*.key`, `*.p12`, `*.pfx`, `*.jks`, `*.keystore`, `*.kdbx`. The `id_*.pub` halves are refused too: not secret, but never site content, they sit next to the private key, and a public key names its owner (GitHub lists every user's keys). Other `*.pub` files are left alone. `.env.example` is refused as well: a site never needs it, and copies often hold real values.
- **A text file holds a key.** Files up to 2 MB without a NUL byte are read; bigger ones (video, huge bundles) and binaries are not. A hit is either a vault value (`PublishPage.vaultNeedles`, the same list Publish blocks on: each value and its parts, as is, HTML-escaped and URL-encoded) or a key shape from `SecretScrubber.TOKEN_SHAPES`, narrowed for whole files:
  - Google API keys (`AIza…`) don't count: Maps and Firebase keys are browser keys, made to ship in a page. One the user saved is still caught as a vault value.
  - A JWT counts only when its payload says `"role":"service_role"`: Supabase's anon key is a JWT a site is meant to carry; its service-role key bypasses row-level security.
  - `sk-…`, `pk-…`/`rk-…`, `xapp-…` and Telegram's `<digits>:<text>` count only when the match has upper case, lower case and a digit, as generated keys do. In minified code they also match CSS class names (SpinKit's `sk-three-bounce`) and `12345678:some_identifier`.
  - The rest (GitHub, GitLab, Slack, Groq, Hugging Face, Google OAuth tokens, AWS key IDs, private key blocks) have prefixes specific enough to use as they are.

The error names the file (and, for content, the line) and says what to do: move the file out or deploy only the build output, and keep keys in the host's environment variables. It never quotes the value.

## Fix: "No such module: locus-static.js" (2026-11-02)

**What the user saw.** On the phone, the script PUT failed with `400 (10021: Uncaught Error: No such module: locus-static.js)`.

**Cause.** Ktor's `formData` (ktor-client-core 3.6.1) wrote a malformed Content-Disposition for our parts:
- `formData` in `formDsl.kt` starts each part's headers with `Content-Disposition: form-data; name="<key>"`, then `appendAll`s the caller's headers.
- `MultiPartFormDataContent.rawParts` in `FormDataContent.kt` writes each header once as `"$key: ${values.joinToString("; ")}"`.
- We passed a full `form-data; name="…"; filename="…"` as the extra header, so the module part went out as `Content-Disposition: form-data; name="locus-static.js"; form-data; name="locus-static.js"; filename="locus-static.js"`.

Cloudflare read the metadata part, which was well formed, and so looked for `main_module`. It found no part by that name. The asset buckets and Supabase's function deploy had the same pattern.

**Fix.** `filePartHeaders(filename, contentType)` in `SiteFiles.kt` passes only `filename="…"`, as Ktor's upload docs do. The parts now match wrangler at workers-sdk `199efb66`:
- **Module part:** `formData.set(module.name, new File([module.content], module.name, { type: "application/javascript+module" }))`. Source: `packages/deploy-helpers/src/deploy/helpers/create-worker-upload-form.ts`, near the end of `createWorkerUploadForm`. It sends `Content-Disposition: form-data; name="locus-static.js"; filename="locus-static.js"` and `Content-Type: application/javascript+module`.
- **Metadata:** `formData.set("metadata", JSON.stringify(metadata))`, with `main_module: main.name`.
- **Asset bucket:** `payload.append(hash, new File([base64], hash, { type }), hash)`. Source: `packages/deploy-helpers/src/deploy/helpers/assets.ts`.

`DevPlatformTest` parses the exact bytes and checks that every part has one well-formed disposition. It also pins Ktor's joining behaviour.

**Kept as is:**
- **The module.** The metadata doc says "At a minimum, the `main_module` key is required", and the direct-upload guide's example uploads a module with an `ASSETS` binding. Wrangler has a second path: when there is no user Worker, it sends only `metadata` with `assets` and `compatibility_date` and no module (the "static assets upload only" short circuit in `createWorkerUploadForm`). That is the fallback if the module path still fails live.
- **`compatibility_date`** stays `2026-10-01`, a past date. Wrangler sends the configured date, and the guide's example uses today's date.

**Pages (the user's point 2).** Cloudflare's Pages docs document Direct Upload only through wrangler and drag-and-drop (https://developers.cloudflare.com/pages/get-started/direct-upload/). Their Pages overview says: "Start new projects with Workers." So Pages Direct Upload stays out. When creating a deployment fails with not-found or another non-permission error, `cloudflare_pages_deploy` now adds a pointer to `cloudflare_deploy_static`.

**wrangler in Linux (point 3).** Locus's Linux is Alpine (musl). wrangler needs workerd, which is built for glibc. `project_info` now says so for projects with a `wrangler.toml` or `wrangler.json(c)` and names `cloudflare_deploy_static`.

## Not verified against the live API
- That an upload works end to end with a real token.
- Whether a GET of the subdomain on an account without one returns 404. That error isn't documented; any other error is reported as is.
- How the stub module behaves with `404-page` and `single-page-application` on the live runtime.
- Whether the server accepts our SHA-256 hashes alongside wrangler's BLAKE3 ones for the same Worker. A mismatch would only cost a re-upload.
- Whether intermediate bucket uploads return a JWT. We keep the last one returned, as the guide's code and wrangler do.
