package com.arcmove.app.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.arcmove.app.R
import com.arcmove.app.model.ArcMoveStateHolder
import com.arcmove.app.service.ScreenCaptureService

/**
 * Transparent, isolated-task helper Activity (`taskAffinity=""`, `launchMode="singleInstance"`)
 * launched from FloatingBubbleService to request a fresh single-use MediaProjection token
 * without pulling MainActivity to the foreground, so the user stays directly in their chess app.
 */
class ScreenCapturePermissionActivity : ComponentActivity() {

    private var pendingAction: String? = null

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            if (result.resultCode == Activity.RESULT_OK && data != null) {
                ScreenCaptureService.startWithProjection(
                    context = this,
                    resultCode = result.resultCode,
                    resultData = data,
                    pendingAction = pendingAction
                )
            } else {
                ArcMoveStateHolder.setAnalysisEnabled(false)
                Toast.makeText(
                    this,
                    getString(R.string.toast_capture_permission_denied),
                    Toast.LENGTH_SHORT
                ).show()
            }
            finishSilently()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingAction = intent?.getStringExtra(EXTRA_PENDING_ACTION)

        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        projectionLauncher.launch(captureIntent)
    }

    private fun finishSilently() {
        finishAndRemoveTask()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    companion object {
        private const val EXTRA_PENDING_ACTION = "com.arcmove.app.extra.PENDING_CAPTURE_ACTION"

        fun launch(context: Context, pendingAction: String? = null) {
            val intent = Intent(context, ScreenCapturePermissionActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION
                )
                if (pendingAction != null) {
                    putExtra(EXTRA_PENDING_ACTION, pendingAction)
                }
            }
            context.startActivity(intent)
        }
    }
}
