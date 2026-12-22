/*
 * Copyright (C) 2017 Moez Bhatti <moez.bhatti@gmail.com>
 *
 * This file is part of QKSMS.
 *
 * QKSMS is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * QKSMS is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with QKSMS.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.wanderwildwood.kotozute.feature.blocking.filters

import android.content.DialogInterface
import androidx.core.widget.doAfterTextChanged
import android.view.LayoutInflater
import android.view.View
import androidx.appcompat.app.AlertDialog
import com.jakewharton.rxbinding2.view.clicks
import com.uber.autodispose.android.lifecycle.scope
import com.uber.autodispose.autoDisposable
import com.wanderwildwood.kotozute.R
import com.wanderwildwood.kotozute.common.base.QkController
import com.wanderwildwood.kotozute.common.util.Colors
import com.wanderwildwood.kotozute.common.util.extensions.setBackgroundTint
import com.wanderwildwood.kotozute.common.util.extensions.setTint
import com.wanderwildwood.kotozute.common.util.extensions.turnsAPageOnSwipe
import com.wanderwildwood.kotozute.common.widget.PreferenceView
import com.wanderwildwood.kotozute.injection.appComponent
import com.wanderwildwood.kotozute.model.MessageContentFilterData
import com.wanderwildwood.kotozute.util.tryOrNull
import io.reactivex.Observable
import io.reactivex.subjects.PublishSubject
import io.reactivex.subjects.Subject
import javax.inject.Inject
import com.wanderwildwood.kotozute.databinding.MessageContentFiltersControllerBinding
import com.wanderwildwood.kotozute.databinding.MessageContentFiltersAddDialogBinding
import com.wanderwildwood.kotozute.common.util.einkDialog
import android.view.WindowManager

class MessageContentFiltersController : QkController<MessageContentFiltersView, MessageContentFiltersState,
        MessageContentFiltersPresenter>(), MessageContentFiltersView {

    private val binding get() = MessageContentFiltersControllerBinding.bind(containerView!!)

    @Inject override lateinit var presenter: MessageContentFiltersPresenter
    @Inject lateinit var colors: Colors

    private val adapter = MessageContentFiltersAdapter()
    private val saveFilterSubject: Subject<MessageContentFilterData> = PublishSubject.create()

    init {
        appComponent.inject(this)
        retainViewMode = RetainViewMode.RETAIN_DETACH
        layoutRes = R.layout.message_content_filters_controller
    }

    override fun onAttach(view: View) {
        super.onAttach(view)
        presenter.bindIntents(this)
        setTitle(R.string.message_content_filters_title)
        showBackButton(true)
    }

    override fun onViewCreated() {
        super.onViewCreated()
        binding.add.setBackgroundTint(colors.theme().theme)
        binding.add.setTint(colors.theme().textPrimary)
        adapter.emptyView = binding.empty
        binding.filters.adapter = adapter
        binding.filters.turnsAPageOnSwipe()
    }

    override fun render(state: MessageContentFiltersState) {
        adapter.updateData(state.filters)
    }

    override fun removeFilter(): Observable<Long> = adapter.removeMessageContentFilter
    override fun addFilter(): Observable<*> = binding.add.clicks()
    override fun saveFilter(): Observable<MessageContentFilterData> = saveFilterSubject

    override fun showAddDialog() {
        val dialogBinding = MessageContentFiltersAddDialogBinding.inflate(LayoutInflater.from(activity))
        val layout = dialogBinding.root

        (0 until dialogBinding.addDialog.childCount)
            .map { index -> dialogBinding.addDialog.getChildAt(index) }
            .mapNotNull { view -> view as? PreferenceView }
            .map { preference -> preference.clicks().map { preference } }
            .let { Observable.merge(it) }
            .autoDisposable(scope())
            .subscribe {
                it.checkbox.isChecked = !it.checkbox.isChecked
                dialogBinding.caseSensitivity.isEnabled = !dialogBinding.regexp.checkbox.isChecked
            }

        val dialog = activity!!.einkDialog()
                .setView(layout)
                .setPositiveButton(R.string.message_content_filters_dialog_create, null)
                .setNegativeButton(R.string.button_cancel) { _, _ -> }
        // The words are what the dialog is for: the cursor goes in and the keyboard comes up, asked
        // by the window itself (a request from the field alone is dropped while the window is new).
        val alert = dialog.create()
        alert.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        alert.show()
        // Set after show(), so that a filter that cannot be saved keeps the dialog open and says why.
        alert.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            if (saveFilterIfValid(dialogBinding)) alert.dismiss()
        }
        dialogBinding.input.doAfterTextChanged {
            dialogBinding.dialogTitle.setText(R.string.message_content_filters_dialog_title)
        }
        dialogBinding.input.requestFocus()
    }

    private fun saveFilterIfValid(dialogBinding: MessageContentFiltersAddDialogBinding): Boolean {
        val isRegex = dialogBinding.regexp.checkbox.isChecked
        val text = dialogBinding.input.text.toString().trim()
        val problem = when {
            text.isEmpty() -> R.string.message_content_filters_dialog_error_empty
            // Not logged: the pattern is the person's own words.
            isRegex && tryOrNull(logOnError = false) { Regex(text) } == null ->
                R.string.message_content_filters_dialog_error_invalid_regex
            else -> null
        }
        if (problem != null) {
            // In the title's place: the field's own error bubble would cover the buttons.
            dialogBinding.dialogTitle.setText(problem)
            return false
        }
        saveFilterSubject.onNext(
            MessageContentFilterData(
                text,
                dialogBinding.caseSensitivity.checkbox.isChecked && !isRegex,
                isRegex,
                dialogBinding.contacts.checkbox.isChecked
            )
        )
        return true
    }

}
