package com.wanderwildwood.kotozute.worker

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.wanderwildwood.kotozute.data.R
import com.wanderwildwood.kotozute.manager.NotificationManager
import com.wanderwildwood.kotozute.model.Message
import com.wanderwildwood.kotozute.model.SignalMessage
import com.wanderwildwood.kotozute.moving.MovingReply
import com.wanderwildwood.kotozute.moving.SpeedCheck
import com.wanderwildwood.kotozute.repository.ContactRepository
import com.wanderwildwood.kotozute.repository.MessageRepository
import com.wanderwildwood.kotozute.repository.SignalRepository
import com.wanderwildwood.kotozute.util.Preferences
import io.realm.Realm
import timber.log.Timber
import javax.inject.Inject

/**
 * Settings, Sending, Reply while moving: answers a contact's message by itself when the phone is
 * going faster than [MovingReply.MOVING_SPEED].
 *
 * Its own piece of work, started after the message has been filed and announced, so a slow GPS
 * never holds up a message or its notification. The message it answers stays unread.
 */
class MovingReplyWorker(appContext: Context, workerParams: WorkerParameters) : Worker(appContext, workerParams) {

    @Inject lateinit var prefs: Preferences
    @Inject lateinit var messageRepo: MessageRepository
    @Inject lateinit var signalRepo: SignalRepository
    @Inject lateinit var contactsRepo: ContactRepository
    @Inject lateinit var notificationManager: NotificationManager

    override fun doWork(): Result {
        // One at a time: two messages at once would each look up the speed.
        synchronized(LOCK) { answer() }
        return Result.success()
    }

    private fun answer() {
        if (!prefs.movingReply.get()) return
        val signalId = inputData.getString(SIGNAL_ID)
        val textId = inputData.getLong(TEXT_ID, -1)
        val (key, send) = (if (signalId != null) forSignal(signalId) else forText(textId)) ?: return

        val now = System.currentTimeMillis()
        if (MovingReply.answeredLately(prefs.movingReplyAnswered.get(), key, now)) return
        if (!MovingReply.mayLook(prefs.movingReplyStill.get(), now)) return
        if (!SpeedCheck.isMoving(applicationContext)) {
            prefs.movingReplyStill.set(System.currentTimeMillis())
            return
        }
        // Looking took a while. Somebody who has read it since is at the phone and can answer.
        if (signalId != null) { if (forSignal(signalId) == null) return } else if (forText(textId) == null) return
        if (!prefs.movingReply.get()) return

        // Noted before sending: one that fails is shown as not sent, and is not tried over and over.
        prefs.movingReplyAnswered.set(
            MovingReply.noteAnswered(prefs.movingReplyAnswered.get(), key, System.currentTimeMillis())
        )
        val body = prefs.movingReplyText.get().ifBlank { applicationContext.getString(R.string.moving_reply_default) }
        runCatching { send(body) }
            .onSuccess { Timber.i("moving reply: answered one message") }
            .onFailure { Timber.w(it, "moving reply: not sent") }
    }

    private fun forText(id: Long): Pair<String, (String) -> Unit>? {
        if (!prefs.movingReplyTexts.get()) return null
        val message: Message = messageRepo.getUnmanagedMessage(id) ?: return null
        if (message.isMe() || message.read) return null
        if (!MovingReply.isFresh(message.date, System.currentTimeMillis())) return null
        if (!contactsRepo.isContact(message.address)) return null
        val key = MovingReply.textKey(message.threadId)
        return key to { body ->
            val sent = messageRepo.sendNewMessages(message.subId, listOf(message.address), body, listOf(), false)
            sent.forEach { noteSent(key, it.date) }
            // The inbox reads a conversation's unread mark off its last message, which is now ours.
            messageRepo.markUnread(listOf(message.threadId))
        }
    }

    private fun forSignal(id: String): Pair<String, (String) -> Unit>? {
        if (!prefs.movingReplySignal.get() || !prefs.signalEnabled.get()) return null
        val message = Realm.getDefaultInstance().use { realm ->
            val row = realm.where(SignalMessage::class.java).equalTo("id", id).findFirst() ?: return null
            realm.copyFromRealm(row)
        }
        val key = message.threadKey
        if (message.outgoing || message.read || !key.startsWith("direct:")) return null
        if (!MovingReply.isFresh(message.date, System.currentTimeMillis())) return null
        // Signal messages rarely carry a number now; the account's own contact list knows it.
        val number = message.senderNumber.ifBlank { signalRepo.smsNumberFor(key).orEmpty() }
        if (number.isBlank() || !contactsRepo.isContact(number)) return null
        if (signalRepo.isRequest(key) || signalRepo.isBlocked(key)) return null
        return key to { body -> noteSent(key, signalRepo.send(key, body)) }
    }

    private fun noteSent(key: String, date: Long) =
        prefs.movingReplySent.set(MovingReply.noteSent(prefs.movingReplySent.get(), key, date))

    override fun getForegroundInfo() = ForegroundInfo(
        0,
        notificationManager.getForegroundNotificationForWorkersOnOlderAndroids()
    )

    companion object {
        private const val TEXT_ID = "textId"
        private const val SIGNAL_ID = "signalId"
        private val LOCK = Any()

        /** A text or picture message that has just been filed and announced. Groups are left alone. */
        fun offerText(context: Context, prefs: Preferences, messageId: Long, people: Int) {
            if (people != 1 || !prefs.movingReply.get() || !prefs.movingReplyTexts.get()) return
            start(context, "moving-reply-text-$messageId", workDataOf(TEXT_ID to messageId))
        }

        fun offerSignal(context: Context, prefs: Preferences, message: SignalMessage) {
            if (!prefs.movingReply.get() || !prefs.movingReplySignal.get()) return
            if (message.outgoing || !message.threadKey.startsWith("direct:")) return
            if (message.body.isBlank() && message.attachments.isBlank()) return
            start(context, "moving-reply-signal-${message.id}", workDataOf(SIGNAL_ID to message.id))
        }

        private fun start(context: Context, name: String, data: androidx.work.Data) {
            if (!SpeedCheck.hasBackground(context)) return
            runCatching {
                WorkManager.getInstance(context).enqueueUniqueWork(
                    name,
                    ExistingWorkPolicy.KEEP,
                    OneTimeWorkRequestBuilder<MovingReplyWorker>()
                        .setInputData(data)
                        .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                        .build()
                )
            }.onFailure { Timber.w(it, "moving reply: not started") }
        }
    }
}
