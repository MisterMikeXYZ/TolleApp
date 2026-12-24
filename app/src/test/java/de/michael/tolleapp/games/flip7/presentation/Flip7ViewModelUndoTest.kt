package de.michael.tolleapp.games.flip7.presentation

import de.michael.tolleapp.games.flip7.domain.Flip7Game
import de.michael.tolleapp.games.flip7.domain.Flip7Repository
import de.michael.tolleapp.games.flip7.domain.Flip7RoundData
import de.michael.tolleapp.games.util.GameType
import de.michael.tolleapp.games.util.PausedGame
import de.michael.tolleapp.games.util.player.Player
import de.michael.tolleapp.games.util.player.PlayerDao
import de.michael.tolleapp.games.util.player.PlayerRepository
import de.michael.tolleapp.games.util.presets.*
import de.michael.tolleapp.games.util.startScreen.StartAction
import de.michael.tolleapp.statistics.gameStats.Flip7Stats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class Flip7ViewModelUndoTest {

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun undoLastRound_afterEndRound_keepsSubmittedScoresInCurrentRound() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val playerDao = FakePlayerDao()
        val alice = Player(name = "Alice")
        val bob = Player(name = "Bob")
        playerDao.insertPlayer(alice)
        playerDao.insertPlayer(bob)
        val gameRepo = FakeFlip7Repository()
        val viewModel = Flip7ViewModel(
            gameRepo,
            PlayerRepository(playerDao),
            GamePresetRepository(FakeGamePresetDao())
        )
        val collect = launch { viewModel.state.collect {} }

        startGameWithTwoPlayers(viewModel, alice, bob)

        viewModel.onAction(Flip7Action.InputScore(alice.id, 50))
        viewModel.onAction(Flip7Action.InputScore(bob.id, 30))
        advanceUntilIdle()
        viewModel.onAction(Flip7Action.EndRound)
        advanceUntilIdle()

        assertEquals(2, viewModel.state.value.rounds.size)
        assertEquals(mapOf(alice.id to 50, bob.id to 30), viewModel.state.value.rounds.first().scores)

        var finished = false
        viewModel.onAction(Flip7Action.UndoLastRound) { finished = true }
        advanceUntilIdle()

        assertTrue(finished)
        val state = viewModel.state.value
        // The undone round is the current round again and keeps its submitted scores.
        assertEquals(1, state.rounds.size)
        assertEquals(mapOf(alice.id to 50, bob.id to 30), state.rounds.last().scores)
        // Totals revert, since the round is no longer committed.
        assertEquals(0, state.totalPoints[alice.id])
        assertEquals(0, state.totalPoints[bob.id])
        // Only the empty in-progress tail is removed from the DB; the reopened round stays.
        assertEquals(1, gameRepo.removeLastRoundCalls)
        assertEquals(listOf(1), gameRepo.rounds.map { it.roundNumber })
        assertEquals(mapOf(alice.id to 50, bob.id to 30), gameRepo.rounds.last().scores)

        collect.cancel()
    }

    @Test
    fun undoLastRound_withOnlyFirstRoundInProgress_keepsScoresAndDoesNothing() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val playerDao = FakePlayerDao()
        val alice = Player(name = "Alice")
        val bob = Player(name = "Bob")
        playerDao.insertPlayer(alice)
        playerDao.insertPlayer(bob)
        val gameRepo = FakeFlip7Repository()
        val viewModel = Flip7ViewModel(
            gameRepo,
            PlayerRepository(playerDao),
            GamePresetRepository(FakeGamePresetDao())
        )
        val collect = launch { viewModel.state.collect {} }

        startGameWithTwoPlayers(viewModel, alice, bob)

        viewModel.onAction(Flip7Action.InputScore(alice.id, 50))
        advanceUntilIdle()

        var finished = false
        viewModel.onAction(Flip7Action.UndoLastRound) { finished = true }
        advanceUntilIdle()

        assertTrue(finished)
        assertEquals(1, viewModel.state.value.rounds.size)
        assertEquals(mapOf(alice.id to 50), viewModel.state.value.rounds.last().scores)
        assertEquals(0, gameRepo.removeLastRoundCalls)
        assertTrue(gameRepo.rounds.isEmpty())

        collect.cancel()
    }

    @Test
    fun undoLastRound_fromFinishedGame_reopensLastRoundWithScores() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val playerDao = FakePlayerDao()
        val alice = Player(name = "Alice")
        val bob = Player(name = "Bob")
        playerDao.insertPlayer(alice)
        playerDao.insertPlayer(bob)
        val gameRepo = FakeFlip7Repository()
        val viewModel = Flip7ViewModel(
            gameRepo,
            PlayerRepository(playerDao),
            GamePresetRepository(FakeGamePresetDao())
        )
        val collect = launch { viewModel.state.collect {} }

        startGameWithTwoPlayers(viewModel, alice, bob)

        viewModel.onAction(Flip7Action.InputScore(alice.id, 250))
        viewModel.onAction(Flip7Action.InputScore(bob.id, 30))
        advanceUntilIdle()
        viewModel.onAction(Flip7Action.EndRound)
        advanceUntilIdle()

        assertTrue(viewModel.state.value.isFinished)
        assertEquals(1, viewModel.state.value.rounds.size)
        assertEquals(alice.id, gameRepo.winnerId)

        var finished = false
        viewModel.onAction(Flip7Action.UndoLastRound) { finished = true }
        advanceUntilIdle()

        assertTrue(finished)
        val state = viewModel.state.value
        assertFalse(state.isFinished)
        assertEquals(1, state.rounds.size)
        assertEquals(mapOf(alice.id to 250, bob.id to 30), state.rounds.last().scores)
        assertEquals(0, state.totalPoints[alice.id])
        assertFalse(gameRepo.finished)
        assertNull(gameRepo.winnerId)
        // Only the empty tail still in the DB is removed; the committed round stays.
        assertEquals(1, gameRepo.removeLastRoundCalls)
        assertEquals(mapOf(alice.id to 250, bob.id to 30), gameRepo.rounds.last().scores)

        collect.cancel()
    }

    private suspend fun TestScope.startGameWithTwoPlayers(
        viewModel: Flip7ViewModel,
        alice: Player,
        bob: Player,
    ) {
        viewModel.onStartAction(StartAction.SelectPlayer(0, alice.id))
        viewModel.onStartAction(StartAction.SelectPlayer(1, bob.id))
        advanceUntilIdle()
        viewModel.onStartAction(StartAction.StartGame)
        advanceUntilIdle()
        assertEquals(1, viewModel.state.value.rounds.size)
    }

    private class FakeFlip7Repository : Flip7Repository {
        val rounds = mutableListOf<Flip7RoundData>()
        var removeLastRoundCalls = 0
        var winnerId: String? = null
        var finished = false

        override suspend fun createGame(gameId: String): Result<Unit> = Result.success(Unit)
        override suspend fun getGameById(gameId: String): Result<Flip7Game?> = Result.success(null)
        override fun getPausedGames(): Flow<List<PausedGame>> = flowOf(emptyList())
        override suspend fun finishGame(gameId: String): Result<Unit> {
            finished = true
            return Result.success(Unit)
        }
        override suspend fun unfinishGame(gameId: String): Result<Unit> {
            finished = false
            return Result.success(Unit)
        }
        override suspend fun deleteGame(gameId: String): Result<Unit> = Result.success(Unit)
        override suspend fun upsertRound(gameId: String, roundData: Flip7RoundData): Result<Unit> {
            rounds.removeAll { it.roundNumber == roundData.roundNumber }
            rounds.add(roundData)
            rounds.sortBy { it.roundNumber }
            return Result.success(Unit)
        }
        override suspend fun removeLastRound(gameId: String): Result<Unit> {
            removeLastRoundCalls++
            if (rounds.isNotEmpty()) rounds.removeAt(rounds.lastIndex)
            return Result.success(Unit)
        }
        override suspend fun addPlayerToGame(gameId: String, playerId: String, index: Int): Result<Unit> = Result.success(Unit)
        override suspend fun removePlayerFromGame(gameId: String, playerId: String): Result<Unit> = Result.success(Unit)
        override suspend fun setWinner(gameId: String, winnerId: String): Result<Unit> {
            this.winnerId = winnerId
            return Result.success(Unit)
        }
        override suspend fun clearWinner(gameId: String): Result<Unit> {
            winnerId = null
            return Result.success(Unit)
        }
        override suspend fun setDealer(gameId: String, dealerId: String): Result<Unit> = Result.success(Unit)
        override suspend fun getStatsForPlayer(playerId: String): Flip7Stats = Flip7Stats(playerId = playerId)
        override suspend fun resetAllGameStats() {}
    }

    private class FakePlayerDao : PlayerDao {
        val players = MutableStateFlow<List<Player>>(emptyList())
        override fun getAllPlayers(): Flow<List<Player>> = players
        override suspend fun insertPlayer(player: Player) {
            players.value = players.value + player
        }
        override suspend fun updatePlayer(player: Player) {
            players.value = players.value.map { if (it.id == player.id) player else it }
        }
        override suspend fun getAllPlayersOnce(): List<Player> = players.value
        override suspend fun deletePlayer(player: Player) {
            players.value = players.value.filterNot { it.id == player.id }
        }
        override suspend fun deletePresetsByIds(presetIds: List<Long>) {}
        override suspend fun getPresetIdsByPlayer(playerId: String): List<Long> = emptyList()
        override suspend fun getPlayerByName(name: String): Player? = players.value.find { it.name == name }
        override suspend fun getPlayerById(id: String): Player? = players.value.find { it.id == id }
    }

    private class FakeGamePresetDao : GamePresetDao {
        override fun getPresets(gameType: String): Flow<List<GamePresetWithPlayers>> = flowOf(emptyList())
        override fun getPresets(gameType: GameType): Flow<List<GamePresetWithPlayers>> = flowOf(emptyList())
        override fun getPreset(id: Long): Flow<GamePresetWithPlayers> = flowOf(
            GamePresetWithPlayers(
                preset = GamePreset(id = id, gameType = GameType.FLIP7, name = ""),
                players = emptyList()
            )
        )
        override suspend fun insertPreset(preset: GamePreset): Long = preset.id
        override suspend fun insertPresetPlayers(players: List<GamePresetPlayer>) {}
        override suspend fun getPresetByNameAndGameType(gameType: String, name: String): GamePreset? = null
        override suspend fun getPresetByNameAndGameType(gameType: GameType, name: String): GamePreset? = null
        override suspend fun deletePresetById(presetId: Long) {}
        override suspend fun getPresetsByName(name: String): List<GamePresetWithPlayers> = emptyList()
        override suspend fun deletePresetPlayersByPresetId(presetId: Long) {}
    }
}
