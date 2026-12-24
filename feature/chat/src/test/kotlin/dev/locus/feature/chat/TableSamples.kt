package dev.locus.feature.chat

/** Tables of the kinds replies hold, for the renders and the streaming checks. */
internal object TableSamples {
    /** Two short columns, one with a few words and one with sentences: the table the owner saw with four equal columns. */
    const val ANIMALS = "| Animal | Legs | What it eats | Care notes |\n|---|---|---|---|\n" +
        "| Cat | 4 | Meat and fish, some grass | Needs a clean litter tray every day and a visit to the vet once a year |\n" +
        "| Chicken | 2 | Grain and greens | Shut the coop at dusk, or a fox gets in |\n" +
        "| Horse | 4 | Hay, oats | Needs company, daily exercise and its hooves trimmed every six to eight weeks |\n"

    const val TWO = "| Step | Why it's slow |\n|---|---|\n| Install | It downloads every dependency again on each run |\n" +
        "| Tests | They run twice: in `check` and in `ci:all` |\n"

    const val SHORT = "| Step | Before | After |\n|---|---|---|\n| Install | 3m 40s | 22s |\n| Tests | 2 × 4m | 4m |\n"

    const val SIX = "| Plan | Price | Seats | Storage | Support | Good for |\n|---|---|---|---|---|---|\n" +
        "| Free | €0 | 1 | 5 GB | Forum | Trying it out, or one small project |\n" +
        "| Team | €12 | 10 | 200 GB | Email, one working day | A small company that shares files |\n" +
        "| Business | €39 | No limit | 2 TB | Phone and chat, day and night | Offices that need audit logs and single sign-on |\n"

    private const val ROOT = "\\frac{-b \\pm \\sqrt{b^2 - 4ac}}{2a}"
    const val MATHS = "| Case | Roots | Note |\n|---|---|---|\n| Two | \$x = $ROOT\$ | Both are real when the part under the root is above zero |\n| One | \$x\$ | double |\n"

    /** The widest text first, then short columns, so they settle after it; and a first row shorter than the next ones. */
    const val LONG_FIRST = "| What changed | File | Lines |\n|---|---|---|\n" +
        "| The cart client waits for the session before its first call, and retries once when it is missing | CartClient.kt | 42 |\n" +
        "| Shorter timeout | SessionGate.kt | 3 |\n| None | A | 1 |\n"

    const val GROWING = "| Key | Value |\n|---|---|\n| a | 1 |\n| timeout | 30 seconds |\n| description | A sentence that is a good deal longer than anything in the rows above it |\n" +
        "| b | 2 |\n| extraordinarily | short |\n| c | Another sentence, about as long as the first one was, to fill the row |\n"

    const val LONG_BOTH = "| Choice | For | Against |\n|---|---|---|\n" +
        "| Cache | Every run after the first starts at once, and the build box downloads far less | It has to be thrown away when the lock file changes |\n" +
        "| Mirror | No outside network | One more machine to look after, to update and to pay for, for as long as the project lives |\n" +
        "| Neither, for now | Nothing to do | Slow |\n"

    val all = listOf(ANIMALS, TWO, SHORT, SIX, LONG_FIRST, LONG_BOTH, GROWING)
}
