package com.wanderwildwood.kotozute.feature.contacts

import com.wanderwildwood.kotozute.feature.compose.editing.ComposeItem
import com.wanderwildwood.kotozute.feature.contacts.SignalShareList.Chat
import org.junit.Assert.assertEquals
import org.junit.Test

/** Who a shared file can be given to on Signal, and in which order. */
class SignalShareListTest {

    private val ada = ComposeItem.SignalPerson("direct:ada", "Ada Whitlock", "+15550100101")
    private val tomas = ComposeItem.SignalPerson("direct:tomas", "Tomas Reyes", "")

    private fun chat(key: String, name: String = key, open: Boolean = true) = Chat(key, name, "", open)

    private fun keys(chats: List<Chat>, archived: List<Chat> = emptyList()) =
        SignalShareList.of(chats, archived, listOf(ada, tomas)).map { it.threadKey }

    @Test
    fun `conversations come first, groups among them, and nobody twice`() {
        assertEquals(
            listOf("group:walks", "direct:tomas", "direct:ada"),
            keys(listOf(chat("group:walks"), chat("direct:tomas")))
        )
    }

    @Test
    fun `a person keeps the name they have in the list of people`() {
        val rows = SignalShareList.of(listOf(chat("direct:ada", "")), emptyList(), listOf(ada))
        assertEquals(listOf(ada), rows)
    }

    @Test
    fun `a request or an ended group is not offered, as a chat or as a person`() {
        assertEquals(
            listOf("direct:ada"),
            keys(listOf(chat("group:over", open = false), chat("direct:tomas", open = false)))
        )
        assertEquals(listOf("direct:ada"), keys(emptyList(), listOf(chat("direct:tomas", open = false))))
    }

    @Test
    fun `an archived group comes last, and an archived person once`() {
        assertEquals(
            listOf("direct:ada", "direct:tomas", "group:old"),
            keys(emptyList(), listOf(chat("group:old"), chat("direct:ada")))
        )
    }
}
