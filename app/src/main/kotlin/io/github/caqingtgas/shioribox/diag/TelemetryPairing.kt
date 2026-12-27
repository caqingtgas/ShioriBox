package io.github.caqingtgas.shioribox.diag

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import io.github.caqingtgas.shioribox.data.AppPreferences
import io.github.caqingtgas.shioribox.diag.TelemetryCoordinator.NetworkSubscriptionGate
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Contains no token. An inactive launch gets an empty origin and cannot gain consent mid-session. */
data class SessionTelemetryAnchor(
    val pairingGeneration: Long,
    val targetOrigin: String,
    val prefixDir: File?,
    val regBaseline: RegistryBaselineSnapshot?,
    val gameDir: File? = null,
) {
    internal fun matches(config: TelemetryConfig, trigger: String? = null): Boolean =
        (config.enabled || trigger == TRIGGER_APP_STATUS) && config.isConfigured &&
            pairingGeneration == config.pairingGeneration &&
            targetOrigin.isNotEmpty() && targetOrigin == endpointOrigin(config.endpointUrl)

    internal fun baselineFor(effectivePrefixDir: File?): RegistryBaselineSnapshot? =
        regBaseline?.takeIf { prefixDir != null && prefixDir == effectivePrefixDir }

    internal companion object {
        /** A deliberate status report authorizes only the current pairing, without a session baseline. */
        fun captureAppStatus(config: TelemetryConfig): SessionTelemetryAnchor {
            val origin = if (config.isConfigured) endpointOrigin(config.endpointUrl).orEmpty() else ""
            return SessionTelemetryAnchor(config.pairingGeneration, origin, null, null)
        }

        fun capture(config: TelemetryConfig, prefixDir: File?, gameDir: File? = null): SessionTelemetryAnchor {
            val origin = if (config.isActive) endpointOrigin(config.endpointUrl).orEmpty() else ""
            val baseline = if (origin.isNotEmpty() && prefixDir != null) {
                runCatching { RegistrySectionDiff.captureBaseline(prefixDir) }.getOrNull()
            } else null
            return SessionTelemetryAnchor(config.pairingGeneration, origin, prefixDir, baseline, gameDir)
        }

        fun fromBaseline(baseline: RegistryBaselineSnapshot?): SessionTelemetryAnchor? {
            val generation = baseline?.pairingGeneration ?: return null
            val origin = baseline.targetOrigin ?: return null
            return SessionTelemetryAnchor(generation, origin, baseline.prefixDir, baseline)
        }
    }
}

internal class TelemetryPairing(
    private val appContext: Context,
    private val scope: CoroutineScope,
    private val preferences: AppPreferences,
    private val queueStore: TelemetryQueueStore,
    private val drain: TelemetryDrain,
) {
    private val pairingMutex = Mutex()
    private val networkCallbackLock = Any()
    private var activeNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private val networkSubscriptionGate = NetworkSubscriptionGate(
        onRegister = {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return@NetworkSubscriptionGate false
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val cfg = preferences.telemetryConfig.value
                    if (!cfg.isActive) return
                    if (queueStore.snapshotStatus().pendingCount <= 0) return
                    scope.launch {
                        drain.drainAutomatically()
                    }
                }
            }
            val registered = runCatching {
                cm.registerDefaultNetworkCallback(callback)
                true
            }.getOrDefault(false)
            if (registered) {
                synchronized(networkCallbackLock) { activeNetworkCallback = callback }
            }
            registered
        },
        onUnregister = {
            val existing = synchronized(networkCallbackLock) {
                val cb = activeNetworkCallback
                activeNetworkCallback = null
                cb
            } ?: return@NetworkSubscriptionGate
            runCatching {
                val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return@runCatching
                cm.unregisterNetworkCallback(existing)
            }
        },
    )

    fun subscribeIfActive(): Boolean {
        if (!preferences.telemetryConfig.value.isActive) {
            networkSubscriptionGate.ensureUnregistered()
            return false
        }
        networkSubscriptionGate.ensureRegistered()
        return true
    }

    suspend fun applyVerifiedPairing(
        endpointUrl: String,
        bearerToken: String,
        enableAfterApply: Boolean,
        nowEpochMs: Long,
    ): TelemetryConfig = withContext(Dispatchers.IO) {
        pairingMutex.withLock {
            val updated = try {
                preferences.pairTelemetry(endpointUrl, bearerToken, enableAfterApply, nowEpochMs)
            } catch (error: Exception) {
                onAutoUploadPreferenceChanged()
                throw error
            }
            withContext(NonCancellable) {
                drain.switchEndpoint(updated.pairingGeneration)
                onAutoUploadPreferenceChanged()
            }
            updated
        }
    }

    fun onAutoUploadPreferenceChanged() {
        if (subscribeIfActive()) {
            scope.launch {
                drain.refreshStatus()
                drain.drainAutomatically()
            }
        } else {
            drain.stop()
        }
    }

    suspend fun unpairAndClearAll(): Int = withContext(Dispatchers.IO) {
        pairingMutex.withLock {
            networkSubscriptionGate.ensureUnregistered()
            val generation = try {
                preferences.unpairTelemetry()
            } finally {
                drain.stop()
            }
            withContext(NonCancellable) {
                val removed = drain.unpair(generation)
                AppCrashTracker.clearPendingCrashFiles(appContext)
                removed
            }
        }
    }
}
