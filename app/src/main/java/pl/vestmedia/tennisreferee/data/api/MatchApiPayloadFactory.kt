package pl.vestmedia.tennisreferee.data.api

import pl.vestmedia.tennisreferee.data.api.dto.DirectorDeviceSnapshotDto
import pl.vestmedia.tennisreferee.data.api.dto.MatchConfigDto
import pl.vestmedia.tennisreferee.data.api.dto.MatchDto
import pl.vestmedia.tennisreferee.data.api.dto.MatchStatusDto
import pl.vestmedia.tennisreferee.data.api.dto.MatchStatisticsRequestDto
import pl.vestmedia.tennisreferee.data.api.dto.PlayerStatsDto
import pl.vestmedia.tennisreferee.data.api.dto.ScoreDto
import pl.vestmedia.tennisreferee.data.api.dto.toDto
import pl.vestmedia.tennisreferee.domain.match.model.FinishMatchRequest
import pl.vestmedia.tennisreferee.domain.match.model.MatchState
import pl.vestmedia.tennisreferee.domain.match.model.MatchFinishReason

object MatchApiPayloadFactory {
    fun toMatch(state: MatchState): MatchDto {
        return MatchDto(
            id = state.matchId ?: 0,
            courtId = state.courtId,
            player1Name = if (state.isDoubles) state.getTeam1FullName() else state.player1.getFullName(),
            player2Name = if (state.isDoubles) state.getTeam2FullName() else state.player2.getFullName(),
            score = ScoreDto(
                player1Sets = state.player1Sets,
                player2Sets = state.player2Sets,
                player1Games = state.player1Games,
                player2Games = state.player2Games,
                player1Points = state.player1Points,
                player2Points = state.player2Points,
                setsHistory = state.setsHistory.map { it.toDto() }
            ),
            status = when {
                state.isMatchFinished -> MatchStatusDto.FINISHED
                state.matchStartTime > 0 -> MatchStatusDto.IN_PROGRESS
                else -> MatchStatusDto.NOT_STARTED
            },
            createdAt = null,
            updatedAt = null,
            scheduleId = state.scheduleId,
            clientMatchUuid = state.clientMatchUuid,
            finishReason = state.finishReason.toDto(),
            winnerName = state.finishWinnerName,
            injuredPlayerName = state.injuredPlayerName,
            resultNote = state.resultNote,
            matchConfig = matchConfigDto(state),
            matchStartTimeMs = state.matchStartTime.takeIf { it > 0L },
            serve = if (state.isPlayer1Serving) "A" else "B",
            endedAt = state.finishedEndedAt(),
            durationSeconds = state.finishedDurationSeconds()
        )
    }

    fun matchConfigDto(state: MatchState): MatchConfigDto {
        return MatchConfigDto(
            gamesPerSet = state.matchConfig.gamesPerSet,
            setsToWin = state.matchConfig.setsToWin,
            tiebreakPoints = state.matchConfig.tiebreakPoints,
            superTiebreakPoints = state.matchConfig.superTiebreakPoints,
            tiebreakAtGames = state.matchConfig.tiebreakAt,
            noAdvantage = state.matchConfig.noAdvantage || state.noAdvantage,
            tiebreakOnly = state.matchConfig.tiebreakOnly,
            statsMode = state.statsMode.name
        )
    }

    fun toDirectorSnapshot(state: MatchState): DirectorDeviceSnapshotDto {
        val match = toMatch(state)
        return DirectorDeviceSnapshotDto(
            courtId = match.courtId,
            courtName = state.courtName.ifBlank { match.courtId },
            player1Name = match.player1Name,
            player2Name = match.player2Name,
            isDoubles = state.isDoubles,
            player1Sets = match.score.player1Sets,
            player2Sets = match.score.player2Sets,
            player1Games = match.score.player1Games,
            player2Games = match.score.player2Games,
            player1Points = match.score.player1Points,
            player2Points = match.score.player2Points,
            setsHistory = match.score.setsHistory,
            isPlayer1Serving = state.isPlayer1Serving,
            isTiebreak = state.isTiebreak,
            isSuperTiebreak = state.isSuperTiebreak,
            matchStartTimeMs = match.matchStartTimeMs,
            matchDurationMs = state.matchDuration,
            gamesPerSet = match.matchConfig?.gamesPerSet,
            setsToWin = match.matchConfig?.setsToWin,
            tiebreakAtGames = match.matchConfig?.tiebreakAtGames,
            noAdvantage = match.matchConfig?.noAdvantage,
            tiebreakOnly = match.matchConfig?.tiebreakOnly,
            statsMode = match.matchConfig?.statsMode
        )
    }

