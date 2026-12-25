### Changed
- **Load models when the address is ready.** In Settings → Models, the model list loads by itself while the address is on the provider's own server. For a new address, or a plain `http://` one on the internet, tap **Load models** once it's finished. In English, Spanish, Portuguese and Chinese. Not yet tried on a phone.
- **The same warning for unencrypted addresses everywhere.** Settings, setup and the Library show one note under a plain `http://` address on the internet. Your phone and home network show none.
- **SSH machines show the host key for the host and port in the form.** Change either and tap **Check host key** again before you trust and save.
- **A task's ntfy token goes with its server.** Move the topic to another server and the task asks for that server's token.
### Fixed
- **Saving while your saved keys can't be opened** no longer closes the app or saves only part of a provider, a machine, the default proxy, a task or an integration. The form stays open with what you typed and says why at the top, and so does removing Telegram, Email, Gotify, Matrix or a webhook.
- **Replacing a saved login asks first.** Locus keeps one login per site; the editor names the one it would replace.
- **Saved logins has Retry** when the saved keys can't be opened, loads by itself once they can, and says when a login couldn't be deleted.
- **Extra headers, proxy and request fields you're editing stay when the phone turns.**
- **On-device models shows the right Default** after you change it on a model's page.
- **Smaller fixes:** download progress is read out as progress, a failed Linux install says why in your language during setup, and a model list that fails without a reason says what to check.
