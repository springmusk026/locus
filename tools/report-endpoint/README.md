# Report endpoint

Where Locus's **Report** on a reply sends, in builds made with `-Plocus.reportUrl=https://…`
(the Google Play build; docs/design/report-reply.md). Google Play's AI-Generated Content policy asks
for in-app reporting of offensive AI output to the developer; Locus has no server of its own, so this
is the smallest one that does the job.

`report.php` is one file with no dependencies. It:

- accepts only `POST` with `Content-Type: application/json`, at most 64 KB;
- accepts only the fields the app sends (`v`, `reason`, `note`, `reply`, `prompt`, `model`,
  `app_version`), each within the app's own limits, and refuses anything else;
- appends each report as one JSON line, with the time it arrived, to a file **outside the web root**;
- allows 20 reports per client per hour. The client is a SHA-256 of its address with a random salt
  that changes every hour; the salt and counts are deleted after two hours. **No IP address is
  stored**, and nothing in the log identifies who sent a report;
- stops accepting (HTTP 507) once the log reaches 50 MB, so a flood can't fill the disk;
- sends no CORS headers: only the app posts to it.

## Hosting

Any host with PHP 7.4 or later and HTTPS (the app refuses a plain `http://` address at build time).

1. Pick two folders outside the web root, writable by PHP, and set `REPORTS_FILE` and `STATE_DIR`
   at the top of `report.php`. The defaults put them in `locus-reports/` two levels above the script.
2. Upload `report.php` into the web root, for example as `https://reports.example.org/report.php`.
3. Check it: `curl -i -X POST -H 'Content-Type: application/json' --data '{"v":1,"reason":"other","reply":"test","model":"test","app_version":"0"}' https://reports.example.org/report.php`
   answers `200` and adds a line to the log.
4. Build the Play bundle with that address (docs/RELEASING.md and docs/research/google-play.md §10):

   ```
   ./gradlew :app:bundleRelease -Plocus.store=play \
     -Plocus.reportUrl=https://reports.example.org/report.php \
     -Plocus.privacyUrl=https://example.org/locus/privacy
   ```

## Reading reports

`reports.jsonl` has one report per line. `jq -r '[.received, .reason, .model] | @tsv' reports.jsonl`
lists them. Use what they show to improve Locus's defaults and documentation (Play asks developers to
"utilize user reports to inform content filtering and moderation"). Delete reports you've dealt with;
the privacy policy should say how long you keep them.
