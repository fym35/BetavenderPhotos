package com.kaii.bphotos.helpers

import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import android.util.Log

private const val TAG = "BIOMETRIC_AUTH"

fun Context.authenticateForSecureFolder(
    title: String = "Unlock Secure Folder",
    subtitle: String = "Use your biometric credentials to continue",
    onFailure: () -> Unit = {},
    onSuccess: () -> Unit
) {
    val cancellationSignal = CancellationSignal()
    val prompt = BiometricPrompt.Builder(this)
        .setTitle(title)
        .setSubtitle(subtitle)
        .setAllowedAuthenticators(
            BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL
        )
        .build()

    val callback = object : BiometricPrompt.AuthenticationCallback() {
        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
            super.onAuthenticationSucceeded(result)
            onSuccess()
        }

        override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
            super.onAuthenticationError(errorCode, errString)
            Log.w(TAG, "Authentication error $errorCode: $errString")
            onFailure()
        }
    }

    try {
        prompt.authenticate(cancellationSignal, mainExecutor, callback)
    } catch (e: Throwable) {
        Log.e(TAG, "Unable to start authentication", e)
        onFailure()
    }
}
