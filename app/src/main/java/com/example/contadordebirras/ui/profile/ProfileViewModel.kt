package com.example.contadordebirras.ui.profile

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.contadordebirras.data.UserRepository
import com.example.contadordebirras.domain.AuthRepository
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Job

data class C4UiState(
    val engineMode: com.example.contadordebirras.sync.c4.SyncEngineMode = com.example.contadordebirras.sync.c4.SyncEngineMode.LEGACY,
    val isPilotAuthorized: Boolean = false,
    val isActivating: Boolean = false,
    val progressMessage: String? = null,
    val successMessage: String? = null,
    val errorMessage: String? = null
)

class ProfileViewModel(
    private val userRepository: UserRepository,
    private val authRepository: AuthRepository
) : ViewModel() {
    val alias = userRepository.userAlias
    val username = userRepository.username
    val isLocationEnabled = userRepository.isLocationEnabled
    val currentUser = authRepository.currentUser
    
    private val _usernameError = MutableStateFlow<String?>(null)
    val usernameError: StateFlow<String?> = _usernameError

    private val _c4UiState = MutableStateFlow(C4UiState())
    val c4UiState: StateFlow<C4UiState> = _c4UiState

    private var activationJob: Job? = null

    init {
        viewModelScope.launch {
            com.example.contadordebirras.sync.c4.C4SyncConfig.engineModeFlow.collect { mode ->
                _c4UiState.update { it.copy(engineMode = mode) }
            }
        }
        viewModelScope.launch {
            currentUser.collect { user ->
                val uid = user?.uid
                if (uid.isNullOrBlank() || uid == "guest_local") {
                    _c4UiState.update { it.copy(isPilotAuthorized = false) }
                } else {
                    val isAuth = com.example.contadordebirras.sync.c4.C4SyncConfig.isUserAuthorizedForC4(uid)
                    _c4UiState.update { it.copy(isPilotAuthorized = isAuth) }
                }
            }
        }
    }

    fun refreshC4State(context: android.content.Context) {
        val user = currentUser.value
        if (user == null || user.uid.isBlank() || user.uid == "guest_local") {
            _c4UiState.update {
                it.copy(
                    engineMode = com.example.contadordebirras.sync.c4.SyncEngineMode.LEGACY,
                    isPilotAuthorized = false
                )
            }
            return
        }
        val uid = user.uid
        val persistedMode = com.example.contadordebirras.sync.c4.C4SyncStateStore.getEngineMode(context, uid)
        if (com.example.contadordebirras.sync.c4.C4SyncConfig.engineMode != persistedMode) {
            com.example.contadordebirras.sync.c4.C4SyncConfig.restoreUserEngineMode(context, uid)
        }
        val isAuthorized = com.example.contadordebirras.sync.c4.C4SyncConfig.isUserAuthorizedForC4(uid)
        _c4UiState.update { current ->
            current.copy(
                engineMode = persistedMode,
                isPilotAuthorized = isAuthorized
            )
        }
    }

    private val profileEditor = com.example.contadordebirras.domain.ProfileEditor(
        userRepository = userRepository,
        setRemoteUsername = { username, expectedUid -> authRepository.setUsername(username, expectedUid) },
        syncRemoteProfile = { alias, uid -> authRepository.syncProfile(alias, uid) }
    )

    fun setAlias(newAlias: String) {
        val initialUid = currentUser.value?.uid
        viewModelScope.launch {
            profileEditor.setAlias(newAlias, initialUid) { currentUser.value?.uid }
        }
    }

    fun setUsername(newUsername: String, onSuccess: () -> Unit) {
        val initialUid = currentUser.value?.uid
        viewModelScope.launch {
            _usernameError.value = null
            val error = profileEditor.setUsername(newUsername, initialUid) { currentUser.value?.uid }
            if (error == null) {
                onSuccess()
            } else {
                _usernameError.value = error
            }
        }
    }

    fun setLocationEnabled(enabled: Boolean) {
        val initialUid = currentUser.value?.uid
        val scope = UserRepository.getScopeId(initialUid)
        viewModelScope.launch {
            userRepository.setLocationEnabledForScope(scope, enabled)
        }
    }

    fun signOut() {
        authRepository.signOut()
    }

    fun signInTestUser(email: String = "test_internal@demo-contador-c44.test", password: String = "password123456", onResult: (Boolean, String?) -> Unit) {
        viewModelScope.launch {
            try {
                val auth = com.google.firebase.auth.FirebaseAuth.getInstance()
                try {
                    auth.signInWithEmailAndPassword(email, password).await()
                } catch (_: Exception) {
                    auth.createUserWithEmailAndPassword(email, password).await()
                }
                authRepository.updateCurrentUser()
                onResult(true, null)
            } catch (e: Exception) {
                onResult(false, e.message)
            }
        }
    }

    fun updateCurrentUser() {
        authRepository.updateCurrentUser()
    }

    fun activateC4ForAuthorizedUser(context: android.content.Context, onResult: (Boolean, String) -> Unit) {
        val user = currentUser.value
        if (user == null) {
            val msg = "No hay usuario autenticado"
            _c4UiState.update { it.copy(errorMessage = msg) }
            onResult(false, msg)
            return
        }
        val uid = user.uid
        if (uid.isBlank() || uid == "guest_local") {
            val msg = "Sesión no válida"
            _c4UiState.update { it.copy(errorMessage = msg) }
            onResult(false, msg)
            return
        }

        // Si es usuario de prueba en DEBUG, autorizar bajo demanda
        if (com.example.contadordebirras.BuildConfig.DEBUG && user.email == "test_internal@demo-contador-c44.test") {
            com.example.contadordebirras.sync.c4.C4SyncConfig.configureControlledActivation(
                context = context.applicationContext,
                featureEnabled = true,
                authorizedUid = uid
            )
        }

        if (!com.example.contadordebirras.sync.c4.C4SyncConfig.isProductionC4FeatureEnabled ||
            !com.example.contadordebirras.sync.c4.C4SyncConfig.isUserAuthorizedForC4(uid)
        ) {
            val msg = "Usuario no autorizado para la activación del piloto C4"
            _c4UiState.update { it.copy(errorMessage = msg) }
            onResult(false, msg)
            return
        }

        // Impedir ejecuciones concurrentes
        if (_c4UiState.value.isActivating || activationJob?.isActive == true) {
            return
        }

        _c4UiState.update {
            it.copy(
                isActivating = true,
                progressMessage = "Iniciando migración controlada a C4...",
                errorMessage = null,
                successMessage = null
            )
        }

        activationJob = viewModelScope.launch {
            try {
                val activationManager = com.example.contadordebirras.sync.c4.C4ControlledActivationManager(
                    context = context.applicationContext
                )
                when (val result = activationManager.activateAccount(uid, onProgress = { stepMsg ->
                    _c4UiState.update { it.copy(progressMessage = stepMsg) }
                })) {
                    is com.example.contadordebirras.sync.c4.ActivationResult.Success -> {
                        _c4UiState.update {
                            it.copy(
                                isActivating = false,
                                engineMode = com.example.contadordebirras.sync.c4.SyncEngineMode.C4_ACTIVE,
                                progressMessage = null,
                                successMessage = "C4 activado exitosamente. Tus cervezas han sido migradas al protocolo seguro.",
                                errorMessage = null
                            )
                        }
                        onResult(true, "C4 activado exitosamente")
                    }
                    is com.example.contadordebirras.sync.c4.ActivationResult.AlreadyActive -> {
                        _c4UiState.update {
                            it.copy(
                                isActivating = false,
                                engineMode = com.example.contadordebirras.sync.c4.SyncEngineMode.C4_ACTIVE,
                                progressMessage = null,
                                successMessage = "La cuenta ya se encuentra activa en el protocolo C4.",
                                errorMessage = null
                            )
                        }
                        onResult(true, "C4 ya activo")
                    }
                    is com.example.contadordebirras.sync.c4.ActivationResult.Blocked -> {
                        val reason = result.reason
                        _c4UiState.update {
                            it.copy(
                                isActivating = false,
                                engineMode = com.example.contadordebirras.sync.c4.C4SyncConfig.engineMode,
                                progressMessage = null,
                                errorMessage = "Activación bloqueada: $reason"
                            )
                        }
                        onResult(false, "Activación bloqueada: $reason")
                    }
                    is com.example.contadordebirras.sync.c4.ActivationResult.Unauthorized -> {
                        val reason = result.reason
                        _c4UiState.update {
                            it.copy(
                                isActivating = false,
                                progressMessage = null,
                                errorMessage = "No autorizado: $reason"
                            )
                        }
                        onResult(false, "No autorizado: $reason")
                    }
                    is com.example.contadordebirras.sync.c4.ActivationResult.Failed -> {
                        val reason = result.reason
                        _c4UiState.update {
                            it.copy(
                                isActivating = false,
                                engineMode = com.example.contadordebirras.sync.c4.C4SyncConfig.engineMode,
                                progressMessage = null,
                                errorMessage = "Fallo: $reason"
                            )
                        }
                        onResult(false, "Fallo: $reason")
                    }
                }
            } catch (e: Exception) {
                _c4UiState.update {
                    it.copy(
                        isActivating = false,
                        progressMessage = null,
                        errorMessage = "Error: ${e.message}"
                    )
                }
                onResult(false, "Error: ${e.message}")
            }
        }
    }

    fun activateC4ForCurrentTestUser(context: android.content.Context, onResult: (Boolean, String) -> Unit) {
        activateC4ForAuthorizedUser(context, onResult)
    }
}
