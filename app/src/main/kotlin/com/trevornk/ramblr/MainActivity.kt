package com.trevornk.ramblr

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/**
 * Launcher / main settings screen: the status row, then rows grouped by what you come here to
 * do (Speech and text, Starting dictation, Your recordings, Privacy and data, More). Each row
 * opens its own Activity; BehaviorActivity, InvocationActivity and DataLogsActivity show one
 * section per launch (see their EXTRA_SECTION). This used to be one continuous ScrollView
 * holding every row for every category directly -- see git history before #93 for that version.
 *
 * The onboarding wizard (dialogs + advance/finish state machine) stays owned by this Activity
 * rather than moving to any of the category screens: it's a cross-cutting flow that touches
 * Transcription, Cleanup, and Streaming Preview state in sequence, so splitting it across those
 * screens would mean either duplicating the dialog logic or having each screen reach into its
 * siblings' prefs. SetupActivity's "Redo setup walkthrough" row hands off to this Activity via
 * [EXTRA_START_WALKTHROUGH] rather than re-implementing any wizard step itself.
 */
class MainActivity : BaseSettingsActivity() {

    private lateinit var statusSubtitle: TextView
    private lateinit var setupRowSub: TextView
    private lateinit var transcriptionRowSub: TextView
    private lateinit var cleanupRowSub: TextView
    private lateinit var cloudRowSub: TextView
    private lateinit var vocabularyRowSub: TextView
    private lateinit var invocationRowSub: TextView
    private lateinit var voiceKeyboardRowSub: TextView
    private lateinit var historyRowSub: TextView
    private lateinit var audioFilesRowSub: TextView
    private lateinit var floatingIconRowSub: TextView
    private lateinit var diagnosticsRowSub: TextView
    private lateinit var sections: LinearLayout
    private lateinit var serviceKilledBanner: View
    private lateinit var staleComponentBanner: View

    // First-run wizard state (#6). Tracked in-memory so a dialog already on screen is never
    // duplicated by a stray onResume, and reset per Activity instance so a fresh launch always
    // re-shows the intro while setup remains incomplete.
    private var onboardingIntroShown = false
    private var onboardingDialog: android.app.AlertDialog? = null

    // Sticky forced re-entry (#H4). "Redo setup walkthrough" / a Status-row tap forces the intro
    // via advanceOnboardingStep(force = true), but the intro's own "Get started" button (and the
    // mic/accessibility steps that resume via onResume) call the *unforced* advance -- which, for a
    // returning user whose onboarding_complete is already true, refuses to advance, dead-ending the
    // wizard on screen 1. Keeping the forced flag for the whole re-entry session and OR-ing it into
    // every advance call is what carries the user past the intro. Cleared when the wizard finishes
    // or is explicitly abandoned, so it never re-nags on a later onResume.
    private var walkthroughForced = false

    // #H6: tracks whether we've already requested mic permission this session, so the mic step can
    // tell a fresh never-asked state (shouldShowRequestPermissionRationale is also false there)
    // apart from a permanent "don't ask again" denial -- the latter makes requestPermissions a
    // silent no-op that would otherwise loop the wizard on the mic dialog forever.
    private var micPermissionAsked = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // A fold/rotation recreates this Activity mid-wizard; without restoring "the wizard has
        // started", OnboardingWizard.shouldAdvance stops advancing the moment Accessibility gets
        // enabled (its shouldShow signal clears) and strands the wizard before the
        // transcription/cleanup/streaming steps (#80). Fold-posture change while in system
        // Settings is the *normal* way this happens on a Fold.
        walkthroughForced = savedInstanceState?.getBoolean(STATE_WALKTHROUGH_FORCED) ?: false
        onboardingIntroShown = savedInstanceState?.getBoolean(STATE_ONBOARDING_INTRO_SHOWN) ?: false
        // The invocation choice is persisted before leaving for mic/system settings. A process
        // recreation must resume that chosen path rather than asking the user to choose again.
        if (onboardingSetupModeOrNull() != null) onboardingIntroShown = true

        val root = vertical(0, 0)

        val header = TextView(this).apply {
            text = "Ramblr"
            textSize = 32f
            setPadding(dp(24), dp(64), dp(24), dp(24))
        }
        root.addView(header)

        // #156 guard rail: the invisible-toggle recovery banner. Built unconditionally and
        // shown/hidden in refresh() (the #L16 lesson from BehaviorActivity's iconHiddenRow --
        // the triggering state changes precisely while this Activity is paused, in system
        // Settings), so onResume picks up a fresh kill immediately.
        serviceKilledBanner = buildServiceKilledBanner()
        root.addView(serviceKilledBanner)

        // #258 stale-component banner: same build-once/toggle-in-refresh pattern, same reason --
        // an automation macro flips enabled_accessibility_services while this Activity is paused.
        staleComponentBanner = buildStaleComponentBanner()
        root.addView(staleComponentBanner)

        // Status row -- tapping it (re-)launches the setup walkthrough when setup isn't done yet
        // (#52); once ready it's just informational, same as before.
        val statusRow = settingsRow("Status", "Checking...") { onStatusRowTapped() }
        statusSubtitle = statusRow.findViewWithTag("subtitle")
        root.addView(statusRow)

        root.addView(settingsRow(
            getString(R.string.dictation_advanced_title),
            getString(R.string.dictation_advanced_subtitle),
        ) {
            startActivity(Intent(this, AdvancedSettingsActivity::class.java))
        })

        sections = vertical(0, 0)
        root.addView(sections)

        sections.addView(sectionHeader("Speech and text"))

        sections.addView(settingsRow(
            "Dictation mode",
            getString(R.string.dictation_guided_subtitle),
            icon = R.drawable.ic_settings_tune,
        ) {
            startActivity(Intent(this, DictationPresetsActivity::class.java))
        })

        val transcriptionRow = settingsRow("Speech recognition", "Checking...", icon = R.drawable.ic_settings_mic) {
            startActivity(Intent(this, TranscriptionActivity::class.java))
        }
        transcriptionRowSub = transcriptionRow.findViewWithTag("subtitle")
        sections.addView(transcriptionRow)

        val cleanupRow = settingsRow("AI cleanup", "Checking...", icon = R.drawable.ic_settings_auto_awesome) {
            startActivity(Intent(this, CleanupActivity::class.java))
        }
        cleanupRowSub = cleanupRow.findViewWithTag("subtitle")
        sections.addView(cleanupRow)

        // Personal vocabulary (#217) now opens its own screen together with snippets and smart
        // suggestions, still one tap from here and findable through search.
        val vocabularyRow = settingsRow("Words and snippets", "Checking...", icon = R.drawable.ic_settings_menu_book) {
            startActivity(BehaviorActivity.intent(this, BehaviorActivity.Section.WORDS))
        }
        vocabularyRowSub = vocabularyRow.findViewWithTag("subtitle")
        sections.addView(vocabularyRow)

        val cloudRow = settingsRow("Cloud providers", "Checking...", icon = R.drawable.ic_settings_cloud) {
            startActivity(Intent(this, CloudProviderActivity::class.java))
        }
        cloudRowSub = cloudRow.findViewWithTag("subtitle")
        sections.addView(cloudRow)

        // Live Preview keeps its own screen; its entry point now sits on Recognition, next to
        // the other speech-to-text options.

        sections.addView(sectionHeader("Starting dictation"))

        val floatingIconRow = settingsRow("Floating icon", "Checking...", icon = R.drawable.ic_settings_radio_button_checked) {
            startActivity(BehaviorActivity.intent(this, BehaviorActivity.Section.ICON))
        }
        floatingIconRowSub = floatingIconRow.findViewWithTag("subtitle")
        sections.addView(floatingIconRow)

