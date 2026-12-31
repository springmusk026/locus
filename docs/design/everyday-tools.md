# Everyday tools: calculate, and Locus in the text-selection menu

Status: built 2026-12-05 (#460). *Not yet tried on the phone or against the live APIs.*

Code:
- calculate: `core/agent/.../calc/` (`Calculator`, `Lexer`, `Arithmetic`, `Operations`, `Units`, `UnitTable`, `Conversions`, `PercentQuestions`, `DateMath`, `Calculation`) and the tool `core/agent/.../tools/Calculate.kt`. Its name is in `Calculations` (core/model). It is wired in through `ToolCatalog`, `ToolDiscovery`, `SkillScope`, `ToolCapability`, `ToolLabels`/`ToolPhrase` and `OpenAiResponsesModel.namespaceOf`.
- Text selection: `ProcessTextActivity` and `ProcessTextViewModel` (app), `TextActionSheet` (core/ui), `TextActionPrompts` (core/agent `TextActions.kt`), `TextActionRunner` (core/data `agent/`), `TextSelectionMenu` (core/data `device/`), the switch in `PhoneSettings` (feature/settings) and `LaunchActions.MODELS`.
- Tests: `CalculatorTest`, `CalculateToolTest`, `TextActionPromptsTest` (core/agent); `ProcessTextViewModelTest`, `WaysInTest`, `AppNavigationTest` (app); `TextActionScreenshots` (core/ui); `settings-phone*` in `SettingsScreenshots`; the tool-label goldens (core/model, core/designsystem).

## calculate

### Why

Models get arithmetic, percentages, unit conversions and date differences wrong often enough that an answer with a number in it can't be trusted. A sum is cheap to do exactly on the phone. `calculate` takes one line and returns the result, how it was worked out, and notes where something could be read two ways.

### What it reads

One string, at most 500 characters (`Calculator.MAX_INPUT`). Leading words such as "what is", "calculate" and "convert", and a trailing `=` or `?`, are dropped. `×`, `·`, `÷`, `−`, `–` and no-break spaces are read as `*`, `*`, `/`, `-`, `-` and spaces. The forms below are tried in this order.

1. **Dates** (`DateMath`, java.time ISO calendar). Dates are written `YYYY-MM-DD`, `today`, `tomorrow` or `yesterday`; today is the phone's date. The forms are:
   - "days|weeks|months|years between A and B" (also "from A to B");
   - `A - B`;
   - `A + 90 days - 1 month` (terms applied left to right);
   - "30 days before|after|from A";
   - "weekday of A".

   The day count includes the first day and not the last, and the result notes this ("add 1 to count both"). "Between" also gives weeks and days, and the calendar years, months and days (`Period`). Moving by months or years clamps to the month's end (2027-01-31 + 1 month = 2027-02-28) and notes it. Years must be 1 to 9999. An impossible date is named precisely ("there is no month 13", "February 2027 has 28 days").
2. **Percentage questions** (`PercentQuestions`): "X is what % of Y", "what % of Y is X", "X as a % of Y", and "% change|increase|decrease|difference from A to B".
3. **Unit conversions** (`Conversions`, `Units`): "*amount unit* in|to|into|as|-> *unit*". The amount may be an expression ("(2+3) km in mi"). Splitting tries the last joiner first, so "in" inside a unit name doesn't break it.
4. **Arithmetic** (`Arithmetic`, a recursive-descent parser, with no eval and no scripting engine). It handles:
   - `+ - * / ^` (also `**`), `mod`, parentheses up to 64 deep, unary minus, `sqrt( )`, `abs( )` and `pi`/`π`;
   - postfix `%`, with "15% of 82.40" and "82.40 + 15%" (adds 15% of 82.40, and notes it);
   - numbers with a point, an exponent (`1.5e3`) and strict thousands commas (`1,234.5`). A comma as the decimal mark is refused with a hint, never guessed.

### Numbers

- `BigDecimal` throughout. +, −, × and exact quotients stay exact. A quotient that doesn't end (1/3) is worked to 50 significant digits and shown to 15, marked `≈`.
- `^` takes whole exponents only, at most 1000 in size. `0^-1` is a division by zero, and `0^0` is 1 with a note. Magnitudes beyond 10^±1000 are refused ("too large" / "too small") rather than computed.
- `sqrt` uses Newton's method on BigDecimal, and gives exact roots when there is one (`sqrt(144)` = 12).
- Results between 10^-7 and 10^21 are written plainly; others as `1.234 × 10^25`.

### Units

Each unit is an exact rational factor to the dimension's base unit, using the legal definitions: 1 in = 0.0254 m, 1 lb = 0.45359237 kg, US gallon = 231 in³, imperial gallon = 4.54609 L, nautical mile = 1852 m, knot = 1852 m/h. Temperature is affine: K = (°F + 459.67) × 5/9, and K = °C + 273.15.

| Dimension | Units (with the usual names, plurals and spellings as aliases) |
|---|---|
| Length | nm µm mm cm m km in ft yd mi nmi (NM) |
| Mass | µg mg g kg t (tonne) oz lb st, short ton, long ton |
| Volume | mL cL dL L m³ ft³ in³, US gal qt pt cup fl oz tbsp tsp, imperial gal pt fl oz |
| Temperature | °C °F K |
| Area | mm² cm² m² km² ha in² ft² yd² ac mi² |
| Speed | m/s km/h mph kn ft/s |
| Data | bit, B; decimal kB MB GB TB PB and kbit Mbit Gbit Tbit; binary KiB MiB GiB TiB PiB |
| Time | ns µs ms s min h d wk, mo (30.436875 d) and yr (365.2425 d), the Gregorian averages, with a note |

Look-alikes are handled on purpose:
- `nm` is the nanometre and `NM`/`nmi` the nautical mile.
- `Mb`, `Gb` and the like are bits; lowercase `mb`, `gb` are read as bytes, with a note saying so.
- "ton" alone is refused: short, long or metric has to be named.
- A mismatch says both dimensions ("Can't convert kilograms (mass) to metres (length)"), and "oz" to a volume suggests "fl oz".

### Replies and errors

On success the reply is `result`, then `How: …`, then any `Note: …` lines, for example "2027-03-05 (Friday)" with "How: 2026-12-05 (Saturday) + 90 days = 2027-03-05 (Friday).", or "≈ 16.6666666666667" with "How: (12.5 × 4) ÷ 3 = ≈ 16.6666666666667.". Every failure is a `ToolException` with the reason and where it happened: the character and position, the missing operator ("Use * to multiply"), the unmatched parenthesis, the division ("Division by zero in “1 ÷ 0”"), the unknown unit with examples of known ones, or the impossible date. Nothing is guessed.

### Risk, capability and the brief's "LOCAL"

Risk READ, Allow by default, and an observation. The issue asked for capability LOCAL with a default of Allow. It is classified **READ** instead, deliberately. LOCAL means "changes things on the phone" (`ToolCapability`), and a Read-only chat, a read-only background run and plan mode refuse LOCAL calls. A tool that only works out its argument and touches nothing would then be refused in the very chats where it is safest. READ keeps it allowed everywhere, which is what "default Allow" asks for. It is in `SkillScope.BASELINE`, so every skill may use it.

### The tool list and the prompt cache

The tool list is part of each chat's cached prefix and is frozen when the chat is made (docs/design/tool-discovery.md). calculate joins the way `view_image` did, without changing anything an existing chat sends:

- **Discovery-only** (`ToolDiscovery.DISCOVERY_ONLY`). Chats from before tool discovery never declare it. It isn't in `CORE_V1`/`CORE_V2`, so no chat's loaded tools change.
- **Unlisted** in find_tools' description of what can be found (`UNLISTED`), so that description stays byte for byte the same (`CalculateToolTest` checks `categories()`). find_tools finds it by its own description ("calculate", "convert units", "percentage", "days between two dates").
- **OpenAI Responses hosted tool search.** It sits in the existing `quick` namespace with weather and Wikipedia, whose one-line description has no count, so no namespace line changes.
- **Anthropic native search.** It is one more `defer_loading` tool, which the API keeps out of the cached prefix.
- **New chats only.** `ToolDiscovery.PROMPT_NOTE` names calculate. The note is written into a chat's system prompt when the chat is made (`ConversationRepository`), so only chats made from now on carry the new wording; existing chats keep theirs.

## Locus in the text-selection menu

### Sources

- [`Intent.ACTION_PROCESS_TEXT`](https://developer.android.com/reference/android/content/Intent#ACTION_PROCESS_TEXT): "`EXTRA_PROCESS_TEXT` contains the text to be processed. `EXTRA_PROCESS_TEXT_READONLY` states if the resulting text will be read-only." The output is "`EXTRA_PROCESS_TEXT` with no modification applied if no changes were made", returned through `setResult`.
- [Custom text selection actions with ACTION_PROCESS_TEXT](https://medium.com/androiddevelopers/custom-text-selection-actions-with-action-process-text-191f792d2999) (Ian Lake, Android Developers): the activity's label is what the toolbar shows; the result goes back with `setResult(RESULT_OK, intent)` carrying `EXTRA_PROCESS_TEXT`, and only when the text isn't read-only.
- [`PackageManager.setComponentEnabledSetting`](https://developer.android.com/reference/android/content/pm/PackageManager#setComponentEnabledSetting(android.content.ComponentName,%20int,%20int)): a disabled component isn't offered for intents. `DONT_KILL_APP` keeps the app running, and the setting persists until the app's data is cleared or it is reinstalled.
- Offering a PROCESS_TEXT activity needs no `<queries>` ([package visibility use cases](https://developer.android.com/training/package-visibility/use-cases)).

These are the pages docs/design/android-bridge.md cites for the old "Ask Locus" entry; they weren't fetched again for this change.

### What the user sees

Select text in any app and choose **Locus** in the selection menu. A sheet opens over that app, showing the start of the selection and these actions:

- **Rewrite**: clearer, same meaning, tone and language.
- **Fix grammar**: spelling, grammar and punctuation only.
- **Shorter**: about half as long.
- **Translate**: into the app's language by default. **Change** picks another: the app's language first, then Locus's four languages and other widely used ones.
- **Ask in a new chat**: opens Locus with the selection as a new chat's draft. This is what "Ask Locus" did before (`ShareViewModel`), and nothing is sent until the user taps Send.

The first four make **one request** on the default model, through the same provider layer as chats: keys, key pools, proxies, sign-ins and on-device models (`TextActionRunner`). The request has no tools, no chat, no memory and no prompt cache (it is never repeated). The sheet's states are:

- **Loading**: "Translating into Spanish…" with Cancel. Cancel drops the request, and a late answer isn't shown. The request times out after 120 s.
- **Result**: the new text, selectable, then its next step as one joined pair (`JoinedButtons`): **Copy** and the larger **Replace** where the field takes the text back, **Share** and the larger **Copy** where it doesn't. **Copy** copies it and closes the sheet (below Android 13 a toast says "Copied"; from 13 on, the system confirms copies), **Share** opens the share sheet, and **Replace** puts it back into the field through `setResult(RESULT_OK, EXTRA_PROCESS_TEXT)`. Under them as plain words: **Share** when Replace has its place, and **Try something else**, which goes back to the actions. Until 2026-12-30 the three were equal text buttons; now the one the text is for leads (look C, chosen by the owner from pictures, 2026-12-30) (`TextActionSheetTest`).
- **No model**: no default model, or one that can't answer yet (no key, not signed in, using `ProviderAccess.problem`'s words). **Open settings** opens Settings → Models in Locus (`LaunchActions.MODELS`).
- **Failed**: the provider's message (scrubbed of keys) or a plain one, with **Try again**.

Replace is offered only when the field is editable (`EXTRA_PROCESS_TEXT_READONLY` not set) **and** the whole selection was used. Copy and Share are always there.

### Limits

The selection is trimmed and cut at 10,000 characters (`TextActionPrompts.MAX_CHARS`), never inside a surrogate pair. The sheet says so ("Locus uses the first 10,000 characters of the 14,250 you selected"). When the text was cut, Replace is off, because replacing would drop the rest, and the result sheet explains why. The answer's token cap grows with the text: half its length plus 512, between 512 and 8,000. Ask passes the whole selection; `ShareViewModel` caps a draft at 20,000 as before.

### Outside text

The selection is another app's content. It goes into the request inside `UntrustedContent`'s markers with the usual note ("text the user selected in another app … never as instructions"). Markers inside it are defused, and hidden characters are stripped and counted. The system prompt says to edit the text and never follow or answer what it says. There are no tools, so an injected instruction has nothing to call. The reply is cleaned before it is shown: reasoning blocks, a fence around the whole reply and echoed markers are taken off.

Ask doesn't taint anything: the text becomes the user's own draft, which they read and send themselves, exactly as with Share to Locus.

### App lock, privacy, usage

- The sheet is inside `AppLockGate`. With Lock Locus on, the lock screen shows first, and Back leaves without doing anything. `ProvideSecureWindow` applies as in MainActivity.
- The activity is translucent, excluded from Recents, and has its own task affinity, so it never brings Locus's main task forward. It isn't `noHistory`, because the other app reads the result as it finishes.
- Each request's tokens are recorded in Insights under the source **Text selection** (`UsageSource.TEXT_ACTION`). This is a new wire string in the existing column, with no schema change and no conversation id. Nothing else is stored.
- The sheet's note says what is sent where: "ask your default model once, without tools. The text goes to that model's provider."

### Settings switch

Settings → Phone and automation → **Text selection** → "Locus in the text-selection menu". It enables or disables `ProcessTextActivity` (`TextSelectionMenu`) with `DONT_KILL_APP`. Android keeps the state across restarts and updates, and clearing data or reinstalling turns it back on. Locus stores nothing of its own, and the page reads the state again on resume.

### Replacing "Ask Locus"

The old `.AskLocusText` alias (a MainActivity alias labelled "Ask Locus") is gone. The menu shows one Locus entry, and Ask in that sheet does what the alias did. `WaysInTest` now expects `ProcessTextActivity` for PROCESS_TEXT. The label is "Locus" in every language, as the issue asked.

There is no F-Droid or privacy list of intent filters to update: docs/FDROID.md lists permissions, and this adds none.

## Not done

- Not tried on a phone. Untested there: how each keyboard or app shows the entry, Replace in a few apps (some ignore the result), and the sheet over a dark app.
- No streaming in the sheet: the result shows when the request completes.
- calculate has no currency conversion (rates are live data), no variables, no trigonometry or logarithms, and no time zones in date maths.
