package com.wanderwildwood.kotozute.signalstore

/**
 * One change to a group, as upstream's `GroupManagerV2` makes them. Each becomes one signed
 * change on the server (see [SignalGroups.edit]), told to the members with its signature.
 */
internal sealed interface GroupEdit {
    data class Rename(val title: String) : GroupEdit
    data class Describe(val text: String) : GroupEdit
    /** Members to add; anybody whose profile key this phone lacks is invited instead. */
    data class Add(val acis: List<String>) : GroupEdit
    /** Removes somebody; [deleteMessages] also asks their Signal to delete the group's messages. */
    data class Remove(val aci: String, val deleteMessages: Boolean = false) : GroupEdit
    data class Admin(val aci: String, val admin: Boolean) : GroupEdit
    data class EditInfoAdminsOnly(val on: Boolean) : GroupEdit
    data class AddMembersAdminsOnly(val on: Boolean) : GroupEdit
    data class SendAdminsOnly(val on: Boolean) : GroupEdit
    data class SetLink(val state: SignalGroups.Group.Link) : GroupEdit
    data object ResetLink : GroupEdit
    data class Approve(val aci: String) : GroupEdit
    data class Deny(val aci: String) : GroupEdit
    data object AcceptInvite : GroupEdit
    data object DeclineInvite : GroupEdit
    /** Leaving, handing administration to [newAdmin] when we are the last administrator. */
    data class Leave(val newAdmin: String?) : GroupEdit
    /**
     * Ends the group for everybody, for good: upstream's `GroupManagerV2.terminateGroup`.
     * [deleteMessages] also asks every member's Signal to delete the group's messages.
     */
    data class End(val deleteMessages: Boolean) : GroupEdit

    /** What this asks other people's Signal to delete, sent beside the change; null for nothing. */
    fun asksToDelete(): org.whispersystems.signalservice.internal.push.GroupContextV2.DeleteData? = when {
        this is Remove && deleteMessages -> org.signal.core.models.ServiceId.ACI.parseOrNull(aci)?.let {
            org.whispersystems.signalservice.internal.push.GroupContextV2.DeleteData.Builder()
                .memberAcis(listOf(okio.ByteString.of(*it.toByteArray()))).build()
        }
        this is End && deleteMessages ->
            org.whispersystems.signalservice.internal.push.GroupContextV2.DeleteData.Builder().terminate(true).build()
        else -> null
    }
}
