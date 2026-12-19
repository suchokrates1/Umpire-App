package pl.vestmedia.tennisreferee.ui.match

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.vestmedia.tennisreferee.R
import pl.vestmedia.tennisreferee.TennisRefereeApp
import pl.vestmedia.tennisreferee.data.api.MatchApiPayloadFactory
import pl.vestmedia.tennisreferee.data.api.dto.DirectorCommandDto
import pl.vestmedia.tennisreferee.data.api.dto.DirectorDeviceSnapshotDto
import pl.vestmedia.tennisreferee.data.auth.CourtSession
import pl.vestmedia.tennisreferee.data.auth.parseSessionExpiry
import pl.vestmedia.tennisreferee.data.database.RoomMatchOutboxStore
import pl.vestmedia.tennisreferee.data.database.TennisDatabase
import pl.vestmedia.tennisreferee.domain.match.DirectorCommandApplier
import pl.vestmedia.tennisreferee.domain.match.model.*
import pl.vestmedia.tennisreferee.domain.match.MatchActionReducer
import pl.vestmedia.tennisreferee.domain.match.MatchActionResult
import pl.vestmedia.tennisreferee.domain.match.MatchCommand
import pl.vestmedia.tennisreferee.domain.match.MatchFinishOutcomeApplier
import pl.vestmedia.tennisreferee.domain.match.MatchPointEvent
import pl.vestmedia.tennisreferee.domain.match.MatchProgressEvent
import pl.vestmedia.tennisreferee.domain.match.MatchProgressReducer
import pl.vestmedia.tennisreferee.domain.match.MatchProgressScreen
import pl.vestmedia.tennisreferee.domain.match.MatchUndoManager
import pl.vestmedia.tennisreferee.domain.match.MatchUndoResult
import pl.vestmedia.tennisreferee.utils.AppLogger

/**
 * ViewModel zarządzający logiką meczu tenisowego
 */
class MatchViewModel(application: Application) : AndroidViewModel(application) {
    private val _matchState = MutableLiveData<MatchState>()
    val matchState: LiveData<MatchState> = _matchState
    
    private val _currentView = MutableLiveData<MatchView>(MatchView.SERVER_SELECTION)
    val currentView: LiveData<MatchView> = _currentView
    
    private val _canUndo = MutableLiveData<Boolean>(false)
    val canUndo: LiveData<Boolean> = _canUndo
    
    private val _undoMessage = MutableLiveData<String?>()
    val undoMessage: LiveData<String?> = _undoMessage
    
    private val _bracketWarning = MutableLiveData<BracketWarningEvent?>()
    val bracketWarning: LiveData<BracketWarningEvent?> = _bracketWarning

    private val _syncStatus = MutableLiveData<SyncStatus>(SyncStatus.IDLE)
    val syncStatus: LiveData<SyncStatus> = _syncStatus

    private val batteryInfoProvider = DeviceBatteryInfoProvider(application)
    private val syncDiagnosticsStore = SyncDiagnosticsStore(application)
    
    /** Helper: get localized string from resources */
    private fun str(resId: Int, vararg args: Any): String =
        getApplication<Application>().getString(resId, *args)
    
    // Pending announcement type — set before switching to ANNOUNCEMENT view
    var pendingAnnouncementType: String? = null
        private set
    
    /**
     * Called when the umpire taps "Continue" on the announcement card.
     * Transitions to the appropriate scoring view.
     */
    fun continueFromAnnouncement() {
        pendingAnnouncementType = null
        val state = _matchState.value ?: return
        _currentView.value = scoringViewFor(state)
    }
    
    /**
     * Called when the umpire taps "Don't change sides" – reverses the swap and continues.
     */
    fun skipSideChange() {
        _matchState.value?.let { state ->
            applyMatchCommand(state, MatchCommand.ToggleSides)
        }
        AppLogger.action("Match", "SideChangeSkipped")
        continueFromAnnouncement()
    }
    
