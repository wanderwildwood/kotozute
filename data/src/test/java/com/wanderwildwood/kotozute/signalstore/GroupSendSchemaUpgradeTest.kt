package com.wanderwildwood.kotozute.signalstore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v47: the group send state and the members' endorsements, kept locally.
 *
 * Worked on the statements, as [EnvelopeSchemaUpgradeTest] is: there is no SQLite in these
 * tests. What matters is that a store at any older version reaches the same two tables a fresh
 * one is made with, that the step touches nothing that holds keys, and that every version up to
 * now still has a step.
 */
class GroupSendSchemaUpgradeTest {

    private val creates = Regex("""CREATE TABLE (\w+)\s*\(""")

    private fun columnsOf(create: String): List<String> =
        create.substringAfter("(").substringBeforeLast(")")
            .lines()
            .map { it.substringBefore("--").trim() }
            .filter { it.isNotEmpty() && !it.startsWith("UNIQUE") }
            .map { it.substringBefore(" ") }

    /** The tables a store at [from] has after the upgrade runs, by name. */
    private fun tablesAfterUpgradeFrom(from: Int): Map<String, List<String>> {
        val tables = mutableMapOf<String, List<String>>()
        for (version in (from + 1)..ProtocolStoreSchema.VERSION) {
            val steps = ProtocolStoreSchema.MIGRATIONS[version]
            assertNotNull("no step for v$version", steps)
            steps!!.forEach { sql ->
                creates.find(sql)?.let { tables[it.groupValues[1]] = columnsOf(sql) }
            }
        }
        return tables
    }

    @Test
    fun `v47 adds the two group send tables and nothing else`() {
        assertEquals(
            listOf(ProtocolStoreSchema.GROUP_SEND_STATE, ProtocolStoreSchema.GROUP_SEND_ENDORSEMENT),
            ProtocolStoreSchema.MIGRATIONS[47]
        )
        assertTrue(ProtocolStoreSchema.GROUP_SEND_STATE in ProtocolStoreSchema.ALL)
        assertTrue(ProtocolStoreSchema.GROUP_SEND_ENDORSEMENT in ProtocolStoreSchema.ALL)
        // Nothing that holds keys is altered on the way.
        ProtocolStoreSchema.MIGRATIONS[47]!!.forEach { sql ->
            assertEquals(null, ProtocolStoreSchema.ADD_COLUMN.find(sql))
            assertTrue(!sql.contains("DROP", ignoreCase = true))
        }
    }

    @Test
    fun `v48 gives a v47 store the ended column, last, and off for every group it holds`() {
        assertEquals(48, ProtocolStoreSchema.VERSION)
        val steps = ProtocolStoreSchema.MIGRATIONS[48]!!
        assertEquals(1, steps.size)
        // Recognised as an added column, so a store that came through v47's step a moment ago,
        // whose table was made with it, does not add it twice.
        val added = ProtocolStoreSchema.ADD_COLUMN.find(steps[0])
        assertNotNull(added)
        assertEquals(listOf("group_send_state", "ended"), added!!.groupValues.drop(1).take(2))
        assertTrue(steps[0].endsWith("INTEGER NOT NULL DEFAULT 0;"))
        assertEquals("ended", columnsOf(ProtocolStoreSchema.GROUP_SEND_STATE).last())
    }

    @Test
    fun `a v46 store gets both tables in the shape a fresh store has`() {
        val after = tablesAfterUpgradeFrom(46)
        assertEquals(columnsOf(ProtocolStoreSchema.GROUP_SEND_STATE), after["group_send_state"])
        assertEquals(columnsOf(ProtocolStoreSchema.GROUP_SEND_ENDORSEMENT), after["group_send_endorsement"])
    }

    @Test
    fun `so does a store from every older version, and none skips a step`() {
        (1 until ProtocolStoreSchema.VERSION).forEach { from ->
            // A v47 store has both already, and only gains the column; see the v48 test.
            if (from >= 47) return@forEach
            val after = tablesAfterUpgradeFrom(from)
            assertTrue("from v$from", "group_send_state" in after)
            assertTrue("from v$from", "group_send_endorsement" in after)
        }
    }

    @Test
    fun `the state keeps the distribution id and the endorsement expiration`() {
        val columns = columnsOf(ProtocolStoreSchema.GROUP_SEND_STATE)
        listOf("group_id", "master_key", "distribution_id", "revision", "members", "admins",
            "announcement_only", "is_member", "stale", "seen_revision", "endorsements_expiration", "fetched_at")
            .forEach { assertTrue("$it missing", it in columns) }
        assertEquals(listOf("_id", "group_id", "aci", "endorsement"), columnsOf(ProtocolStoreSchema.GROUP_SEND_ENDORSEMENT))
    }
}
