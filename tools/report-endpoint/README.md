# Report endpoint

Where Locus's **Report** on a reply sends, in builds made with `-Plocus.reportUrl=https://…`
(the Google Play build; docs/design/report-reply.md). Google Play's AI-Generated Content policy asks
for in-app reporting of offensive AI output to the developer; Locus has no server of its own, so this
is the smallest one that does the job.

`report.php` is one file with no dependencies. It:

- accepts only `POST` with `Content-Type: application/json`, at most 64 KB;
- accepts only the fields the app sends (`v`, `reason`, `note`, `reply`, `prompt`, `model`,
  `app_version`), each within the app's own limits, and refuses anything else;
- appends each report as one JSON line, with the time it arrived, to a dated file
  (`reports-YYYY-MM-DD.jsonl`) in a directory **outside the web root**. It refuses to run (HTTP 500)
  until `REPORTS_DIR` is set, or when that directory is inside `DOCUMENT_ROOT` or not writable;
- allows 20 reports per client per hour, and 200 from everyone per hour. A client is an IPv4 address,
  or an IPv6 address's /64 (one subscriber's block, so rotating addresses within it doesn't help).
  The count is read and written under one exclusive file lock, so parallel requests can't slip past it;
- keeps the newest days of reports up to 200 MB and deletes the oldest days beyond that, so a flood
  can't fill the disk and real reports are never refused for space;
- sends no CORS headers: only the app posts to it. Errors are never shown to the client.

## What is kept

- **Reports:** only the fields above and the arrival time. No address, no headers.
- **Rate-limit state:** one small file per hour holding a random salt and, per client, a count keyed
  by a truncated SHA-256 of salt + address. **No IP address is stored, but this is not anonymous
  while it exists:** someone who can read the server's disk can hash candidate addresses with the
  salt and test whether one of them sent a report that hour. Every request deletes state older than
  two hours. On a quiet endpoint no request may come to do that, so also add a cron line, for example
  `17 * * * * find /path/to/locus-reports/state -name 'rate-*.json' -mmin +120 -delete`.

## Hosting

Any host with PHP 7.4 or later (mbstring optional) and HTTPS (the app refuses a plain `http://` address at build time).

1. Pick a directory outside the web root, writable by PHP, and set `REPORTS_DIR` at the top of
   `report.php` to its absolute path. There is no default.
   Behind a reverse proxy or CDN, list its addresses in `TRUSTED_PROXIES` so the client is read from
   `X-Forwarded-For` for requests that came through it; leave it empty otherwise (the default), since
   anyone can send that header.
2. Upload `report.php` into the web root, for example as `https://reports.example.org/report.php`.
3. Check it: `curl -i -X POST -H 'Content-Type: application/json' --data '{"v":1,"reason":"other","reply":"test","model":"test","app_version":"0"}' https://reports.example.org/report.php`
   answers `200` and adds a line to today's file.
4. Build the Play bundle with that address (docs/RELEASING.md and docs/research/google-play.md §10):

   ```
   ./gradlew :app:bundleRelease -Plocus.store=play \
     -Plocus.reportUrl=https://reports.example.org/report.php \
     -Plocus.privacyUrl=https://example.org/locus/privacy
   ```

## Reading reports

Each `reports-YYYY-MM-DD.jsonl` has one report per line. `jq -r '[.received, .reason, .model] | @tsv' reports-*.jsonl`
lists them. Use what they show to improve Locus's defaults and documentation (Play asks developers to
"utilize user reports to inform content filtering and moderation"). Delete reports you've dealt with;
the privacy policy should say how long you keep them.
