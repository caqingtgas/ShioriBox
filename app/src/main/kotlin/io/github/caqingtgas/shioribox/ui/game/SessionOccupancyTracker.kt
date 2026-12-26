package io.github.caqingtgas.shioribox.ui.game

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

internal enum class SessionOccupancyStage {
    UNOCCUPIED,
    ACQUIRED_PRELAUNCH,
    STARTED,
    CLEANING_OR_CLEANED,
}

internal data class SessionOccupancyToken(
    val dirPath: String,
    val sessionId: String,
)

/**
 * Explicit atomic lifecycle state machine for fast-storage session occupancy across both
 * Wine (`VnGameActivity`) and WebView (`WebVnGameActivity`) tracks:
 *
 *   UNOCCUPIED -> ACQUIRED_PRELAUNCH -> STARTED -> CLEANING_OR_CLEANED
 *                         \----------------------> CLEANING_OR_CLEANED (abort prelaunch, no dirty bit)
 *
 * All cleanup work runs inside `withContext(NonCancellable)` and exposes its real [Job] so
 * crash retries and track switches genuinely `join()` until sync + release complete.
 */
internal class SessionOccupancyTracker {
    private val stageRef = AtomicReference(SessionOccupancyStage.UNOCCUPIED)
    private val tokenRef = AtomicReference<SessionOccupancyToken?>(null)
    private val cleanupJobRef = AtomicReference<Job?>(null)
    private val cleanupJobDeferred = CompletableDeferred<Job?>()
    private val launchHandoverDeferred = CompletableDeferred<Unit>()

    val stage: SessionOccupancyStage get() = stageRef.get()
    val token: SessionOccupancyToken? get() = tokenRef.get()

    fun completeLaunchHandover() {
        launchHandoverDeferred.complete(Unit)
    }

    suspend fun awaitLaunchHandover() {
        launchHandoverDeferred.await()
    }

    fun markAcquired(dirPath: String, sessionId: String): Boolean {
        val token = SessionOccupancyToken(dirPath, sessionId)
        if (!stageRef.compareAndSet(SessionOccupancyStage.UNOCCUPIED, SessionOccupancyStage.ACQUIRED_PRELAUNCH)) {
            return false
        }
        tokenRef.set(token)
        return true
    }

    fun markStarted(): Boolean =
        stageRef.compareAndSet(SessionOccupancyStage.ACQUIRED_PRELAUNCH, SessionOccupancyStage.STARTED)

    /**
     * Atomically aborts an acquired occupancy that never actually launched the game.
     * Runs [abortAction] inside `NonCancellable` on [scope] so cancellation of the Activity
     * coroutine scope can never strand occupancy or leave `sessionDirty` set.
     */
    fun abortIfPrelaunchAsync(
        scope: CoroutineScope,
        abortAction: suspend (SessionOccupancyToken) -> Unit,
    ): Job? {
        if (!stageRef.compareAndSet(
                SessionOccupancyStage.ACQUIRED_PRELAUNCH,
                SessionOccupancyStage.CLEANING_OR_CLEANED,
            )
        ) {
            return cleanupJobRef.get()
        }
        val token = tokenRef.get()
        if (token == null) {
            cleanupJobDeferred.complete(null)
            return null
        }
        val job = scope.launch(Dispatchers.IO) {
            withContext(NonCancellable) {
                runCatching { abortAction(token) }
            }
        }
        cleanupJobRef.set(job)
        cleanupJobDeferred.complete(job)
        return job
    }

    /**
     * Suspends until prelaunch abort completes (inside `NonCancellable`).
     * Safe to invoke from `catch`/`finally` of a cancelled coroutine.
     */
    suspend fun abortIfPrelaunchAndJoin(
        scope: CoroutineScope,
        abortAction: suspend (SessionOccupancyToken) -> Unit,
    ) {
        val job = abortIfPrelaunchAsync(scope, abortAction)
        if (job != null) {
            withContext(NonCancellable) { job.join() }
        }
    }

    /**
     * Transitions a started session (or a prelaunch session whose monitor exited before
     * `markStarted()` returned) into exit sync + release cleanup.
     *
     * [markPendingSync] runs synchronously before launching the async sync job so no concurrent
     * caller can observe an unlocked idle window between process exit and sync start.
     */
    fun beginStartedExitCleanup(
        scope: CoroutineScope,
        markPendingSync: (SessionOccupancyToken) -> Unit,
        syncAndReleaseAction: suspend (SessionOccupancyToken) -> Unit,
    ): Job? {
        while (true) {
            when (val current = stageRef.get()) {
                SessionOccupancyStage.STARTED,
                SessionOccupancyStage.ACQUIRED_PRELAUNCH,
                -> {
                    if (stageRef.compareAndSet(current, SessionOccupancyStage.CLEANING_OR_CLEANED)) {
                        val token = tokenRef.get()
                        if (token == null) {
                            cleanupJobDeferred.complete(null)
                            return null
                        }
                        runCatching { markPendingSync(token) }
                        val job = scope.launch(Dispatchers.IO) {
                            withContext(NonCancellable) {
                                syncAndReleaseAction(token)
                            }
                        }
                        cleanupJobRef.set(job)
                        cleanupJobDeferred.complete(job)
                        return job
                    }
                }

                SessionOccupancyStage.CLEANING_OR_CLEANED -> {
                    return cleanupJobRef.get()
                }

                SessionOccupancyStage.UNOCCUPIED -> return null
            }
        }
    }

    /**
     * Awaits completion of any in-flight or soon-to-start cleanup job.
     * When the tracker is in [SessionOccupancyStage.STARTED], waits until exit triggers
     * [beginStartedExitCleanup] and then joins the resulting sync+release [Job].
     */
    suspend fun awaitCleanup() {
        when (stageRef.get()) {
            SessionOccupancyStage.UNOCCUPIED -> return
            SessionOccupancyStage.ACQUIRED_PRELAUNCH -> {
                launchHandoverDeferred.await()
                if (stageRef.get() == SessionOccupancyStage.STARTED ||
                    stageRef.get() == SessionOccupancyStage.CLEANING_OR_CLEANED
                ) {
                    val job = cleanupJobDeferred.await()
                    job?.join()
                }
            }
            SessionOccupancyStage.STARTED,
            SessionOccupancyStage.CLEANING_OR_CLEANED,
            -> {
                val job = cleanupJobDeferred.await()
                job?.join()
            }
        }
    }

    /**
     * Joins an already-scheduled cleanup job without blocking if no cleanup has begun yet.
     */
    suspend fun joinStartedCleanupIfPresent() {
        cleanupJobRef.get()?.join()
    }
}
