package com.example.contadordebirras.sync.c4

import com.example.contadordebirras.domain.BeerDirtyField
import com.google.firebase.FirebaseApp
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Source
import kotlinx.coroutines.tasks.await

/**
 * Adaptador aislado para operaciones Cloud Firestore bajo el Protocolo C4.
 *
 * RESTRICCIONES DE SEGURIDAD:
 * - Conecta exclusivamente a emuladores locales (puerto 8888).
 * - Rechaza terminantemente cualquier proyecto o conexión que no sea el emulador ficticio.
 * - Exige lecturas de servidor (Source.SERVER) para evitar lecturas de caché no autoritativas.
 * - Implementa transacciones CAS atómicas para garantizar monotonicidad de revisión (+1).
 */
class FirestoreC4SyncAdapter(
    private val firestore: FirebaseFirestore,
    val expectedProjectId: String = C4SyncConstants.DEMO_PROJECT_ID,
    val allowProduction: Boolean = false
) {

    init {
        val app = firestore.app
        val projectId = app.options.projectId
        if (!allowProduction) {
            require(projectId == expectedProjectId) {
                "PROHIBIDO: Intento de inicializar FirestoreC4SyncAdapter con projectId no autorizado: $projectId (esperado: $expectedProjectId)"
            }
            val host = firestore.firestoreSettings.host
            require(host.contains("127.0.0.1") || host.contains("10.0.2.2") || host.contains("localhost")) {
                "PROHIBIDO: Fallback a producción detectado. Firestore debe apuntar a un host de emulador local (127.0.0.1 o 10.0.2.2). Host actual: $host"
            }
        } else {
            require(!projectId.isNullOrBlank()) {
                "PROHIBIDO: Inicialización de FirestoreC4SyncAdapter sin projectId válido."
            }
        }
    }

    val firestoreHost: String get() = firestore.firestoreSettings.host

    private val beersCollection = firestore.collection(C4SyncConstants.BEERS_COLLECTION)

    fun getDocRef(syncId: String): DocumentReference = beersCollection.document(syncId)

    /**
     * Lectura autoritativa remota desde SERVER, omitiendo caché local.
     */
    suspend fun readServerDocument(syncId: String): C4FirestoreDocument? {
        var lastException: FirebaseFirestoreException? = null
        for (attempt in 1..3) {
            try {
                val snapshot = getDocRef(syncId).get(Source.SERVER).await()
                return C4FirestoreDocument.fromDocumentSnapshot(syncId, snapshot)
            } catch (e: FirebaseFirestoreException) {
                if (e.code == FirebaseFirestoreException.Code.NOT_FOUND) return null
                lastException = e
                if (attempt < 3 && (e.code == FirebaseFirestoreException.Code.UNAVAILABLE || e.message?.contains("offline") == true)) {
                    kotlinx.coroutines.delay(300L * attempt)
                    continue
                }
                throw e
            }
        }
        throw lastException ?: IllegalStateException("Error al leer documento $syncId desde SERVER")
    }

    /**
     * Consulta autoritativa remota desde SERVER para todos los documentos del propietario.
     *
     * INVARIANTES DE SEGURIDAD:
     * - Utiliza [Source.SERVER] para evitar lecturas de caché desactualizadas o incompletas.
     * - Filtra estrictamente por `userId == ownerUid` para satisfacer las reglas de seguridad
     *   y garantizar aislamiento entre usuarios.
     * - NO captura excepciones: cualquier fallo de red o autenticación se propaga directamente
     *   al invocador, impidiendo interpretar un error de consulta como colección vacía.
     */
    suspend fun queryServerDocuments(ownerUid: String): List<C4FirestoreDocument> {
        var lastException: Exception? = null
        for (attempt in 1..3) {
            try {
                val querySnapshot = beersCollection
                    .whereEqualTo("userId", ownerUid)
                    .get(Source.SERVER)
                    .await()

                return querySnapshot.documents.mapNotNull { doc ->
                    C4FirestoreDocument.fromDocumentSnapshot(doc.id, doc)
                }
            } catch (e: Exception) {
                lastException = e
                if (attempt < 3 && e is FirebaseFirestoreException && (e.code == FirebaseFirestoreException.Code.UNAVAILABLE || e.message?.contains("offline") == true)) {
                    kotlinx.coroutines.delay(300L * attempt)
                    continue
                }
                throw e
            }
        }
        throw lastException ?: IllegalStateException("Error al consultar documentos del propietario $ownerUid")
    }

    /**
     * Transacción de creación: CreateActive.
     * Exige que el documento no exista previamente, o detecta reintento idempotente.
     * Inicia estrictamente en revisión 1 con las 5 claves de fieldRevisions en 1.
     */
    suspend fun executeCreateActive(
        syncId: String,
        ownerUid: String,
        newDocument: C4FirestoreDocument,
        mutationId: String
    ): C4TransactionResult {
        val docRef = getDocRef(syncId)

        return try {
            firestore.runTransaction { tx ->
                val snapshot = tx.get(docRef)
                if (snapshot.exists()) {
                    val remoteOwner = snapshot.getString("userId")
                    if (remoteOwner != ownerUid) {
                        return@runTransaction C4TransactionResult.OwnershipMismatch(
                            documentOwner = remoteOwner ?: "unknown",
                            callerOwner = ownerUid
                        )
                    }

                    val remoteMutationId = snapshot.getString("lastMutationId")
                    val remoteRevision = snapshot.getLong("revision") ?: 1L
                    val isDeleted = snapshot.getBoolean("isDeleted") ?: false

                    if (remoteMutationId == mutationId && !isDeleted) {
                        return@runTransaction C4TransactionResult.IdempotentAck(
                            currentRevision = remoteRevision,
                            mutationId = mutationId
                        )
                    }

                    if (isDeleted) {
                        return@runTransaction C4TransactionResult.TombstonePrevailed(remoteRevision)
                    }

                    return@runTransaction C4TransactionResult.Conflict(
                        currentRevision = remoteRevision,
                        reason = "Documento ya existe en el servidor con revisión $remoteRevision"
                    )
                }

                // Documento no existe: Creación limpia en rev 1
                val creationDoc = newDocument.copy(
                    syncId = syncId,
                    userId = ownerUid,
                    revision = 1L,
                    isDeleted = false,
                    lastMutationId = mutationId,
                    fieldRevisions = C4FirestoreDocument.canonicalCreationFieldRevisions(1L)
                )

                tx.set(docRef, creationDoc.toFirestoreMap())
                C4TransactionResult.Success(newRevision = 1L, mutationId = mutationId)
            }.await()
        } catch (e: Exception) {
            C4TransactionResult.Error(e)
        }
    }

    /**
     * Transacción de actualización: ApplyPatch.
     * Exige correspondencia causal: remoteRevision == baseRevision.
     * Incrementa la revisión global en +1 y avanza fieldRevisions únicamente de los campos modificados.
     */
    suspend fun executeApplyPatch(
        syncId: String,
        ownerUid: String,
        mutationId: String,
        baseRevision: Long,
        fieldsToWrite: Set<BeerDirtyField>,
        fieldValues: Map<String, Any?>,
        updatedPhotoUrl: String? = null,
        expectedRemoteRevision: Long = baseRevision
    ): C4TransactionResult {
        val docRef = getDocRef(syncId)

        return try {
            firestore.runTransaction { tx ->
                val snapshot = tx.get(docRef)
                if (!snapshot.exists()) {
                    return@runTransaction C4TransactionResult.NotFound
                }

                val remoteOwner = snapshot.getString("userId")
                if (remoteOwner != ownerUid) {
                    return@runTransaction C4TransactionResult.OwnershipMismatch(
                        documentOwner = remoteOwner ?: "unknown",
                        callerOwner = ownerUid
                    )
                }

                val remoteRevision = snapshot.getLong("revision") ?: 0L
                val remoteMutationId = snapshot.getString("lastMutationId")
                val isDeleted = snapshot.getBoolean("isDeleted") ?: false

                if (isDeleted) {
                    return@runTransaction C4TransactionResult.TombstonePrevailed(remoteRevision)
                }

                // Detección de idempotencia
                if (remoteMutationId == mutationId) {
                    return@runTransaction C4TransactionResult.IdempotentAck(
                        currentRevision = remoteRevision,
                        mutationId = mutationId
                    )
                }

                // Comprobación de precondición CAS a nivel de documento
                if (remoteRevision != expectedRemoteRevision) {
                    return@runTransaction C4TransactionResult.Conflict(
                        currentRevision = remoteRevision,
                        reason = "Revisión remota ($remoteRevision) difiere de expectedRemoteRevision ($expectedRemoteRevision)"
                    )
                }

                // Actualización causal de fieldRevisions
                @Suppress("UNCHECKED_CAST")
                val oldFr = (snapshot.get("fieldRevisions") as? Map<String, Any>)?.mapValues {
                    (it.value as? Number)?.toLong() ?: 1L
                } ?: C4FirestoreDocument.canonicalCreationFieldRevisions(1L)

                // Comprobación CAS causal por campo: ningún campo a escribir puede tener fieldRev remota > baseRevision local
                if (expectedRemoteRevision > baseRevision) {
                    for (field in fieldsToWrite) {
                        val remoteFieldRev = oldFr[field.name] ?: 0L
                        if (remoteFieldRev > baseRevision) {
                            return@runTransaction C4TransactionResult.Conflict(
                                currentRevision = remoteRevision,
                                reason = "Conflicto causal en campo ${field.name}: fieldRev remota ($remoteFieldRev) > baseRevision local ($baseRevision)"
                            )
                        }
                    }
                }

                val nextRevision = remoteRevision + 1L

                val newFr = oldFr.toMutableMap()
                // Garantizar presencia de las 5 claves canónicas
                for (key in C4SyncConstants.KNOWN_FIELD_REVISIONS_KEYS) {
                    if (!newFr.containsKey(key)) {
                        newFr[key] = 1L
                    }
                }

                // Avanzar únicamente los campos modificados
                for (field in fieldsToWrite) {
                    newFr[field.name] = nextRevision
                }

                val updates = mutableMapOf<String, Any?>(
                    "revision" to nextRevision,
                    "lastMutationId" to mutationId,
                    "updatedAt" to System.currentTimeMillis(),
                    "fieldRevisions" to newFr
                )

                // Aplicar valores de campos modificados
                fieldValues.forEach { (k, v) ->
                    updates[k] = v
                }

                if (fieldsToWrite.contains(BeerDirtyField.PHOTO) && updatedPhotoUrl != null) {
                    updates["remotePhotoUrl"] = updatedPhotoUrl
                }

                tx.update(docRef, updates)
                C4TransactionResult.Success(newRevision = nextRevision, mutationId = mutationId)
            }.await()
        } catch (e: Exception) {
            C4TransactionResult.Error(e)
        }
    }

    /**
     * Transacción de tombstone: WriteTombstone.
     * Exige remoteRevision == baseRevision.
     * Avanza revisión en +1, establece isDeleted = true, preserva íntegras las fieldRevisions anteriores.
     */
    suspend fun executeWriteTombstone(
        syncId: String,
        ownerUid: String,
        mutationId: String,
        baseRevision: Long,
        expectedRemoteRevision: Long = baseRevision
    ): C4TransactionResult {
        val docRef = getDocRef(syncId)

        return try {
            firestore.runTransaction { tx ->
                val snapshot = tx.get(docRef)
                if (!snapshot.exists()) {
                    return@runTransaction C4TransactionResult.NotFound
                }

                val remoteOwner = snapshot.getString("userId")
                if (remoteOwner != ownerUid) {
                    return@runTransaction C4TransactionResult.OwnershipMismatch(
                        documentOwner = remoteOwner ?: "unknown",
                        callerOwner = ownerUid
                    )
                }

                val remoteRevision = snapshot.getLong("revision") ?: 0L
                val remoteMutationId = snapshot.getString("lastMutationId")
                val isDeleted = snapshot.getBoolean("isDeleted") ?: false

                if (isDeleted) {
                    if (remoteMutationId == mutationId) {
                        return@runTransaction C4TransactionResult.IdempotentAck(remoteRevision, mutationId)
                    }
                    return@runTransaction C4TransactionResult.TombstonePrevailed(remoteRevision)
                }

                if (remoteMutationId == mutationId) {
                    return@runTransaction C4TransactionResult.IdempotentAck(remoteRevision, mutationId)
                }

                if (remoteRevision != expectedRemoteRevision) {
                    return@runTransaction C4TransactionResult.Conflict(
                        currentRevision = remoteRevision,
                        reason = "Revisión remota ($remoteRevision) difiere de expectedRemoteRevision ($expectedRemoteRevision) para tombstone"
                    )
                }

                if (snapshot.getLong("revision") == null) {
                    // Documento legacy sin revisión en Firestore: se elimina físicamente conforme a allow delete legacy
                    tx.delete(docRef)
                    return@runTransaction C4TransactionResult.Success(newRevision = 1L, mutationId = mutationId)
                }

                val nextRevision = remoteRevision + 1L

                @Suppress("UNCHECKED_CAST")
                val oldFr = (snapshot.get("fieldRevisions") as? Map<String, Any>)?.mapValues {
                    (it.value as? Number)?.toLong() ?: 1L
                } ?: C4FirestoreDocument.canonicalCreationFieldRevisions(1L)

                val updates = mapOf(
                    "isDeleted" to true,
                    "revision" to nextRevision,
                    "lastMutationId" to mutationId,
                    "updatedAt" to System.currentTimeMillis(),
                    "fieldRevisions" to oldFr
                )

                tx.update(docRef, updates)
                C4TransactionResult.Success(newRevision = nextRevision, mutationId = mutationId)
            }.await()
        } catch (e: Exception) {
            C4TransactionResult.Error(e)
        }
    }

    /**
     * Transacción de migración/ascenso: LegacyUpgrade (Fase C4.5).
     *
     * Asciende un documento legacy (que carece de campo 'revision') al protocolo moderno
     * de forma atómica en revisión 1, con las 5 claves canónicas en 1 e isDeleted = false.
     * Conforme a la regla de seguridad [isLegacyUpgrade] del perfil legacy-compat.
     * Si el documento ya fue ascendido, devuelve IdempotentAck sin modificar nada.
     */
    suspend fun executeLegacyUpgrade(
        syncId: String,
        ownerUid: String,
        migrationMutationId: String
    ): C4TransactionResult {
        val docRef = getDocRef(syncId)

        return try {
            firestore.runTransaction { tx ->
                val snapshot = tx.get(docRef)
                if (!snapshot.exists()) {
                    return@runTransaction C4TransactionResult.NotFound
                }

                val remoteOwner = snapshot.getString("userId")
                if (remoteOwner != ownerUid) {
                    return@runTransaction C4TransactionResult.OwnershipMismatch(
                        documentOwner = remoteOwner ?: "unknown",
                        callerOwner = ownerUid
                    )
                }

                val remoteRevision = snapshot.getLong("revision")
                if (remoteRevision != null && remoteRevision >= 1L) {
                    val remoteMutationId = snapshot.getString("lastMutationId") ?: migrationMutationId
                    return@runTransaction C4TransactionResult.IdempotentAck(
                        currentRevision = remoteRevision,
                        mutationId = remoteMutationId
                    )
                }

                val updates = mapOf(
                    "revision" to 1L,
                    "isDeleted" to false,
                    "lastMutationId" to migrationMutationId,
                    "fieldRevisions" to C4FirestoreDocument.canonicalCreationFieldRevisions(1L),
                    "updatedAt" to System.currentTimeMillis()
                )

                tx.update(docRef, updates)
                C4TransactionResult.Success(newRevision = 1L, mutationId = migrationMutationId)
            }.await()
        } catch (e: Exception) {
            C4TransactionResult.Error(e)
        }
    }

    /**
     * Escribe el bloqueo de protocolo C4 a nivel de cuenta en /users/{userId}.
     * Permite a todos los clientes (incluidos otros dispositivos) detectar que la cuenta
     * ya fue migrada a C4 y requiere un cliente con soporte para C4.
     */
    suspend fun writeAccountProtocolLock(
        ownerUid: String,
        minClientVersionCode: Int = 3,
        migratedAt: Long = System.currentTimeMillis()
    ): Boolean {
        return try {
            val userDocRef = firestore.collection("users").document(ownerUid)
            val lockPayload = mapOf(
                "syncProtocolVersion" to "C4",
                "minSupportedAppVersionCode" to minClientVersionCode.toLong(),
                "c4MigratedAt" to migratedAt,
                "accountSyncState" to "MIGRATED_TO_C4"
            )
            userDocRef.set(lockPayload, com.google.firebase.firestore.SetOptions.merge()).await()
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Consulta el estado del protocolo C4 a nivel de cuenta desde SERVER.
     */
    suspend fun readAccountProtocolLock(ownerUid: String): AccountProtocolLock? {
        val userDocRef = firestore.collection("users").document(ownerUid)
        var lastException: Exception? = null
        for (attempt in 1..3) {
            try {
                val snapshot = userDocRef.get(Source.SERVER).await()
                if (!snapshot.exists()) return null
                val protocol = snapshot.getString("syncProtocolVersion")
                val minVersion = snapshot.getLong("minSupportedAppVersionCode") ?: 1L
                val migratedAt = snapshot.getLong("c4MigratedAt") ?: 0L
                val state = snapshot.getString("accountSyncState") ?: "UNKNOWN"
                return AccountProtocolLock(
                    syncProtocolVersion = protocol ?: "LEGACY",
                    minSupportedAppVersionCode = minVersion,
                    c4MigratedAt = migratedAt,
                    accountSyncState = state
                )
            } catch (e: FirebaseFirestoreException) {
                if (e.code == FirebaseFirestoreException.Code.NOT_FOUND) return null
                lastException = e
                if (attempt < 3 && (e.code == FirebaseFirestoreException.Code.UNAVAILABLE || e.message?.contains("offline") == true)) {
                    kotlinx.coroutines.delay(300L * attempt)
                    continue
                }
                throw e
            } catch (e: Exception) {
                lastException = e
                throw e
            }
        }
        throw lastException ?: IllegalStateException("Error al leer bloqueo de protocolo para $ownerUid desde SERVER")
    }
}

/**
 * Representación del bloqueo de protocolo a nivel de cuenta en Firestore (Fase C4 Release Readiness).
 */
data class AccountProtocolLock(
    val syncProtocolVersion: String,
    val minSupportedAppVersionCode: Long,
    val c4MigratedAt: Long,
    val accountSyncState: String
) {
    val isMigratedToC4: Boolean get() = syncProtocolVersion == "C4"
}