    fun toFinishRequest(state: MatchState): FinishMatchRequest {
        return FinishMatchRequest(
            finishReason = state.finishReason,
            winnerName = state.finishWinnerName,
            injuredPlayerName = state.injuredPlayerName,
            resultNote = state.resultNote,
            endedAt = state.finishedEndedAt(),
            durationSeconds = state.finishedDurationSeconds()
        )
    }

    /**
     * A finish the umpire already named (retirement, walkover) keeps that request and
     * only gains the clock when the caller did not set it. The dialog builds the request
     * before the end time is known; the state has it once the outcome is applied.
     */
    fun finishRequestWithClock(state: MatchState, request: FinishMatchRequest): FinishMatchRequest {
        if (!state.isMatchFinished && state.matchEndTime == null) return request
        val clock = toFinishRequest(state)
        return request.copy(
            endedAt = request.endedAt ?: clock.endedAt,
            durationSeconds = request.durationSeconds ?: clock.durationSeconds
        )
    }

    fun toStatisticsRequest(state: MatchState): MatchStatisticsRequestDto? {
        if (!state.isMatchFinished) return null
        if (state.finishReason == MatchFinishReason.TEST) return null

        // In doubles the side is the pair, as on the match row; one player's name named half of it.
        val side1 = if (state.isDoubles) state.getTeam1FullName() else state.player1.getFullName()
        val side2 = if (state.isDoubles) state.getTeam2FullName() else state.player2.getFullName()
        // The winner the umpire named (walkover, retirement) comes first; a walkover has no sets.
        val named = state.finishWinnerName?.trim().orEmpty()
        val winner = when {
            named.isNotEmpty() && named == state.getTeam1FullName() -> side1
            named.isNotEmpty() && named == state.getTeam2FullName() -> side2
            state.player1Sets > state.player2Sets -> side1
            state.player2Sets > state.player1Sets -> side2
            else -> null
        }

        // matchId may still be null when CREATE is waiting in the outbox; 0 is a placeholder
        // the flusher rewrites from serverMatchId once CREATE succeeds.
        return MatchStatisticsRequestDto(
            matchId = state.matchId ?: 0,
            player1Name = side1,
            player2Name = side2,
            player1Stats = PlayerStatsDto(
                aces = state.player1Stats.aces,
                doubleFaults = state.player1Stats.doubleFaults,
                winners = state.player1Stats.winners,
                forcedErrors = state.player1Stats.forcedErrors,
                unforcedErrors = state.player1Stats.unforcedErrors,
                firstServes = state.player1Stats.firstServesTotal,
                firstServesIn = state.player1Stats.firstServesIn,
                firstServePercentage = state.player1Stats.getFirstServePercentage().toDouble()
            ),
            player2Stats = PlayerStatsDto(
                aces = state.player2Stats.aces,
                doubleFaults = state.player2Stats.doubleFaults,
                winners = state.player2Stats.winners,
                forcedErrors = state.player2Stats.forcedErrors,
                unforcedErrors = state.player2Stats.unforcedErrors,
                firstServes = state.player2Stats.firstServesTotal,
                firstServesIn = state.player2Stats.firstServesIn,
                firstServePercentage = state.player2Stats.getFirstServePercentage().toDouble()
            ),
            matchDurationMs = state.matchDuration,
            winner = winner,
            statsMode = state.statsMode.name
        )
    }
}

internal fun MatchState.finishedEndedAt(): String? =
    if (isMatchFinished) matchEndTime?.let { MatchTimestamps.isoOffset(it) } else null

internal fun MatchState.finishedDurationSeconds(): Int? {
    if (!isMatchFinished) return null
    val seconds = matchDuration.coerceAtLeast(0L) / 1000L
    return seconds.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}