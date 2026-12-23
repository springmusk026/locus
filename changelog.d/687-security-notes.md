### Security
- **ntfy needs `https://`, except on your own network.** Topics on this phone or your home network still work with `http://`; for any other server Locus now asks for the `https://` address, in Settings, in setup and in a task's trigger. If you saved an `http://` topic on a public server, save it again with `https://`: until then Locus sends nothing there and says why. (#687)
- **Telegram setup no longer picks a chat for you.** Find my chat lists everyone who messaged the bot, and you tap yours. A chat you linked earlier stays linked. (#687)
- **Other apps can read `.git` and `.locus` folders in the workspace, but not change them.** Everything else in the workspace works in file managers as before. (#687)
- **Voice mode starts only from Locus itself:** the app, the Voice shortcut and the Talk to Locus tile. Not yet tried on a phone. (#687)
