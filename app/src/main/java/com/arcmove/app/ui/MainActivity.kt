package com.arcmove.app.ui

import android.Manifest
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.arcmove.app.BuildConfig
import com.arcmove.app.R
import com.arcmove.app.databinding.ActivityMainBinding
import com.arcmove.app.databinding.ItemMoveCandidateBinding
import com.arcmove.app.engine.FenSanityValidator
import com.arcmove.app.engine.FenValidationResult
import com.arcmove.app.engine.StockfishEngine
import com.arcmove.app.engine.WinProbabilityCalculator
import com.arcmove.app.license.AppConfig
import com.arcmove.app.license.LicenseFormatters
import com.arcmove.app.license.LicenseInfo
import com.arcmove.app.license.LicenseManager
import com.arcmove.app.license.LicenseState
import com.arcmove.app.model.ArcMoveStateHolder
import com.arcmove.app.model.ArcMoveUiState
import com.arcmove.app.model.AssistMode
import com.arcmove.app.model.EngineAnalysisResult
import com.arcmove.app.model.MoveCandidate
import com.arcmove.app.model.PlayerSide
import com.arcmove.app.service.FloatingBubbleService
import com.arcmove.app.service.ScreenCaptureService
import com.arcmove.app.util.AppUpdateChecker
import com.arcmove.app.util.AppVersionInfo
import com.arcmove.app.util.PermissionHelper
import com.arcmove.app.util.PrefsManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var stockfishEngine: StockfishEngine
    private lateinit var prefsManager: PrefsManager
    private lateinit var licenseManager: LicenseManager
    private var analysisJob: Job? = null
    private var licenseCheckJob: Job? = null
    private var appUpdateCheckJob: Job? = null
    private var isAdvancedExpanded: Boolean = false
    private var isConsoleExpanded: Boolean = false
    private var activeGuideDialog: AlertDialog? = null
    private var activeBlockingDialog: AlertDialog? = null
    private var activeUpdateDialog: AlertDialog? = null
    private var dismissedAnnouncementText: String? = null
    private var lastVerifiedAtMs: Long = 0L

    private val overlayPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            refreshPermissionStatuses()
        }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            refreshPermissionStatuses()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        licenseManager = LicenseManager.getInstance(applicationContext)
        if (!licenseManager.hasStoredSession()) {
            redirectToActivationGate(reasonMessage = null)
            return
        }

        val darkNavColor = Color.parseColor("#0F172A")
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(darkNavColor),
            navigationBarStyle = SystemBarStyle.dark(darkNavColor)
        )
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.main) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        stockfishEngine = StockfishEngine(applicationContext)
        prefsManager = PrefsManager(applicationContext)

        if (ArcMoveStateHolder.currentState.calibration == null) {
            prefsManager.loadCalibration()?.let { saved ->
                ArcMoveStateHolder.setCalibration(saved)
            }
        }
        ArcMoveStateHolder.setPlayerSide(prefsManager.loadPlayerSide())
        ArcMoveStateHolder.setSpeedPreset(prefsManager.loadSpeedPreset())
        ArcMoveStateHolder.setClockThresholdSeconds(prefsManager.loadClockThresholdSeconds())

        setupInitialInputs()
        setupListeners()
        observeArcMoveState()
        renderStoredLicensePreview()
        refreshPermissionStatuses()

        handleIncomingIntent(intent)
        runLicenseGateCheck(forceOnline = true)
        runInAppUpdateCheckOnce()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (!::binding.isInitialized) return
        refreshPermissionStatuses()
        if (!licenseManager.hasStoredSession()) {
            redirectToActivationGate(reasonMessage = null)
            return
        }
        val elapsedSinceLastCheck = SystemClock.elapsedRealtime() - lastVerifiedAtMs
        if (elapsedSinceLastCheck >= RESUME_VERIFY_COOLDOWN_MS) {
            runLicenseGateCheck(forceOnline = true)
        }
    }

    override fun onDestroy() {
        activeGuideDialog?.dismiss()
        activeGuideDialog = null
        activeBlockingDialog?.dismiss()
        activeBlockingDialog = null
        activeUpdateDialog?.dismiss()
        activeUpdateDialog = null
        appUpdateCheckJob?.cancel()
        licenseCheckJob?.cancel()
        analysisJob?.cancel()
        if (::stockfishEngine.isInitialized) {
            stockfishEngine.shutdownAsync()
        }
        super.onDestroy()
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_OPEN_MODE_GUIDE, false) == true) {
            intent.removeExtra(EXTRA_OPEN_MODE_GUIDE)
            showModeGuideDialog(highlightMode = ArcMoveStateHolder.currentState.activeMode)
        }
    }

    private fun renderStoredLicensePreview() {
        val session = licenseManager.getCurrentSession() ?: return
        val expiryLabel = LicenseFormatters.formatExpiryForDisplay(session.expiresAt)
        binding.tvLicenseStatusBadge.text = getString(R.string.license_badge_checking)
        binding.tvLicenseStatusBadge.setBackgroundResource(R.drawable.bg_badge_blue)
        binding.tvLicenseStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.arc_blue_accent))
        binding.tvLicenseExpirySummary.text = "Masa berlaku: $expiryLabel"
        renderAnnouncement(session.lastAppConfig?.announcementText)
    }

    private fun runLicenseGateCheck(forceOnline: Boolean) {
        if (licenseCheckJob?.isActive == true) return
        licenseCheckJob = lifecycleScope.launch {
            val state = if (forceOnline) {
                licenseManager.verifyAccessOnStartup()
            } else {
                licenseManager.verifyOfflineOnly()
            }
            lastVerifiedAtMs = SystemClock.elapsedRealtime()
            applyLicenseState(state)
        }
    }

    private fun applyLicenseState(state: LicenseState) {
        if (isFinishing || isDestroyed) return
        when (state) {
            is LicenseState.ValidOnline -> {
                dismissBlockingDialog()
                renderActiveLicenseCard(info = state.info, isOfflineMode = false)
                renderAnnouncement(state.appConfig.announcementText)
            }

            is LicenseState.ValidOffline -> {
                dismissBlockingDialog()
                renderActiveLicenseCard(info = state.info, isOfflineMode = true)
                renderAnnouncement(state.appConfig?.announcementText)
            }

            is LicenseState.Maintenance -> {
                stopOverlayServices()
                showMaintenanceBlockingDialog(state.message)
            }

            is LicenseState.ForceUpdate -> {
                stopOverlayServices()
                showForceUpdateBlockingDialog(state.appConfig)
            }

            is LicenseState.Unactivated -> {
                redirectToActivationGate(state.message)
            }

            is LicenseState.Expired -> {
                redirectToActivationGate(state.message)
            }

            is LicenseState.Revoked -> {
                redirectToActivationGate(state.message)
            }

            is LicenseState.DeviceMismatch -> {
                redirectToActivationGate(state.message)
            }

            is LicenseState.ClockRollback -> {
                redirectToActivationGate(state.message)
            }

            is LicenseState.NetworkError -> {
                redirectToActivationGate(state.message)
            }
        }
    }

    private fun renderActiveLicenseCard(info: LicenseInfo, isOfflineMode: Boolean) {
        if (isOfflineMode) {
            binding.tvLicenseStatusBadge.text = getString(R.string.license_badge_offline)
            binding.tvLicenseStatusBadge.setBackgroundResource(R.drawable.bg_badge_blue)
            binding.tvLicenseStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.arc_blue_accent))
        } else {
            binding.tvLicenseStatusBadge.text = getString(R.string.license_badge_online)
            binding.tvLicenseStatusBadge.setBackgroundResource(R.drawable.bg_badge_ok)
            binding.tvLicenseStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.arc_emerald))
        }

        val expiryLabel = LicenseFormatters.formatExpiryForDisplay(info.expiresAt)
        val modeNote = if (isOfflineMode) " • Grace period offline aktif" else ""
        binding.tvLicenseExpirySummary.text = "Masa berlaku: $expiryLabel$modeNote"
    }

    private fun renderAnnouncement(text: String?) {
        val clean = text?.trim().orEmpty()
        if (clean.isEmpty() || clean == dismissedAnnouncementText) {
            binding.cardAnnouncement.visibility = View.GONE
            return
        }
        binding.tvAnnouncementText.text = clean
        binding.cardAnnouncement.visibility = View.VISIBLE
    }

    private fun showMaintenanceBlockingDialog(message: String) {
        dismissBlockingDialog()
        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.dialog_maintenance_title))
            .setMessage(message)
            .setCancelable(false)
            .setPositiveButton(getString(R.string.btn_retry)) { _, _ ->
                runLicenseGateCheck(forceOnline = true)
            }
            .setNegativeButton(getString(R.string.btn_exit_app)) { _, _ ->
                finishAffinity()
            }
            .create()
        activeBlockingDialog = dialog
        dialog.show()
    }

    private fun showForceUpdateBlockingDialog(appConfig: AppConfig) {
        dismissBlockingDialog()
        val versionSuffix = appConfig.latestVersionName
            .takeIf { it.isNotBlank() }
            ?.let { " versi $it" }
            .orEmpty()
        val body = "Versi ArcMove Anda sudah usang. Silakan perbarui ke$versionSuffix untuk melanjutkan penggunaan."

        val builder = AlertDialog.Builder(this)
            .setTitle(getString(R.string.dialog_force_update_title))
            .setMessage(body)
            .setCancelable(false)
            .setNegativeButton(getString(R.string.btn_exit_app)) { _, _ ->
                finishAffinity()
            }

        val downloadUrl = appConfig.downloadUrl?.trim().orEmpty()
        if (downloadUrl.startsWith("https://", ignoreCase = true) ||
            downloadUrl.startsWith("http://", ignoreCase = true)
        ) {
            builder.setPositiveButton(getString(R.string.btn_update_now)) { _, _ ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(downloadUrl)))
                } catch (_: Exception) {
                    Toast.makeText(this, "Tidak dapat membuka tautan pembaruan.", Toast.LENGTH_SHORT).show()
                }
            }
        } else {
            builder.setPositiveButton(getString(R.string.btn_retry)) { _, _ ->
                runLicenseGateCheck(forceOnline = true)
            }
        }

        val dialog = builder.create()
        activeBlockingDialog = dialog
        dialog.show()
    }

    private fun dismissBlockingDialog() {
        activeBlockingDialog?.dismiss()
        activeBlockingDialog = null
    }

    private fun runInAppUpdateCheckOnce() {
        if (appUpdateCheckJob != null) return
        val checker = AppUpdateChecker(baseUrl = BuildConfig.ARCMOVE_API_BASE_URL)
        appUpdateCheckJob = lifecycleScope.launch {
            val updateInfo = checker.checkForUpdate(BuildConfig.VERSION_CODE) ?: return@launch
            if (isFinishing || isDestroyed) return@launch
            if (activeBlockingDialog?.isShowing == true) return@launch
            showInAppUpdateDialog(updateInfo)
        }
    }

    private fun showInAppUpdateDialog(info: AppVersionInfo) {
        activeUpdateDialog?.dismiss()
        val downloadUrl = AppUpdateChecker.resolveDownloadUrl(info.downloadUrl)
        val openBrowser = {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(downloadUrl)))
            } catch (_: Exception) {
                // Fail silently if no external browser is available.
            }
        }

        val builder = AlertDialog.Builder(this)
            .setTitle(AppUpdateChecker.formatDialogTitle(info.versionName))
            .setMessage(AppUpdateChecker.buildDialogMessage(info))
            .setCancelable(!info.isMandatory)
            .setPositiveButton(getString(R.string.btn_update_now), null)

        if (info.isMandatory) {
            builder.setNegativeButton(getString(R.string.btn_exit_app)) { _, _ ->
                finishAffinity()
            }
        } else {
            builder.setNegativeButton(getString(R.string.btn_update_later), null)
        }

        val dialog = builder.create()
        activeUpdateDialog = dialog
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            openBrowser()
            if (!info.isMandatory) {
                dialog.dismiss()
            }
        }
    }

    private fun confirmSwitchLicense() {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.dialog_logout_title))
            .setMessage(getString(R.string.dialog_logout_message))
            .setPositiveButton(getString(R.string.btn_confirm_logout)) { _, _ ->
                stopOverlayServices()
                licenseManager.logout()
                redirectToActivationGate(reasonMessage = null)
            }
            .setNegativeButton(getString(R.string.btn_cancel_dialog), null)
            .show()
    }

    private fun stopOverlayServices() {
        FloatingBubbleService.stop(this)
        ScreenCaptureService.stop(this)
    }

    private fun redirectToActivationGate(reasonMessage: String?) {
        stopOverlayServices()
        startActivity(LicenseActivationActivity.createIntent(this, reasonMessage))
        finish()
    }

    private fun setupInitialInputs() {
        if (binding.etFenInput.text.isNullOrBlank()) {
            binding.etFenInput.setText(DEFAULT_TACTICAL_FEN)
        }
        binding.etClockThresholdSec.setText(prefsManager.loadClockThresholdSeconds().toString())
        binding.cardEngineConsole.visibility = if (BuildConfig.DEBUG) View.VISIBLE else View.GONE
        updateAdvancedExpansionUi()
        updateConsoleExpansionUi()
    }

    private fun setupListeners() {
        binding.btnDismissAnnouncement.setOnClickListener {
            dismissedAnnouncementText = binding.tvAnnouncementText.text?.toString()
            binding.cardAnnouncement.visibility = View.GONE
        }

        binding.btnSwitchLicense.setOnClickListener {
            confirmSwitchLicense()
        }

        binding.btnModeGuideInfo.setOnClickListener {
            showModeGuideDialog(highlightMode = ArcMoveStateHolder.currentState.activeMode)
        }

        binding.headerAdvancedSettings.setOnClickListener {
            isAdvancedExpanded = !isAdvancedExpanded
            updateAdvancedExpansionUi()
        }

        binding.cardDashMode2.setOnClickListener {
            selectAssistModeWithGuide(AssistMode.ON_DEMAND_CLOCK)
        }

        binding.cardDashMode1.setOnClickListener {
            selectAssistModeWithGuide(AssistMode.EVERY_TURN)
        }

        binding.btnGrantOverlay.setOnClickListener {
            overlayPermissionLauncher.launch(PermissionHelper.createOverlayPermissionIntent(this))
        }

        binding.btnGrantNotification.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !PermissionHelper.hasNotificationPermission(this)
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                startActivity(PermissionHelper.createNotificationSettingsIntent(this))
            }
        }

        binding.btnBatteryOptimization.setOnClickListener {
            try {
                startActivity(PermissionHelper.createBatteryOptimizationSettingsIntent())
            } catch (_: Exception) {
                Toast.makeText(
                    this,
                    "Buka pengaturan baterai perangkat secara manual.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        binding.btnSaveAdvancedSettings.setOnClickListener {
            saveAdvancedSettings()
        }

        binding.btnToggleService.setOnClickListener {
            val isRunning = ArcMoveStateHolder.currentState.isServiceRunning
            if (isRunning) {
                FloatingBubbleService.stop(this)
            } else {
                startArcMoveService()
            }
        }

        binding.headerEngineConsole.setOnClickListener {
            isConsoleExpanded = !isConsoleExpanded
            updateConsoleExpansionUi()
        }

        binding.btnResetFen.setOnClickListener {
            binding.etFenInput.setText(DEFAULT_TACTICAL_FEN)
        }

        binding.btnAnalyzeFen.setOnClickListener {
            runStockfishConsoleAnalysis()
        }

        binding.btnTestOverlayArrows.setOnClickListener {
            sendMovesToArrowOverlay()
        }
    }

    private fun selectAssistModeWithGuide(mode: AssistMode) {
        val previous = ArcMoveStateHolder.currentState.activeMode
        ArcMoveStateHolder.setActiveMode(mode)
        if (!prefsManager.hasSeenModeGuide(mode) || previous != mode) {
            prefsManager.markModeGuideSeen(mode)
            showModeGuideDialog(highlightMode = mode)
        }
    }

    private fun showModeGuideDialog(highlightMode: AssistMode? = null) {
        activeGuideDialog?.dismiss()

        val dp = resources.displayMetrics.density
        val pad = (18 * dp).toInt()
        val gap = (10 * dp).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (12 * dp).toInt(), pad, (8 * dp).toInt())
            setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.arc_surface))
        }

        fun addSection(title: String, body: String, highlighted: Boolean) {
            val sectionCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 10f * dp
                    setColor(ContextCompat.getColor(this@MainActivity, R.color.arc_bg_dark))
                    setStroke(
                        (1.2f * dp).toInt().coerceAtLeast(1),
                        ContextCompat.getColor(
                            this@MainActivity,
                            if (highlighted) R.color.arc_cyan else R.color.arc_border
                        )
                    )
                }
            }
            val titleView = TextView(this).apply {
                text = title
                textSize = 13f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (highlighted) R.color.arc_cyan else R.color.arc_text_primary
                    )
                )
            }
            val bodyView = TextView(this).apply {
                text = body
                textSize = 12f
                setLineSpacing(0f, 1.2f)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.arc_text_secondary))
                setPadding(0, (4 * dp).toInt(), 0, 0)
            }
            sectionCard.addView(titleView)
            sectionCard.addView(bodyView)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = gap
            }
            container.addView(sectionCard, lp)
        }

        addSection(
            title = getString(R.string.guide_mode2_heading),
            body = getString(R.string.guide_mode2_body),
            highlighted = highlightMode == AssistMode.ON_DEMAND_CLOCK
        )
        addSection(
            title = getString(R.string.guide_mode1_heading),
            body = getString(R.string.guide_mode1_body),
            highlighted = highlightMode == AssistMode.EVERY_TURN
        )
        addSection(
            title = getString(R.string.guide_firefox_heading),
            body = getString(R.string.guide_firefox_body),
            highlighted = false
        )

        val scrollView = ScrollView(this).apply {
            addView(container)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.guide_dialog_title))
            .setView(scrollView)
            .setPositiveButton(getString(R.string.btn_guide_understand), null)
            .create()

        activeGuideDialog = dialog
        dialog.show()
    }

    private fun updateAdvancedExpansionUi() {
        binding.llAdvancedSettingsBody.visibility = if (isAdvancedExpanded) View.VISIBLE else View.GONE
        binding.tvAdvancedToggle.text = getString(
            if (isAdvancedExpanded) R.string.console_toggle_hide else R.string.console_toggle_show
        )
    }

    private fun updateConsoleExpansionUi() {
        binding.llEngineConsoleBody.visibility = if (isConsoleExpanded) View.VISIBLE else View.GONE
        binding.tvConsoleToggle.text = getString(
            if (isConsoleExpanded) R.string.console_toggle_hide else R.string.console_toggle_show
        )
    }

    private fun sendMovesToArrowOverlay() {
        if (!licenseManager.isLicenseCurrentlyAuthorized()) {
            Toast.makeText(this, getString(R.string.toast_license_required), Toast.LENGTH_SHORT).show()
            runLicenseGateCheck(forceOnline = true)
            return
        }
        if (!PermissionHelper.canDrawOverlays(this)) {
            Toast.makeText(this, getString(R.string.toast_overlay_required), Toast.LENGTH_SHORT).show()
            overlayPermissionLauncher.launch(PermissionHelper.createOverlayPermissionIntent(this))
            return
        }

        val calibration = ArcMoveStateHolder.currentState.calibration
            ?: prefsManager.loadCalibration()?.also { ArcMoveStateHolder.setCalibration(it) }

        if (!ArcMoveStateHolder.currentState.isServiceRunning) {
            startArcMoveService()
        }

        val currentResult = ArcMoveStateHolder.currentState.latestResult
        val resultToDisplay = if (currentResult != null && currentResult.candidates.isNotEmpty()) {
            currentResult
        } else {
            FloatingBubbleService.createStandardOpeningDemoResult()
        }

        ArcMoveStateHolder.setLatestResult(resultToDisplay)
        ArcMoveStateHolder.setAnalysisEnabled(true)

        val messageRes = if (calibration == null) {
            R.string.toast_calibrate_first
        } else {
            R.string.toast_demo_arrows_sent
        }
        Toast.makeText(this, getString(messageRes), Toast.LENGTH_LONG).show()
    }

    private fun startArcMoveService() {
        if (!licenseManager.isLicenseCurrentlyAuthorized()) {
            Toast.makeText(this, getString(R.string.toast_license_required), Toast.LENGTH_SHORT).show()
            runLicenseGateCheck(forceOnline = true)
            return
        }
        if (!PermissionHelper.canDrawOverlays(this)) {
            Toast.makeText(this, getString(R.string.toast_overlay_required), Toast.LENGTH_SHORT).show()
            overlayPermissionLauncher.launch(PermissionHelper.createOverlayPermissionIntent(this))
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !PermissionHelper.hasNotificationPermission(this)
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        val currentMode = ArcMoveStateHolder.currentState.activeMode
        if (!prefsManager.hasSeenModeGuide(currentMode)) {
            prefsManager.markModeGuideSeen(currentMode)
            showModeGuideDialog(highlightMode = currentMode)
        }

        FloatingBubbleService.start(this)
    }

    private fun observeArcMoveState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                ArcMoveStateHolder.uiState.collect { state ->
                    renderServiceState(state)
                }
            }
        }
    }

    private fun renderServiceState(state: ArcMoveUiState) {
        if (state.isServiceRunning) {
            binding.tvServiceBadge.text = getString(R.string.service_status_running)
            binding.tvServiceBadge.setBackgroundResource(R.drawable.bg_badge_ok)
            binding.tvServiceBadge.setTextColor(ContextCompat.getColor(this, R.color.arc_emerald))

            binding.btnToggleService.text = getString(R.string.btn_stop_arcmove)
            binding.btnToggleService.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.arc_coral)
            )
            binding.btnToggleService.setTextColor(ContextCompat.getColor(this, R.color.white))
        } else {
            binding.tvServiceBadge.text = getString(R.string.service_status_stopped)
            binding.tvServiceBadge.setBackgroundResource(R.drawable.bg_badge_missing)
            binding.tvServiceBadge.setTextColor(ContextCompat.getColor(this, R.color.arc_amber))

            binding.btnToggleService.text = getString(R.string.btn_start_arcmove)
            binding.btnToggleService.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.arc_blue_primary)
            )
            binding.btnToggleService.setTextColor(ContextCompat.getColor(this, R.color.white))
        }

        binding.cardDashMode2.setBackgroundResource(
            if (state.activeMode == AssistMode.ON_DEMAND_CLOCK) {
                R.drawable.bg_mode_radio_selected
            } else {
                R.drawable.bg_mode_radio_unselected
            }
        )
        binding.cardDashMode1.setBackgroundResource(
            if (state.activeMode == AssistMode.EVERY_TURN) {
                R.drawable.bg_mode_radio_selected
            } else {
                R.drawable.bg_mode_radio_unselected
            }
        )

        val analysisText = if (state.isAnalysisEnabled) "Aktif" else "Nonaktif"
        val modeText = when (state.activeMode) {
            AssistMode.EVERY_TURN -> "Mode 1 (Otomatis)"
            AssistMode.ON_DEMAND_CLOCK -> "Mode 2 (Manual 1-Ketuk)"
        }
        val sideText = if (state.playerSide == PlayerSide.WHITE) "Putih" else "Hitam"
        val calibrationText = state.calibration?.let { cal ->
            val clockSuffix = if (cal.clockRect != null) " + Jam" else ""
            "Auto (${cal.boardRect.width()}px$clockSuffix)"
        } ?: "Auto saat mulai"
        val statusText = state.overlayStatusMessage?.takeIf { it.isNotBlank() }
            ?: state.overlayStatus.defaultLabel
        binding.tvLiveStateSummary.text =
            "Analisis: $analysisText  •  $modeText  •  Sisi: $sideText\nKalibrasi: $calibrationText  •  Status: $statusText"
    }

    private fun refreshPermissionStatuses() {
        val overlayGranted = PermissionHelper.canDrawOverlays(this)
        binding.tvOverlayStatus.text = getString(
            if (overlayGranted) R.string.status_granted else R.string.status_missing
        )
        binding.tvOverlayStatus.setBackgroundResource(
            if (overlayGranted) R.drawable.bg_badge_ok else R.drawable.bg_badge_missing
        )
        binding.tvOverlayStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (overlayGranted) R.color.arc_emerald else R.color.arc_amber
            )
        )
        binding.btnGrantOverlay.text = getString(
            if (overlayGranted) R.string.btn_open_settings else R.string.btn_grant_permission
        )

        val notifGranted = PermissionHelper.hasNotificationPermission(this)
        binding.tvNotificationStatus.text = getString(
            if (notifGranted) R.string.status_granted else R.string.status_missing
        )
        binding.tvNotificationStatus.setBackgroundResource(
            if (notifGranted) R.drawable.bg_badge_ok else R.drawable.bg_badge_missing
        )
        binding.tvNotificationStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (notifGranted) R.color.arc_emerald else R.color.arc_amber
            )
        )
        binding.btnGrantNotification.text = getString(
            if (notifGranted) R.string.btn_open_settings else R.string.btn_grant_permission
        )

        val batteryExempt = PermissionHelper.isIgnoringBatteryOptimizations(this)
        binding.tvBatteryStatus.text = getString(
            if (batteryExempt) R.string.status_granted else R.string.status_recommended
        )
        binding.tvBatteryStatus.setBackgroundResource(
            if (batteryExempt) R.drawable.bg_badge_ok else R.drawable.bg_badge_blue
        )
        binding.tvBatteryStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (batteryExempt) R.color.arc_emerald else R.color.arc_blue_accent
            )
        )
    }

    private fun saveAdvancedSettings() {
        val clockSec = binding.etClockThresholdSec.text?.toString()?.trim()?.toIntOrNull()
        if (clockSec == null || clockSec !in 5..300) {
            Toast.makeText(
                this,
                "Ambang batas jam harus antara 5 hingga 300 detik.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        prefsManager.saveClockThresholdSeconds(clockSec)
        ArcMoveStateHolder.setClockThresholdSeconds(clockSec)
        Toast.makeText(this, getString(R.string.toast_settings_saved), Toast.LENGTH_SHORT).show()
    }

    private fun runStockfishConsoleAnalysis() {
        val fen = binding.etFenInput.text?.toString()?.trim().orEmpty()
        val validation = FenSanityValidator.validate(fen)
        if (validation is FenValidationResult.Invalid) {
            binding.tvConsoleStatus.text = "FEN tidak valid: ${validation.reason}"
            binding.tvConsoleStatus.setTextColor(ContextCompat.getColor(this, R.color.arc_amber))
            return
        }

        analysisJob?.cancel()
        binding.pbAnalyzing.visibility = View.VISIBLE
        binding.btnAnalyzeFen.isEnabled = false
        binding.tvConsoleStatus.text = getString(R.string.console_status_analyzing)
        binding.tvConsoleStatus.setTextColor(ContextCompat.getColor(this, R.color.arc_cyan))

        val startMs = SystemClock.elapsedRealtime()
        analysisJob = lifecycleScope.launch {
            try {
                val result = stockfishEngine.analyzeFen(fen, CONSOLE_MOVE_TIME_MS)
                val elapsedMs = SystemClock.elapsedRealtime() - startMs
                renderAnalysisResult(result, elapsedMs)
            } finally {
                binding.pbAnalyzing.visibility = View.GONE
                binding.btnAnalyzeFen.isEnabled = true
            }
        }
    }

    private fun renderAnalysisResult(result: EngineAnalysisResult, elapsedMs: Long) {
        binding.llCandidatesContainer.removeAllViews()

        if (result.candidates.isEmpty()) {
            val errorMsg = stockfishEngine.lastError.value
                ?: "Analisis gagal atau tidak menghasilkan kandidat langkah."
            binding.tvConsoleStatus.text = errorMsg
            binding.tvConsoleStatus.setTextColor(ContextCompat.getColor(this, R.color.arc_coral))
            binding.tvEmptyCandidates.visibility = View.VISIBLE
            return
        }

        ArcMoveStateHolder.setLatestResult(result)
        ArcMoveStateHolder.setAnalysisEnabled(true)
        if (ArcMoveStateHolder.currentState.isServiceRunning &&
            ArcMoveStateHolder.currentState.calibration == null
        ) {
            Toast.makeText(this, getString(R.string.toast_calibrate_first), Toast.LENGTH_SHORT).show()
        }
        binding.tvEmptyCandidates.visibility = View.GONE
        binding.tvConsoleStatus.text =
            "Selesai dalam ${elapsedMs}ms • Depth ${result.depth} • ${result.candidates.size} kandidat"
        binding.tvConsoleStatus.setTextColor(ContextCompat.getColor(this, R.color.arc_emerald))

        for (candidate in result.candidates) {
            addCandidateRow(candidate)
        }
    }

    private fun addCandidateRow(candidate: MoveCandidate) {
        val rowBinding = ItemMoveCandidateBinding.inflate(
            layoutInflater,
            binding.llCandidatesContainer,
            false
        )

        val accentColorRes = when (candidate.rank) {
            1 -> R.color.arc_cyan
            2 -> R.color.arc_gold
            else -> R.color.arc_coral
        }
        val accentColor = ContextCompat.getColor(this, accentColorRes)

        rowBinding.viewRankAccent.setBackgroundColor(accentColor)
        rowBinding.tvRankLabel.text = "#${candidate.rank}"
        rowBinding.tvRankLabel.setTextColor(accentColor)
        rowBinding.tvUciMove.text = candidate.uciMove
        rowBinding.tvEvalScore.text = WinProbabilityCalculator.formatScoreText(
            candidate.scoreCp,
            candidate.mateIn
        )
        rowBinding.tvPvLine.text = "PV: ${candidate.pvLine}"

        val badgeLabel = WinProbabilityCalculator.formatBadgeLabel(
            candidate.scoreCp,
            candidate.mateIn,
            candidate.winProbabilityPercent
        )
        rowBinding.tvWinBadge.text = badgeLabel
        rowBinding.tvWinBadge.setTextColor(accentColor)

        val badgeBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = resources.displayMetrics.density * 999f
            setColor(ContextCompat.getColor(this@MainActivity, R.color.arc_surface))
            setStroke(
                (resources.displayMetrics.density * 1.2f).toInt().coerceAtLeast(1),
                accentColor
            )
        }
        rowBinding.tvWinBadge.background = badgeBg

        binding.llCandidatesContainer.addView(rowBinding.root)
    }

    companion object {
        const val EXTRA_OPEN_MODE_GUIDE = "com.arcmove.app.extra.OPEN_MODE_GUIDE"
        private const val RESUME_VERIFY_COOLDOWN_MS = 60_000L

        // Tactical position with Mate-in-1 (h5f7) plus strong centipawn alternatives to verify MultiPV=3.
        private const val DEFAULT_TACTICAL_FEN =
            "r1bqkb1r/pppp1ppp/2n2n2/4p2Q/2B1P3/8/PPPP1PPP/RNB1K1NR w KQkq - 4 4"
        private const val CONSOLE_MOVE_TIME_MS = 600L
    }
}
