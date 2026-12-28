# Where Locus starts

Locus starts on home. Settings → Appearance → Start in the last chat (`AppearanceSettings.startInLastChat`, off by
default, #778) starts it in the chat that was open last instead, with home under it, so Back goes home.

## When

`startScreens` (app, `LastChat.kt`) makes the first back stack. It is only used for a new one: after a rotation, the lock
screen or a stopped process, the saved back stack comes back as it was.

| Locus is opened by | Starts on |
|---|---|
| Its icon, or Recents after it was closed | the last chat when the setting is on, else home |
| A share, selected text, a shortcut, a widget, the tile, the assist gesture, a chat's notification | home, then what it opens over it |
| A notification without a chat (Needs you, backups, Linux setup, Telegram) | home, where Needs you is |
| The restart after a restore | home |
| Any of these while setup isn't done | setup |

The icon is recognised by the launcher's own intent (`ACTION_MAIN`, `CATEGORY_LAUNCHER`; `AppIntents.fromIcon`). Locus's
notifications use the same launch intent, so one without a chat is marked (`OpenChatLink.markHome`). A new notification
without a chat needs that mark too. Something else opened while the lock screen is still in front wins over the icon.

## Which chat

- The chat nearest the top of the back stack, remembered as it opens, or as the setting is turned on.
- A coding agent's chat counts like any other. Temporary, helper and locked chats aren't remembered: the one before them stays.
- Checked again at the start. If the chat was deleted or locked since, Locus starts on home. It doesn't ask for a locked
  chat's unlock by itself.
- With Lock Locus on, the lock screen comes first as always; nothing of the chat is drawn before the unlock
  ([app-lock.md](app-lock.md)).

Only the chat's id is kept, in a preferences file of its own (`last_chat`), and only while the setting is on. The setting
is in backups; the id isn't.

## Tests

app `LastChatTest`: each way in, and deleted, locked, temporary and missing chats. Not covered by a test: the real
launcher's intent on a phone.
