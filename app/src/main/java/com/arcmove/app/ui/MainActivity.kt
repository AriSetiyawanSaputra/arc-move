package com.arcmove.app.ui

import android.Manifest
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.arcmove.app.R
import com.arcmove.app.databinding.ActivityMainBinding
import com.arcmove.app.databinding.ItemMoveCandidateBinding
import com.arcmove.app.engine.StockfishEngine
import com.arcmove.app.engine.WinProbabilityCalculator
import com.arcmove.app.model.ArcMoveStateHolder
import com.arcmove.app.model.ArcMoveUiState
import com.arcmove.app.model.AssistMode
import com.arcmove.app.model.EngineAnalysisResult
import com.arcmove.app.model.MoveCandidate
import com.arcmove.app.model.PlayerSide
import com.arcmove.app.service.FloatingBubbleService
import com.arcmove.app.service.GestureStyle
import com.arcmove.app.service.HumanizedGestureConfig
import com.arcmove.app.util.PermissionHelper
import com.arcmove.app.util.PrefsManager
import com.arcmove.app.util.SecurePrefsManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var stockfishEngine: StockfishEngine
    private lateinit var prefsManager: PrefsManager
    private lateinit var securePrefsManager: SecurePrefsManager
    private var selectedGestureStyle: GestureStyle = GestureStyle.TAP_TO_TAP
    private var analysisJob: Job? = null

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
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.main) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        stockfishEngine = StockfishEngine(applicationContext)
        prefsManager = PrefsManager(applicationContext)
        securePrefsManager = SecurePrefsManager(applicationContext)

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
        refreshPermissionStatuses()
        refreshApiKeyStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionStatuses()
    }

    override fun onDestroy() {
        analysisJob?.cancel()
        stockfishEngine.shutdownAsync()
        super.onDestroy()
    }

    private fun setupInitialInputs() {
        if (binding.etFenInput.text.isNullOrBlank()) {
            binding.etFenInput.setText(DEFAULT_TACTICAL_FEN)
        }
        binding.etClockThresholdSec.setText(prefsManager.loadClockThresholdSeconds().toString())
        val gestureConfig = prefsManager.loadHumanizedGestureConfig()
        binding.etAutoMoveMinMs.setText(gestureConfig.minDelayMs.toString())
        binding.etAutoMoveMaxMs.setText(gestureConfig.maxDelayMs.toString())
        selectedGestureStyle = gestureConfig.gestureStyle
        renderGestureStyleSegments()
    }

    private fun setupListeners() {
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

        binding.btnGrantAccessibility.setOnClickListener {
            startActivity(PermissionHelper.createAccessibilitySettingsIntent())
        }

        binding.btnBatteryOptimization.setOnClickListener {
            try {
                startActivity(PermissionHelper.createBatteryOptimizationSettingsIntent())
            } catch (_: Exception) {
                Toast.makeText(this, "Buka pengaturan baterai perangkat secara manual.", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnSaveApiKey.setOnClickListener {
            val rawKey = binding.etGeminiApiKey.text?.toString()?.trim().orEmpty()
            if (rawKey.isEmpty()) {
                Toast.makeText(this, "Masukkan Gemini API Key terlebih dahulu.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (securePrefsManager.saveGeminiApiKey(rawKey)) {
                binding.etGeminiApiKey.setText("")
                refreshApiKeyStatus()
                Toast.makeText(this, getString(R.string.toast_api_key_saved), Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Gagal mengenkripsi API Key.", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnClearApiKey.setOnClickListener {
            securePrefsManager.clearGeminiApiKey()
            binding.etGeminiApiKey.setText("")
            refreshApiKeyStatus()
            Toast.makeText(this, getString(R.string.toast_api_key_cleared), Toast.LENGTH_SHORT).show()
        }

        binding.btnGestureTap.setOnClickListener {
            selectedGestureStyle = GestureStyle.TAP_TO_TAP
            renderGestureStyleSegments()
        }

        binding.btnGestureDrag.setOnClickListener {
            selectedGestureStyle = GestureStyle.SMOOTH_DRAG
            renderGestureStyleSegments()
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

    private fun sendMovesToArrowOverlay() {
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
            binding.btnToggleService.setTextColor(ContextCompat.getColor(this, R.color.arc_bg_dark))
        } else {
            binding.tvServiceBadge.text = getString(R.string.service_status_stopped)
            binding.tvServiceBadge.setBackgroundResource(R.drawable.bg_badge_missing)
            binding.tvServiceBadge.setTextColor(ContextCompat.getColor(this, R.color.arc_amber))

            binding.btnToggleService.text = getString(R.string.btn_start_arcmove)
            binding.btnToggleService.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.arc_cyan)
            )
            binding.btnToggleService.setTextColor(ContextCompat.getColor(this, R.color.arc_bg_dark))
        }

        val analysisText = if (state.isAnalysisEnabled) "Aktif" else "Nonaktif"
        val modeText = when (state.activeMode) {
            AssistMode.EVERY_TURN -> "Mode 1 (Tiap Giliran)"
            AssistMode.ON_DEMAND_CLOCK -> "Mode 2 (On-Demand/Jam)"
            AssistMode.AUTO_MOVE -> "Mode 3 (Auto Jalan)"
        }
        val sideText = if (state.playerSide == PlayerSide.WHITE) "Putih" else "Hitam"
        val calibrationText = state.calibration?.let { cal ->
            val clockSuffix = if (cal.clockRect != null) " + Jam" else ""
            "Tersimpan (${cal.boardRect.width()}px$clockSuffix)"
        } ?: "Belum diatur"
        binding.tvLiveStateSummary.text =
            "Analisis: $analysisText  •  $modeText  •  Sisi: $sideText\nKalibrasi: $calibrationText"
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

        val accessibilityEnabled = PermissionHelper.isAccessibilityServiceEnabled(this)
        binding.tvAccessibilityStatus.text = getString(
            if (accessibilityEnabled) R.string.status_granted else R.string.status_missing
        )
        binding.tvAccessibilityStatus.setBackgroundResource(
            if (accessibilityEnabled) R.drawable.bg_badge_ok else R.drawable.bg_badge_missing
        )
        binding.tvAccessibilityStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (accessibilityEnabled) R.color.arc_emerald else R.color.arc_amber
            )
        )
        binding.btnGrantAccessibility.text = getString(
            if (accessibilityEnabled) R.string.btn_open_settings else R.string.btn_grant_permission
        )
    }

    private fun refreshApiKeyStatus() {
        val hasKey = securePrefsManager.hasGeminiApiKey()
        binding.tvApiKeyStatus.text = getString(
            if (hasKey) R.string.status_saved else R.string.status_not_set
        )
        binding.tvApiKeyStatus.setBackgroundResource(
            if (hasKey) R.drawable.bg_badge_ok else R.drawable.bg_badge_missing
        )
        binding.tvApiKeyStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (hasKey) R.color.arc_emerald else R.color.arc_amber
            )
        )
    }

    private fun renderGestureStyleSegments() {
        val isTap = selectedGestureStyle == GestureStyle.TAP_TO_TAP
        binding.btnGestureTap.setBackgroundResource(
            if (isTap) R.drawable.bg_segment_selected else R.drawable.bg_segment_unselected
        )
        binding.btnGestureTap.setTextColor(
            ContextCompat.getColor(this, if (isTap) R.color.arc_bg_dark else R.color.arc_text_primary)
        )
        binding.btnGestureDrag.setBackgroundResource(
            if (!isTap) R.drawable.bg_segment_selected else R.drawable.bg_segment_unselected
        )
        binding.btnGestureDrag.setTextColor(
            ContextCompat.getColor(this, if (!isTap) R.color.arc_bg_dark else R.color.arc_text_primary)
        )
    }

    private fun saveAdvancedSettings() {
        val clockSec = binding.etClockThresholdSec.text?.toString()?.trim()?.toIntOrNull()
        val minMs = binding.etAutoMoveMinMs.text?.toString()?.trim()?.toLongOrNull()
        val maxMs = binding.etAutoMoveMaxMs.text?.toString()?.trim()?.toLongOrNull()

        if (clockSec == null || clockSec !in 5..300) {
            Toast.makeText(this, "Ambang batas jam harus antara 5 hingga 300 detik.", Toast.LENGTH_SHORT).show()
            return
        }
        if (minMs == null || maxMs == null || minMs < HumanizedGestureConfig.MIN_ALLOWED_DELAY_MS) {
            Toast.makeText(this, "Jeda minimum Mode 3 harus minimal 200 ms.", Toast.LENGTH_SHORT).show()
            return
        }
        if (minMs >= maxMs) {
            Toast.makeText(this, "Jeda minimum harus lebih kecil dari jeda maksimum.", Toast.LENGTH_SHORT).show()
            return
        }

        prefsManager.saveClockThresholdSeconds(clockSec)
        prefsManager.saveHumanizedGestureConfig(
            HumanizedGestureConfig(
                minDelayMs = minMs,
                maxDelayMs = maxMs,
                gestureStyle = selectedGestureStyle
            )
        )
        ArcMoveStateHolder.setClockThresholdSeconds(clockSec)
        Toast.makeText(this, getString(R.string.toast_settings_saved), Toast.LENGTH_SHORT).show()
    }

    private fun runStockfishConsoleAnalysis() {
        val fen = binding.etFenInput.text?.toString()?.trim().orEmpty()
        if (fen.isEmpty()) {
            binding.tvConsoleStatus.text = "Masukkan string FEN terlebih dahulu."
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
            setStroke((resources.displayMetrics.density * 1.2f).toInt().coerceAtLeast(1), accentColor)
        }
        rowBinding.tvWinBadge.background = badgeBg

        binding.llCandidatesContainer.addView(rowBinding.root)
    }

    companion object {
        // Tactical position with Mate-in-1 (h5f7) plus strong centipawn alternatives to verify MultiPV=3.
        private const val DEFAULT_TACTICAL_FEN =
            "r1bqkb1r/pppp1ppp/2n2n2/4p2Q/2B1P3/8/PPPP1PPP/RNB1K1NR w KQkq - 4 4"
        private const val CONSOLE_MOVE_TIME_MS = 600L
    }
}
