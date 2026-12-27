package com.wanderwildwood.kotozute.signalstore

import org.signal.core.models.ServiceId
import org.signal.storageservice.storage.protos.groups.local.DecryptedGroupChange
import org.whispersystems.signalservice.internal.push.GroupContextV2
import timber.log.Timber

/**
 * An administrator's request, sent beside a group change, that the group's messages be deleted:
 * from everybody's phone when the group is ended, or from one person's when they are removed.
 *
 * A port of upstream's `GroupChangeDeleteData`. The request is not covered by the server's
 * signature on the change, so it counts only when it comes from whoever made the change, and
 * only for what the change really does.
 */
internal object GroupChangeDeleteData {

    /** [change] with what [deleteData] asks for, dropped unless [sender] made the change. */
    fun applyFromPeer(
        change: DecryptedGroupChange,
        sender: ServiceId?,
        deleteData: GroupContextV2.DeleteData?
    ): DecryptedGroupChange {
        if (deleteData != null && (sender == null || ServiceId.parseOrNull(change.editorServiceIdBytes.toByteArray()) != sender)) {
            Timber.w("signal group: a request to delete messages did not come from whoever changed the group; ignored")
            return apply(change, null)
        }
        return apply(change, deleteData)
    }

    /**
     * Keeps only the removals and the ending that are in the change itself. Somebody removing
     * themselves has left, and leaving never deletes anything.
     */
    fun apply(change: DecryptedGroupChange, deleteData: GroupContextV2.DeleteData?): DecryptedGroupChange {
        val requested = deleteData?.memberAcis?.toSet().orEmpty()
        return change.newBuilder()
            .deleteMembersDeleteData(
                change.deleteMembers.filter { it in requested && it != change.editorServiceIdBytes }.distinct()
            )
            .terminateGroupDeleteData(change.terminateGroup && deleteData?.terminate == true)
            .build()
    }

    /** What to send beside [change], or null when it asks for nothing to be deleted. */
    fun toDeleteData(change: DecryptedGroupChange?): GroupContextV2.DeleteData? {
        if (change == null || (change.deleteMembersDeleteData.isEmpty() && !change.terminateGroupDeleteData)) return null
        return GroupContextV2.DeleteData.Builder()
            .memberAcis(change.deleteMembersDeleteData)
            .terminate(if (change.terminateGroupDeleteData) true else null)
            .build()
    }

    /**
     * Whether [change] means this phone deletes its copy: the group was ended with that request,
     * or this account was removed with it and is not in the group now ([stillAMember]).
     */
    fun deletesOurs(change: DecryptedGroupChange, self: ServiceId?, stillAMember: () -> Boolean): Boolean {
        if (change.terminateGroupDeleteData) return true
        if (self == null) return false
        val removed = change.deleteMembersDeleteData.any { ServiceId.parseOrNull(it.toByteArray()) == self }
        return removed && !stillAMember()
    }

    /**
     * Whether this account is in the group again after [changeRevision] removed it. An old
     * removal, sent once more after somebody added us back, must not delete what came since.
     *
     * Upstream compares against the group as its own table has it; the kept copy here answers
     * when it can, and the server is asked ([ask]) when something newer than the change has been
     * seen or nothing is kept. When the server cannot be asked this throws, and the message is
     * kept and tried again: neither answer may be guessed at.
     */
    fun stillAMember(kept: GroupSendState.Stored?, changeRevision: Int, ask: () -> SignalGroups.Outcome): Boolean = when {
        kept?.ended == true -> false
        kept == null || kept.seenRevision > changeRevision -> when (val answer = ask()) {
            SignalGroups.Outcome.NotAMember, SignalGroups.Outcome.Gone -> false
            is SignalGroups.Outcome.Got -> true
            is SignalGroups.Outcome.Unknown ->
                throw java.io.IOException("could not ask whether this account is in the group: " + answer.why)
        }
        kept.revision < changeRevision -> false
        else -> kept.isMember
    }
}