    private val outboxApiClient = RetrofitMatchApiClient(
        getApplication<TennisRefereeApp>().container.apiService
    )
    private val outboxStore = RoomMatchOutboxStore(
        TennisDatabase.getDatabase(application).outboxMutationDao()
    )
    private val outboxFlusher = MatchOutboxFlusher(
        outboxStore = outboxStore,
        apiClient = outboxApiClient,
        afterSuccessfulFlush = {
            getApplication<TennisRefereeApp>().matchReconciler.reconcilePending()
        }
    )

    private val matchSyncCoordinator = MatchSyncCoordinator(
        apiClient = outboxApiClient,
        matchHistorySaver = RoomMatchHistorySaver((application as TennisRefereeApp).matchHistoryRepository),
        batteryInfoProvider = { batteryInfoProvider.current() },
        onSyncStatus = { status -> _syncStatus.postValue(status) },
        onBracketWarning = { warning, matchId -> _bracketWarning.postValue(BracketWarningEvent(warning, matchId)) },
        onSyncDiagnostics = { status, error -> syncDiagnosticsStore.record(status, error) },
        outboxFlusher = outboxFlusher,
        onFinishedMatchSaved = {
            getApplication<TennisRefereeApp>().matchReconciler.reconcilePending()
        }
    )
    
    private val appliedDirectorCommands = linkedSetOf<String>()
    private var directorPollJob: Job? = null
    private var tutorialMode = false

    @Volatile
    private var latestDirectorSnapshot: DirectorDeviceSnapshotDto? = null

    private fun refreshDirectorSnapshot(state: MatchState) {
        latestDirectorSnapshot = MatchApiPayloadFactory.toDirectorSnapshot(state)
    }

    /**
     * Inicjalizuje nowy mecz
     */
    fun initializeMatch(matchState: MatchState) {
        refreshDirectorSnapshot(matchState)
        _matchState.value = matchState
        if (matchState.isMatchFinished) {
            _currentView.value = MatchView.MATCH_FINISHED
        } else if (matchState.matchStartTime > 0) {
            _currentView.value = scoringViewFor(matchState)
        }
        if (tutorialMode) return
        val app = getApplication<TennisRefereeApp>()
        app.healthCheckManager.matchId = matchState.matchId
        app.healthCheckManager.clientMatchUuid = matchState.clientMatchUuid
        app.healthCheckManager.snapshotProvider = { latestDirectorSnapshot }
        app.healthCheckManager.sendNow()
        startDirectorPolling()
    }

    fun restoreTutorial(
        matchState: MatchState,
        view: MatchView,
        pending: String?,
        canUndo: Boolean,
    ) {
        tutorialMode = true
        pendingAnnouncementType = pending
        _canUndo.value = canUndo
        rebaseStaleTutorialClock(matchState)
        _matchState.value = matchState
        _currentView.value = view
    }

    /** Tutorial snapshots store a fixed start instant, which otherwise reads as tens of thousands of hours. */
    private fun rebaseStaleTutorialClock(state: MatchState) {
        val start = state.matchStartTime
        if (start <= 0L) return
        val elapsed = System.currentTimeMillis() - start
        if (elapsed > 12 * 60 * 60 * 1000L) {
            state.matchStartTime = System.currentTimeMillis() - state.matchDuration.coerceAtLeast(0L)
        }
    }
    
    /**
     * Ustawia który gracz serwuje pierwszy
     */
    fun setFirstServer(serverNumber: Int) {
        _matchState.value?.let { state ->
            applyMatchCommand(state, MatchCommand.StartMatch(serverNumber, System.currentTimeMillis()))
            _currentView.value = scoringViewFor(state)
            logMatchEvent("match_start")
            // Same as PWA: persist the row at first serve so director/heartbeat have match_id
            // before the first completed game (TB-only never hits syncMatch on a point).
            syncMatchWithServer()
        }
    }
    
    /**
     * Zamienia strony (gracze przechodzą na przeciwległe strony kortu)
     */
    fun swapSides() {
        _matchState.value?.let { state ->
            applyMatchCommand(state, MatchCommand.ToggleSides)
        }
    }
    
