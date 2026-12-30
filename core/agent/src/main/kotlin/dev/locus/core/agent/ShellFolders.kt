package dev.locus.core.agent

/** A `( … )` of a shell line, inside [outer]: a folder change in it ends with it. [apart]: a `$(…)` or the like, which runs somewhere on the way. */
internal class ShellGroup(val outer: ShellGroup?, val apart: Boolean = false)

/** The group commands are in after a separator [c]: `(` starts one, `)` ends it. */
internal fun ShellGroup?.after(c: Char): ShellGroup? = when {
    c == '(' -> ShellGroup(this)
    c == ')' && this?.apart == false -> outer
    else -> this
}

/**
 * Follows the folder a line's commands run in, for [LocalOutput]: `cd`, `pushd` and `popd`, each `( … )` for itself. Where the
 * text doesn't say (`cd "$DIR"`, `popd +1`, a `$(…)`), it answers several: the folder so far and the one the line started in.
 */
internal class ShellFolders(private val start: Set<String>) {
    /** Where a group's next command runs, and what `popd` goes back to, the next one first. */
    private class Place(val now: Set<String>, val stack: List<Set<String>> = emptyList())

    private val places = HashMap<ShellGroup?, Place>()
    private val been = LinkedHashSet(start)

    /** The folders the words of the next command, [name] with [args] in [group], are read from: after it, when it changes the folder. */
    fun at(group: ShellGroup?, name: String?, args: List<String>): Set<String> {
        val before = placeOf(group)
        val after = when (name) {
            "cd" -> Place(changed(before.now, args), before.stack)
            "pushd" -> pushed(before, args)
            "popd" -> popped(before, args)
            else -> before
        }
        places[group] = after
        if (been.size < MAX) been += after.now
        return after.now
    }

    /** [group]'s place: at first, that of the group around it. */
    private fun placeOf(group: ShellGroup?): Place {
        val fresh = generateSequence(group) { it.outer }.takeWhile { it !in places }.toList()
        val around = fresh.lastOrNull()?.outer ?: group.takeIf { fresh.isEmpty() }
        val place = if (fresh.lastOrNull()?.apart == true) Place(been.toSet()) else places[around] ?: Place(start)
        fresh.forEach { places[it] = place }
        return place
    }

    private fun pushed(before: Place, args: List<String>): Place = when {
        args.isEmpty() -> before.stack.firstOrNull()?.let { Place(it, listOf(before.now) + before.stack.drop(1)) } ?: before
        turns(args) -> Place(unknown(before), before.stack)
        else -> Place(changed(before.now, args), (listOf(before.now) + before.stack).take(MAX))
    }

    private fun popped(before: Place, args: List<String>): Place = when {
        args.isNotEmpty() -> Place(unknown(before), before.stack)
        else -> before.stack.firstOrNull()?.let { Place(it, before.stack.drop(1)) } ?: before
    }

    /** `pushd +1`, `popd -0`, `popd -n`: any of the folders put aside. */
    private fun turns(args: List<String>) = args[0].startsWith("+") || args[0].length > 1 && args[0].startsWith("-") && args[0][1].isLetterOrDigit()

    private fun unknown(place: Place): Set<String> = (place.now + start + place.stack.flatten()).take(MAX).toSet()

    /** The folder after `cd [args]`: `cd`, `cd ~` and `cd $HOME` go home, and so may `cd -`. */
    private fun changed(now: Set<String>, args: List<String>): Set<String> {
        val word = args.firstOrNull { !it.startsWith("-") || it == "-" }.orEmpty()
        val target = WorkspacePaths.expandHome(word)
        return when {
            target.isEmpty() || target == "-" || target.startsWith("~") -> setOf(WorkspacePaths.HOME)
            ShellText.VAR in word || ShellText.MARK in word -> (now + start).take(MAX).toSet()
            else -> now.mapTo(LinkedHashSet()) { WorkspacePaths.resolve(it, target) }
        }
    }

    private companion object {
        /** The most folders kept at a time: a line that changes them hundreds of times isn't followed to the end. */
        const val MAX = 16
    }
}
