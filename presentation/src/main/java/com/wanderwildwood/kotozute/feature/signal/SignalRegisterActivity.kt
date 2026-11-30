package com.wanderwildwood.kotozute.feature.signal

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import com.wanderwildwood.kotozute.R
import com.wanderwildwood.kotozute.common.base.QkThemedActivity
import com.wanderwildwood.kotozute.common.util.extensions.setVisible
import com.wanderwildwood.kotozute.databinding.SignalRegisterActivityBinding
import com.wanderwildwood.kotozute.repository.SignalRepository
import com.wanderwildwood.kotozute.signalstore.TypedNumber
import dagger.android.AndroidInjection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * Registering a number as a Signal account on this phone.
 *
 * Any number that can get a text or a call: it does not have to be this phone's SIM. When it
 * is on another phone, the code arrives there, and the screen says so.
 *
 * The other way in is [SignalLinkActivity], which is right for almost everyone. This is for
 * the person with no other phone to link to — installing Signal for the first time, through
 * this app.
 *
 * The screen leads with what it costs, before anything is typed, because the cost is not
 * recoverable by tapping back: Signal allows one primary device per number, so registering
 * here deregisters that number's Signal wherever else it is and drops its linked devices.
 *
 * Steps are shown and hidden in one screen rather than pushed. The flow genuinely goes
 * backwards — a captcha can be demanded again, a code can be resent or asked for by voice —
 * and a back stack that has to be unwound to allow that is a worse machine than a visibility.
 */
class SignalRegisterActivity : QkThemedActivity() {

    @Inject lateinit var signalRepo: SignalRepository

    private lateinit var binding: SignalRegisterActivityBinding

    /**
     * Carried rather than kept in the repository, so abandoning leaves nothing behind.
     *
     * Also written to a private file by [remember] (see [RegisterProgress]) and read back by [restore], for
     * [RegisterProgress.WINDOW_MS] at most. Leaving for the text message that holds the code is the
     * whole of this flow when this app is the default messaging app, and the screen must be
     * where it was left when that person comes back -- whether the activity survived or was
     * rebuilt, or was backed out of and opened again from the menu. Cleared as soon as the
     * account exists or the attempt is refused, so nothing is left sitting on disk.
     */
    private var sessionId: String? = null
    private var number: String = ""

    /**
     * Which way the last code was asked for.
     *
     * The screen said "Code sent" either way, so asking to be called looked exactly like
     * doing nothing -- and on a number that cannot receive short-code texts, which is the
     * whole reason the voice option exists, that is the moment someone most needs to be told
     * something is happening.
     */
    private var askedForACall = false

