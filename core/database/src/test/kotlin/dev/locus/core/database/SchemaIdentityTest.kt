package dev.locus.core.database

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import kotlin.test.assertEquals

/**
 * Room writes the current version's schema into `schemas/` while compiling, over the committed file. An
 * entity change without a version bump therefore rewrites the newest file, the migration tests read that
 * rewritten file and pass, and the app ships a schema no migration was checked against: users on that
 * version then fail Room's integrity check. Each committed version's identity hash is pinned here, so the
 * rewrite fails this test (and CI's "Committed Room schemas match the build" step).
 *
 * After an entity change: bump `version` in [LocusDatabase], add the migration, commit the new schema file
 * and add its hash below (docs/TESTING.md, "Database schema"). Never change an existing line.
 */
class SchemaIdentityTest {
    private val dir = File("schemas/dev.locus.core.database.LocusDatabase")

    private fun hash(file: File): String = Json.parseToJsonElement(file.readText()).jsonObject
        .getValue("database").jsonObject.getValue("identityHash").jsonPrimitive.content

    private val exported: Map<Int, String> by lazy {
        dir.listFiles { f -> f.name.endsWith(".json") }.orEmpty()
            .associate { it.nameWithoutExtension.toInt() to hash(it) }
    }

    @Test
    fun `every committed schema keeps its identity hash`() {
        assertEquals(PINNED.toSortedMap(), exported.toSortedMap(), "A schema file changed or appeared without a version bump: see this class's comment.")
    }

    @Test
    fun `the newest schema is the database's version`() {
        val source = File("src/main/kotlin/dev/locus/core/database/LocusDatabase.kt").readText()
        val version = Regex("""\bversion = (\d+)""").find(source)!!.groupValues[1].toInt()
        assertEquals(version, exported.keys.max())
    }

    private companion object {
        val PINNED = mapOf(
            1 to "f7944282f6e2b61c1cee8ed516eb146b",
            2 to "e9a43154a12504d19c68a040283cca37",
            3 to "2313af27ba49a120a279257b1962914a",
            4 to "3f06f45d6ae2ae2e2ff753b3bdc5d54f",
            5 to "659776ead5a02f3bc016cd2d4f0563d3",
            6 to "aa8486c1addc3ebdf0a050e67fb067e6",
            7 to "8b863826e1701d16307d86dbcec29437",
            8 to "dc6f24d475e80333f539391d18d9ef83",
            9 to "408285d3562e3308c4395ac23c5b1c1b",
            10 to "b3f07de3585610d4de3768e2023c7299",
            11 to "6c526e9855c013c98283b408fb2b8ec0",
            12 to "a7d69f1b4af6ed589dcb9fcebd4c0bbf",
            13 to "a95dc0b7b6641f8c2ec6d44db3dee809",
            14 to "fd114b08b22cc0acf973a13782a9eb76",
            15 to "92677fdda642c6ce1d8eef9cc2311382",
            16 to "4acb672efa6b86ffa46f4cfb4a64e87a",
            17 to "e4a5a801500867eb76733ff7e9f1d967",
            18 to "3ede07c579eb6b962a3fe3d31f27f917",
            19 to "e241272ad011b73e3faec4b88293073b",
            20 to "3f6a8b0d98ecf530f6f7fa6c522bf737",
            21 to "95e083142da4d0a08a95c96f77289195",
            22 to "2616f2f8942888709935903aab4e2634",
            23 to "8ca04100940af21427f85cd642d73475",
            24 to "63a8d04d58114e70fcd43fd4ad039395",
            25 to "3bcc220eb4d883a2bf222d2b31030dca",
            26 to "65eba9bb3d79047c88196be797df4981",
            27 to "6555f4349b445f98dc2cf61fe888130f",
            28 to "67987de86be07e09a1bcbb66c86ee479",
        )
    }
}