    /**
     * Zapisuje aktualny stan przed wykonaniem akcji
     */
    private fun saveStateBeforeAction(actionType: ActionType, description: String) {
        _matchState.value?.let { state ->
            MatchUndoManager.saveStateBeforeAction(state, actionType, description)
            _canUndo.value = true
        }
    }
    
    /**
     * Cofa ostatnią akcję
     */
    fun undoLastAction() {
        _matchState.value?.let { state ->
            when (val result = MatchUndoManager.undoLastAction(state)) {
                MatchUndoResult.NoAction -> {
                    _undoMessage.value = getApplication<Application>().getString(R.string.no_actions_to_undo)
                }
                is MatchUndoResult.Restored -> {
                    _canUndo.value = result.canUndo
                    _undoMessage.value = getApplication<Application>().getString(R.string.undo_action_format, result.description)
                    refreshDirectorSnapshot(state)
                    _matchState.value = state
                    _currentView.value = scoringViewFor(state)
                    // The server and the stream showed the point that was just taken back.
                    logMatchEvent("undo")
                    syncMatchWithServer()
                }
            }
        }
    }
    
    /**
     * Czyści komunikat o cofnięciu
     */
    fun clearUndoMessage() {
        _undoMessage.value = null
    }
    
    /**
     * Obsługuje ACE - punkt bezpośrednio z serwisu
     */
    fun handleAce() {
        _matchState.value?.let { state ->
            val serverName = serverName(state)
            saveStateBeforeAction(ActionType.ACE, str(R.string.undo_ace, serverName))
            applyMatchCommand(state, MatchCommand.Ace)
        }
    }
    
    /**
     * Obsługuje FAULT - nieudany serwis
     */
    fun handleFault() {
        _matchState.value?.let { state ->
            saveFaultForUndo(state)
            applyMatchCommand(state, MatchCommand.Fault)
        }
    }
    
    /**
     * Obsługuje FOOT FAULT - błąd stopy przy serwisie
     * Traktowany identycznie jak zwykły fault (ITF Rules of Tennis, Rule 18)
     */
    fun handleFootFault() {
        _matchState.value?.let { state ->
            if (state.isFirstServe) {
                saveStateBeforeAction(ActionType.FOOT_FAULT, str(R.string.undo_foot_fault_first))
            } else {
                val serverName = serverName(state)
                saveStateBeforeAction(ActionType.FOOT_FAULT, str(R.string.undo_foot_fault_double, serverName))
            }
            applyMatchCommand(state, MatchCommand.FootFault)
        }
    }
    
    /**
     * Piłka w grze - przejście do widoku rozgrywki
     */
    fun handleBallInPlay() {
        _matchState.value?.let { state ->
            applyMatchCommand(state, MatchCommand.BallInPlay)
        }
    }
    
    /**
     * Obsługuje winner - uderzenie kończące wymianę
     */
    fun handleWinner(isPlayer1: Boolean) {
        _matchState.value?.let { state ->
            val playerName = playerName(state, isPlayer1)
            saveStateBeforeAction(ActionType.WINNER, str(R.string.undo_winner, playerName))
            applyMatchCommand(state, MatchCommand.Winner(isPlayer1))
        }
    }
    
    /**
     * Obsługuje wymuszone błędy
     */
    fun handleForcedError(isPlayer1: Boolean) {
        _matchState.value?.let { state ->
            val playerName = playerName(state, isPlayer1)
            saveStateBeforeAction(ActionType.FORCED_ERROR, str(R.string.undo_forced_error, playerName))
            applyMatchCommand(state, MatchCommand.ForcedError(isPlayer1))
        }
    }
    
    /**
     * Obsługuje niewymuszone błędy
     */
    fun handleUnforcedError(isPlayer1: Boolean) {
        _matchState.value?.let { state ->
            val playerName = playerName(state, isPlayer1)
            saveStateBeforeAction(ActionType.UNFORCED_ERROR, str(R.string.undo_unforced_error, playerName))
            applyMatchCommand(state, MatchCommand.UnforcedError(isPlayer1))
        }
    }
    