        // Reports live IME state (#238) and opens the keyboard part of Invocation.
        val voiceKeyboardRow = settingsRow("Voice keyboard", "Checking...", icon = R.drawable.ic_settings_keyboard) {
            startActivity(InvocationActivity.intent(this, InvocationActivity.Section.KEYBOARD))
        }
        voiceKeyboardRowSub = voiceKeyboardRow.findViewWithTag("subtitle")
        sections.addView(voiceKeyboardRow)

        // Invocation-method chooser (#156): the mode and the OS-owned ways to start dictation.
        val invocationRow = settingsRow("Other ways to start", "Checking...", icon = R.drawable.ic_settings_touch_app) {
            startActivity(InvocationActivity.intent(this, InvocationActivity.Section.SHORTCUTS))
        }
        invocationRowSub = invocationRow.findViewWithTag("subtitle")
        sections.addView(invocationRow)

        sections.addView(settingsRow(
            "Recording",
            "Auto-stop after silence, silence threshold",
            icon = R.drawable.ic_settings_settings_suggest,
        ) { startActivity(BehaviorActivity.intent(this, BehaviorActivity.Section.DICTATION)) })

        sections.addView(sectionHeader("Your recordings"))

        // Top-level History entry (#283): opens the viewer directly; with history off it lands
        // on the History screen's toggle instead.
        val historyRow = settingsRow("History", "Checking...", icon = R.drawable.ic_settings_history) {
            startActivity(
                DataLogsActivity.intent(this, DataLogsActivity.Section.HISTORY)
                    .putExtra(DataLogsActivity.EXTRA_SHOW_HISTORY, true)
            )
        }
        historyRowSub = historyRow.findViewWithTag("subtitle")
        sections.addView(historyRow)

        // Audio files (#285): transcribe a recording from the phone or another app, or record a
        // note now and transcribe it later.
        val audioFilesRow = settingsRow(
            getString(R.string.audio_files_row_title),
            getString(R.string.audio_files_row_idle),
            icon = R.drawable.ic_settings_graphic_eq,
        ) { startActivity(Intent(this, AudioFilesActivity::class.java)) }
        audioFilesRowSub = audioFilesRow.findViewWithTag("subtitle")
        sections.addView(audioFilesRow)

        sections.addView(sectionHeader("Privacy and data"))

        sections.addView(settingsRow(
            "Privacy",
            "Apps where Ramblr stays off, turning Ramblr off, automation",
            icon = R.drawable.ic_settings_shield,
        ) { startActivity(BehaviorActivity.intent(this, BehaviorActivity.Section.PRIVACY)) })

        sections.addView(settingsRow(
            "Backup & restore",
            "Save history, logs and settings to an encrypted file, or load one",
            icon = R.drawable.ic_settings_database,
        ) { startActivity(DataLogsActivity.intent(this, DataLogsActivity.Section.BACKUP)) })

        sections.addView(sectionHeader("More"))

        val setupRow = settingsRow("Setup", "Checking...", icon = R.drawable.ic_settings_build) {
            startActivity(Intent(this, SetupActivity::class.java))
        }
        setupRowSub = setupRow.findViewWithTag("subtitle")
        sections.addView(setupRow)

        val diagnosticsRow = settingsRow("Diagnostics", "Checking...", icon = R.drawable.ic_settings_bolt) {
            startActivity(DataLogsActivity.intent(this, DataLogsActivity.Section.DIAGNOSTICS))
        }
        diagnosticsRowSub = diagnosticsRow.findViewWithTag("subtitle")
        sections.addView(diagnosticsRow)

        // Self-update lives in the github flavor only, so it's looked up reflectively and the row
        // simply doesn't exist on storefront builds (see selfUpdateSettingsActivityClass).
        selfUpdateSettingsActivityClass()?.let { activityClass ->
            sections.addView(settingsRow("Updates", "Check for and manage app updates", icon = R.drawable.ic_settings_system_update) {
                startActivity(Intent(this, activityClass))
            })
        }

        setContentView(ScrollView(this).apply {
            setBackgroundColor(attrColor(android.R.attr.colorBackground))
            addView(root)
        })

        // The wizard requests mic permission itself as one of its steps; only auto-request here
        // for a returning user who's already past onboarding.
        val alreadyOnboarded = !OnboardingWizard.shouldShow(
            accessibilityEnabled = WhisperAccessibilityService.instance != null,
            onboardingComplete = prefs().getBoolean(KEY_ONBOARDING_COMPLETE, false)
        )
        // Only auto-request permissions for a returning (already-onboarded) user: during onboarding
        // the wizard owns the mic ask, and the notification ask is deferred until after onboarding.
        // Mic + notifications go in ONE requestPermissions call (M13): two back-to-back calls both
        // using request code 1 could cancel each other on some Android versions, so the mic prompt
        // might never appear. Notifications (#56) never block a download if declined -- see
        // DownloadNotifications. Notifications are asked for once only (NotificationPermissionAsk);
        // Setup's "Notifications" row turns them on later.
        if (alreadyOnboarded) {
            val needed = mutableListOf<String>()
            if (!hasPerm(Manifest.permission.RECORD_AUDIO)) needed += Manifest.permission.RECORD_AUDIO
            val notificationsGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                hasPerm(Manifest.permission.POST_NOTIFICATIONS)
            if (NotificationPermissionAsk.shouldAutoAsk(Build.VERSION.SDK_INT, notificationsGranted, NotificationPermissionAsk.alreadyAsked(this))) {
                needed += Manifest.permission.POST_NOTIFICATIONS
                NotificationPermissionAsk.markAsked(this)
            }
            if (needed.isNotEmpty()) ActivityCompat.requestPermissions(this, needed.toTypedArray(), 1)
        }

        handleWalkthroughIntent(intent)
        refresh()

        // Part 5, first-run scheduling (github flavor only): a fresh install's notify toggle
        // defaults to true (see SelfUpdatePrefs.KEY_NOTIFY_ENABLED), but until now nothing ever
        // called SelfUpdateCheckWorker.schedule() for a user who never opens the Updates screen
        // and flips the toggle off/on -- so the periodic check silently never started. Hooked
        // into onCreate (not onResume): this codebase has no existing "run once per
        // install/process" idiom to mirror (onboarding's KEY_ONBOARDING_COMPLETE tracks wizard
        // completion, not a general first-run marker), and onCreate already fires far less often
        // than onResume, so calling schedule() here is a small enough redundancy to accept rather
        // than invent a new one-shot-marker mechanism for this alone -- enqueueUniquePeriodicWork
        // + KEEP (see SelfUpdateCheckWorker.schedule) makes every repeat call a harmless no-op
        // regardless. Reflective lookup because SelfUpdateCheckWorker/SelfUpdatePrefs live in
        // src/github/ and this Activity is compiled into every flavor including storefront,
        // which never has those classes at all -- mirrors this Activity's own
        // selfUpdateSettingsActivityClass() Class.forName pattern.
        scheduleSelfUpdateCheckIfEnabled()

