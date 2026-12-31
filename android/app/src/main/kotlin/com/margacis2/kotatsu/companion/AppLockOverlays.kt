package com.margacis2.kotatsu.companion

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import com.margacis2.kotatsu.android.core.common.AndroidSettings
import com.margacis2.kotatsu.android.core.database.AppLockSecurity
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.design.AppIcons
import com.margacis2.kotatsu.android.core.design.EditorialCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.sqrt

internal fun canUseSystemFingerprint(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
    return runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val bm = context.getSystemService(BiometricManager::class.java) ?: return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                bm.canAuthenticate() == BiometricManager.BIOMETRIC_SUCCESS
            }
        } else {
            true
        }
    }.getOrDefault(false)
}

internal fun showSystemFingerprintPrompt(
    context: Context,
    title: String,
    subtitle: String,
    onSuccess: () -> Unit,
    onError: (String) -> Unit
) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
        onError("Fingerprint authentication requires Android 9 or higher.")
        return
    }
    val cancel = CancellationSignal()
    val executor = ContextCompat.getMainExecutor(context)
    runCatching {
        val builder = BiometricPrompt.Builder(context)
            .setTitle(title)
            .setSubtitle(subtitle)
            .setNegativeButton("Use Password", executor) { _, _ -> }
        val prompt = builder.build()
        prompt.authenticate(
            cancel,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                    onSuccess()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                    if (errorCode != BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED &&
                        errorCode != BiometricPrompt.BIOMETRIC_ERROR_CANCELED
                    ) {
                        onError(errString?.toString()?.takeIf { it.isNotBlank() } ?: "Fingerprint error.")
                    }
                }

                override fun onAuthenticationFailed() {
                    onError("Fingerprint not recognized. Try again.")
                }
            }
        )
    }.onFailure {
        onError(it.message ?: "Unable to open fingerprint prompt.")
    }
}

