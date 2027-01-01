/*
 * Copyright (C) 2025
 *
 * This file is part of QUIK.
 *
 * QUIK is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * QUIK is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with QUIK.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.wanderwildwood.kotozute.worker

import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.Worker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import com.wanderwildwood.kotozute.blocking.BlockingClient
import com.wanderwildwood.kotozute.interactor.UpdateBadge
import com.wanderwildwood.kotozute.manager.ActiveConversationManager
import com.wanderwildwood.kotozute.manager.NotificationManager
import com.wanderwildwood.kotozute.manager.ShortcutManager
import com.wanderwildwood.kotozute.repository.BackupRepository
import com.wanderwildwood.kotozute.repository.ContactRepository
import com.wanderwildwood.kotozute.repository.ConversationRepository
import com.wanderwildwood.kotozute.repository.MessageContentFilterRepository
import com.wanderwildwood.kotozute.repository.MessageRepository
import com.wanderwildwood.kotozute.repository.SignalRepository
import com.wanderwildwood.kotozute.repository.ScheduledMessageRepository
import com.wanderwildwood.kotozute.repository.SyncRepository
import com.wanderwildwood.kotozute.util.Preferences
import javax.inject.Inject

class InjectionWorkerFactory @Inject constructor(
    private val conversationRepo: ConversationRepository,
    private val blockingClient: BlockingClient,
    private val prefs: Preferences,
    private val messageRepo: MessageRepository,
    private val updateBadge: UpdateBadge,
    private val shortcutManager: ShortcutManager,
    private val scheduledMessageRepository: ScheduledMessageRepository,
    private val notificationManager: NotificationManager,
    private val activeConversationManager: ActiveConversationManager,
    private val syncRepo: SyncRepository,
    private val filterRepo: MessageContentFilterRepository,
    private val contactRepo: ContactRepository,
    private val signalRepo: SignalRepository,
    private val backupRepo: BackupRepository,

) : WorkerFactory() {
    override fun createWorker(
        appContext: Context,
        workerClassName: String,
        workerParameters: WorkerParameters
    ): ListenableWorker? {
        val instance = Class
            .forName(workerClassName)
            .asSubclass(Worker::class.java)
            .getDeclaredConstructor(Context::class.java, WorkerParameters::class.java)
            .newInstance(appContext, workerParameters)

        when (instance) {
            is HousekeepingWorker ->
                instance.scheduledMessageRepository = scheduledMessageRepository
            is BackupWorker -> {
                instance.backupRepo = backupRepo
                instance.prefs = prefs
                instance.notificationManager = notificationManager
            }
            is SignalSyncWorker -> {
                instance.signalRepo = signalRepo
                instance.prefs = prefs
            }
            is MovingReplyWorker -> {
                instance.prefs = prefs
                instance.messageRepo = messageRepo
                instance.signalRepo = signalRepo
                instance.contactsRepo = contactRepo
                instance.notificationManager = notificationManager
            }
            is ReceiveSmsWorker -> {
                instance.signalRepo = signalRepo
                instance.conversationRepo  = conversationRepo
                instance.blockingClient = blockingClient
                instance.prefs = prefs
                instance.messageRepo = messageRepo
                instance.shortcutManager = shortcutManager
                instance.notificationManager = notificationManager
                instance.updateBadge =  updateBadge
                instance.filterRepo = filterRepo
                instance.contactsRepo = contactRepo
            }
            is ReceiveMmsWorker -> {
                instance.signalRepo = signalRepo
                instance.syncRepo = syncRepo
                instance.activeConversationManager = activeConversationManager
                instance.conversationRepo = conversationRepo
                instance.blockingClient = blockingClient
                instance.prefs = prefs
                instance.messageRepo = messageRepo
                instance.shortcutManager = shortcutManager
                instance.notificationManager = notificationManager
                instance.updateBadge = updateBadge
                instance.filterRepo = filterRepo
                instance.contactsRepo = contactRepo
            }
        }

        return instance
    }
}