        // #254: the out-of-app half of the #258 recovery story. Idempotent (KEEP), so calling it
        // on every onCreate is a no-op once scheduled. Unlike the self-update scheduling above
        // this needs no reflection -- ServiceRecoveryWorker is in src/main and exists in every
        // flavor, because an automation-broken accessibility service is not a github-only problem.
        ServiceRecoveryWorker.schedule(this)
    }

    /** No-op on the storefront flavor (ClassNotFoundException, caught silently) -- see call
     *  site's kdoc in [onCreate] for why this must be reflective rather than a direct reference. */
    private fun scheduleSelfUpdateCheckIfEnabled() {
        try {
            val prefsClass = Class.forName("com.trevornk.ramblr.SelfUpdatePrefs")
            val prefsInstance = prefsClass.getField("INSTANCE").get(null)
            val notifyEnabled = prefsClass.getMethod("isNotifyEnabled", android.content.Context::class.java)
                .invoke(prefsInstance, this) as Boolean
            if (!notifyEnabled) return

            val workerClass = Class.forName("com.trevornk.ramblr.SelfUpdateCheckWorker")
            val companion = workerClass.getField("Companion").get(null)
            companion.javaClass.getMethod("schedule", android.content.Context::class.java)
                .invoke(companion, this)
        } catch (_: ClassNotFoundException) {
            // storefront flavor: these classes don't exist in the compiled classes at all.
        } catch (_: ReflectiveOperationException) {
            // Defensive: a reflection signature mismatch must not crash app launch.
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleWalkthroughIntent(intent)
    }

    /** Setup's "Redo setup walkthrough" row hands off here rather than duplicating any
     *  wizard-dialog logic (#93) -- see this class's own kdoc. */
    private fun handleWalkthroughIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_START_WALKTHROUGH, false) == true) {
            intent.removeExtra(EXTRA_START_WALKTHROUGH)
            startWalkthrough()
        }
    }

    private fun floatingIconSubtitle(): String {
        // The on/off switch for the ring itself moved onto this screen, so say when it's hidden.
        if (IconHiddenState.isHidden(this)) return "Off — the ring is hidden"
        val shown = when (RingVisibilityMode.read(this)) {
            RingVisibilityMode.ALWAYS -> "Always shown"
            RingVisibilityMode.KEYBOARD -> "Shown while the keyboard is open"
            RingVisibilityMode.TEXT_FIELD -> "Shown while a text field is selected"
        }
        val peek = if (AutoPeekToggle.isEnabled(this)) "slides to the edge when idle" else "stays in place"
        return "$shown, $peek"
    }

    /** `SelfUpdateSettingsActivity` exists only in the github flavor; null on storefront builds,
     *  where the class isn't compiled in at all. */
    @Suppress("UNCHECKED_CAST")
    private fun selfUpdateSettingsActivityClass(): Class<out android.app.Activity>? = try {
        Class.forName("com.trevornk.ramblr.SelfUpdateSettingsActivity") as Class<out android.app.Activity>
    } catch (_: ClassNotFoundException) {
        null
    }

    override fun onResume() {
        super.onResume() // sets the #35 foreground flag via BaseSettingsActivity
        refresh()
        advanceOnboarding()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_ONBOARDING_INTRO_SHOWN, onboardingIntroShown)
        outState.putBoolean(STATE_WALKTHROUGH_FORCED, walkthroughForced)
    }

    override fun onDestroy() {
        // The wizard dialog would otherwise leak its window on recreation (WindowLeaked) and
        // vanish; onResume of the new instance re-advances the wizard to the right step (#80).
        onboardingDialog?.dismiss()
        onboardingDialog = null
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(c: Int, p: Array<String>, r: IntArray) {
        super.onRequestPermissionsResult(c, p, r); refresh(); advanceOnboarding()
    }

    private fun refresh() {
        val audio = hasPerm(Manifest.permission.RECORD_AUDIO)
        val acc = WhisperAccessibilityService.instance != null
        val useLocal = prefs().getBoolean("use_local", true)
        // Any configured non-LOCAL transcription-capable provider counts as "has a cloud key", not
        // just OpenAI, so a Gemini-only cloud-transcription user isn't stuck on "Setup required" (M8).
        val hasKey = hasConfiguredCloudTranscription(ProviderChainStore.load(this)) { entry ->
            ProviderCredentialStore.isConfiguredOrLegacy(this, entry)
        }
        val hasModel = transcriptionModelReady()
        val setupMode = onboardingSetupMode()
        val imeEnabled = isVoiceKeyboardEnabled()

        setupRowSub.text = if (setupMode == OnboardingSetupMode.VOICE_KEYBOARD) {
            when {
                audio && imeEnabled -> "Permission and Ramblr Voice enabled"
                !audio && !imeEnabled -> "Audio permission and Ramblr Voice needed"
                !audio -> "Audio permission needed"
                else -> "Ramblr Voice needs enabling"
            }
        } else {
            SetupActivity.subtitle(hasAudio = audio, hasAccessibility = acc)
        }
        transcriptionRowSub.text = TranscriptionActivity.subtitle(this)
        cleanupRowSub.text = CleanupActivity.subtitle(this)
        cloudRowSub.text = CloudProviderActivity.subtitle(this)
        vocabularyRowSub.text = vocabularyMainRowSubtitleText(VocabularyEditor.terms(this).size)
        invocationRowSub.text = InvocationActivity.subtitle(this)
        voiceKeyboardRowSub.text = invocationVoiceKeyboardSubtitleText(voiceKeyboardStatus())
        historyRowSub.text = DataLogsActivity.historyRowSubtitle(this)
        audioFilesRowSub.text = AudioFilesActivity.rowSubtitle(this)
        floatingIconRowSub.text = floatingIconSubtitle()
        diagnosticsRowSub.text = DataLogsActivity.diagnosticsSubtitle(this)
        serviceKilledBanner.visibility =
            if (InvocationGuardRail.shouldShowBanner(this)) View.VISIBLE else View.GONE

        // #258: the inactive component is listed (or Ramblr was stripped) and the user didn't
        // ask for that. On the advanced tier repair it silently -- the intent is unambiguous and
        // a self-healing service beats a banner. Otherwise explain it, once.
        staleComponentBanner.visibility = View.GONE
        when (InvocationGuardRail.staleComponentAction(this)) {
            StaleComponentAction.REPAIR_TO_ACTIVE ->
                if (InvocationSecureSettings.repairToActiveComponent(this)) {
                    toast("Ramblr's accessibility service was restored")
                    // #254: the repair just fixed the very condition the notification reports, so
                    // drop it here rather than leaving it until the next worker tick.
                    ServiceRecoveryNotifications.cancel(this)
                } else if (!InvocationGuardRail.staleBannerDismissed(this)) {
                    staleComponentBanner.visibility = View.VISIBLE
                }
            StaleComponentAction.OFFER_RECOVERY ->
                if (!InvocationGuardRail.staleBannerDismissed(this)) {
                    staleComponentBanner.visibility = View.VISIBLE
                }
            // #254: the loss is over. WhisperAccessibilityService.onServiceConnected also cancels,
            // but it only fires when the service actually rebinds in this process -- a user whose
            // service came back some other way (or whose process was already running) would
            // otherwise stare at a "Ramblr was turned off" notification, open the app to fix it,
            // and find it still there for up to 15 minutes. Opening the app must clear it.
            StaleComponentAction.NONE -> ServiceRecoveryNotifications.cancel(this)
        }

        // Ready logic -- see OnboardingWizard.isSetupComplete for what "ready" means (#52).
        val ready = OnboardingWizard.isSetupComplete(
            audioGranted = audio,
            accessibilityEnabled = acc,
            transcriptionLocal = useLocal,
            hasLocalModel = hasModel,
            hasApiKey = hasKey,
            setupMode = setupMode,
            imeEnabled = imeEnabled,
        )

        statusSubtitle.text = when {
            !ready -> "Setup required — tap to finish setup"
            setupMode == OnboardingSetupMode.VOICE_KEYBOARD -> "Ready — select Ramblr Voice to dictate"
            else -> "Ready — tap the overlay dot to dictate"
        }
        statusSubtitle.setTextColor(if (ready) attrColor(com.google.android.material.R.attr.colorPrimary) else attrColor(android.R.attr.textColorSecondary))
    }

    private fun hasPerm(p: String) = ContextCompat.checkSelfPermission(this, p) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun onboardingSetupModeOrNull(): OnboardingSetupMode? = prefs()
        .getString(KEY_ONBOARDING_SETUP_MODE, null)
        ?.let { stored -> OnboardingSetupMode.entries.firstOrNull { it.name == stored } }

    private fun onboardingSetupMode(): OnboardingSetupMode =
        onboardingSetupModeOrNull() ?: OnboardingSetupMode.FLOATING_BUTTON

    private fun selectOnboardingSetupMode(mode: OnboardingSetupMode) {
        prefs().edit().putString(KEY_ONBOARDING_SETUP_MODE, mode.name).apply()
    }

    private fun isVoiceKeyboardEnabled(): Boolean {
        val manager = getSystemService(InputMethodManager::class.java) ?: return false
        return manager.enabledInputMethodList.any {
            it.packageName == packageName && it.serviceName == RamblrImeService::class.java.name
        }
    }

    /**
     * The keyboard's live OS state (#238). Default-ness is compared with [componentEquals], not
     * string equality: the OS stores DEFAULT_INPUT_METHOD in whichever flatten form it likes and
     * a real device uses the short one, so a plain compare reports "not default" on the very
     * device where it is.
     */
    private fun voiceKeyboardStatus(): VoiceKeyboardStatus {
        val default = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        val isDefault = default != null && componentEquals(
            default,
            ComponentName(this, RamblrImeService::class.java).flattenToString(),
        )
        return resolveVoiceKeyboardStatus(isEnabled = isVoiceKeyboardEnabled(), isDefault = isDefault)
    }

    // --- #156 guard rail: "Ramblr was turned off by the system shortcut switch" banner ---

    /**
     * The recovery banner for the invisible-toggle kill (#156): the OS disables the whole
     * service when its last shortcut is removed in system Settings, silently and with the app
     * closed. Detection is [InvocationGuardRail.shouldShowBanner] (pure decision:
     * [shouldShowServiceKilledBanner], unit-tested); this just builds the card once -- visibility
     * is owned by [refresh], mirroring how the other rows update.
     *
     * Tap = the best available recovery per tier: with WRITE_SECURE_SETTINGS granted, a true
     * one-tap re-enable (raw write to enabled_accessibility_services, preserving other services'
     * entries); base tier deep-links straight to Ramblr's own Accessibility page where the
     * enable switch lives. Dismiss = quiet until a FRESH kill (the dismissal is cleared when the
     * service next connects), so the banner never turns into a nag.
     */
    private fun buildServiceKilledBanner(): View {
        val banner = vertical(dp(16), dp(12)).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(withAlpha(attrColor(com.google.android.material.R.attr.colorPrimary), 0x22))
            }
            layoutParams = android.widget.LinearLayout.LayoutParams(LP_MATCH, LP_WRAP).apply {
                setMargins(dp(16), 0, dp(16), dp(8))
            }
            visibility = View.GONE
        }
        banner.addView(TextView(this).apply {
            text = "Ramblr was turned off by the system shortcut switch"
            textSize = 16f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(attrColor(android.R.attr.textColorPrimary))
        })
        banner.addView(TextView(this).apply {
            text = if (InvocationSecureSettings.canWrite(this@MainActivity))
                "Tap to turn it back on."
            else
                "Tap to open its Accessibility page and turn it back on."
            textSize = 14f
            setTextColor(attrColor(android.R.attr.textColorSecondary))
            setPadding(0, dp(4), 0, 0)
        })
        val dismiss = TextView(this).apply {
            text = "Dismiss"
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(attrColor(com.google.android.material.R.attr.colorPrimary))
            setPadding(dp(8), dp(8), dp(8), dp(4))
            setOnClickListener {
                InvocationGuardRail.dismissBanner(this@MainActivity)
                refresh()
            }
        }
        banner.addView(dismiss)
        banner.setOnClickListener { onServiceKilledBannerTapped() }
        return banner
    }

    /**
     * The #258 recovery banner: Ramblr's accessibility service is off because something outside
     * the app named the wrong service component -- in practice an automation macro holding a
     * stale component after a mode switch, which AMS then strips from
     * `enabled_accessibility_services` because the named component is PM-disabled.
     *
     * Only shown on the base tier (the advanced tier repairs silently in [refresh]) or when a
     * repair write fails. Tap deep-links to the service's own Accessibility page where the enable
     * switch lives; dismiss stays quiet until the service next connects, matching the #156
     * banner's non-nagging contract.
     */
    private fun buildStaleComponentBanner(): View {
        val banner = vertical(dp(16), dp(12)).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(withAlpha(attrColor(com.google.android.material.R.attr.colorPrimary), 0x22))
            }
            layoutParams = android.widget.LinearLayout.LayoutParams(LP_MATCH, LP_WRAP).apply {
                setMargins(dp(16), 0, dp(16), dp(8))
            }
            visibility = View.GONE
        }
        banner.addView(TextView(this).apply {
            text = "Ramblr's accessibility service was turned off"
            textSize = 16f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(attrColor(android.R.attr.textColorPrimary))
        })
        banner.addView(TextView(this).apply {
            text = staleComponentBannerText(InvocationServiceMode.currentMode(this@MainActivity))
            textSize = 14f
            setTextColor(attrColor(android.R.attr.textColorSecondary))
            setPadding(0, dp(4), 0, 0)
        })
        banner.addView(TextView(this).apply {
            text = "Dismiss"
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(attrColor(com.google.android.material.R.attr.colorPrimary))
            setPadding(dp(8), dp(8), dp(8), dp(4))
            setOnClickListener {
                InvocationGuardRail.dismissStaleBanner(this@MainActivity)
                refresh()
            }
        })
        // Same recovery target as the #156 banner: advanced tier re-enables in one tap, base tier
        // deep-links to the service's Accessibility page. Reused rather than duplicated -- the
        // two banners differ in WHY the service is off, not in how to turn it back on.
        banner.setOnClickListener { onServiceKilledBannerTapped() }
        return banner
    }

    private fun onServiceKilledBannerTapped() {
        // Advanced tier: true one-tap re-enable via a raw Secure write (#156 memo §3 -- raw
        // writes bypass the invisible-toggle sync, and here that's exactly what we want: restore
        // enabled_accessibility_services without the OS "helpfully" re-syncing shortcuts).
        if (InvocationSecureSettings.reEnableService(this)) {
            toast("Ramblr re-enabled")
            refresh()
            return
        }
        // Base tier: the OS offers no app-side re-enable, so the best path IS the service's own
        // Settings page (resolvable since API 30 = minSdk; the action is a string constant --
        // see InvocationSecureSettings.ACTION_ACCESSIBILITY_DETAILS_SETTINGS -- because the SDK
        // symbol is @hide), where the enable switch is one tap away. Targets whichever component
        // the current #156 mode says should be active (the banner only fires in system-controls
        // mode, so in practice this is SystemControlsAccessibilityService).
        InvocationSecureSettings.openServiceDetailsSettings(this)
    }

    // --- Onboarding wizard (#6/#52/#80/#98) -- kept on MainActivity, see class kdoc ---

    /** Advances the wizard from wherever it's paused, called on every entry point (onResume) and
     *  point the Activity resumes control (onResume, permission results) so a step that requires
     *  leaving the app (mic prompt, Accessibility settings) picks back up automatically. */
    private fun advanceOnboarding() = advanceOnboardingStep(force = walkthroughForced)

    /** Re-enters the walkthrough on demand (#52) -- from the Status row when setup isn't fully
     *  done, or Advanced's "Redo setup walkthrough" row -- always starting from the intro, same
     *  as a fresh install, though steps already satisfied (permissions already granted) are
     *  skipped as usual by [advanceOnboardingStep]'s own `when`. */
    private fun startWalkthrough() {
        onboardingDialog?.dismiss()
        dismissOnboarding()
        walkthroughForced = true
        onboardingIntroShown = false
        prefs().edit().remove(KEY_ONBOARDING_SETUP_MODE).apply()
        // A deliberate "redo" starts the callback-chained steps over from the mode step rather than
        // resuming at whatever step a prior incomplete run left persisted (#L15).
        markOnboardingStep(STEP_MODE)
        advanceOnboardingStep(force = true)
    }

    private fun advanceOnboardingStep(force: Boolean) {
        if (onboardingDialog?.isShowing == true) return
        val accessibilityEnabled = WhisperAccessibilityService.instance != null
        val setupMode = onboardingSetupModeOrNull()
        val complete = prefs().getBoolean(KEY_ONBOARDING_COMPLETE, false)
        val dismissed = prefs().getBoolean(KEY_ONBOARDING_DISMISSED, false)
        if (!OnboardingWizard.shouldAdvance(onboardingIntroShown, force, accessibilityEnabled, complete, dismissed)) return

        when {
            !onboardingIntroShown || setupMode == null -> {
                onboardingIntroShown = true
                showOnboardingIntro()
            }
            !hasPerm(Manifest.permission.RECORD_AUDIO) -> showOnboardingMicStep()
            setupMode == OnboardingSetupMode.FLOATING_BUTTON && !accessibilityEnabled ->
                showOnboardingAccessibilityStep()
            setupMode == OnboardingSetupMode.VOICE_KEYBOARD && !isVoiceKeyboardEnabled() ->
                showOnboardingVoiceKeyboardStep()
            // Resume the callback-chained steps 4/5 at the furthest one reached, so process death
            // mid-onboarding doesn't drop the user back to the mode step (#L15).
            else -> when (prefs().getString(KEY_ONBOARDING_STEP, STEP_MODE)) {
                STEP_TRY -> showOnboardingTryStep()
                STEP_STREAMING -> showOnboardingStreamingStep()
                STEP_CLEANUP -> showOnboardingCleanupStep()
                else -> showOnboardingModeStep()
            }
        }
    }

    /** Persists the furthest onboarding dialog reached so it can be resumed after process death (#L15). */
    private fun markOnboardingStep(step: String) {
        prefs().edit().putString(KEY_ONBOARDING_STEP, step).apply()
    }

    /** Whether the Status row's "tap to finish setup" affordance should do anything (#52) --
     *  mirrors [refresh]'s own ready computation so tapping Status while "Ready" is a no-op. */
    private fun onStatusRowTapped() {
        val ready = OnboardingWizard.isSetupComplete(
            audioGranted = hasPerm(Manifest.permission.RECORD_AUDIO),
            accessibilityEnabled = WhisperAccessibilityService.instance != null,
            transcriptionLocal = prefs().getBoolean("use_local", true),
            hasLocalModel = transcriptionModelReady(),
            hasApiKey = hasConfiguredCloudTranscription(ProviderChainStore.load(this)) { entry ->
                ProviderCredentialStore.isConfiguredOrLegacy(this, entry)
            },
            setupMode = onboardingSetupMode(),
            imeEnabled = isVoiceKeyboardEnabled(),
        )
        if (!ready) startWalkthrough()
    }

    private fun dismissOnboarding() { onboardingDialog = null }

    /** A top-level "Not now" that abandons the wizard entirely (as opposed to a mid-wizard "Skip"
     *  that continues to the next step): drops the forced-re-entry stickiness so a returning user
     *  who bailed out isn't re-nagged on the next onResume (#H4). */
    private fun abandonWalkthrough() {
        walkthroughForced = false
        // Remembered across launches so the wizard stays away until the user re-enters it from the
        // Status row or "Redo setup walkthrough".
        prefs().edit().putBoolean(KEY_ONBOARDING_DISMISSED, true).apply()
        onboardingIntroShown = false
        dismissOnboarding()
    }

    private fun finishOnboarding() {
        prefs().edit().putBoolean(KEY_ONBOARDING_COMPLETE, true).remove(KEY_ONBOARDING_STEP).apply()
        // #98: belt-and-suspenders alongside the OnboardingWizard.shouldAdvance fix -- resetting
        // this here means even a future logic change to shouldAdvance can't silently reintroduce
        // the same "wizard state never clears" class of bug.
        onboardingIntroShown = false
        walkthroughForced = false // #H4: forced re-entry ends when the wizard completes
        onboardingDialog = null
        refresh()
    }

    private fun showOnboardingIntro() {
        val page = OnboardingPage(this, "Welcome to Ramblr")
        page.paragraph(
            "Choose how to start dictation. The floating button uses Android Accessibility. " +
                "Ramblr Voice is a keyboard you enable in Android. Both need microphone access."
        )
        page.action("Guided example") {
            page.dialog.dismiss()
            showOnboardingExample(onReturn = ::showOnboardingIntro)
        }
        page.action("Set up floating button") {
            page.dialog.dismiss()
            selectOnboardingSetupMode(OnboardingSetupMode.FLOATING_BUTTON)
            advanceOnboarding()
        }
        page.action("Set up voice keyboard") {
            page.dialog.dismiss()
            selectOnboardingSetupMode(OnboardingSetupMode.VOICE_KEYBOARD)
            advanceOnboarding()
        }
        page.action("Advanced") { openOnboardingAdvanced(page) }
        page.action("Not now") { page.dialog.dismiss(); abandonWalkthrough() }
        onboardingDialog = page.show(onBack = ::abandonWalkthrough)
    }

    private fun openOnboardingAdvanced(page: OnboardingPage) {
        page.dialog.dismiss()
        abandonWalkthrough()
        startActivity(Intent(this, AdvancedSettingsActivity::class.java))
    }

    private fun showOnboardingExample(
        setupMode: OnboardingSetupMode? = null,
        onReturn: () -> Unit,
    ) {
        onboardingDialog = OnboardingGuidedExample.show(this, setupMode, onReturn)
    }

    private fun showOnboardingMicStep() {
        // #H6: after a permanent denial ("don't ask again", or Android 11+'s second denial),
        // requestPermissions is auto-denied with no dialog -- re-prompting would loop the wizard
        // here forever. Detect it (we've asked at least once, the system won't show a rationale,
        // and it's still denied) and route to App info instead, mirroring the restricted-settings
        // Accessibility flow.
        if (micPermissionAsked &&
            !hasPerm(Manifest.permission.RECORD_AUDIO) &&
            !ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.RECORD_AUDIO)
        ) {
            showOnboardingMicPermanentlyDeniedStep()
            return
        }
        onboardingDialog = android.app.AlertDialog.Builder(this)
            .setTitle("Step 1 of 5: Microphone access")
            .setMessage("Ramblr needs the microphone to record what you say before transcribing it.")
            .setOnCancelListener { showOnboardingIntro() }
            .setPositiveButton("Allow microphone") { _, _ ->
                dismissOnboarding()
                micPermissionAsked = true
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            }
            .setNegativeButton("Not now") { _, _ -> abandonWalkthrough() }
            .show()
    }

    /** Mic step's dead-end recovery (#H6): the permission is permanently denied, so the only way
     *  forward is App info -> Permissions -> Microphone -> Allow. Routes there instead of firing a
     *  request that Android silently drops. */
    private fun showOnboardingMicPermanentlyDeniedStep() {
        onboardingDialog = android.app.AlertDialog.Builder(this)
            .setTitle("Step 1 of 5: Microphone access")
            .setMessage(
                "Microphone access is turned off for Ramblr, and Android won't ask again from " +
                    "here. Ramblr can't record without it.\n\n" +
                    "Tap below to open Ramblr's App info, then choose Permissions → Microphone " +
                    "→ Allow, and come back here."
            )
            .setOnCancelListener { showOnboardingIntro() }
            .setPositiveButton("Open App info") { _, _ ->
                dismissOnboarding()
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        android.net.Uri.fromParts("package", packageName, null),
                    )
                )
            }
            .setNegativeButton("Not now") { _, _ -> abandonWalkthrough() }
            .show()
    }

    private fun showOnboardingAccessibilityStep() {
        // #44 follow-up: a sideloaded install (GitHub Releases, not Play Store) hits Android 13+'s
        // Restricted Settings block here -- the toggle on the next screen will silently refuse to
        // turn on with zero explanation. Previously this dialog only *explained* the block in text
        // while still routing to Accessibility Settings, where the tap would fail again exactly as
        // before -- the user had to notice, back out, and find App info on their own. Now the
        // primary button routes to App info FIRST when blocked, so the flow is a real fix instead
        // of just a warning: unblock there, come back, onResume() re-runs this same step, and since
        // isBlocked() is now false the button correctly points at Accessibility Settings instead.
        val blocked = RestrictedSettingsCheck.isBlocked(this)
        val message = if (blocked) {
            "Ramblr uses Android's Accessibility service for one narrow reason: to insert " +
                "dictated text into whatever text field is currently focused. It doesn't replace your " +
                "keyboard and doesn't run background automation.\n\n" +
                "\u26a0\ufe0f Since Ramblr was installed outside the Play Store, Android blocks the " +
                "Accessibility toggle by default (a security feature, not a bug) until you allow it " +
                "once per install.\n\n" +
                "Tap below to open Ramblr's App info, then:\n" +
                "1. Tap the \u22ee menu in the top-right corner\n" +
                "2. Choose \"Allow restricted settings\"\n" +
                "3. Come back here"
        } else {
            "Ramblr uses Android's Accessibility service for one narrow reason: to insert " +
                "dictated text into whatever text field is currently focused. It doesn't replace your " +
                "keyboard and doesn't run background automation.\n\n" +
                "On the next screen, look for \"Ramblr\" in the list and turn it on."
        }
        onboardingDialog = android.app.AlertDialog.Builder(this)
            .setTitle("Step 2 of 5: Turn on Accessibility")
            .setMessage(message)
            .setOnCancelListener { showOnboardingIntro() }
            .setPositiveButton(if (blocked) "Open App info" else "Open Accessibility Settings") { _, _ ->
                dismissOnboarding()
                if (blocked) {
                    startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.fromParts("package", packageName, null),
                        )
                    )
                } else {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
            }
            .setNegativeButton("Not now") { _, _ -> abandonWalkthrough() }
            .show()
    }

    private fun showOnboardingVoiceKeyboardStep() {
        onboardingDialog = android.app.AlertDialog.Builder(this)
            .setTitle("Step 2 of 5: Enable Ramblr Voice")
            .setMessage(
                "Android controls which keyboards are enabled. On the next screen, enable " +
                    "Ramblr Voice, then return here. Ramblr will not enable or select itself.\n\n" +
                    "When you want to dictate, select Ramblr Voice using Android's keyboard switch."
            )
            .setOnCancelListener { showOnboardingIntro() }
            .setPositiveButton("Open Keyboard Settings") { _, _ ->
                dismissOnboarding()
                startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
            }
            .setNegativeButton("Not now") { _, _ -> abandonWalkthrough() }
            .show()
    }

    private fun showOnboardingModeStep() {
        markOnboardingStep(STEP_MODE)
        val recommended = OnboardingGuidedExample.recommendedModel()
        val selected = prefs().getString("model_name", "").orEmpty()
        val local = prefs().getBoolean("use_local", true)
        val target = MODEL_CATALOG.firstOrNull { local && it.archive == selected } ?: recommended
        val modelFiles = LocalTranscriber.modelFiles(this, target)
        val ready = modelFiles == LocalTranscriber.ModelFiles.READY
        val page = OnboardingPage(this, "Transcription setup")
        if (ready) {
            page.paragraph("${target.name} is installed.")
        } else {
            val modelStatus = if (modelFiles == LocalTranscriber.ModelFiles.INCOMPLETE) {
                "${target.name} is missing required files."
            } else "On-device dictation needs a model."
            page.paragraph(
                "$modelStatus You can queue ${target.name} " +
                    "(${target.sizeMb} MB) now or download later from Transcription settings. " +
                    "If you are offline, the download waits for a connection."
            )
            page.action("Download ${target.name}") {
                downloadModelWithLicenseConsent(
                    target,
                    onStarted = {
                        // An explicit download can fill the empty local slot. Preserve any
                        // configured model or cloud selection, including on walkthrough replay.
                        if (prefs().getBoolean("use_local", true) &&
                            prefs().getString("model_name", "").isNullOrBlank() &&
                            LocalTranscriber.availableModels(this).all { it == target.archive }
                        ) {
                            prefs().edit().putString("model_name", target.archive).apply()
                        }
                        toast("Download queued for ${target.name}")
                        page.dialog.dismiss()
                        showOnboardingTryStep()
                    },
                    onDeclined = { /* Keep the choices visible after the license dialog closes. */ },
                )
            }
        }
        page.action(if (ready) "Continue" else "Continue without downloading") {
            page.dialog.dismiss()
            showOnboardingTryStep()
        }
        page.action("Advanced") { openOnboardingAdvanced(page) }
        page.action("Back") { page.dialog.dismiss(); showOnboardingIntro() }
        page.action("Not now") { page.dialog.dismiss(); abandonWalkthrough() }
        onboardingDialog = page.show(onBack = ::showOnboardingIntro)
    }

    /** Cloud-credential entry point for [showOnboardingCloudProviderChoiceStep] (#98 revision,
     *  unified post-spaghetti-cleanup): one path for every addable [ProviderKind], including
     *  OpenAI. Writes to [ProviderCredentialStore]'s legacy per-kind slot (#274: onboarding runs
     *  before any chain entry has a stable id, so there is no per-entry slot to write yet --
     *  [ProviderAccountMigration] copies this value onto the entry [enableOnboardingCleanupCloud]
     *  seeds once it gets an id on the next migration pass). Reads via
     *  [ProviderCredentialStore.isConfiguredLegacyByKind] for the same reason. */
    private fun promptOnboardingProviderKey(kind: ProviderKind, onDone: () -> Unit) {
        if (ProviderCredentialStore.isConfiguredLegacyByKind(this, kind)) {
            onDone()
            return
        }
        val label = when (kind) {
            ProviderKind.OPENAI -> "OpenAI"
            ProviderKind.GEMINI -> "Gemini"
            ProviderKind.ANTHROPIC -> "Anthropic"
            ProviderKind.OMNIROUTE -> "OmniRoute"
            else -> kind.name
        }
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = "Paste key"
        }
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle("$label API Key")
            .setMessage("Used only to call $label's API directly from your phone — billed pay-per-use to your own account.")
            .setView(input.apply { setPadding(dp(24), dp(8), dp(24), dp(8)) })
            .setCancelable(false)
            .setPositiveButton("Save", null) // real handler wired below so a blank key doesn't dismiss
            .setNegativeButton("Skip") { _, _ -> dismissOnboarding(); onDone() }
            .create()
        // Override Save so a blank entry shows an inline error and keeps the dialog open instead of
        // silently proceeding with no key stored (which then leaves the user on "Setup required"
        // with no explanation) -- "Skip" is the explicit no-key path (M12).
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val entered = input.text.toString().trim()
                if (entered.isBlank()) {
                    input.error = "Enter a key, or tap Skip"
                } else {
                    ProviderCredentialStore.setLegacyByKind(this, kind, entered)
                    dismissOnboarding()
                    dialog.dismiss()
                    refresh()
                    onDone()
                }
            }
        }
        onboardingDialog = dialog
        dialog.show()
    }

    /**
     * Cleanup onboarding step (#98, revised): optional, off by default, same Local/Cloud shape
     * as Transcription. Neither Cloud nor On-device is labeled "recommended" here -- there is no
     * verified latency data comparing Gemini vs OpenAI (the "Gemini is faster" idea floating
     * around this project traced back to an unverifiable eval-report reference that turned out
     * not to exist in the repo, and a real live side-by-side check found Gemini's latency
     * inconsistent, sometimes much slower, not clearly faster). Cloud vs Local is described
     * factually (cloud needs a key and network; on-device can be slow on a phone under memory
     * pressure, as Trevor's was independently measured to be) without a speed claim on either
     * side; if Cloud is chosen, [showOnboardingCloudProviderChoiceStep] lets the user pick
     * Gemini or OpenAI directly with no bias toward either.
     */
    private fun showOnboardingCleanupStep() {
        markOnboardingStep(STEP_CLEANUP)
        val recommendedLocal = LOCAL_CLEANUP_MODEL_CATALOG.firstOrNull { it.recommended } ?: LOCAL_CLEANUP_MODEL_CATALOG.first()
        onboardingDialog = android.app.AlertDialog.Builder(this)
            .setTitle("Step 4 of 5: Clean up dictation with AI? (optional)")
            .setMessage(
                "Cleanup rewrites your raw dictation to fix grammar, punctuation, and filler words — " +
                    "off by default.\n\nCloud: uses your own API key (Gemini or OpenAI, your choice) — " +
                    "no download, and doesn't compete with your phone's other apps for memory.\n\n" +
                    "On-device: downloads \"${recommendedLocal.name}\" and keeps the text on this phone, " +
                    "but on a phone that's also running lots of other apps, it can sometimes be too slow " +
                    "to finish and fall back to raw text."
            )
            .setCancelable(false)
            .setPositiveButton("Use cloud") { _, _ ->
                dismissOnboarding()
                showOnboardingCloudProviderChoiceStep()
            }
            .setNegativeButton("Use on-device") { _, _ ->
                dismissOnboarding()
                enableOnboardingCleanupLocal(recommendedLocal) { showOnboardingStreamingStep() }
            }
            // #174: the label asserts an end state ("leave off"), so the handler must actually
            // write it. A pure no-op diverged from the label whenever onboarding re-ran on a
            // device with cleanup already on (Advanced -> "Redo setup walkthrough"): the user
            // picked "leave off" and finished with cleanup still enabled. A user re-running
            // setup and choosing this option is expressing intent about the end state, not
            // asking to preserve whatever was configured before.
            .setNeutralButton("Skip (leave off)") { _, _ ->
                dismissOnboarding()
                PostProcessingToggle.setEnabled(this, false)
                showOnboardingStreamingStep()
            }
            .show()
    }

    /** Sub-step of [showOnboardingCleanupStep]'s Cloud choice (#98 revision): lets the user pick
     *  Gemini or OpenAI directly, with neither marked "recommended" -- see the kdoc above for why
     *  no latency claim is made either way. Both are legitimate, inexpensive choices; picking
     *  whichever account the user already has (or wants to try) is a perfectly good reason. */
    private fun showOnboardingCloudProviderChoiceStep() {
        val chain = ProviderChainStore.load(this)
        val geminiHosts = CleanupDestination.consentHostsSummary(onboardingCleanupChainFor(chain, ProviderKind.GEMINI))
        val openAiHosts = CleanupDestination.consentHostsSummary(onboardingCleanupChainFor(chain, ProviderKind.OPENAI))
        val hostNote = if (geminiHosts == openAiHosts) {
            "With on-device transcription, cloud cleanup sends transcribed text to $geminiHosts."
        } else {
            "With on-device transcription, cloud cleanup sends transcribed text to $geminiHosts (Gemini) or $openAiHosts (OpenAI)."
        }
        val fallbackNote = if (DictationModeToggle.allowCloudFallback(this)) {
            " (Cloud fallback is on, so audio may also leave the phone if on-device fails.)"
        } else {
            ""
        }
        onboardingDialog = android.app.AlertDialog.Builder(this)
            .setTitle("Step 4b of 5: Choose a cloud cleanup provider")
            .setMessage(
                "Gemini and OpenAI are both good, inexpensive choices for cleanup. Pick whichever " +
                    "you'd like to use — e.g. one you already have an account or API key for.\n\n" +
                    hostNote + fallbackNote
            )
            .setCancelable(false)
            .setPositiveButton("Gemini") { _, _ ->
                dismissOnboarding()
                enableOnboardingCleanupCloud(ProviderKind.GEMINI)
                promptOnboardingProviderKey(ProviderKind.GEMINI) { showOnboardingStreamingStep() }
            }
            .setNegativeButton("OpenAI") { _, _ ->
                dismissOnboarding()
                enableOnboardingCleanupCloud(ProviderKind.OPENAI)
                promptOnboardingProviderKey(ProviderKind.OPENAI) { showOnboardingStreamingStep() }
            }
            // Escape hatch (M12): a mistaken "Use cloud" tap on the previous step can otherwise
            // not be backed out. "Back" re-shows the cleanup step (Local/Skip still available); no
            // cloud config is seeded until a provider is actually picked above.
            .setNeutralButton("Back") { _, _ -> dismissOnboarding(); showOnboardingCleanupStep() }
            .show()
    }

    /**
     * Onboarding step 4's "Use on-device" branch.
     *
     * Ordering matters (#153): a non-free model must not be *selected* until its license is
     * accepted. This used to write the selection first and prompt afterwards, so cancelling
     * the license dialog left cleanup enabled and pointed at a model that was never
     * installed -- the exact slip F-Droid review caught in fdroiddata!42401.
     *
     * Sequencing matters too (#170): the caller used to invoke this and then advance the wizard
     * on the very next line, but for a not-yet-installed model this only *starts* an
     * asynchronous license dialog, so step 5 and FINISH SETUP stacked over an unanswered consent
     * prompt. [advance] is therefore run by [OnboardingCleanupLocalFlow] instead -- after the
     * license is answered, either way, and never before. See that object for the full rule.
     */
    private fun enableOnboardingCleanupLocal(model: Model, advance: () -> Unit) {
        OnboardingCleanupLocalFlow.start(
            isInstalled = ModelDownloader.isInstalled(this, model),
            commit = { commitOnboardingCleanupLocal(model) },
            advance = advance,
            requestConsent = { onAccepted, onDeclined ->
                downloadModelWithLicenseConsent(
                    model,
                    onStarted = {
                        onAccepted()
                        toast("Downloading ${model.name}...")
                    },
                    onDeclined = onDeclined,
                )
            },
        )
    }

    /** Persists the local-cleanup selection for [model]. Split out of
     *  [enableOnboardingCleanupLocal] so it can be gated behind license consent (#153). */
    private fun commitOnboardingCleanupLocal(model: Model) {
        prefs().edit()
            .putBoolean("use_post_processing", true)
            .putString(KEY_LOCAL_CLEANUP_MODEL_NAME, model.archive)
            .apply()
        // #37/#52 follow-up: add/update only the LOCAL floor entry, never overwrite the whole
        // chain (see ProviderChain.withLocalFloor's kdoc -- the same real regression Trevor hit
        // live applies here too, even though onboarding usually runs on a fresh chain).
        ProviderChainStore.save(this, ProviderChainStore.load(this).withLocalFloor(model.archive))
        CloudFeatureToggle.setCleanupEnabled(this, false)
        refresh()
    }

    /** The dialog in [showOnboardingCleanupStep] already explains that Cloud cleanup sends text
     *  off-device even when transcription stays local, so this also marks that one-time consent
     *  (#23) satisfied -- otherwise Settings' own toggle would show the same warning again right
     *  after onboarding finishes. [kind] is whichever provider the user picked in
     *  [showOnboardingCloudProviderChoiceStep] (Gemini or OpenAI) -- neither is defaulted to
     *  automatically; the model id used is that provider's catalog-recommended entry, falling
     *  back to its hardcoded default constant if the catalog is somehow unavailable. */
    private fun enableOnboardingCleanupCloud(kind: ProviderKind) {
        prefs().edit()
            .putBoolean("use_post_processing", true)
            .putBoolean(KEY_LOCAL_CLEANUP_CONSENT, true)
            .apply()
        // #37/#52 follow-up: seed a default entry for the chosen provider only if the chain has
        // no cloud-capable entry yet -- same non-destructive rule as
        // CleanupActivity.onSelectSimpleCleanup.
        val chain = ProviderChainStore.load(this)
        val updated = onboardingCleanupChainFor(chain, kind)
        if (updated !== chain) {
            ProviderChainStore.save(this, updated)
        }
        CloudFeatureToggle.setCleanupEnabled(this, true)
        refresh()
    }

    private fun onboardingCleanupChainFor(chain: ProviderChain, kind: ProviderKind): ProviderChain {
        if (chain.capableEntriesFor(needsTranscription = false).any { it.kind != ProviderKind.LOCAL }) return chain
        val catalog = ModelCatalogStore.currentCatalog(this)
        // ModelUseCase.CLEANUP filter (#104): recommendedEntryFor(catalog, kind) alone
        // returns the top entry across ALL use cases for kind, so it could recommend a
        // transcription-only model (e.g. gpt-4o-transcribe) as the CLEANUP model this saves
        // to entry.model.
        val model = ModelCatalogResolver.entriesFor(catalog, kind, ModelUseCase.CLEANUP).firstOrNull()?.modelId
            ?: when (kind) {
                ProviderKind.GEMINI -> GeminiCleanupProvider.DEFAULT_MODEL
                else -> PostProcessor.DEFAULT_MODEL
            }
        return ProviderChain(chain.entries + ProviderChainEntry(kind, model))
    }

    /** Streaming live-preview onboarding step (#52, revised): a plain on/off toggle, not a
     *  Local/Cloud choice -- the streaming path is always on-device (#29), there is no cloud
     *  option to offer. "Skip (leave off)" is now the recommended choice: live preview runs a
     *  second on-device model continuously throughout the whole recording, competing for CPU
     *  with local (Parakeet) transcription right as that transcription needs to run at full
     *  speed the moment recording stops -- real, code-confirmed contention (see
     *  StreamingTranscriber's numThreads=2 decode running the entire time the user is talking),
     *  not a guess. This delays the whole pipeline (transcribe -> cleanup -> inject), which is
     *  what actually produces the "cleanup feels slower" perception some users report -- cleanup
     *  itself (a network call) isn't affected by local CPU load, but it starts later when local
     *  transcription had to compete with the streaming model for the phone's cores. */
    private fun showOnboardingStreamingStep() {
        markOnboardingStep(STEP_STREAMING)
        val recommended = STREAMING_MODEL_CATALOG.firstOrNull { it.recommended } ?: STREAMING_MODEL_CATALOG.first()
        onboardingDialog = android.app.AlertDialog.Builder(this)
            .setTitle("Step 5 of 5: Show live text while you speak? (optional)")
            .setMessage(
                "Streaming preview shows your words appearing in the field as you talk, using a small " +
                    "on-device model — always local, nothing is ever sent anywhere for this. The final " +
                    "text after you stop recording still comes from your Transcription + Cleanup " +
                    "settings above; this only changes what's shown while recording.\n\n" +
                    "Recommended off: this model runs continuously while you talk, competing for your " +
                    "phone's CPU with transcription right when recording stops — it can make the final " +
                    "text feel slower to appear, especially if you're also using on-device " +
                    "transcription.\n\nTurning this on downloads \"${recommended.name}\" now."
            )
            .setCancelable(false)
            .setPositiveButton("Turn on") { _, _ ->
                dismissOnboarding()
                enableOnboardingStreaming(recommended)
                showOnboardingTryStep()
            }
            .setNegativeButton("Skip (recommended)") { _, _ -> dismissOnboarding(); showOnboardingTryStep() }
            .show()
    }

    private fun enableOnboardingStreaming(model: Model) {
        prefs().edit()
            .putBoolean(KEY_STREAMING_PREVIEW, true)
            .putString(KEY_STREAMING_MODEL_NAME, model.archive)
            .apply()
        if (!ModelDownloader.isInstalled(this, model)) {
            ModelDownloadWorker.enqueue(this, model)
            toast("Downloading ${model.name}...")
        }
        WhisperAccessibilityService.instance?.reloadStreamingModel()
        refresh()
    }

    /** Whether the configured route has the model files it needs. */
    private fun transcriptionModelReady(): Boolean {
        if (!prefs().getBoolean("use_local", true)) return true
        val selected = prefs().getString("model_name", "")
        val model = MODEL_CATALOG.firstOrNull { it.archive == selected } ?: return false
        return LocalTranscriber.modelFiles(this, model) == LocalTranscriber.ModelFiles.READY
    }

    private fun showOnboardingTryStep() {
        markOnboardingStep(STEP_TRY)
        showOnboardingFinishPage()
    }

    private fun showOnboardingFinishPage() {
        val page = OnboardingPage(this, "Finish setup")
        page.paragraph(OnboardingGuidedExample.routeInstructions(onboardingSetupMode()))
        if (prefs().getBoolean("use_local", true) && !transcriptionModelReady()) {
            page.paragraph(
                "Your selected on-device model is unavailable. You can finish setup now and " +
                    "manage model downloads in Transcription settings."
            )
        }
        page.action("Guided example") {
            page.dialog.dismiss()
            showOnboardingExample(onboardingSetupMode(), ::showOnboardingFinishPage)
        }
        page.action("Finish setup") { page.dialog.dismiss(); finishOnboarding() }
        page.action("Back") { page.dialog.dismiss(); showOnboardingModeStep() }
        onboardingDialog = page.show(onBack = ::showOnboardingModeStep)
    }

    companion object {
        private const val TAG = "MainActivity"
        private const val KEY_LOCAL_CLEANUP_CONSENT = "local_cleanup_consent_seen"
        private const val KEY_ONBOARDING_COMPLETE = "onboarding_complete"
        private const val KEY_ONBOARDING_DISMISSED = "onboarding_dismissed"
        private const val KEY_ONBOARDING_SETUP_MODE = "onboarding_setup_mode"
        /** Instance-state key: whether the wizard already started this session (#80). */
        private const val STATE_WALKTHROUGH_FORCED = "state_walkthrough_forced"
        private const val STATE_ONBOARDING_INTRO_SHOWN = "state_onboarding_intro_shown"
        private const val KEY_STREAMING_PREVIEW = "streaming_preview_enabled"
        private const val KEY_STREAMING_MODEL_NAME = "streaming_model_name"
        private const val KEY_LOCAL_CLEANUP_MODEL_NAME = "local_cleanup_model_name"

        /** Furthest onboarding dialog reached, persisted so the callback-chained steps 4/5 resume
         *  at the right place after process death rather than restarting from the mode step (#L15).
         *  The earlier steps (intro/mic/accessibility) are already state-driven and resume on their
         *  own. Cleared in [finishOnboarding]. */
        private const val KEY_ONBOARDING_STEP = "onboarding_step"
        private const val STEP_MODE = "mode"
        private const val STEP_CLEANUP = "cleanup"
        private const val STEP_STREAMING = "streaming"
        private const val STEP_TRY = "try"

        /** Intent extra SetupActivity sets when handing off "Redo setup walkthrough" back to
         *  this Activity (#93) -- see [handleWalkthroughIntent]. */
        const val EXTRA_START_WALKTHROUGH = "start_walkthrough"
    }
}