    // ===== BASIC MODE =====
    
    /**
     * Tryb BASIC: Gracz wygrywa punkt (serwujący lub odbierający)
     * W basic mode nie rozróżniamy ace/winner/forced/unforced — po prostu WIN.
     */
    fun handleBasicWin(isPlayer1: Boolean) {
        _matchState.value?.let { state ->
            val playerName = playerName(state, isPlayer1)
            saveStateBeforeAction(ActionType.WINNER, str(R.string.undo_win, playerName))
            applyMatchCommand(state, MatchCommand.BasicWin(isPlayer1))
        }
    }
    
    /**
     * Tryb BASIC: Fault serwującego
     * 1. serwis → przejście na 2. serwis
     * 2. serwis → podwójny błąd, punkt dla odbierającego
     */
    fun handleBasicFault() {
        _matchState.value?.let { state ->
            saveFaultForUndo(state)
            applyMatchCommand(state, MatchCommand.BasicFault)
        }
    }

    /** A first-serve fault moves to the second serve; on the second serve it is a double fault. */
    private fun saveFaultForUndo(state: MatchState) {
        if (state.isFirstServe) {
            saveStateBeforeAction(ActionType.FAULT, str(R.string.undo_fault_first))
        } else {
            saveStateBeforeAction(ActionType.DOUBLE_FAULT, str(R.string.undo_double_fault, serverName(state)))
        }
    }

    private fun applyMatchCommand(state: MatchState, command: MatchCommand) {
        val result = MatchActionReducer.reduce(state, command)

        result.pointWinner?.let { pointWinner ->
            val pointResult = MatchActionReducer.reduce(state, MatchCommand.PointWon(pointWinner))
            handlePointResult(state, pointResult)
        }
        handlePointResult(state, result)
        refreshDirectorSnapshot(state)
        _matchState.value = state

        if (result.transitionToRally) {
            _currentView.value = MatchView.RALLY
        }
        if (result.pointWinner != null || result.pointScored) {
            checkGameAndSetStatus()
        }
    }

    private fun handlePointResult(state: MatchState, result: MatchActionResult) {
        result.pointEvents.forEach { event ->
            when (event) {
                MatchPointEvent.Point -> logMatchEvent("point")
                MatchPointEvent.ServeChange -> logMatchEvent("serve_change")
                MatchPointEvent.SideChange -> logMatchEvent("side_change")
            }
        }

        result.announcementType?.let { pendingAnnouncementType = it }
        if (result.showAnnouncementImmediately) {
            refreshDirectorSnapshot(state)
            _matchState.value = state
            _currentView.value = MatchView.ANNOUNCEMENT
        }
    }

    private fun serverName(state: MatchState): String {
        return if (state.isDoubles) {
            state.getCurrentServerName()
        } else if (state.isPlayer1Serving) {
            state.player1.getDisplayName()
        } else {
            state.player2.getDisplayName()
        }
    }

    private fun playerName(state: MatchState, isPlayer1: Boolean): String {
        return if (isPlayer1) state.player1.getDisplayName() else state.player2.getDisplayName()
    }
    
    /**
     * Sprawdza czy gem/set został wygrany i aktualizuje stan
     */
    private fun checkGameAndSetStatus() {
        _matchState.value?.let { state ->
            val result = MatchProgressReducer.reduceAfterPoint(
                state = state,
                currentAnnouncementType = pendingAnnouncementType,
                nowMs = System.currentTimeMillis()
            )

            result.events.forEach { event ->
                when (event) {
                    MatchProgressEvent.Game -> logMatchEvent("game")
                    MatchProgressEvent.Set -> logMatchEvent("set")
                }
            }
            pendingAnnouncementType = result.announcementType

            if (result.publishState) {
                refreshDirectorSnapshot(state)
                _matchState.value = state
            }

            if (result.finalizeMatch && !tutorialMode) {
                finalizeMatchOnServer(state)
            }

            _currentView.value = when (result.nextScreen) {
                MatchProgressScreen.Announcement -> MatchView.ANNOUNCEMENT
                MatchProgressScreen.MatchFinished -> MatchView.MATCH_FINISHED
                MatchProgressScreen.Scoring -> scoringViewFor(state)
            }

            if (result.syncMatch && !tutorialMode) {
                syncMatchWithServer()
            }
        }
    }

