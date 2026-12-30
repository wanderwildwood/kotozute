package com.wanderwildwood.kotozute.feature.desktopsync

import android.content.Context
import com.wanderwildwood.kotozute.R
import com.wanderwildwood.kotozute.feature.conversations.InboxItem
import com.wanderwildwood.kotozute.feature.signal.sayFailure
import com.wanderwildwood.kotozute.model.SignalMessage
import com.wanderwildwood.kotozute.model.SignalThread
import com.wanderwildwood.kotozute.repository.SentButNotFiled
import com.wanderwildwood.kotozute.repository.SignalRepository
import com.wanderwildwood.kotozute.repository.SignalRepository.GroupEditResult
import com.wanderwildwood.kotozute.signalstore.Polls
import fi.iki.elonen.NanoHTTPD.Response.Status
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/** An answer to the page, before it is a response. */
internal class Answer(val status: Status, val body: JSONObject) {
    val done: Boolean get() = status == Status.OK

    companion object {
        fun ok() = Answer(Status.OK, JSONObject().put("ok", true))
        fun no(status: Status, why: String) = Answer(status, JSONObject().put("error", why))
    }
}

/** Whether the phone's own menu would offer to edit this message; see SignalThreadActivity. */
internal fun SignalMessage.editableNow(now: Long = System.currentTimeMillis()): Boolean =
    !isLine() && poll.isBlank() && body.isNotBlank() &&
        SignalRepository.canEdit(outgoing, date, viewOnce, attachments.isNotBlank(), sendState, now)

/** A call, or a note of what changed: history, not something anybody said. */
internal fun SignalMessage.isLine(): Boolean =
    id.startsWith("call:") || id.startsWith("groupcall:") || update

/** A poll as the page draws it, or null when [stored] is not one. [mine] are this account's votes. */
internal fun pollJson(stored: String?, outgoing: Boolean, mine: List<Int>): JSONObject? {
    val poll = Polls.decode(stored) ?: return null
    val tally = poll.tally()
    return JSONObject()
        .put("question", poll.question)
        .put("multiple", poll.multiple)
        .put("ended", poll.ended)
        // Only whoever asked can end it, as on the phone.
        .put("canEnd", outgoing && !poll.ended)
        .put("options", JSONArray().apply {
            poll.options.forEachIndexed { i, text ->
                put(JSONObject().put("text", text).put("votes", tally[i]).put("mine", i in mine))
            }
        })
}

/**
 * Whether leaving needs a new admin named first: a group with members and no admin can never
 * be changed again, so Signal asks the last one to choose.
 */
internal fun mustChooseAdmin(group: SignalRepository.GroupInfo): Boolean =
    group.selfAdmin && group.members.any { !it.self } && group.members.none { it.admin && !it.self }

/**
 * What the page can do on the Signal side beyond sending: groups, polls and edits. Each asks
 * the repository the phone's own screens ask, and reports its refusal in the phone's words.
 */
internal class DesktopSyncSignalRoutes(private val context: Context, private val signal: SignalRepository) {

    /** Everybody a group can be made with, by name. */
    fun people(): Answer = trying("could not read who is on Signal") {
        Answer(Status.OK, JSONObject().put("people", peopleJson(signal.people())))
    }

    fun newGroup(request: JSONObject): Answer {
        val name = request.optString("name").trim()
        val members = request.strings("members").filter { it.startsWith(DIRECT) }.distinct()
        if (name.isEmpty()) return refuse(R.string.signal_group_needs_a_name)
        if (members.isEmpty()) return refuse(R.string.signal_group_needs_somebody)
        return trying(context.getString(R.string.signal_group_not_made)) {
            val threadKey = signal.createGroup(name, members)
            Answer(
                Status.OK,
                JSONObject().put("ok", true).put("threadId", InboxItem.signalStableId(threadKey)).put("title", name)
            )
        }
    }

    fun group(thread: SignalThread): Answer {
        if (!thread.threadKey.startsWith(GROUP)) return Answer.no(Status.BAD_REQUEST, "not a group")
        val info = runCatching { signal.groupInfo(thread.threadKey) }
            .onFailure { Timber.w(it, "Desktop Sync: group details") }
            .getOrNull() ?: return Answer.no(Status.SERVICE_UNAVAILABLE, "The phone could not read this group just now.")
        val inside = info.members.any { it.self }
        val there = (info.members + info.pending).map { it.aci }.toSet()
        val canAdd = !info.ended && inside && (!info.addMembersAdminsOnly || info.selfAdmin)
        val addable = if (!canAdd) emptyList() else runCatching { signal.people() }.getOrDefault(emptyList())
            .filter { it.threadKey.removePrefix(DIRECT) !in there }
        return Answer(Status.OK, JSONObject()
            .put("title", info.title)
            .put("description", info.description)
            .put("ended", info.ended)
            .put("inside", inside)
            .put("members", JSONArray().apply {
                info.members.forEach {
                    put(JSONObject().put("id", it.aci).put("name", it.name).put("admin", it.admin).put("self", it.self))
                }
            })
            .put("invited", JSONArray(info.pending.map { it.name }))
            .put("canRename", !info.ended && inside && (!info.editInfoAdminsOnly || info.selfAdmin))
            .put("canAdd", canAdd)
            .put("mustChooseAdmin", mustChooseAdmin(info))
            .put("people", peopleJson(addable)))
    }

