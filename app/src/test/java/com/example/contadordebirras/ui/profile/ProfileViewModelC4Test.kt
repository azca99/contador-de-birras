package com.example.contadordebirras.ui.profile

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.contadordebirras.data.UserRepository
import com.example.contadordebirras.domain.AuthRepository
import com.example.contadordebirras.sync.c4.C4SyncConfig
import com.example.contadordebirras.sync.c4.C4SyncStateStore
import com.example.contadordebirras.sync.c4.SyncEngineMode
import com.google.firebase.auth.FirebaseUser
import io.mockk.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class ProfileViewModelC4Test {

    private lateinit var context: Context
    private val testDispatcher = StandardTestDispatcher()
    private val pilotUid = "authorized_pilot_user"

    private lateinit var userRepository: UserRepository
    private lateinit var authRepository: AuthRepository
    private val currentUserFlow = MutableStateFlow<FirebaseUser?>(null)

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        context = ApplicationProvider.getApplicationContext()
        C4SyncConfig.reset()
        C4SyncStateStore.clearForTesting(context, pilotUid)

        userRepository = mockk(relaxed = true)
        authRepository = mockk(relaxed = true)
        every { authRepository.currentUser } returns currentUserFlow
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        C4SyncConfig.reset()
        C4SyncStateStore.clearForTesting(context, pilotUid)
    }

    @Test
    fun testInitialState_isLegacyAndNotAuthorized() = runBlocking {
        val viewModel = ProfileViewModel(userRepository, authRepository)
        testDispatcher.scheduler.advanceUntilIdle()

        val state = viewModel.c4UiState.value
        assertEquals(SyncEngineMode.LEGACY, state.engineMode)
        assertFalse(state.isPilotAuthorized)
        assertFalse(state.isActivating)
        assertNull(state.successMessage)
        assertNull(state.errorMessage)
    }

    @Test
    fun testRefreshC4State_whenPersistedModeIsC4Active_updatesStateWithoutMigration() = runBlocking {
        // Simular que el usuario ya migró previamente a C4
        C4SyncStateStore.setEngineMode(context, pilotUid, SyncEngineMode.C4_ACTIVE)
        C4SyncConfig.configureControlledActivation(context, featureEnabled = true, authorizedUid = pilotUid)

        val mockUser = mockk<FirebaseUser> {
            every { uid } returns pilotUid
            every { email } returns "pilot@test.com"
        }
        currentUserFlow.value = mockUser

        val viewModel = ProfileViewModel(userRepository, authRepository)
        testDispatcher.scheduler.advanceUntilIdle()

        viewModel.refreshC4State(context)
        testDispatcher.scheduler.advanceUntilIdle()

        val state = viewModel.c4UiState.value
        assertEquals(SyncEngineMode.C4_ACTIVE, state.engineMode)
        assertTrue(state.isPilotAuthorized)
        assertFalse(state.isActivating)
    }

    @Test
    fun testRefreshC4State_whenPersistedModeIsHalted_reflectsHaltedState() = runBlocking {
        // Simular que la cuenta está en HALTED
        C4SyncStateStore.setEngineMode(context, pilotUid, SyncEngineMode.HALTED)
        C4SyncConfig.configureControlledActivation(context, featureEnabled = true, authorizedUid = pilotUid)

        val mockUser = mockk<FirebaseUser> {
            every { uid } returns pilotUid
            every { email } returns "pilot@test.com"
        }
        currentUserFlow.value = mockUser

        val viewModel = ProfileViewModel(userRepository, authRepository)
        testDispatcher.scheduler.advanceUntilIdle()

        viewModel.refreshC4State(context)
        testDispatcher.scheduler.advanceUntilIdle()

        val state = viewModel.c4UiState.value
        assertEquals(SyncEngineMode.HALTED, state.engineMode)
        assertTrue(state.isPilotAuthorized)
        assertNotEquals(SyncEngineMode.LEGACY, state.engineMode)
    }

    @Test
    fun testReactiveEngineModeFlow_updatesStateWhenEngineModeChanges() = runBlocking {
        val mockUser = mockk<FirebaseUser> {
            every { uid } returns pilotUid
            every { email } returns "pilot@test.com"
        }
        currentUserFlow.value = mockUser

        val viewModel = ProfileViewModel(userRepository, authRepository)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(SyncEngineMode.LEGACY, viewModel.c4UiState.value.engineMode)

        // Simular cambio global del motor en C4SyncConfig
        C4SyncConfig.engineMode = SyncEngineMode.CUTOVER_IN_PROGRESS
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(SyncEngineMode.CUTOVER_IN_PROGRESS, viewModel.c4UiState.value.engineMode)

        C4SyncConfig.engineMode = SyncEngineMode.C4_ACTIVE
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(SyncEngineMode.C4_ACTIVE, viewModel.c4UiState.value.engineMode)
    }

    @Test
    fun testActivateC4_unauthorizedUser_setsErrorMessageAndDoesNotMigrate() = runBlocking {
        // Feature flag activo pero UID no autorizado
        C4SyncConfig.isProductionC4FeatureEnabled = true
        C4SyncConfig.clearAuthorizedPilotUids()

        val mockUser = mockk<FirebaseUser> {
            every { uid } returns "unauthorized_uid"
            every { email } returns "bob@test.com"
        }
        currentUserFlow.value = mockUser

        val viewModel = ProfileViewModel(userRepository, authRepository)
        testDispatcher.scheduler.advanceUntilIdle()

        var callbackSuccess: Boolean? = null
        var callbackMsg: String? = null
        viewModel.activateC4ForAuthorizedUser(context) { success, msg ->
            callbackSuccess = success
            callbackMsg = msg
        }
        testDispatcher.scheduler.advanceUntilIdle()

        assertFalse(callbackSuccess ?: true)
        assertTrue(viewModel.c4UiState.value.errorMessage?.contains("no autorizado") == true)
        assertFalse(viewModel.c4UiState.value.isActivating)
    }
}
