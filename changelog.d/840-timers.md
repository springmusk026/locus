### Changed
- **Timers and alarms start without a second tap in the Clock app.** Ask in a chat or in voice mode and Locus asks Clock to start it right away. Locus asks you first when the chat has read outside content such as a web page or mail, or when a helper wants it; a scheduled task's timer or alarm waits for you in Needs you. Your own Ask or Deny for these tools still applies. Android doesn't say whether Clock did it, so Locus says it asked Clock and offers Open Clock. Alarms can repeat on days you name. If your clock app shows its own screen anyway, you finish there, and voice mode goes on when you're back in Locus. Not yet tried on a phone. (#840)

### Fixed
- **Impossible timers and alarms are refused.** A timer of 0 seconds or 40 hours, or an alarm at 24:00, used to be changed to the nearest possible value without a word. Now Locus says what's wrong. (#840)