    fun changeGroup(thread: SignalThread, request: JSONObject): Answer {
        val key = thread.threadKey
        if (!key.startsWith(GROUP)) return Answer.no(Status.BAD_REQUEST, "not a group")
        val change: () -> GroupEditResult = when (request.optString("action")) {
            "rename" -> {
                val title = request.optString("title").trim()
                if (title.isEmpty()) return refuse(R.string.signal_group_needs_a_name)
                ({ signal.renameGroup(key, title) })
            }
            "add" -> {
                val acis = request.strings("members").map { it.removePrefix(DIRECT) }.filter { it.isNotBlank() }.distinct()
                if (acis.isEmpty()) return Answer.no(Status.BAD_REQUEST, "Nobody was chosen.")
                ({ signal.addToGroup(key, acis) })
            }
            "leave" -> {
                val next = request.optString("newAdmin").trim().ifEmpty { null }
                // Asked again here: the page may have been open since before the others left.
                if (next == null) {
                    val info = runCatching { signal.groupInfo(key) }.getOrNull()
                    if (info != null && mustChooseAdmin(info))
                        return Answer(Status.CONFLICT, JSONObject()
                            .put("error", context.getString(R.string.group_choose_admin)).put("chooseAdmin", true))
                }
                ({ signal.leaveGroup(key, next) })
            }
            else -> return Answer.no(Status.BAD_REQUEST, "unknown change")
        }
        return trying(context.getString(R.string.group_failed)) {
            when (change()) {
                GroupEditResult.DONE, GroupEditResult.UNNEEDED -> Answer.ok()
                GroupEditResult.NOT_ALLOWED -> refuse(R.string.group_not_allowed)
                GroupEditResult.NOT_A_MEMBER -> refuse(R.string.info_timer_not_member)
                GroupEditResult.ENDED -> refuse(R.string.group_ended)
                GroupEditResult.FAILED -> Answer.no(Status.INTERNAL_ERROR, context.getString(R.string.group_failed))
            }
        }
    }

    fun edit(request: JSONObject): Answer {
        val id = request.optString("messageId").trim()
        val body = request.optString("body").trim()
        if (id.isEmpty() || body.isEmpty()) return Answer.no(Status.BAD_REQUEST, "nothing to send")
        return trying("that message could not be edited") { signal.edit(id, body); Answer.ok() }
    }

    fun ask(thread: SignalThread, request: JSONObject): Answer {
        if (runCatching { signal.isGroupEnded(thread.threadKey) }.getOrDefault(false))
            return refuse(R.string.signal_send_group_ended)
        val question = request.optString("question")
        val options = request.strings("options")
        if (Polls.create(question, request.optBoolean("multiple"), options) == null)
            return refuse(R.string.signal_poll_invalid)
        return trying("the poll could not be sent") {
            signal.createPoll(thread.threadKey, question, request.optBoolean("multiple"), options)
            Answer.ok()
        }
    }

    fun vote(request: JSONObject): Answer {
        val id = request.optString("messageId").trim()
        val option = request.optInt("option", -1)
        if (id.isEmpty() || option < 0) return Answer.no(Status.BAD_REQUEST, "no such choice")
        return trying("the vote could not be sent") { signal.togglePollOption(id, option); Answer.ok() }
    }

    fun endPoll(request: JSONObject): Answer {
        val id = request.optString("messageId").trim()
        if (id.isEmpty()) return Answer.no(Status.BAD_REQUEST, "no such poll")
        return trying("the poll could not be ended") { signal.endPoll(id); Answer.ok() }
    }

    private fun peopleJson(people: List<SignalRepository.Person>) = JSONArray().apply {
        people.filter { it.name.isNotBlank() }.sortedBy { it.name.lowercase() }
            .forEach { put(JSONObject().put("id", it.threadKey).put("name", it.name).put("number", it.number)) }
    }

    private fun refuse(words: Int) = Answer.no(Status.BAD_REQUEST, context.getString(words))

    private fun trying(otherwise: String, run: () -> Answer): Answer = runCatching(run).getOrElse { failure ->
        // It went, and only this phone's own record of it did not: sending again would double it.
        if (failure is SentButNotFiled) return Answer.ok()
        Timber.w(failure, "Desktop Sync: Signal request")
        Answer.no(Status.INTERNAL_ERROR, context.sayFailure(failure) ?: otherwise)
    }

    private fun JSONObject.strings(name: String): List<String> =
        optJSONArray(name)?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty()

    private companion object {
        const val DIRECT = "direct:"
        const val GROUP = "group:"
    }
}