    private fun scoringViewFor(state: MatchState): MatchView {
        return if (state.statsMode == StatsMode.BASIC) MatchView.BASIC_SCORING else MatchView.SERVE
    }
    
    /**
     * Powrót do poprzedniego widoku
     */
    fun goBack() {
        when (_currentView.value) {
            MatchView.SERVE -> _currentView.value = MatchView.SERVER_SELECTION
            MatchView.RALLY -> _currentView.value = MatchView.SERVE
            MatchView.BASIC_SCORING -> _currentView.value = MatchView.SERVER_SELECTION
            else -> {}
        }
    }
    
    /**
     * Where outgoing match sync runs. Not viewModelScope: leaving the screen while a point
     * or finish is in flight must not cancel it, and one sequential queue keeps events and
     * score updates in exact order without touching the mutable UI MatchState off-thread.
     */
    private val syncScope = (application as? TennisRefereeApp)?.backgroundScope ?: viewModelScope

    private val matchSyncQueue = MatchSyncQueue(
        scope = syncScope,
        coordinator = matchSyncCoordinator,
        onServerMatchIdResolved = { uuid, serverMatchId ->
            viewModelScope.launch {
                val current = _matchState.value
                if (current != null && current.clientMatchUuid == uuid && current.matchId == null) {
                    current.matchId = serverMatchId
                    refreshDirectorSnapshot(current)
                }
                getApplication<TennisRefereeApp>().healthCheckManager.matchId = serverMatchId
            }
        },
    )

    private fun snapshotForSync(state: MatchState): MatchState =
        state.detachedCopy(includeActionsHistory = false)

    /**
     * Sekwencyjne zakończenie meczu na serwerze.
     * Kolejność: sync → match_end event → finish → statistics → local save
     */
    private fun finalizeMatchOnServer(state: MatchState) {
        matchSyncQueue.enqueueFinalizeOnce(snapshotForSync(state))
    }

    fun finishMatchWithOutcome(request: FinishMatchRequest) {
        _matchState.value?.let { state ->
            MatchFinishOutcomeApplier.apply(state, request, System.currentTimeMillis())
            refreshDirectorSnapshot(state)
            _matchState.value = state
            _currentView.value = MatchView.MATCH_FINISHED
            if (!tutorialMode) {
                matchSyncQueue.enqueueFinalizeOnce(snapshotForSync(state), request)
            }
        }
    }

    /**
     * Ensures PUT+finish reached the server before leaving the finished screen.
     * Both "next match" buttons call this so a quick tap cannot cancel finalize.
     */
    fun ensureMatchFinalized(onDone: () -> Unit) {
        if (tutorialMode) {
            onDone()
            return
        }
        val state = _matchState.value
        if (state == null || !state.isMatchFinished) {
            onDone()
            return
        }
        val done = matchSyncQueue.enqueueFinalizeOnce(snapshotForSync(state))
        // Only the wait belongs to the screen: if it closes, the match is still sent.
        viewModelScope.launch {
            done.await()
            onDone()
        }
    }

    /**
     * Loguje zdarzenie meczowe do serwera
     */
    private fun logMatchEvent(eventType: String) {
        if (tutorialMode) return
        val state = _matchState.value ?: return

        AppLogger.action("Match", eventType, "score=${state.player1Points}-${state.player2Points} games=${state.player1Games}-${state.player2Games} sets=${state.player1Sets}-${state.player2Sets}")
        matchSyncQueue.enqueueEvent(snapshotForSync(state), eventType)
    }

    /**
     * Synchronizuje aktualny stan meczu z serwerem
     */
    fun syncMatchWithServer() {
        if (tutorialMode) return
        _matchState.value?.let { state ->
            matchSyncQueue.enqueueSync(snapshotForSync(state))
        }
    }
    
