package com.wanderwildwood.kotozute.feature.signal

import com.wanderwildwood.kotozute.model.SignalMessage

/**
 * Everything a message row's status line is drawn from, as one value: on its way, not sent and
 * why, delivered, read, opened or played, edited.
 *
 * A conversation keeps the one it drew each row with, so that when a send settles or a receipt
 * arrives it can tell whether that row now says something else -- and redraw that row, and only
 * that row, when it does. On this panel a row redrawn for nothing is still a refresh.
 *
 * ⚠ The row's id, body and date stay the same from "Sending…" to sent to read. Whatever is
 * compared has to be the delivery state itself, or a settled send looks unchanged.
 */
internal data class SignalRowStatus(
    val sendState: Int,
    val failure: String,
    val delivered: Boolean,
    val read: Boolean,
    val viewed: Boolean,
    val edited: Boolean,
) {
    companion object {
        fun of(m: SignalMessage): SignalRowStatus =
            of(m.outgoing, m.sendState, m.sendFailure, m.deliveredAt, m.readAt, m.viewedAt, m.revisionTs)

        /**
         * An incoming message is never on its way and carries no receipts of ours, whatever
         * those fields hold: the row shows neither for it.
         */
        fun of(
            outgoing: Boolean,
            sendState: Int,
            sendFailure: String,
            deliveredAt: Long,
            readAt: Long,
            viewedAt: Long,
            revisionTs: Long,
        ): SignalRowStatus = SignalRowStatus(
            sendState = if (outgoing) sendState else SignalMessage.SEND_SENT,
            failure = if (outgoing && sendState == SignalMessage.SEND_FAILED) sendFailure else "",
            delivered = outgoing && deliveredAt > 0,
            read = outgoing && readAt > 0,
            viewed = outgoing && viewedAt > 0,
            edited = revisionTs > 0,
        )
    }
}
