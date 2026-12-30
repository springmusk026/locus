package dev.locus.core.agent

/** A `( … )` of a shell line, inside [outer]: a folder change in it ends with it. [apart]: a `$(…)` or the like, which runs where the command holding it does. */
internal class ShellGroup(val outer: ShellGroup?, val apart: Boolean = false)

/** The group commands are in after a separator [c]: `(` starts one, `)` ends it. */
internal fun ShellGroup?.after(c: Char): ShellGroup? = when {
    c == '(' -> ShellGroup(this)
    c == ')' && this?.apart == false -> outer
    else -> this
}

/**
 * Follows the folder a line's commands run in, for [LocalOutput]: `cd`, `pushd` and `popd`, each `( … )` for itself. Where the
 * text doesn't say (`cd "$DIR"`), it answers several: the folder so far and the one the line started in. So it does for `pushd`
 * and `popd`, which `/bin/sh` doesn't have and bash may refuse: the folder before, and each one put aside.
 */
internal class ShellFolders(private val start: Set<String>) {
    /** Where a group's next command runs, and the folders `popd` may go back to. */
    private class Place(val now: Set<String>, val aside: Set<String> = emptySet())

    private val places = HashMap<ShellGroup?, Place>()

    /** Every folder the commands so far were in. */
    var been = start
        private set

    /**
     * The folders the words of [command], the next one, which runs [name] with [args], are read from: after it, when it changes
     * the folder. A `$(…)` in it runs before that.
     */
    fun at(command: SimpleCommand, name: String?, args: List<String>): Set<String> {
        val before = placeOf(command.group)
        command.substitutions.forEach { places[it] = before }
        val after = when (name) {
            "cd" -> Place(changed(before.now, args), before.aside)
            "pushd" -> pushed(before, args)
            "popd" -> Place(anyOf(before), before.aside)
            else -> before
        }
        places[command.group] = after
        been = capped(been + after.now)
        return after.now
    }

    /** [group]'s place: at first, that of the group around it. */
    private fun placeOf(group: ShellGroup?): Place {
        val fresh = generateSequence(group) { it.outer }.takeWhile { it !in places }.toList()
        val around = fresh.lastOrNull()?.outer ?: group.takeIf { fresh.isEmpty() }
        val place = if (fresh.lastOrNull()?.apart == true) Place(been) else places[around] ?: Place(start)
        fresh.forEach { places[it] = place }
        return place
    }

    /** `pushd x`, also with `-n`; without a folder (`pushd`, `pushd +1`) it goes to one put aside. */
    private fun pushed(before: Place, args: List<String>): Place {
        val folder = args.filterNot { it.startsWith("+") || it.length > 1 && it.startsWith("-") }
        val target = if (folder.isEmpty()) emptySet() else changed(before.now, folder)
        val after = Place(capped(before.now + target), capped(before.aside + before.now + target))
        return if (folder.isEmpty()) Place(anyOf(after), after.aside) else after
    }

    private fun anyOf(place: Place): Set<String> = capped(place.now + start + place.aside)

    /** Too many to follow: as if one of them were outside the workspace. */
    private fun capped(folders: Set<String>): Set<String> = if (folders.size <= MAX) folders else folders.take(MAX - 1).toSet() + WorkspacePaths.HOME

    /** The folder after `cd [args]`: `cd`, `cd ~` and `cd $HOME` go home, and so may `cd -`. */
    private fun changed(now: Set<String>, args: List<String>): Set<String> {
        val word = args.firstOrNull { !it.startsWith("-") || it == "-" }.orEmpty()
        val target = WorkspacePaths.expandHome(word)
        return when {
            target.isEmpty() || target == "-" || target.startsWith("~") -> setOf(WorkspacePaths.HOME)
            ShellText.VAR in word || ShellText.MARK in word -> capped(now + start)
            else -> now.mapTo(LinkedHashSet()) { WorkspacePaths.resolve(it, target) }
        }
    }

    private companion object {
        /** The most folders kept at a time: a line that changes them hundreds of times isn't followed to the end. */
        const val MAX = 16
    }
}