    fun clearBracketWarning() {
        _bracketWarning.value = null
    }

    override fun onCleared() {
        directorPollJob?.cancel()
        // queued points and the finish still go out; the worker ends after them
        matchSyncQueue.close()
        val app = getApplication<TennisRefereeApp>()
        app.healthCheckManager.snapshotProvider = null
        app.healthCheckManager.matchId = null
        app.healthCheckManager.clientMatchUuid = null
        super.onCleared()
    }

    private fun startDirectorPolling() {
        if (tutorialMode || directorPollJob?.isActive == true) return
        directorPollJob = viewModelScope.launch(Dispatchers.IO) {
            while (isActive) {
                val pollTarget = withContext(Dispatchers.Main) {
                    _matchState.value?.let { Triple(it.matchId, it.clientMatchUuid, it.courtId) }
                } ?: break
                val (matchId, clientMatchUuid, courtId) = pollTarget
                getApplication<TennisRefereeApp>().healthCheckManager.matchId = matchId
                getApplication<TennisRefereeApp>().healthCheckManager.clientMatchUuid = clientMatchUuid
                try {
                    val response = getApplication<TennisRefereeApp>().container.apiService.pollDirectorCommands(
                        matchId = matchId,
                        clientMatchUuid = clientMatchUuid,
                        waitMs = 15_000,
                        courtId = courtId
                    )
                    if (response.isSuccessful) {
                        val commands = response.body()?.commands.orEmpty()
                        if (commands.isNotEmpty()) {
                            withContext(Dispatchers.Main) {
                                commands.forEach { applyDirectorCommandOnMain(it) }
                            }
                        }
                    } else {
                        delay(2_000)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    AppLogger.error("DirectorPoll", error)
                    delay(2_000)
                }
            }
        }
    }

    internal fun applyDirectorCommandOnMain(command: DirectorCommandDto) {
        val commandId = command.id?.trim().orEmpty()
        if (commandId.isNotEmpty()) {
            synchronized(appliedDirectorCommands) {
                if (!appliedDirectorCommands.add(commandId)) return
            }
        }
        val current = _matchState.value ?: return
        if (!DirectorCommandApplier.appliesTo(current, command)) return
        val next = DirectorCommandApplier.apply(current, command)
        refreshDirectorSnapshot(next)
        _matchState.value = next
        if (command.score != null) {
            // the corrected state has no undo history (see DirectorCommandApplier)
            _canUndo.value = false
        }
        val app = getApplication<TennisRefereeApp>()
        app.healthCheckManager.matchId = next.matchId
        app.healthCheckManager.clientMatchUuid = next.clientMatchUuid
        val tokenToSave = command.courtToken?.takeIf { it.isNotBlank() }
        val resolvedCourtId = command.courtId?.trim()?.takeIf { it.isNotEmpty() } ?: next.courtId
        if (tokenToSave != null || !command.courtId.isNullOrBlank()) {
            app.healthCheckManager.courtId = resolvedCourtId
        }
        AppLogger.action("Match", "DirectorCommand", "id=$commandId court=${next.courtId}")
        viewModelScope.launch(Dispatchers.IO) {
            if (tokenToSave != null) {
                app.container.sessionStore.save(
                    CourtSession(
                        courtId = resolvedCourtId,
                        token = tokenToSave,
                        expiresAtMillis = parseSessionExpiry(command.courtTokenExpiresAt)
                    )
                )
            }
            // Drop stale UPDATEs first, then flush on this same coroutine so a FAILED_AUTH
            // final score is not deleted while a parallel flush is already sending it, and
            // so a flush cannot race ahead of the drop with an older director-corrected score.
            runCatching { outboxStore.dropPendingUpdates(next.clientMatchUuid) }
            if (tokenToSave != null) {
                runCatching { app.flushOutboxNow() }
            }
            if (commandId.isNotEmpty()) {
                runCatching {
                    app.container.apiService.ackDirectorCommand(commandId)
                }
            }
        }
    }
}
