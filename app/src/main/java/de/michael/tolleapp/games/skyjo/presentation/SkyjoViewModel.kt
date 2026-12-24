package de.michael.tolleapp.games.skyjo.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import de.michael.tolleapp.games.skyjo.domain.SkyjoRepository
import de.michael.tolleapp.games.skyjo.domain.SkyjoRoundData
import de.michael.tolleapp.games.util.GameType
import de.michael.tolleapp.games.util.player.PlayerRepository
import de.michael.tolleapp.games.util.presets.GamePresetRepository
import de.michael.tolleapp.games.util.startScreen.StartAction
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted.Companion.WhileSubscribed
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.*

class SkyjoViewModel(
    private val gameRepo: SkyjoRepository,
    private val playerRepo: PlayerRepository,
    private val presetRepo: GamePresetRepository
): ViewModel() {
    private val _allPlayers = playerRepo.getAllPlayers()
    private val _presets = presetRepo.getPresets(GameType.SKYJO.toString())
    private val _pausedGames = gameRepo.getPausedGames()
    private val _selectedPlayerIds = MutableStateFlow<List<String?>>(listOf(null, null))
    private val _state = MutableStateFlow(SkyjoState())

    val state = combine(
        _allPlayers,
        _presets,
        _selectedPlayerIds,
        _pausedGames,
        _state
    ) { players, presets, selectedPlayerIds, pausedGames, state ->
        state.copy(
            allPlayers = players,
            presets = presets,
            pausedGames = pausedGames,
            selectedPlayers = selectedPlayerIds.map { selectedPlayerId ->
                players.find { it.id == selectedPlayerId }
            },
            selectedPlayerIds = selectedPlayerIds,

        )
    }.stateIn(
            scope = viewModelScope,
            started = WhileSubscribed(5_000),
            initialValue = SkyjoState()
    )


    fun onStartAction(action: StartAction) {
        when (action) {
            is StartAction.CreatePlayer -> viewModelScope.launch {
                val player = playerRepo.addPlayer(action.name)
                selectPlayer(action.index, player.id)
            }

            is StartAction.SelectPlayer -> selectPlayer(action.index, action.playerId)

            is StartAction.UnselectPlayer -> unselectPlayer(action.index)

            is StartAction.ResetSelectedPlayers -> _selectedPlayerIds.update { listOf(null, null) }

            is StartAction.CreatePreset -> viewModelScope.launch {
                presetRepo.createPreset(GameType.SKYJO, action.presetName, action.playerIds)
            }

            is StartAction.SelectPreset -> viewModelScope.launch {
                val players = state.value.presets.first { it.preset.id == action.presetId }.players
                _selectedPlayerIds.update { listOf(null, null) }
                players.map { it.playerId }.forEachIndexed { index, playerId ->
                    selectPlayer(index, playerId)
                }
            }

            is StartAction.DeletePreset -> viewModelScope.launch {
                presetRepo.deletePreset(action.presetId)
            }

            is StartAction.StartGame -> {
                val selectedPlayers = state.value.selectedPlayers.filterNotNull()
                if (selectedPlayers.isEmpty()) {
                    return
                }

                val gameId = UUID.randomUUID().toString()
                _selectedPlayerIds.update { it.filterNotNull() }

                _state.update { state -> state.copy(
                    currentGameId = gameId,
                    currentDealerId = selectedPlayers.first().id,
                    rounds = listOf(
                        SkyjoRoundData(
                            roundNumber = 1,
                            dealerId = selectedPlayers.first().id
                        )
                    )
                ) }

                viewModelScope.launch {
                    gameRepo.createGame(gameId = gameId)
                    selectedPlayers.forEachIndexed { index, player ->
                        gameRepo.addPlayerToGame(gameId = gameId, playerId = player.id, index = index)
                    }
                }
            }

            is StartAction.ResumeGame -> {
                viewModelScope.launch {
                    val pausedGame = gameRepo.getGameById(action.gameId)
                        .getOrThrow()
                        ?: throw IllegalStateException("Could not find game #${action.gameId}")
                    _selectedPlayerIds.update { pausedGame.playerIds }
                    val totalPoints: Map<String, Int> =
                        pausedGame.rounds
                            .flatMap { it.scores.entries }
                            .groupBy({ it.key }, { it.value })
                            .mapValues { (_, pts) -> pts.sum() }

                    _state.update { state ->
                        state.copy(
                        currentGameId = pausedGame.id,
                        rounds = pausedGame.rounds,
                        totalPoints = totalPoints,
                        currentDealerId = pausedGame.rounds.last().dealerId,
                    ) }
                }
            }

            is StartAction.DeleteGame -> {
                viewModelScope.launch {
                    gameRepo.deleteGame(action.gameId)
                }
            }

            else -> throw NotImplementedError("Action '$action' not implemented in WizardViewModel")
        }
    }

    private fun unselectPlayer(index: Int) {
        _selectedPlayerIds.update { selectedPlayerIds ->
            val updated = selectedPlayerIds.toMutableList()
            if (index < updated.size) {
                updated.removeAt(index)
            }
            if (updated.size < 8 && updated.last() != null) {
                updated.add(null)
            }
            return@update updated
        }
    }

    private fun selectPlayer(index: Int, playerId: String) {
        _selectedPlayerIds.update { selectedPlayerIds ->
            val newValue = selectedPlayerIds.toMutableList().apply {
                this[index] = playerId
                if (index == this.lastIndex && this.size < 8) this.add(null) // auto add empty row if last row got a player
            }
            return@update newValue
        }
    }


    fun onAction(action: SkyjoAction, onFinished: (() -> Unit)? = null) {
        when (action) {
            is SkyjoAction.UndoLastRound -> {
                viewModelScope.launch {
                    undoLastRound()
                    onFinished?.invoke()
                }
            }

            is SkyjoAction.EndRound -> {
                val currentRound = _state.value.rounds.last()
                val newRound = currentRound.copy(
                    roundNumber = currentRound.roundNumber,
                    dealerId = currentRound.dealerId,
                )
                val nextDealerId = advanceDealer()
                val nextRound = SkyjoRoundData(
                    roundNumber = currentRound.roundNumber + 1,
                    dealerId = nextDealerId,
                    scores = emptyMap()
                )
                _state.update { state ->
                    state.copy(
                        rounds = state.rounds.dropLast(1) + newRound + nextRound,
                        totalPoints = state.totalPoints.toMutableMap().apply {
                            newRound.scores.forEach { (playerId, points) ->
                                val currentTotal = this[playerId] ?: 0
                                this[playerId] = currentTotal + points
                            }
                        },
                        visibleRoundRows =  if(state.rounds.size <= 5) 5 else state.visibleRoundRows + 1,
                    )
                }
                viewModelScope.launch {
                    gameRepo.upsertRound(_state.value.currentGameId, newRound)
                    gameRepo.upsertRound(_state.value.currentGameId, nextRound)
                }
                checkEndCondition()
            }

            is SkyjoAction.AdvanceDealer -> { advanceDealer() }

            is SkyjoAction.DeleteGame -> {
                viewModelScope.launch {
                    gameRepo.deleteGame(action.gameId)
                }
            }

            is SkyjoAction.EndGame -> {
                viewModelScope.launch {
                    val gameId = _state.value.currentGameId
                    gameRepo.finishGame(gameId)
                }
            }

            is SkyjoAction.PlayAgain -> {
                val players = action.players
                if (players.isEmpty()) {
                    return
                }

                val gameId = UUID.randomUUID().toString()
                _selectedPlayerIds.update { players.map { it.id } }

                _state.update { state -> state.copy(
                    currentGameId = gameId,
                    currentDealerId = players.first().id,
                    rounds = listOf(
                        SkyjoRoundData(
                            roundNumber = 1,
                            dealerId = players.first().id
                        )
                    ),
                    isGameEnded = false,
                    loserId = listOf(null),
                    totalPoints = emptyMap(),
                    visibleRoundRows = 5,
                ) }

                viewModelScope.launch {
                    gameRepo.createGame(gameId = gameId)
                    players.forEachIndexed { index, player ->
                        gameRepo.addPlayerToGame(gameId = gameId, playerId = player.id, index = index)
                    }
                }
            }

            is SkyjoAction.ResetGame -> {_state.update { SkyjoState() } }

            is SkyjoAction.SetLastKeyboardPage -> {
                _state.update { it.copy(lastKeyboardPage = action.page) }
            }

            is SkyjoAction.OnSortDirectionChange -> _state.update { state ->
                state.copy(sortDirection = action.newDirection)
            }

            is SkyjoAction.InputScore -> _state.update { state ->
                val currentRound = state.rounds.last()
                val newRound = currentRound.copy(
                    scores = currentRound.scores.toMutableMap().apply {
                        this[action.playerId] = action.newScore
                    }
                )
                state.copy(rounds = state.rounds.dropLast(1) + newRound)
            }

            else -> throw NotImplementedError("Action '$action' not implemented in WizardViewModel")
        }
    }

    private fun checkEndCondition() {
        val totals = _state.value.totalPoints
        val hasLoser = totals.values.any { it >= 100 }

        if (hasLoser) {
            val sortedEntries = totals.entries.sortedBy { it.value }
            val lowestScore = sortedEntries.first().value
            val winners = sortedEntries.filter { it.value == lowestScore && it.value <= 99 }.map { it.key }
            val highestScore = sortedEntries.last().value
            val losers = sortedEntries.filter { it.value == highestScore && it.value >= 100 }.map { it.key }
            val rounds = _state.value.rounds.dropLast(1)

            _state.update {
                it.copy(
                    isGameEnded = true,
                    loserId = losers,
                    rounds = rounds,
                )
            }

            // --- Persist winners and losers in DB ---
            viewModelScope.launch {
                gameRepo.setWinnerAndLoser(_state.value.currentGameId, winners, losers)
                gameRepo.finishGame(_state.value.currentGameId)
            }
        }
    }


    // Dealer logic --------------------------------------------------------------
    private fun advanceDealer(): String {
        val currentDealerId = state.value.currentDealerId
        val players = state.value.selectedPlayerIds.filterNotNull()
        var nextDealerId: String = currentDealerId ?: ""
        if (players.isNotEmpty()) {
            val currentIndex = players.indexOf(currentDealerId)
            val nextIndex =
                if (currentIndex == -1 || currentIndex + 1 >= players.size) 0 else currentIndex + 1
            nextDealerId = players[nextIndex]
            setDealer(nextDealerId)
        }
        return nextDealerId
    }

    private fun setDealer(dealerId: String) {
        val gameId = _state.value.currentGameId
        if (gameId.isEmpty()) return
        viewModelScope.launch {
            gameRepo.setDealer(gameId, dealerId)
            _state.update { it.copy(currentDealerId = dealerId) }
        }
    }

    private fun reverseDealer() {
        val currentDealerId = _state.value.currentDealerId
        val players = _state.value.selectedPlayerIds.filterNotNull()
        if (players.isNotEmpty()) {
            val currentIndex = players.indexOf(currentDealerId)
            val prevIndex =
                if (currentIndex <= 0) players.lastIndex else currentIndex - 1
            val prevDealerId = players[prevIndex]
            setDealer(prevDealerId)
        }
    }


    // Round logic ----------------------------------------------------------------
    // TODO make it work
    private suspend fun undoLastRound() {
        val s = _state.value
        val rounds = s.rounds

        if (rounds.isEmpty()) return

        // The last round is the in-progress one, so the last committed round sits before
        // it — unless the game is finished, where the last round itself is the committed one.
        val lastCommittedIndex = if (s.isGameEnded) rounds.lastIndex else rounds.lastIndex - 1
        if (lastCommittedIndex < 0) return

        val lastCommitted = rounds[lastCommittedIndex]
        val lastCommittedScores = lastCommitted.scores

        if (lastCommittedScores.isEmpty()) return

        if (s.isGameEnded) {
            gameRepo.unfinishGame(s.currentGameId)
        }

        // Removes only the in-progress tail (or, when finished, the empty tail still in the
        // DB); the reopened round stays persisted as the current round.
        gameRepo.removeLastRound(s.currentGameId)

        gameRepo.clearWinnersAndLosers(s.currentGameId, s.selectedPlayerIds.filterNotNull())

        val newTotals = s.totalPoints.toMutableMap().apply {
            lastCommittedScores.forEach { (playerId, points) ->
                this[playerId] = (this[playerId] ?: 0) - points
            }
        }

        // Keep the submitted scores so the input fields stay filled after undo.
        val newCurrentRound = lastCommitted
        val newRounds = buildList {
            addAll(rounds.take(lastCommittedIndex))
            add(newCurrentRound)
        }
        val newVisibleRows =
            if (s.visibleRoundRows <= 5) 5 else s.visibleRoundRows - 1
        _state.update {
            it.copy(
                rounds = newRounds,
                totalPoints = newTotals,
                isGameEnded = false,
                loserId = listOf<String?>(null),
                visibleRoundRows = newVisibleRows
            )
        }
        reverseDealer()
    }
}