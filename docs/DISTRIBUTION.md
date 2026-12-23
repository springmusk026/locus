# Distribution

Where Locus is published, and what only the owner can do. Updated 2026-11-05; the Google Play row on 2026-11-27, F-Droid and developer verification on 2026-12-22.

| Channel | State | Details |
|---|---|---|
| GitHub releases | Live. One signed APK per ABI per release. | [RELEASING.md](RELEASING.md) |
| F-Droid | Submitted 2026-11-05 as fdroiddata [MR !55897](https://gitlab.com/fdroid/fdroiddata/-/merge_requests/55897), closed the same day as too new (Quality point 6). F-Droid now asks for 6 months in public, so resubmit on or after 2027-04-30; 0.1.6 reproduces against its release APKs. | [FDROID.md](FDROID.md) |
| IzzyOnDroid | Request text ready. Likely declined under its generative-AI policy; owner's call. | [FDROID.md](FDROID.md#izzyondroid) |
| Google Play | **Closed testing** since 2026-12-08: 0.2.0 approved for the closed track; production access needs 12 testers for 14 days. Built with `-Plocus.store=play` (`:app:bundleRelease`), signed with the owner's upload key, Play App Signing. Testers join through the README's Google Play steps. Updates through Play's in-app updates (`:store:play`, only in this build; [updates](design/updates.md#play-build)). | [research/google-play.md](research/google-play.md), [ROADMAP-HISTORY.md](ROADMAP-HISTORY.md#recommended-next-after-020) |
| Android developer verification | Play's registration of `dev.locus` and the GitHub release key's are both unconfirmed. The global rollout starts in January 2027 ([#770](https://github.com/springmusk026/locus/issues/770)). | [Owner checklist](#owner-checklist-register-the-github-release-key) |

## Android developer verification

Read again on 2026-12-22. Dated sources: [Android Developers Blog, 2026-11-19](https://developer.android.com/blog/posts/android-developer-verification-2027) and the [FAQ](https://developer.android.com/developer-verification/guides/faq), whose entries carry their own dates (given below). These pages show no date: [guides overview](https://developer.android.com/developer-verification/guides), [Play Console guide](https://developer.android.com/developer-verification/guides/google-play-console), [open-source app registration](https://developer.android.com/developer-verification/guides/open-source-app-registration), [limited distribution](https://developer.android.com/developer-verification/guides/limited-distribution), [Play Console Help: register package names](https://support.google.com/googleplay/android-developer/answer/16761053) and [Android Help: advanced flow](https://support.google.com/android/answer/17588095).

### What it is

"Android requires all apps to be registered by verified developers for users to install them on certified Android devices" ([guides](https://developer.android.com/developer-verification/guides)). A developer proves their identity to Google, then registers each package name with its signing keys. It applies to "all certified Android devices running Android 8 (API level 26) or higher" and arrives through Google Play services (FAQ, 2026-11-10). That is every Android version Locus supports. Once the rollout is complete it applies "regardless of your app's download source" (guides).

### Timeline

- **30 September 2026**: live for users in Brazil, Indonesia, Singapore and Thailand, only for installs from seven participating stores. Direct downloads and other stores aren't checked yet (FAQ, 2026-07-15).
- **January 2027**: "Our global rollout will begin in January 2027", with Google Play, Galaxy Store, Honor, Oppo, Xiaomi, Transsion and Vivo. Protections then "gradually expand to all countries to cover all installation sources" on certified devices "over several months" (blog, 2026-11-19).
- **Not published**: a country schedule, or a date for apps installed directly from GitHub. Plan for January.

### What it means for Locus

- **Today**: nothing changes for GitHub installs.
- **Once direct installs are checked, if the release key isn't registered**: "Unregistered apps can only be installed or updated when the advanced flow is enabled or by using ADB so if the advanced flow is disabled updates to unregistered apps will fail" (FAQ, 2026-03-25). That stops GitHub downloads, F-Droid copies carrying our signature, and Locus's own updater.
- **The advanced flow** is a one-time setup by the user: Settings → System → Developer options → "Allow apps from unverified developers", then a 24-hour wait. Each install still shows a warning with **Install anyway** (Android Help).
- **If it's registered**: "No changes for your users" (open-source guide).
- **The Play key and the release key are separate registrations.** Play registers `dev.locus` with the key it signs with. If Google generated that key ([the recommended setup](research/google-play.md#can-locus-upload-its-release-key)), GitHub APKs carry a different one, so the release key has to be added too. Google allows several keys for one package (FAQ, 2026-03-23), but doesn't describe this exact case.
- **The release key covers GitHub, F-Droid and IzzyOnDroid**, as long as they ship Locus's own signed APK ([reproducible builds](FDROID.md#reproducible-builds)). If F-Droid ever signs Locus with its own key, that key needs adding as well.
- **Limited distribution accounts don't fit**: they cover "up to 50 devices" (the limit was 20 before; blog, 2026-11-19).
- **F-Droid's position**: it advises developers against signing up ([open letter, 2026-02-24](https://f-droid.org/en/2026/02/24/open-letter-opposing-developer-verification.html)). Its Inclusion Policy has no rule against registered apps.

### Owner checklist: register the GitHub release key

Do this before January 2027, in the **existing Play Console account**. Don't open an Android Developer Console account: "If you have a Play Console account, use it to complete the verification requirements" (guides).

1. [ ] Open Play Console → **Android developer verification** ([direct link](https://play.google.com/console/u/0/developers/android-developer-verification)). Identity is under Settings → Developer account.
2. [ ] On the **Package names** tab, find `dev.locus`, check that it says **Registered**, and look at its SHA-256 fingerprints. If the release key below is listed, you're done.
3. [ ] If it isn't, open `dev.locus` and choose **Add key**. If `dev.locus` isn't there at all, use **Register package name** first. Give the release key's SHA-256 certificate fingerprint:

   ```
   0F:C4:AB:07:AA:55:22:DF:AB:AC:92:D8:18:FD:5C:F0:75:EA:D9:6D:A4:E2:B4:0A:75:7A:C8:05:41:49:0E:1B
   ```

   The same value without colons: `0fc4ab07aa5522dfabac92d818fd5cf075ead96da4e2b40a757ac80541490e1b`. It was read from the published v0.5.0 APK on 2026-12-22 with `apksigner verify --print-certs locus-v0.5.0-arm64-v8a.apk`. It's public; the keystore and its passwords are never needed in the console.
4. [ ] Expect Google to ask for **proof** (**Upload APK**): its help page lists this for every additional key. It needs a release, so allow time for one. The console shows a snippet that ties the APK to your account:
   1. Copy the snippet into a new file, `app/src/main/assets/adi-registration.properties`, exactly as given, and merge it.
   2. Cut a normal release ([RELEASING.md](RELEASING.md)); the workflow signs it with the release key.
   3. Upload that release's `locus-v<version>-arm64-v8a.apk` in the console. Don't upload the Play bundle or an APK downloaded from Play: they carry the wrong key.
5. [ ] If the console says the key isn't eligible, choose it under the other keys, prove ownership as in step 4 and give a reason: it signs every GitHub release of the same app. Google reviews these requests and can refuse them.
6. [ ] Wait for Google's email, check that the release key is listed for `dev.locus`, then close [#770](https://github.com/springmusk026/locus/issues/770).

Register only `dev.locus`. `dev.locus.debug` is never distributed.

## Google Play: in-app updates

The Play build (`-Plocus.store=play`) includes `:store:play`, Google Play's in-app update library, and no other build does ([updates](design/updates.md#play-build)). What it means for releasing:

- **Build**: `./gradlew :app:bundleRelease -Plocus.store=play -Plocus.privacyUrl=https://…` as before; the module comes in with the property. `gradle/verification-metadata.xml` lists the Play artifacts (app-update, core-common, play-services-basement, play-services-tasks), so the build verifies them like everything else.
- **Testing before a release**: internal app sharing. Install version N from its sharing link, upload N+1 and open its link but don't tap Update, then open Locus: About shows the update, **Update** opens Play's screen, and **Restart to update** installs it. "Internal app sharing" must be on in the Play Store app's settings, and the account must own the app.
- **Priority**: Play only takes `inAppUpdatePriority` from the Play Developer API (`Edits.tracks.releases`), not the Console. Uploading by hand gives every release priority 0, so Locus only asks by itself once an update is 3 days old. To push an urgent fix (priority 4 or 5: Play's full-screen update when no agent task runs), the release has to go through the API.
- **Data safety**: Play's in-app updates are Play's own service on the phone; the Play Store app sends Google the app version and device details it always does. Locus sends nothing to its own servers. Mention it in the Data safety notes; the privacy map says the same. The answers to set in the form are in [play-data-safety.md](play-data-safety.md).
- **The GitHub and F-Droid builds** never include the module; CI checks the GitHub APK has no `com.google.android.play` or `com.google.android.gms` classes, and F-Droid's recipe deletes `store/play` before its scan ([FDROID.md](FDROID.md)).
