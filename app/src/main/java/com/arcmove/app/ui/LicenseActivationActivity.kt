package com.arcmove.app.ui

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.arcmove.app.R
import com.arcmove.app.databinding.ActivityLicenseActivationBinding
import com.arcmove.app.license.LicenseFormatters
import com.arcmove.app.license.LicenseManager
import com.arcmove.app.license.LicenseState
import com.arcmove.app.service.FloatingBubbleService
import com.arcmove.app.service.ScreenCaptureService
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Clean commercial License Key activation gate (Dark Navy `#0F172A` / ArcMove Blue `#2563EB`).
 * Strictly contains ZERO external links per PRD_PHASE2.md Scope Freeze.
 */
class LicenseActivationActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLicenseActivationBinding
    private lateinit var licenseManager: LicenseManager
    private var activationJob: Job? = null
    private var isFormattingInput = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val darkNavColor = Color.parseColor("#0F172A")
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(darkNavColor),
            navigationBarStyle = SystemBarStyle.dark(darkNavColor)
        )
        binding = ActivityLicenseActivationBinding.inflate(layoutInflater)
        setContentView(binding.root)

        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.licenseActivationRoot) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        // Ensure overlay services are stopped whenever the activation gate is shown.
        FloatingBubbleService.stop(this)
        ScreenCaptureService.stop(this)

        licenseManager = LicenseManager.getInstance(applicationContext)

        intent.getStringExtra(EXTRA_REASON_MESSAGE)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { showError(it) }

        setupInputFormatting()
        setupListeners()
    }

    override fun onDestroy() {
        activationJob?.cancel()
        super.onDestroy()
    }

    private fun setupInputFormatting() {
        binding.etLicenseKey.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit

            override fun afterTextChanged(s: Editable?) {
                if (isFormattingInput || s == null) return
                val raw = s.toString()
                val formatted = LicenseFormatters.formatLicenseKeyForDisplay(raw)
                if (formatted != raw) {
                    isFormattingInput = true
                    try {
                        s.replace(0, s.length, formatted)
                        binding.etLicenseKey.setSelection(formatted.length)
                    } finally {
                        isFormattingInput = false
                    }
                }
            }
        })

        binding.etLicenseKey.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitActivation()
                true
            } else {
                false
            }
        }
    }

    private fun setupListeners() {
        binding.btnPasteLicenseKey.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val clipText = clipboard?.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)
                ?.coerceToText(this)
                ?.toString()
                .orEmpty()
            if (clipText.isNotBlank()) {
                val formatted = LicenseFormatters.formatLicenseKeyForDisplay(clipText)
                binding.etLicenseKey.setText(formatted)
                binding.etLicenseKey.setSelection(formatted.length)
                hideError()
            }
        }

        binding.btnActivateLicense.setOnClickListener {
            submitActivation()
        }
    }

    private fun submitActivation() {
        if (activationJob?.isActive == true) return
        hideError()

        val rawKey = binding.etLicenseKey.text?.toString().orEmpty()
        val sanitized = LicenseFormatters.sanitizeLicenseKey(rawKey)
        if (!LicenseFormatters.isPlausibleLicenseKey(sanitized)) {
            showError(getString(R.string.license_error_invalid_format))
            return
        }

        setLoading(true)
        activationJob = lifecycleScope.launch {
            try {
                when (val state = licenseManager.activate(sanitized)) {
                    is LicenseState.ValidOnline,
                    is LicenseState.ValidOffline -> {
                        navigateToMain()
                    }

                    is LicenseState.Maintenance -> {
                        showError(state.message)
                    }

                    is LicenseState.ForceUpdate -> {
                        // MainActivity owns the ForceUpdate dialog cleanly.
                        navigateToMain()
                    }

                    is LicenseState.Expired -> showError(state.message)
                    is LicenseState.Revoked -> showError(state.message)
                    is LicenseState.DeviceMismatch -> showError(state.message)
                    is LicenseState.ClockRollback -> showError(state.message)
                    is LicenseState.NetworkError -> showError(state.message)
                    is LicenseState.Unactivated -> {
                        showError(state.message ?: getString(R.string.license_error_generic))
                    }
                }
            } finally {
                setLoading(false)
            }
        }
    }

    private fun navigateToMain() {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        startActivity(intent)
        finish()
    }

    private fun setLoading(loading: Boolean) {
        binding.pbActivating.visibility = if (loading) View.VISIBLE else View.GONE
        binding.btnActivateLicense.isEnabled = !loading
        binding.btnActivateLicense.text = if (loading) "" else getString(R.string.btn_activate_license)
        binding.etLicenseKey.isEnabled = !loading
        binding.btnPasteLicenseKey.isEnabled = !loading
    }

    private fun showError(message: String) {
        binding.tvActivationError.text = message
        binding.tvActivationError.visibility = View.VISIBLE
    }

    private fun hideError() {
        binding.tvActivationError.visibility = View.GONE
    }

    companion object {
        const val EXTRA_REASON_MESSAGE = "com.arcmove.app.extra.LICENSE_REASON_MESSAGE"

        fun createIntent(context: Context, reasonMessage: String? = null): Intent {
            return Intent(context, LicenseActivationActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                if (!reasonMessage.isNullOrBlank()) {
                    putExtra(EXTRA_REASON_MESSAGE, reasonMessage)
                }
            }
        }
    }
}