    /**
     * The server's proof-of-person challenge, when this screen was opened from a message Signal
     * held up rather than to register. Then it is only the captcha: the same page and the same
     * web view, answered with [SignalRepository.answerProof] instead of a registration step.
     */
    private val proofChallenge: String? by lazy { intent.getStringExtra(EXTRA_PROOF_CHALLENGE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        AndroidInjection.inject(this)
        super.onCreate(savedInstanceState)
        binding = SignalRegisterActivityBinding.inflate(layoutInflater)
        setContentView(binding.root)
        showBackButton(true)
        if (proofChallenge != null) {
            title = getString(R.string.signal_proof_title)
            startProof()
            return
        }
        title = getString(R.string.signal_register_title)

        binding.send.setOnClickListener {
            askedForACall = false
            val typed = binding.number.text.toString()
            when (val tidied = TypedNumber.normalize(typed, countryOfThisPhone())) {
                TypedNumber.Result.Empty -> Unit
                TypedNumber.Result.NeedsCountryCode ->
                    binding.status.setText(R.string.signal_register_needs_country_code)
                is TypedNumber.Result.Number -> {
                    // What is sent is what the field shows. And a country code taken from the
                    // SIM is said back first, for a second tap: guessed wrong, it would text the
                    // code to somebody else's phone.
                    val shown = typed.trim()
                    binding.number.setText(tidied.e164)
                    if (tidied.guessedCountry && shown != tidied.e164) {
                        binding.status.text = getString(R.string.signal_register_confirm_number, tidied.e164)
                    } else {
                        number = tidied.e164
                        step(R.string.signal_register_working) { signalRepo.registerBegin(number) }
                    }
                }
            }
        }

        binding.verify.setOnClickListener {
            val id = sessionId ?: return@setOnClickListener
            val code = binding.code.text.toString().trim()
            step(R.string.signal_register_working) { signalRepo.registerVerify(id, code, number) }
        }

        binding.unlock.setOnClickListener {
            val id = sessionId ?: return@setOnClickListener
            val pin = binding.pin.text.toString().trim()
            if (pin.isEmpty()) return@setOnClickListener
            // Emptied as it is sent, so a refused PIN is never left sitting in the field.
            binding.pin.setText("")
            step(R.string.signal_register_working) { signalRepo.registerPin(id, pin, number) }
        }
        binding.callInstead.setOnClickListener {
            askedForACall = true
            val id = sessionId ?: return@setOnClickListener
            step(R.string.signal_register_working) { signalRepo.registerResend(id, voice = true) }
        }

        binding.saveName.setOnClickListener { saveName() }

        showStagingSwitchIfDebug()
        restore()
    }

    /**
     * The country this phone is in, as a two-letter code: the SIM's, or failing that the
     * network's. Only ever used to read a number typed without its country code, and said
     * back before anything is sent. Null when neither is known.
     */
    private fun countryOfThisPhone(): String? = runCatching {
        val telephony = getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager
        telephony?.simCountryIso?.takeIf { it.isNotBlank() }
            ?: telephony?.networkCountryIso?.takeIf { it.isNotBlank() }
    }.getOrNull()

    private val progress by lazy {
        val prefs = getSharedPreferences(PROGRESS_FILE, Context.MODE_PRIVATE)
        RegisterProgress(object : RegisterProgress.Store {
            override fun read(): Map<String, String> =
                prefs.all.mapNotNull { (k, v) -> (v as? String)?.let { k to it } }.toMap()

            // commit(), not apply(): the screen is about to be left for the messaging app and
            // the process may be killed there before an asynchronous write lands.
            override fun write(values: Map<String, String>) {
                val e = prefs.edit().clear()
                values.forEach { (k, v) -> e.putString(k, v) }
                e.commit()
            }
        })
    }

    private fun remember() {
        val id = sessionId ?: return
        progress.codeSent(id, number, askedForACall)
    }

    private fun forget() = progress.forget()

    /**
     * Puts the code step back if this screen was left a moment ago. Works whether the activity
     * was rebuilt or the process was killed, because the state is read from the private store
     * and not from the instance. The code field itself is never saved.
     */
    private fun restore() {
        val saved = progress.resume() ?: return
        sessionId = saved.sessionId
        number = saved.number
        askedForACall = saved.askedForACall
        binding.number.setText(number)
        binding.warning.setVisible(false)
        binding.numberStep.setVisible(false)
        binding.codeStep.setVisible(true)
        binding.status.setText(R.string.signal_register_code_sent)
    }

    /**
     * The staging switch, on debug builds only.
     *
     * ⚠ It does **not** take effect until the process restarts, and the row says so rather
     * than pretending otherwise. The environment decides which servers everything uses and is
     * read once at startup, before Dagger builds the stores that keep a configuration -- so
     * flipping it under a running app would move some things and not others, which is the
     * incoherent state `SignalNetworkConfig.environment` exists to prevent.
     *
     * Living on this screen rather than in Settings is deliberate: this is the only flow that
     * has any use for it, and a release build never shows it at all.
     */
    private fun showStagingSwitchIfDebug() {
        if (!com.wanderwildwood.kotozute.BuildConfig.DEBUG) return

        @Suppress("DEPRECATION")
        val prefs = android.preference.PreferenceManager.getDefaultSharedPreferences(this)
        binding.staging.setVisible(true)
        binding.staging.isChecked = prefs.getBoolean(STAGING_PREF, false)
        binding.staging.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(STAGING_PREF, checked).apply()
            if (checked) binding.status.setText(R.string.signal_register_staging_on)
        }
    }

    /**
     * Sends the profile name, the last step of registering.
     *
     * ⚠ Not routed through [step], and not a [SignalRepository.Registration] either. By the
     * time this runs the account **already exists** -- it was created by the call before this
     * one -- so a failure here is not a failure to register, and rendering it as one would
     * tell somebody their account did not happen when it did, and invite them to start over
     * against a number that is now taken by this very phone. It fails as itself: the account
     * stands, the name did not save, and the button can simply be pressed again.
     */
    private fun saveName() {
        val given = binding.givenName.text.toString().trim()
        val family = binding.familyName.text.toString().trim()
        // Signal's own rule, from `ProfileName.serialize`: no given name is no name at all,
        // whatever the family field says. Refused here so the trip is not wasted.
        if (given.isEmpty()) {
            binding.status.setText(R.string.signal_register_name_hint)
            return
        }

        binding.status.setText(R.string.signal_register_naming)
        binding.saveName.isEnabled = false
        CoroutineScope(Dispatchers.IO).launch {
            val failure = signalRepo.registerSetProfileName(given, family)
            withContext(Dispatchers.Main) {
                binding.saveName.isEnabled = true
                if (failure == null) {
                    binding.nameStep.setVisible(false)
                    binding.status.setText(R.string.signal_register_named)
                } else {
                    binding.status.text = getString(
                        R.string.signal_register_name_failed,
                        say(SignalWording.profileName(failure))
                    )
                }
            }
        }
    }

