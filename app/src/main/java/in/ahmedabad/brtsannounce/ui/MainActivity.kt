package `in`.ahmedabad.brtsannounce.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import `in`.ahmedabad.brtsannounce.R
import `in`.ahmedabad.brtsannounce.data.TransitRepository
import `in`.ahmedabad.brtsannounce.databinding.ActivityMainBinding
import `in`.ahmedabad.brtsannounce.service.BrtsForegroundService
import `in`.ahmedabad.brtsannounce.service.ServiceUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Single-screen, zero-navigation accessible interface designed to work effortlessly
 * with TalkBack alone. Every control carries explicit labels and haptic ticks.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val hasFine = results[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)
        val hasCoarse = results[Manifest.permission.ACCESS_COARSE_LOCATION] == true ||
            hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)

        if (hasFine || hasCoarse) {
            BrtsForegroundService.start(this)
            updateBackgroundHint()
        } else {
            binding.statusHeadline.text = getString(R.string.permission_needed_title)
            binding.statusDetail.text = getString(R.string.permission_needed_detail)
            binding.statusDetail.announceForAccessibility(
                getString(R.string.permission_denied_announcement)
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.toggleButton.setOnClickListener { view ->
            triggerHapticTick(view)
            if (BrtsForegroundService.state.value.isRunning) {
                BrtsForegroundService.stop(this)
            } else {
                startWithPermissions()
            }
        }

        binding.repeatButton.setOnClickListener { view ->
            triggerHapticTick(view)
            BrtsForegroundService.repeat(this)
        }

        checkPlaceholderAudioNotice()
        observeServiceState()
    }

    override fun onResume() {
        super.onResume()
        updateBackgroundHint()
    }

    private fun startWithPermissions() {
        val needed = mutableListOf<String>()
        if (!hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (!hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)) {
            needed.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !hasPermission(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (needed.isEmpty()) {
            BrtsForegroundService.start(this)
            updateBackgroundHint()
        } else {
            permissionsLauncher.launch(needed.toTypedArray())
        }
    }

    private fun observeServiceState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                BrtsForegroundService.state.collect { state ->
                    renderState(state)
                }
            }
        }
    }

    private fun renderState(state: ServiceUiState) {
        if (state.isRunning) {
            binding.toggleButton.text = getString(R.string.action_stop)
            binding.toggleButton.contentDescription = getString(R.string.action_stop_cd)
            binding.toggleButton.setBackgroundResource(R.drawable.bg_primary_button_stop)
            ViewCompat.setStateDescription(binding.toggleButton, getString(R.string.state_active))
            binding.repeatButton.isEnabled = state.currentStopName != null
            binding.repeatButton.alpha = if (binding.repeatButton.isEnabled) 1f else 0.45f
        } else {
            binding.toggleButton.text = getString(R.string.action_start)
            binding.toggleButton.contentDescription = getString(R.string.action_start_cd)
            binding.toggleButton.setBackgroundResource(R.drawable.bg_primary_button)
            ViewCompat.setStateDescription(binding.toggleButton, getString(R.string.state_stopped))
            binding.repeatButton.isEnabled = false
            binding.repeatButton.alpha = 0.45f
        }

        val none = getString(R.string.value_none)

        when {
            !state.isRunning -> {
                binding.statusHeadline.text = getString(R.string.status_idle_title)
                binding.statusHeadline.setTextColor(ContextCompat.getColor(this, R.color.brts_blue))
                binding.statusDetail.text = getString(R.string.status_idle_detail)
            }

            !state.hasGpsFix -> {
                binding.statusHeadline.text = getString(R.string.status_waiting_gps)
                binding.statusHeadline.setTextColor(ContextCompat.getColor(this, R.color.brts_amber))
                binding.statusDetail.text = getString(R.string.status_detecting_route)
            }

            state.routeCode != null -> {
                binding.statusHeadline.text = getString(R.string.status_tracking, state.routeCode)
                binding.statusHeadline.setTextColor(ContextCompat.getColor(this, R.color.brts_green))
                binding.statusDetail.text = state.routeHeadsign ?: getString(R.string.state_active)
            }

            state.currentStopName != null -> {
                binding.statusHeadline.text = getString(R.string.status_near_stop_no_route)
                binding.statusHeadline.setTextColor(ContextCompat.getColor(this, R.color.brts_amber))
                binding.statusDetail.text = getString(R.string.status_detecting_route)
            }

            else -> {
                binding.statusHeadline.text = getString(R.string.status_detecting_route)
                binding.statusHeadline.setTextColor(ContextCompat.getColor(this, R.color.brts_blue))
                binding.statusDetail.text = getString(R.string.status_idle_detail)
            }
        }

        binding.routeValue.text = when {
            state.routeCode != null && !state.routeHeadsign.isNullOrBlank() ->
                "${state.routeCode} · ${state.routeHeadsign}"
            state.routeCode != null -> state.routeCode
            else -> none
        }

        binding.currentStopValue.text = state.currentStopName ?: none

        binding.nextStopValue.text = when {
            state.nextStopName != null && state.nextStopDistanceM != null ->
                getString(R.string.value_next_with_dist, state.nextStopName, state.nextStopDistanceM)
            state.nextStopName != null -> state.nextStopName
            else -> none
        }

        binding.lastSpokenValue.text = state.lastSpokenText ?: none
    }

    private fun checkPlaceholderAudioNotice() {
        lifecycleScope.launch {
            val isPlaceholder = withContext(Dispatchers.IO) {
                TransitRepository(applicationContext).getAudioManifest()?.isPlaceholder == true
            }
            binding.placeholderAudioNotice.visibility = if (isPlaceholder) View.VISIBLE else View.GONE
        }
    }

    private fun updateBackgroundHint() {
        val hasForeground = hasPermission(Manifest.permission.ACCESS_FINE_LOCATION) ||
            hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
        val needsBg = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            hasForeground &&
            !hasPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        binding.backgroundHintText.visibility = if (needsBg) View.VISIBLE else View.GONE
    }

    private fun hasPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun triggerHapticTick(view: View) {
        val feedbackConstant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.VIRTUAL_KEY
        }
        view.performHapticFeedback(
            feedbackConstant,
            HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING
        )

        // Subtle tactile tick fallback on devices with vibration motor
        try {
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vibrator?.hasVibrator() == true) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    vibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
                } else {
                    vibrator.vibrate(VibrationEffect.createOneShot(18L, VibrationEffect.DEFAULT_AMPLITUDE))
                }
            }
        } catch (_: Exception) {
            // Non-fatal on devices without vibrator permission/hardware
        }
    }
}
