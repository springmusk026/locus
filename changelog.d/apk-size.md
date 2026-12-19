### Changed
- **Which APK to download.** The release notes and the README now say plainly that `arm64-v8a` is for almost every phone and tablet and `x86_64` only for emulators and Intel or AMD Chromebooks, since many downloads were the wrong one.
- **Smaller APK.** The arm64-v8a APK drops a duplicate on-device-model CPU library that compiled to the same code as another one, saving about 0.37 MB; no known phone loses speed. Releases now stop if the arm64-v8a APK grows past 28 MiB, below IzzyOnDroid's limit, and `tools/apk_size.py` shows what takes the space.