    /**
     * Runs one step off the main thread and renders whatever comes back.
     *
     * Every button goes through here so that no path can leave the screen showing the previous
     * step's message while a request is in flight — which on a panel that redraws slowly reads
     * as the tap not having registered, and invites a second one.
     */
    private fun step(working: Int, body: suspend () -> SignalRepository.Registration) {
        binding.status.setText(working)
        setButtonsEnabled(false)
        CoroutineScope(Dispatchers.IO).launch {
            val result = body()
            withContext(Dispatchers.Main) {
                setButtonsEnabled(true)
                render(result)
            }
        }
    }

    private fun setButtonsEnabled(enabled: Boolean) {
        binding.send.isEnabled = enabled
        binding.verify.isEnabled = enabled
        binding.callInstead.isEnabled = enabled
        binding.unlock.isEnabled = enabled
    }

    private fun render(result: SignalRepository.Registration) = when (result) {
        is SignalRepository.Registration.NeedsCaptcha -> {
            sessionId = result.sessionId
            // ⛔ Not with the SOCKS proxy on. The puzzle is a web page, and Android's WebView
            // goes out on its own, outside every connection the proxy covers: loading it would
            // tell signalcaptchas.org this phone's address. Said, rather than done quietly.
            if (com.wanderwildwood.kotozute.signalstore.SignalNetworkConfig.proxyOn()) {
                binding.status.setText(R.string.signal_register_captcha_proxy)
            } else {
                binding.status.setText(R.string.signal_register_captcha)
                showCaptcha()
            }
        }


        is SignalRepository.Registration.CodeSent -> {
            sessionId = result.sessionId
            binding.captcha.setVisible(false)
            binding.warning.setVisible(false)
            binding.numberStep.setVisible(false)
            binding.codeStep.setVisible(true)
            binding.scroll.post { binding.scroll.scrollTo(0, 0) }
            binding.status.setText(
                if (askedForACall) R.string.signal_register_calling
                else R.string.signal_register_code_sent
            )
            remember()
        }

        is SignalRepository.Registration.NeedsPin -> {
            sessionId = result.sessionId
            binding.captcha.setVisible(false)
            binding.numberStep.setVisible(false)
            binding.codeStep.setVisible(false)
            binding.pinStep.setVisible(true)
            binding.scroll.post { binding.scroll.scrollTo(0, 0) }
            // Every refusal says how many tries are left: running out is not a wait, it is the
            // PIN's data deleted.
            val tries = result.triesRemaining
            binding.status.text = when {
                tries == null -> getString(R.string.signal_register_pin_needed)
                tries == 1 -> getString(R.string.signal_register_pin_wrong_one)
                else -> getString(R.string.signal_register_pin_wrong, "$tries")
            }
            // Not kept: the PIN check's credentials are memory-only, so it cannot be resumed.
            forget()
        }

        is SignalRepository.Registration.Registered -> {
            binding.pinStep.setVisible(false)
            binding.captcha.setVisible(false)
            // The warning is about taking a number over, which has now happened. Leaving it
            // above the name step would push that step down the same way the captcha was.
            binding.warning.setVisible(false)
            binding.numberStep.setVisible(false)
            binding.codeStep.setVisible(false)
            // The account exists from here. The name is the one thing still missing, and it
            // is asked for now rather than left to a settings screen nobody would think to
            // visit: an account with no profile name is not obviously broken from the inside,
            // only from the outside, where every correspondent sees a bare number.
            binding.nameStep.setVisible(true)
            forget()
            binding.scroll.post { binding.scroll.scrollTo(0, 0) }
            binding.status.setText(R.string.signal_register_done)
        }

        is SignalRepository.Registration.Failed -> {
            binding.pinStep.setVisible(false)
            // ⚠ Puts the number step back. [showCaptcha] hides it, so without this a refused
            // captcha or a rejected number left the screen with a message and no way to try
            // again -- the dead end that hiding it would otherwise create.
            binding.captcha.setVisible(false)
            binding.warning.setVisible(true)
            binding.numberStep.setVisible(true)
            forget()
            binding.scroll.post { binding.scroll.scrollTo(0, 0) }
            binding.status.text = getString(
                R.string.signal_register_failed,
                say(SignalWording.registration(result.failure))
            )
        }
    }