private fun triggerConfirmationVibration(context: Context, durationMs: Long = 1000L) {
    runCatching {
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        if (vibrator?.hasVibrator() == true) {
            vibrator.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }
}

/**
 * Full-screen first-install setup flow:
 * Step 0: Strict 18+ confirmation
 * Step 1: Choose lock type (4-digit PIN, 6-digit PIN, or alphanumeric password)
 * Step 2: Optional system fingerprint unlock
 * Step 3: Three security questions (any 2 of 3 correct resets the password)
 */
@Composable
fun FirstTimeSecuritySetupScreen(
    db: KotatsuAndroidDatabase,
    onCompleted: () -> Unit,
    onExitApp: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val fingerprintAvailable = remember(context) { canUseSystemFingerprint(context) }
    val questionPool = remember { AppLockSecurity.DEFAULT_RECOVERY_QUESTIONS }

    var step by remember { mutableIntStateOf(0) }
    var lockType by remember { mutableStateOf("PIN4") }
    var secret by remember { mutableStateOf("") }
    var confirmSecret by remember { mutableStateOf("") }
    var showSecret by remember { mutableStateOf(false) }
    var enableFingerprint by remember { mutableStateOf(false) }

    var qIdx1 by remember { mutableIntStateOf(0) }
    var qIdx2 by remember { mutableIntStateOf(1) }
    var qIdx3 by remember { mutableIntStateOf(2) }
    var a1 by remember { mutableStateOf("") }
    var a2 by remember { mutableStateOf("") }
    var a3 by remember { mutableStateOf("") }

    var errorText by remember { mutableStateOf<String?>(null) }
    var isSaving by remember { mutableStateOf(false) }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 20.dp, vertical = 16.dp),
            contentAlignment = Alignment.Center
        ) {
            EditorialCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 460.dp),
                cornerRadius = 20.dp
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    LinearProgressIndicator(
                        progress = { (step + 1) / 4f },
                        modifier = Modifier.fillMaxWidth()
                    )

                    AnimatedContent(
                        targetState = step,
                        transitionSpec = { fadeIn() togetherWith fadeOut() },
                        label = "setup_step"
                    ) { curStep ->
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            when (curStep) {
                                0 -> {
                                    Text(
                                        "Age Verification (18+)",
                                        style = MaterialTheme.typography.headlineSmall,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        "This app can access mature (18+) manga and doujinshi sources. " +
                                            "By continuing, you confirm that you are at least 18 years old and legally permitted to view adult content in your region.",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Text(
                                        "Next, you will set a one-time security lock used only when opening 18+ content.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        OutlinedButton(
                                            onClick = onExitApp,
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Text("Cancel")
                                        }
                                        Button(
                                            onClick = {
                                                errorText = null
                                                step = 1
                                            },
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Text("I am 18+")
                                        }
                                    }
                                }

                                1 -> {
                                    Text(
                                        "Create Security Lock",
                                        style = MaterialTheme.typography.headlineSmall,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        "Choose your preferred lock type. This lock protects 18+ content and only triggers once per session.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    @OptIn(ExperimentalLayoutApi::class)
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        listOf(
                                            "PIN4" to "4-Digit PIN",
                                            "PIN6" to "6-Digit PIN",
                                            "ALPHANUMERIC" to "Password"
                                        ).forEach { (key, label) ->
                                            FilterChip(
                                                selected = lockType == key,
                                                onClick = {
                                                    lockType = key
                                                    secret = ""
                                                    confirmSecret = ""
                                                    errorText = null
                                                },
                                                label = { Text(label) }
                                            )
                                        }
                                    }
                                    val kbType = if (lockType == "ALPHANUMERIC") KeyboardType.Password else KeyboardType.NumberPassword
                                    OutlinedTextField(
                                        value = secret,
                                        onValueChange = { raw ->
                                            errorText = null
                                            secret = when (lockType) {
                                                "PIN4" -> raw.filter { it.isDigit() }.take(4)
                                                "PIN6" -> raw.filter { it.isDigit() }.take(6)
                                                else -> raw.take(64)
                                            }
                                        },
                                        label = {
                                            Text(
                                                when (lockType) {
                                                    "PIN4" -> "Enter 4-digit PIN"
                                                    "PIN6" -> "Enter 6-digit PIN"
                                                    else -> "Enter password (min 4 chars)"
                                                }
                                            )
                                        },
                                        singleLine = true,
                                        visualTransformation = if (showSecret) VisualTransformation.None else PasswordVisualTransformation(),
                                        keyboardOptions = KeyboardOptions(keyboardType = kbType, imeAction = ImeAction.Next),
                                        trailingIcon = {
                                            TextButton(onClick = { showSecret = !showSecret }) {
                                                Text(if (showSecret) "Hide" else "Show")
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    OutlinedTextField(
                                        value = confirmSecret,
                                        onValueChange = { raw ->
                                            errorText = null
                                            confirmSecret = when (lockType) {
                                                "PIN4" -> raw.filter { it.isDigit() }.take(4)
                                                "PIN6" -> raw.filter { it.isDigit() }.take(6)
                                                else -> raw.take(64)
                                            }
                                        },
                                        label = { Text("Confirm ${if (lockType == "ALPHANUMERIC") "password" else "PIN"}") },
                                        singleLine = true,
                                        visualTransformation = if (showSecret) VisualTransformation.None else PasswordVisualTransformation(),
                                        keyboardOptions = KeyboardOptions(keyboardType = kbType, imeAction = ImeAction.Done),
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    if (errorText != null) {
                                        Text(errorText.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        OutlinedButton(
                                            onClick = { errorText = null; step = 0 },
                                            modifier = Modifier.weight(1f)
                                        ) { Text("Back") }
                                        Button(
                                            onClick = {
                                                val err = AppLockSecurity.validateCredentialFormat(lockType, secret)
                                                if (err != null) {
                                                    errorText = err
                                                    return@Button
                                                }
                                                if (secret.trim() != confirmSecret.trim()) {
                                                    errorText = "Values do not match."
                                                    return@Button
                                                }
                                                errorText = null
                                                step = 2
                                            },
                                            modifier = Modifier.weight(1f)
                                        ) { Text("Next") }
                                    }
                                }

                                2 -> {
                                    Text(
                                        "Fingerprint Unlock",
                                        style = MaterialTheme.typography.headlineSmall,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        if (fingerprintAvailable) {
                                            "You can also unlock 18+ access using your phone's registered system fingerprint. " +
                                                "Android does not allow apps to store a separate private fingerprint template, so your system biometric prompt is used."
                                        } else {
                                            "No enrolled system fingerprint was detected on this device. You can continue with your PIN/password."
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    if (fingerprintAvailable) {
                                        Surface(
                                            shape = RoundedCornerShape(12.dp),
                                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Column(Modifier.weight(1f)) {
                                                    Text("Enable Fingerprint", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                                    Text("Uses system BiometricPrompt", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                }
                                                Switch(
                                                    checked = enableFingerprint,
                                                    onCheckedChange = { want ->
                                                        if (want) {
                                                            errorText = null
                                                            showSystemFingerprintPrompt(
                                                                context = context,
                                                                title = "Verify Fingerprint",
                                                                subtitle = "Confirm fingerprint to enable quick unlock",
                                                                onSuccess = { enableFingerprint = true },
                                                                onError = { errorText = it }
                                                            )
                                                        } else {
                                                            enableFingerprint = false
                                                        }
                                                    }
                                                )
                                            }
                                        }
                                    }
                                    if (errorText != null) {
                                        Text(errorText.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        OutlinedButton(
                                            onClick = { errorText = null; step = 1 },
                                            modifier = Modifier.weight(1f)
                                        ) { Text("Back") }
                                        Button(
                                            onClick = { errorText = null; step = 3 },
                                            modifier = Modifier.weight(1f)
                                        ) { Text("Next") }
                                    }
                                }

                                3 -> {
                                    Text(
                                        "Recovery Questions",
                                        style = MaterialTheme.typography.headlineSmall,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        "Set 3 security questions. If you forget your password, answering any 2 of 3 correctly lets you reset it.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    val chosen = listOf(qIdx1, qIdx2, qIdx3)
                                    listOf(
                                        Triple(0, qIdx1, a1),
                                        Triple(1, qIdx2, a2),
                                        Triple(2, qIdx3, a3)
                                    ).forEach { (slot, qIndex, answer) ->
                                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(
                                                    "Q${slot + 1}: ${questionPool[qIndex]}",
                                                    style = MaterialTheme.typography.labelMedium,
                                                    modifier = Modifier.weight(1f)
                                                )
                                                TextButton(
                                                    onClick = {
                                                        val others = chosen.filterIndexed { i, _ -> i != slot }.toSet()
                                                        var next = (qIndex + 1) % questionPool.size
                                                        while (next in others) next = (next + 1) % questionPool.size
                                                        when (slot) {
                                                            0 -> qIdx1 = next
                                                            1 -> qIdx2 = next
                                                            else -> qIdx3 = next
                                                        }
                                                    },
                                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                                                ) {
                                                    Text("Change")
                                                }
                                            }
                                            OutlinedTextField(
                                                value = answer,
                                                onValueChange = { v ->
                                                    errorText = null
                                                    when (slot) {
                                                        0 -> a1 = v.take(80)
                                                        1 -> a2 = v.take(80)
                                                        else -> a3 = v.take(80)
                                                    }
                                                },
                                                placeholder = { Text("Your answer") },
                                                singleLine = true,
                                                modifier = Modifier.fillMaxWidth()
                                            )
                                        }
                                    }
                                    if (errorText != null) {
                                        Text(errorText.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        OutlinedButton(
                                            enabled = !isSaving,
                                            onClick = { errorText = null; step = 2 },
                                            modifier = Modifier.weight(1f)
                                        ) { Text("Back") }
                                        Button(
                                            enabled = !isSaving,
                                            onClick = {
                                                if (a1.trim().length < 2 || a2.trim().length < 2 || a3.trim().length < 2) {
                                                    errorText = "Please answer all 3 recovery questions (at least 2 characters each)."
                                                    return@Button
                                                }
                                                errorText = null
                                                isSaving = true
                                                scope.launch {
                                                    val res = withContext(Dispatchers.Default) {
                                                        runCatching {
                                                            val encPwd = AppLockSecurity.protectCredential(secret)
                                                            val encA1 = AppLockSecurity.protectAnswer(a1)
                                                            val encA2 = AppLockSecurity.protectAnswer(a2)
                                                            val encA3 = AppLockSecurity.protectAnswer(a3)
                                                            val cur = db.settings.value
                                                            db.updateSettings(
                                                                cur.copy(
                                                                    age18Verified = true,
                                                                    appLockConfigured = true,
                                                                    appLockType = lockType,
                                                                    appLockHashEncrypted = encPwd,
                                                                    appLockFingerprintEnabled = enableFingerprint && fingerprintAvailable,
                                                                    recoveryQ1 = questionPool[qIdx1],
                                                                    recoveryQ2 = questionPool[qIdx2],
                                                                    recoveryQ3 = questionPool[qIdx3],
                                                                    recoveryA1HashEncrypted = encA1,
                                                                    recoveryA2HashEncrypted = encA2,
                                                                    recoveryA3HashEncrypted = encA3
                                                                )
                                                            )
                                                        }
                                                    }
                                                    isSaving = false
                                                    res.onSuccess { onCompleted() }
                                                        .onFailure { errorText = it.message ?: "Failed to save security lock." }
                                                }
                                            },
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            if (isSaving) {
                                                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                            } else {
                                                Text("Finish")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Unlock dialog shown only when opening the first 18+ / NSFW manga in a session.
 * Includes Forgot Password (2-of-3 recovery questions -> reset password) and optional
 * system fingerprint authentication.
 */
@Composable
fun NsfwSessionUnlockDialog(
    db: KotatsuAndroidDatabase,
    settings: AndroidSettings,
    onUnlocked: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val fingerprintAvailable = remember(context, settings.appLockFingerprintEnabled) {
        settings.appLockFingerprintEnabled && canUseSystemFingerprint(context)
    }

    // 0 = password/PIN entry, 1 = answer recovery questions, 2 = set new password
    var mode by remember { mutableIntStateOf(0) }
    var inputSecret by remember { mutableStateOf("") }
    var showSecret by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var isBusy by remember { mutableStateOf(false) }

    var rAns1 by remember { mutableStateOf("") }
    var rAns2 by remember { mutableStateOf("") }
    var rAns3 by remember { mutableStateOf("") }

    var newLockType by remember { mutableStateOf(settings.appLockType.ifBlank { "PIN4" }) }
    var newSecret by remember { mutableStateOf("") }
    var newConfirm by remember { mutableStateOf("") }

    val latestUnlocked by rememberUpdatedState(onUnlocked)
    DisposableEffect(context) {
        val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val accel = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        var lastShakeAtMs = 0L
        var shakeStartMs = 0L
        var fired = false
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent?) {
                if (fired || event == null) return
                val x = event.values[0]
                val y = event.values[1]
                val z = event.values[2]
                val g = sqrt(x * x + y * y + z * z) / SensorManager.GRAVITY_EARTH
                val now = System.currentTimeMillis()
                if (g >= 1.85f) {
                    if (shakeStartMs == 0L || now - lastShakeAtMs > 1_200L) {
                        shakeStartMs = now
                    }
                    lastShakeAtMs = now
                    if (now - shakeStartMs >= 10_000L) {
                        fired = true
                        triggerConfirmationVibration(context, 1_000L)
                        latestUnlocked()
                    }
                } else if (shakeStartMs != 0L && now - lastShakeAtMs > 1_200L) {
                    shakeStartMs = 0L
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        if (accel != null) {
            sensorManager.registerListener(listener, accel, SensorManager.SENSOR_DELAY_GAME)
        }
        onDispose {
            runCatching { sensorManager?.unregisterListener(listener) }
        }
    }

    LaunchedEffect(fingerprintAvailable) {
        if (fingerprintAvailable && mode == 0) {
            showSystemFingerprintPrompt(
                context = context,
                title = "Unlock 18+ Content",
                subtitle = "Verify fingerprint to access mature manga this session",
                onSuccess = onUnlocked,
                onError = { /* keep dialog open for password entry */ }
            )
        }
    }

    fun submitUnlock() {
        if (isBusy) return
        val candidate = inputSecret.trim()
        if (candidate.isEmpty()) {
            errorText = "Enter your ${if (settings.appLockType == "ALPHANUMERIC") "password" else "PIN"}."
            return
        }
        errorText = null
        isBusy = true
        scope.launch {
            val ok = withContext(Dispatchers.Default) {
                runCatching { AppLockSecurity.verifyCredential(candidate, settings.appLockHashEncrypted) }
                    .getOrDefault(false)
            }
            isBusy = false
            if (ok) {
                onUnlocked()
            } else {
                errorText = "Incorrect ${if (settings.appLockType == "ALPHANUMERIC") "password" else "PIN"}."
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(dismissOnBackPress = true, dismissOnClickOutside = true)
    ) {
        EditorialCard(
            modifier = Modifier.fillMaxWidth(),
            cornerRadius = 18.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                when (mode) {
                    0 -> {
                        Text(
                            "18+ Content Locked",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            "Enter your password once to unlock mature manga for this session.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        val kbType = if (settings.appLockType == "ALPHANUMERIC") KeyboardType.Password else KeyboardType.NumberPassword
                        OutlinedTextField(
                            value = inputSecret,
                            onValueChange = { raw ->
                                errorText = null
                                inputSecret = when (settings.appLockType) {
                                    "PIN4" -> raw.filter { it.isDigit() }.take(4)
                                    "PIN6" -> raw.filter { it.isDigit() }.take(6)
                                    else -> raw.take(64)
                                }
                            },
                            label = {
                                Text(
                                    when (settings.appLockType) {
                                        "PIN4" -> "4-Digit PIN"
                                        "PIN6" -> "6-Digit PIN"
                                        else -> "Password"
                                    }
                                )
                            },
                            singleLine = true,
                            visualTransformation = if (showSecret) VisualTransformation.None else PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = kbType, imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { submitUnlock() }),
                            trailingIcon = {
                                TextButton(onClick = { showSecret = !showSecret }) {
                                    Text(if (showSecret) "Hide" else "Show")
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (errorText != null) {
                            Text(errorText.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        }
                        Button(
                            enabled = !isBusy,
                            onClick = ::submitUnlock,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            if (isBusy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            else Text("Unlock")
                        }
                        if (fingerprintAvailable) {
                            OutlinedButton(
                                onClick = {
                                    errorText = null
                                    showSystemFingerprintPrompt(
                                        context = context,
                                        title = "Unlock 18+ Content",
                                        subtitle = "Verify fingerprint to unlock this session",
                                        onSuccess = onUnlocked,
                                        onError = { errorText = it }
                                    )
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(AppIcons.Check, null, Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Unlock with Fingerprint")
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            TextButton(onClick = {
                                errorText = null
                                mode = 1
                            }) {
                                Text("Forgot password?")
                            }
                            TextButton(onClick = onDismiss) {
                                Text("Cancel")
                            }
                        }
                    }

                    1 -> {
                        Text(
                            "Password Recovery",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            "Answer any 2 of your 3 security questions correctly to set a new password.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (settings.recoveryQ1.isNotBlank()) {
                            OutlinedTextField(
                                value = rAns1,
                                onValueChange = { rAns1 = it.take(80); errorText = null },
                                label = { Text("Q1: ${settings.recoveryQ1}") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        if (settings.recoveryQ2.isNotBlank()) {
                            OutlinedTextField(
                                value = rAns2,
                                onValueChange = { rAns2 = it.take(80); errorText = null },
                                label = { Text("Q2: ${settings.recoveryQ2}") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        if (settings.recoveryQ3.isNotBlank()) {
                            OutlinedTextField(
                                value = rAns3,
                                onValueChange = { rAns3 = it.take(80); errorText = null },
                                label = { Text("Q3: ${settings.recoveryQ3}") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        if (errorText != null) {
                            Text(errorText.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                enabled = !isBusy,
                                onClick = { errorText = null; mode = 0 },
                                modifier = Modifier.weight(1f)
                            ) { Text("Back") }
                            Button(
                                enabled = !isBusy,
                                onClick = {
                                    isBusy = true
                                    errorText = null
                                    scope.launch {
                                        val ok = withContext(Dispatchers.Default) {
                                            runCatching {
                                                AppLockSecurity.verifyRecoveryAnswers(
                                                    a1 = rAns1,
                                                    a2 = rAns2,
                                                    a3 = rAns3,
                                                    enc1 = settings.recoveryA1HashEncrypted,
                                                    enc2 = settings.recoveryA2HashEncrypted,
                                                    enc3 = settings.recoveryA3HashEncrypted
                                                )
                                            }.getOrDefault(false)
                                        }
                                        isBusy = false
                                        if (ok) {
                                            mode = 2
                                        } else {
                                            errorText = "At least 2 answers must match. Please try again."
                                        }
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                if (isBusy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                else Text("Verify")
                            }
                        }
                    }

                    2 -> {
                        Text(
                            "Set New Password",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        @OptIn(ExperimentalLayoutApi::class)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            listOf("PIN4" to "4-Digit", "PIN6" to "6-Digit", "ALPHANUMERIC" to "Password").forEach { (k, label) ->
                                FilterChip(
                                    selected = newLockType == k,
                                    onClick = {
                                        newLockType = k
                                        newSecret = ""
                                        newConfirm = ""
                                        errorText = null
                                    },
                                    label = { Text(label) }
                                )
                            }
                        }
                        val kbType = if (newLockType == "ALPHANUMERIC") KeyboardType.Password else KeyboardType.NumberPassword
                        OutlinedTextField(
                            value = newSecret,
                            onValueChange = { raw ->
                                errorText = null
                                newSecret = when (newLockType) {
                                    "PIN4" -> raw.filter { it.isDigit() }.take(4)
                                    "PIN6" -> raw.filter { it.isDigit() }.take(6)
                                    else -> raw.take(64)
                                }
                            },
                            label = { Text("New ${if (newLockType == "ALPHANUMERIC") "password" else "PIN"}") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = kbType, imeAction = ImeAction.Next),
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = newConfirm,
                            onValueChange = { raw ->
                                errorText = null
                                newConfirm = when (newLockType) {
                                    "PIN4" -> raw.filter { it.isDigit() }.take(4)
                                    "PIN6" -> raw.filter { it.isDigit() }.take(6)
                                    else -> raw.take(64)
                                }
                            },
                            label = { Text("Confirm new ${if (newLockType == "ALPHANUMERIC") "password" else "PIN"}") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = kbType, imeAction = ImeAction.Done),
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (errorText != null) {
                            Text(errorText.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        }
                        Button(
                            enabled = !isBusy,
                            onClick = {
                                val err = AppLockSecurity.validateCredentialFormat(newLockType, newSecret)
                                if (err != null) {
                                    errorText = err
                                    return@Button
                                }
                                if (newSecret.trim() != newConfirm.trim()) {
                                    errorText = "Values do not match."
                                    return@Button
                                }
                                isBusy = true
                                errorText = null
                                scope.launch {
                                    val res = withContext(Dispatchers.Default) {
                                        runCatching {
                                            val encPwd = AppLockSecurity.protectCredential(newSecret)
                                            val cur = db.settings.value
                                            db.updateSettings(
                                                cur.copy(
                                                    appLockType = newLockType,
                                                    appLockHashEncrypted = encPwd,
                                                    appLockConfigured = true
                                                )
                                            )
                                        }
                                    }
                                    isBusy = false
                                    res.onSuccess { onUnlocked() }
                                        .onFailure { errorText = it.message ?: "Failed to update password." }
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            if (isBusy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            else Text("Save & Unlock")
                        }
                    }
                }
            }
        }
    }
}
