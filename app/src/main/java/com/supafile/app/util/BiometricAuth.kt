package com.supafile.app.util

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.supafile.app.R

/**
 * Zero-dependency authentication gate using Android's native [BiometricPrompt]
 * with default device biometrics (fingerprint / face) and device credential
 * (system PIN / pattern / password) — no separate app PIN required.
 */
object BiometricAuth {

    @Volatile
    private var lastVerifiedAtMs: Long = 0L

    @Volatile
    private var vaultUnlockedSessionActive: Boolean = false
    private const val SESSION_GRACE_MS = 45_000L

    fun invalidateSession() {
        lastVerifiedAtMs = 0L
        vaultUnlockedSessionActive = false
    }

    fun markVerifiedNow() {
        lastVerifiedAtMs = System.currentTimeMillis()
        vaultUnlockedSessionActive = true
    }

    fun hasRecentSession(): Boolean = vaultUnlockedSessionActive

    /**
     * Verifies that the device has biometrics or a screen lock configured before moving
     * files into SupaVault; prompts to open Security Settings and returns false if unsecured.
     */
    fun ensureDeviceSecured(activity: Activity): Boolean {
        val km = activity.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km != null && !km.isDeviceSecure && !hasHardwareBiometrics(activity)) {
            Notify.show(
                context = activity,
                message = activity.getString(R.string.vault_no_device_lock_msg),
                actionLabel = activity.getString(R.string.nav_settings),
                error = true
            ) {
                runCatching { activity.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
            }
            return false
        }
        return true
    }

    fun authenticate(
        activity: Activity,
        title: String,
        subtitle: String,
        allowSessionGrace: Boolean = false,
        onSuccess: () -> Unit,
        onCancel: (() -> Unit)? = null
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (allowSessionGrace && System.currentTimeMillis() - lastVerifiedAtMs < SESSION_GRACE_MS) {
            markVerifiedNow()
            onSuccess()
            return
        }

        if (!ensureDeviceSecured(activity)) {
            onCancel?.invoke()
            return
        }

        try {
            val builder = BiometricPrompt.Builder(activity)
                .setTitle(title)
                .setSubtitle(subtitle)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                builder.setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_STRONG or
                        BiometricManager.Authenticators.BIOMETRIC_WEAK or
                        BiometricManager.Authenticators.DEVICE_CREDENTIAL
                )
            } else {
                @Suppress("DEPRECATION")
                builder.setDeviceCredentialAllowed(true)
            }

            val prompt = builder.build()
            val signal = CancellationSignal()
            val executor = ContextCompat.getMainExecutor(activity)
            prompt.authenticate(
                signal,
                executor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                        markVerifiedNow()
                        onSuccess()
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                        if (errorCode == BiometricPrompt.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL ||
                            errorCode == BiometricPrompt.BIOMETRIC_ERROR_NO_BIOMETRICS
                        ) {
                            Notify.show(
                                context = activity,
                                message = activity.getString(R.string.vault_no_device_lock_msg),
                                actionLabel = activity.getString(R.string.nav_settings),
                                error = true
                            ) {
                                runCatching { activity.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
                            }
                        }
                        onCancel?.invoke()
                    }
                }
            )
        } catch (_: Throwable) {
            onCancel?.invoke()
        }
    }

    private fun hasHardwareBiometrics(context: Context): Boolean = runCatching {
        val bm = context.getSystemService(BiometricManager::class.java) ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            bm.canAuthenticate(
                BiometricManager.Authenticators.BIOMETRIC_STRONG or
                    BiometricManager.Authenticators.BIOMETRIC_WEAK or
                    BiometricManager.Authenticators.DEVICE_CREDENTIAL
            ) == BiometricManager.BIOMETRIC_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            bm.canAuthenticate() == BiometricManager.BIOMETRIC_SUCCESS
        }
    }.getOrDefault(false)
}