    /**
     * Signal's own captcha, in a web view.
     *
     * It has to be a web page: the challenge is served and scored by Signal, and nothing here
     * can solve or forge one. All this does is watch for the `signalcaptcha://` URL the page
     * finishes on and take the token out of it.
     *
     * JavaScript is on because the page is a captcha and does not work without it. Nothing
     * else is granted: no file access, no storage, and no other origin is followed — a
     * navigation away from Signal's own host is refused rather than loaded, so a redirect
     * cannot turn this into a general browser pointed wherever a page fancies.
     */
    @Suppress("SetJavaScriptEnabled")
    private fun showCaptcha(
        url: String = com.wanderwildwood.kotozute.signalstore.SignalNetworkConfig.currentCaptchaUrl()
    ) {
        // ⚠ **The step above has to go, or the captcha lands below the fold.**
        //
        // This screen is one scrolling column and the captcha sits under the number step, so
        // showing it without hiding anything left it starting at y=622 on an 800px panel: a
        // ~180px sliver at the very bottom, with the line telling somebody to solve it scrolled
        // off entirely. Measured on the emulator at the Kompakt's own 480x800.
        //
        // What that looks like from the outside is a button that does nothing. The request had
        // gone, the server had answered, the WebView had loaded the challenge -- and the screen
        // still showed a number field and "Send me a code", so the natural thing to do was press
        // it again.
        //
        // There is nothing else to do at this moment, so nothing else is shown: the warning has
        // been read, and the number cannot be changed without a new session anyway.
        binding.warning.setVisible(false)
        binding.numberStep.setVisible(false)
        binding.captcha.setVisible(true)
        // A column that was scrolled down stays scrolled down when its contents change.
        binding.scroll.post { binding.scroll.scrollTo(0, 0) }
        binding.captcha.settings.javaScriptEnabled = true
        binding.captcha.settings.allowFileAccess = false
        binding.captcha.settings.allowContentAccess = false
        binding.captcha.settings.domStorageEnabled = false

        binding.captcha.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val url = request?.url?.toString().orEmpty()
                if (url.startsWith(CAPTCHA_SCHEME)) {
                    onCaptchaSolved(url.removePrefix(CAPTCHA_SCHEME))
                    return true
                }
                // Only Signal's own captcha host is followed. Anything else is not part of
                // this exchange and has no business loading inside it.
                return request?.url?.host != CAPTCHA_HOST
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                if (url != null && url.startsWith(CAPTCHA_SCHEME)) {
                    view?.stopLoading()
                    onCaptchaSolved(url.removePrefix(CAPTCHA_SCHEME))
                }
            }
        }
        // ⚠ Follows the environment. A production captcha token is refused by staging and
        // the reverse is true too, and the refusal reads as "solve it again" -- which never
        // succeeds, however many times it is tried.
        binding.captcha.loadUrl(url)
    }

    /**
     * Upstream's `RecaptchaProofActivity`: its own captcha page (`RECAPTCHA_PROOF_URL`), and the
     * answer goes back with the challenge. Leaving without solving it changes nothing; the
     * message stays not sent, with the tap still on it.
     */
    private fun startProof() {
        binding.warning.setVisible(false)
        binding.numberStep.setVisible(false)
        if (com.wanderwildwood.kotozute.signalstore.SignalNetworkConfig.proxyOn()) {
            binding.status.setText(R.string.signal_register_captcha_proxy)
            return
        }
        binding.status.setText(R.string.signal_register_captcha)
        showCaptcha(com.wanderwildwood.kotozute.signalstore.SignalNetworkConfig.currentProofCaptchaUrl())
    }

    private fun onProofSolved(challenge: String, token: String) {
        binding.captcha.setVisible(false)
        binding.status.setText(R.string.signal_register_working)
        CoroutineScope(Dispatchers.IO).launch {
            val taken = runCatching { signalRepo.answerProof(challenge, token) }.getOrDefault(false)
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                if (taken) finish() else binding.status.setText(R.string.signal_proof_failed)
            }
        }
    }

    private fun onCaptchaSolved(token: String) {
        proofChallenge?.let { onProofSolved(it, token); return }
        val id = sessionId ?: return
        binding.captcha.setVisible(false)
        // The token is single-use and short-lived, and it is not ours to keep: it goes
        // straight back to the server that issued the challenge, and is never logged.
        step(R.string.signal_register_working) { signalRepo.registerCaptcha(id, token) }
    }

    companion object {
        /** Read by [com.wanderwildwood.kotozute.common.QKApplication] at startup. */
        private const val STAGING_PREF = "signalStaging"

        private const val PROGRESS_FILE = "signal_register_progress"

        private const val CAPTCHA_HOST = "signalcaptchas.org"
        private const val CAPTCHA_SCHEME = "signalcaptcha://"

        private const val EXTRA_PROOF_CHALLENGE = "proofChallenge"

        fun intent(context: Context) = Intent(context, SignalRegisterActivity::class.java)

        /** Only the captcha, answering the proof-of-person [challenge] a send was refused with. */
        fun proofIntent(context: Context, challenge: String) =
            intent(context).putExtra(EXTRA_PROOF_CHALLENGE, challenge)
    }
}
