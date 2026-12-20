package pl.vestmedia.tennisreferee

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import pl.vestmedia.tennisreferee.data.database.RoomMatchOutboxStore
import pl.vestmedia.tennisreferee.data.sync.MatchReconciler
import pl.vestmedia.tennisreferee.data.sync.RetrofitMatchReconcileApi
import pl.vestmedia.tennisreferee.data.sync.RoomFinalMatchSyncStore
import pl.vestmedia.tennisreferee.ui.match.MatchOutboxFlusher
import pl.vestmedia.tennisreferee.ui.match.RetrofitMatchApiClient
import pl.vestmedia.tennisreferee.BuildConfig
import pl.vestmedia.tennisreferee.data.database.TennisDatabase
import pl.vestmedia.tennisreferee.data.repository.MatchHistoryRepository
import pl.vestmedia.tennisreferee.utils.AppLogger
import pl.vestmedia.tennisreferee.utils.HealthCheckManager
import pl.vestmedia.tennisreferee.utils.ThemeManager

/**
 * Główna klasa Application
 */
open class TennisRefereeApp : Application() {
    
    lateinit var container: AppContainer
        private set

    /**
     * Work that must outlive the screen that started it, such as sending a finished match:
     * the umpire may leave the match screen before the server has answered.
     */
    val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val database by lazy { TennisDatabase.getDatabase(this) }
    val matchHistoryRepository by lazy { MatchHistoryRepository(database.matchDao()) }
    val matchReconciler by lazy {
        MatchReconciler(
            store = RoomFinalMatchSyncStore(matchHistoryRepository),
            api = RetrofitMatchReconcileApi(container.apiService),
            isOnline = { hasNetwork() },
        )
    }
    val themeManager by lazy { ThemeManager(this) }
    val healthCheckManager by lazy { HealthCheckManager(this) }
    
    override fun onCreate() {
        super.onCreate()
        val debugBackend = if (BuildConfig.DEBUG) "https://test.blindtennis.app/"
            else BuildConfig.BACKEND_OVERRIDE.ifBlank { null }
        container = AppContainer(this, debugBackend)
        // Apply saved theme on app start
        themeManager.applyCurrentTheme()
        // Start health check heartbeat
        AppLogger.info("App started")
        if (shouldStartHealthCheck()) {
            healthCheckManager.start()
        }
        if (shouldSendOutboxWhenOnline()) {
            sendOutboxWhenOnline()
            flushOutboxInBackground()
        }
    }

    protected open fun shouldStartHealthCheck(): Boolean = true

    protected open fun shouldSendOutboxWhenOnline(): Boolean = true

    /**
     * What a match could not deliver waits in the outbox. Until now it went out only with
     * the next point of the next match, so a result finished offline stayed on the tablet
     * for as long as the umpire did not score again. The network coming back (and the app
     * starting with a network) now sends it, whatever screen is open.
     */
    private fun sendOutboxWhenOnline() {
        val connectivity = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        try {
            connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    flushOutboxInBackground()
                }
            })
        } catch (e: RuntimeException) {
            // the system refuses the callback on some devices (too many registered); the
            // outbox is still sent with the next point, as before
            AppLogger.error("OutboxNetworkWatch", e)
        }
    }

    /**
     * Triggers an immediate outbox pass in the background (e.g. right after a court PIN is
     * re-entered for an expired session, when Wi-Fi stayed connected so onAvailable will not fire).
     */
    fun flushOutboxInBackground() {
        backgroundScope.launch { flushOutbox() }
    }

    /** Same flush, awaited on the caller's coroutine (used after dropPendingUpdates). */
    suspend fun flushOutboxNow() = flushOutbox()

    private suspend fun flushOutbox() {
        try {
            val result = MatchOutboxFlusher(
                outboxStore = RoomMatchOutboxStore(database.outboxMutationDao()),
                apiClient = RetrofitMatchApiClient(container.apiService),
                afterSuccessfulFlush = { matchReconciler.reconcilePending() },
            ).flushPending()
            if (result.flushed > 0 || result.failed > 0) {
                AppLogger.info("Outbox after network return: sent=${result.flushed} waiting=${result.failed}")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.error("OutboxNetworkFlush", e)
        }
    }

    private fun hasNetwork(): Boolean {
        val connectivity = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        return connectivity?.activeNetwork != null
    }
}
