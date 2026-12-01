package com.example.contadordebirras.ui.profile

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.material3.TabRowDefaults.tabIndicatorOffset
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.ApiException
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.EmojiEvents
import androidx.compose.ui.graphics.Color
import android.widget.Toast

@Composable
fun ProfileScreen(
    viewModel: ProfileViewModel,
    onAchievementsClick: () -> Unit,
    onC4DebugClick: (() -> Unit)? = null
) {
    val alias by viewModel.alias.collectAsState(initial = "")
    val isLocationEnabled by viewModel.isLocationEnabled.collectAsState(initial = false)
    val currentUser by viewModel.currentUser.collectAsState()
    val c4State by viewModel.c4UiState.collectAsState()

    val context = LocalContext.current
    LaunchedEffect(currentUser?.uid) {
        viewModel.refreshC4State(context)
    }
    val googleSignInClient = remember {
        val webClientIdRes = context.resources.getIdentifier("default_web_client_id", "string", context.packageName)
        val gsoBuilder = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestEmail()
        
        if (webClientIdRes != 0) {
            try {
                val clientId = context.getString(webClientIdRes)
                if (clientId.isNotEmpty()) {
                    gsoBuilder.requestIdToken(clientId)
                }
            } catch (e: Exception) {}
        }
        
        GoogleSignIn.getClient(context, gsoBuilder.build())
    }

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val task = GoogleSignIn.getSignedInAccountFromIntent(result.data)
        try {
            val account = task.getResult(ApiException::class.java)!!
            val credential = GoogleAuthProvider.getCredential(account.idToken, null)
            FirebaseAuth.getInstance().signInWithCredential(credential).addOnCompleteListener {
                viewModel.updateCurrentUser()
            }
        } catch (e: Exception) {
            // Ignorar error
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        Spacer(modifier = Modifier.height(16.dp))
        TabRow(
            selectedTabIndex = 0, 
            containerColor = Color.Transparent,
            indicator = { tabPositions ->
                TabRowDefaults.SecondaryIndicator(
                    Modifier.tabIndicatorOffset(tabPositions[0]),
                    color = MaterialTheme.colorScheme.primary
                )
            }
        ) {
            Tab(selected = true, onClick = { }, text = { Text("Ajustes", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary) })
            Tab(selected = false, onClick = onAchievementsClick, text = { Text("Logros", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) })
        }
        Spacer(modifier = Modifier.height(32.dp))
        
        val username by viewModel.username.collectAsState(initial = "")
        val usernameError by viewModel.usernameError.collectAsState()
        
        var localAlias by remember { mutableStateOf<String?>(null) }
        val displayAlias = localAlias ?: alias

        var localUsername by remember { mutableStateOf<String?>(null) }
        val displayUsername = localUsername ?: username

        OutlinedTextField(
            value = displayAlias,
            onValueChange = { 
                localAlias = it
                viewModel.setAlias(it) 
            },
            label = { Text("Alias") },
            modifier = Modifier.fillMaxWidth()
        )
        
        Spacer(modifier = Modifier.height(16.dp))

        OutlinedTextField(
            value = displayUsername,
            onValueChange = { localUsername = it },
            label = { Text("Username") },
            isError = usernameError != null,
            modifier = Modifier.fillMaxWidth()
        )
        
        if (usernameError != null) {
            Text(text = usernameError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }

        Spacer(modifier = Modifier.height(8.dp))

        Button(
            onClick = { 
                if (localUsername != null) {
                    viewModel.setUsername(localUsername!!) {
                        Toast.makeText(context, "Username guardado", Toast.LENGTH_SHORT).show()
                    }
                }
            },
            enabled = localUsername != null && localUsername != username,
            modifier = Modifier.align(androidx.compose.ui.Alignment.End)
        ) {
            Text("Guardar Username")
        }

        Spacer(modifier = Modifier.height(32.dp))
        
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Activar ubicación al registrar")
            Switch(
                checked = isLocationEnabled,
                onCheckedChange = { viewModel.setLocationEnabled(it) }
            )
        }

        Spacer(modifier = Modifier.height(32.dp))
        HorizontalDivider()
        Spacer(modifier = Modifier.height(16.dp))

        Text("Sincronización en la Nube", style = MaterialTheme.typography.titleMedium)
        Spacer(modifier = Modifier.height(8.dp))

        val user = currentUser
        if (user != null) {
            Text("Conectado como: ${user.email}")
            Spacer(modifier = Modifier.height(4.dp))

            val motorText = when (c4State.engineMode) {
                com.example.contadordebirras.sync.c4.SyncEngineMode.C4_ACTIVE -> "C4_ACTIVE (Protegido)"
                com.example.contadordebirras.sync.c4.SyncEngineMode.CUTOVER_IN_PROGRESS -> "CUTOVER_IN_PROGRESS (Migrando...)"
                com.example.contadordebirras.sync.c4.SyncEngineMode.HALTED -> "HALTED (Detenido por seguridad)"
                com.example.contadordebirras.sync.c4.SyncEngineMode.LEGACY -> "LEGACY"
            }
            val motorColor = when (c4State.engineMode) {
                com.example.contadordebirras.sync.c4.SyncEngineMode.C4_ACTIVE -> MaterialTheme.colorScheme.primary
                com.example.contadordebirras.sync.c4.SyncEngineMode.CUTOVER_IN_PROGRESS -> MaterialTheme.colorScheme.tertiary
                com.example.contadordebirras.sync.c4.SyncEngineMode.HALTED -> MaterialTheme.colorScheme.error
                com.example.contadordebirras.sync.c4.SyncEngineMode.LEGACY -> MaterialTheme.colorScheme.onSurfaceVariant
            }
            Text(
                text = "Motor: $motorText",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = motorColor
            )

            if (c4State.isPilotAuthorized && c4State.engineMode == com.example.contadordebirras.sync.c4.SyncEngineMode.LEGACY) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Cuenta autorizada para piloto C4",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary
                )
            }

            // Indicador de progreso durante la activación / migración
            if (c4State.isActivating || c4State.engineMode == com.example.contadordebirras.sync.c4.SyncEngineMode.CUTOVER_IN_PROGRESS) {
                Spacer(modifier = Modifier.height(12.dp))
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Text(
                                text = "Migrando tus cervezas. No cierres la aplicación.",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            if (!c4State.progressMessage.isNullOrBlank()) {
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = c4State.progressMessage!!,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            // Confirmación visible y persistente al finalizar
            if (!c4State.successMessage.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(12.dp))
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                    ) {
                        Text(
                            text = "✅ ${c4State.successMessage}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                }
            }

            // Mensaje de error visible y persistente ante anomalías
            if (!c4State.errorMessage.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(12.dp))
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                    ) {
                        Text(
                            text = "⚠️ ${c4State.errorMessage}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { viewModel.signOut() },
                    enabled = !c4State.isActivating
                ) {
                    Text("Cerrar Sesión")
                }
                if (c4State.isPilotAuthorized && c4State.engineMode != com.example.contadordebirras.sync.c4.SyncEngineMode.C4_ACTIVE) {
                    Button(
                        onClick = {
                            viewModel.activateC4ForAuthorizedUser(context) { success, msg ->
                                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                            }
                        },
                        enabled = !c4State.isActivating &&
                                c4State.engineMode != com.example.contadordebirras.sync.c4.SyncEngineMode.CUTOVER_IN_PROGRESS &&
                                c4State.engineMode != com.example.contadordebirras.sync.c4.SyncEngineMode.HALTED,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.tertiary)
                    ) {
                        if (c4State.isActivating) {
                            Text("Activando C4...")
                        } else {
                            Text("⚡ Activar C4 (Piloto Controlado)")
                        }
                    }
                }
            }
        } else {
            Text("Inicia sesión para sincronizar tus cervezas.")
            Spacer(modifier = Modifier.height(8.dp))
            Button(onClick = { launcher.launch(googleSignInClient.signInIntent) }) {
                Text("Iniciar Sesión con Google")
            }
            if (com.example.contadordebirras.BuildConfig.DEBUG) {
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        viewModel.signInTestUser { success, error ->
                            if (success) {
                                Toast.makeText(context, "Sesión de prueba iniciada", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(context, "Error al iniciar sesión: $error", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                ) {
                    Text("Iniciar Sesión de Prueba (Emulador)")
                }
            }
        }

        if (com.example.contadordebirras.BuildConfig.DEBUG) {
            Spacer(modifier = Modifier.height(24.dp))
            HorizontalDivider()
            Spacer(modifier = Modifier.height(12.dp))
            OutlinedButton(
                onClick = { onC4DebugClick?.invoke() },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("🔬 Panel de Pruebas C4 (Emulator / Base Descartable)")
            }
        }
    }
}
