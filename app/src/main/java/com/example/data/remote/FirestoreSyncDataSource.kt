package com.example.data.remote

import android.content.Context
import com.example.R
import com.example.data.local.FriendRelationEntity
import com.example.data.local.DirectMessageEntity
import com.example.data.local.GreedyBetHistoryEntity
import com.example.data.local.NotificationEntity
import com.example.data.local.RoomChatMessageEntity
import com.example.data.local.RoomEntity
import com.example.data.local.RoomMemberEntity
import com.example.data.local.UserEntity
import com.example.data.local.WalletTransactionEntity
import com.example.data.remote.FirestoreModels.toDirectMessageEntity
import com.example.data.remote.FirestoreModels.toFriendRelationEntity
import com.example.data.remote.FirestoreModels.toGreedyBetHistoryEntity
import com.example.data.remote.FirestoreModels.toNotificationEntity
import com.example.data.remote.FirestoreModels.toPublicUserEntity
import com.example.data.remote.FirestoreModels.toRoomChatMessageEntity
import com.example.data.remote.FirestoreModels.toRoomEntity
import com.example.data.remote.FirestoreModels.toRoomMemberEntity
import com.example.data.remote.FirestoreModels.toUserEntity
import com.example.data.remote.FirestoreModels.toWalletTransactionEntity
import com.example.util.SecurityHelper
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await
import java.math.BigInteger
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class FirestoreSyncDataSource(context: Context) {
    val db: FirebaseFirestore = FirebaseFirestore.getInstance(
        context.getString(R.string.firestore_database_id)
    )

    val notifDocIdsByNumericId = ConcurrentHashMap<Long, String>()

    fun isVerifiedMasterAdmin(fbUser: FirebaseUser?): Boolean {
        if (fbUser == null) return false
        val email = fbUser.email?.trim().orEmpty()
        return email.equals(UserEntity.MASTER_ADMIN_EMAIL, ignoreCase = true) && fbUser.isEmailVerified
    }

    suspend fun ensureUserProfile(
        fbUser: FirebaseUser,
        preferredName: String? = null
    ): Result<UserEntity> = runCatching {
        val uid = fbUser.uid
        val isOwnerEmail = isVerifiedMasterAdmin(fbUser)
        val provider = if (!fbUser.phoneNumber.isNullOrBlank() && fbUser.email.isNullOrBlank()) {
            UserEntity.PROVIDER_PHONE
        } else {
            UserEntity.PROVIDER_GOOGLE
        }
        val cleanEmail = fbUser.email?.trim()?.lowercase(Locale.US).orEmpty()
        val rawName = preferredName?.trim()?.takeIf { it.length >= 2 }
            ?: fbUser.displayName?.trim()?.takeIf { it.length >= 2 }
            ?: cleanEmail.substringBefore("@").takeIf { it.length >= 2 }
            ?: fbUser.phoneNumber?.takeLast(6)?.let { "KOK_$it" }
            ?: "KOK_${uid.take(6)}"
        val displayName = rawName.take(40)
        val avatarUrl = fbUser.photoUrl?.toString()
        val userRef = db.collection("users").document(uid)
        val publicRef = db.collection("public_users").document(uid)

        var createdNewUser = false
        val syncedUser = db.runTransaction { tx ->
            val snap = tx.get(userRef)
            val existing = snap.toUserEntity()
            if (existing != null) {
                val upgradedCoins = if (isOwnerEmail && existing.coins < UserEntity.OWNER_INITIAL_COINS) {
                    UserEntity.OWNER_INITIAL_COINS
                } else {
                    existing.coins
                }
                val upgradedVip = if (isOwnerEmail) UserEntity.VIP_SVIP else existing.vipTier
                val resolvedEmail = existing.email.ifBlank { cleanEmail }
                val updates = mutableMapOf<String, Any>(
                    "onlineStatus" to UserEntity.STATUS_ONLINE,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                if (upgradedCoins != existing.coins) updates["coins"] = upgradedCoins
                if (upgradedVip != existing.vipTier) updates["vipTier"] = upgradedVip
                if (resolvedEmail != existing.email) updates["email"] = resolvedEmail
                tx.update(userRef, updates)

                val updated = existing.copy(
                    onlineStatus = UserEntity.STATUS_ONLINE,
                    coins = upgradedCoins,
                    vipTier = upgradedVip,
                    email = resolvedEmail
                )
                tx.set(publicRef, FirestoreModels.publicUserMap(updated))
                updated
            } else {
                createdNewUser = true
                val displayId = SecurityHelper.generateUniqueUserId()
                val startCoins = if (isOwnerEmail) UserEntity.OWNER_INITIAL_COINS else UserEntity.WELCOME_BONUS_COINS
                val startVip = if (isOwnerEmail) UserEntity.VIP_SVIP else UserEntity.VIP_NONE
                val startBio = if (isOwnerEmail) {
                    "KOK Voice Chat Owner & Master Admin"
                } else {
                    "Hey! I'm hanging out on KOK VOICE CHAT."
                }
                val createMap = FirestoreModels.userCreateMap(
                    uid = uid,
                    kokDisplayId = displayId,
                    username = displayName,
                    bio = startBio,
                    avatarUri = avatarUrl,
                    email = cleanEmail,
                    phoneNumber = fbUser.phoneNumber,
                    authProvider = provider,
                    coins = startCoins,
                    vipTier = startVip
                )
                tx.set(userRef, createMap)
                val created = UserEntity(
                    userId = uid,
                    email = cleanEmail,
                    username = displayName,
                    bio = startBio,
                    avatarUri = avatarUrl,
                    passwordHash = "",
                    passwordSalt = "",
                    onlineStatus = UserEntity.STATUS_ONLINE,
                    coins = startCoins,
                    vipTier = startVip,
                    authProvider = provider,
                    phoneNumber = fbUser.phoneNumber,
                    kokDisplayId = displayId
                )
                tx.set(publicRef, FirestoreModels.publicUserMap(created))
                created
            }
        }.await()

        if (createdNewUser) {
            runCatching {
                val txTitle = if (isOwnerEmail) {
                    "Owner Master Account (100B Coins)"
                } else {
                    "Welcome Bonus (5M Coins)"
                }
                db.collection("users").document(uid)
                    .collection("wallet_transactions")
                    .add(
                        mapOf(
                            "userId" to uid,
                            "title" to txTitle,
                            "amount" to syncedUser.coins,
                            "createdAt" to FieldValue.serverTimestamp()
                        )
                    ).await()
                db.collection("users").document(uid)
                    .collection("notifications")
                    .add(
                        mapOf(
                            "targetUserId" to uid,
                            "senderId" to uid,
                            "type" to NotificationEntity.TYPE_ACCOUNT_UPDATE,
                            "title" to if (isOwnerEmail) "Owner Master Admin Active" else "Welcome Bonus: 5M Coins!",
                            "body" to "Your KOK ID is ${syncedUser.displayIdBadge()}. Enjoy live voice chat!",
                            "referenceId" to uid,
                            "isRead" to false,
                            "createdAt" to FieldValue.serverTimestamp()
                        )
                    ).await()
            }
        }
        syncedUser
    }.recoverCatching { throw IllegalStateException(FirestoreErrorHandler.toUserMessage(it)) }

    fun observeCurrentUser(uid: String): Flow<UserEntity?> = callbackFlow {
        val path = "users/$uid"
        val reg = db.collection("users").document(uid)
            .addSnapshotListener { snap, err ->
                if (err != null) {
                    FirestoreErrorHandler.handleFirestoreError(err, OperationType.GET, path)
                    return@addSnapshotListener
                }
                trySend(snap?.toUserEntity())
            }
        awaitClose { reg.remove() }
    }

    fun observePublicUser(targetUserId: String): Flow<UserEntity?> = callbackFlow {
        val path = "public_users/$targetUserId"
        val reg = db.collection("public_users").document(targetUserId)
            .addSnapshotListener { snap, err ->
                if (err != null) {
                    FirestoreErrorHandler.handleFirestoreError(err, OperationType.GET, path)
                    return@addSnapshotListener
                }
                trySend(snap?.toPublicUserEntity())
            }
        awaitClose { reg.remove() }
    }

    fun observeOtherPublicUsers(excludeUid: String): Flow<List<UserEntity>> = callbackFlow {
        val reg = db.collection("public_users")
            .whereGreaterThan("userId", "")
            .limit(150)
            .addSnapshotListener { snap, err ->
                if (err != null) {
                    FirestoreErrorHandler.handleFirestoreError(err, OperationType.LIST, "public_users")
                    return@addSnapshotListener
                }
                val list = snap?.documents.orEmpty()
                    .mapNotNull { it.toPublicUserEntity() }
                    .filter { it.userId != excludeUid }
                    .sortedByDescending { it.createdAt }
                trySend(list)
            }
        awaitClose { reg.remove() }
    }

    fun searchPublicUsers(query: String, excludeUid: String): Flow<List<UserEntity>> =
        observeOtherPublicUsers(excludeUid).map { users ->
            val q = query.trim().lowercase(Locale.US)
            if (q.isEmpty()) users
            else users.filter {
                it.userId.lowercase(Locale.US).contains(q) ||
                    it.kokDisplayId.lowercase(Locale.US).contains(q) ||
                    it.username.lowercase(Locale.US).contains(q)
            }.take(25)
        }

    fun observeLiveRooms(): Flow<List<RoomEntity>> = callbackFlow {
        val reg = db.collection("rooms")
            .whereEqualTo("status", "LIVE")
            .addSnapshotListener { snap, err ->
                if (err != null) {
                    FirestoreErrorHandler.handleFirestoreError(err, OperationType.LIST, "rooms")
                    return@addSnapshotListener
                }
                val rooms = snap?.documents.orEmpty()
                    .mapNotNull { it.toRoomEntity() }
                    .sortedWith(
                        compareByDescending<RoomEntity> { it.onlineCount }
                            .thenByDescending { it.createdAt }
                    )
                trySend(rooms)
            }
        awaitClose { reg.remove() }
    }

    fun observeRoom(roomId: String): Flow<RoomEntity?> = callbackFlow {
        val path = "rooms/$roomId"
        val reg = db.collection("rooms").document(roomId)
            .addSnapshotListener { snap, err ->
                if (err != null) {
                    FirestoreErrorHandler.handleFirestoreError(err, OperationType.GET, path)
                    return@addSnapshotListener
                }
                trySend(snap?.toRoomEntity())
            }
        awaitClose { reg.remove() }
    }

    fun observeRoomMembers(roomId: String): Flow<List<RoomMemberEntity>> = callbackFlow {
        val path = "rooms/$roomId/members"
        val reg = db.collection("rooms").document(roomId).collection("members")
            .addSnapshotListener { snap, err ->
                if (err != null) {
                    FirestoreErrorHandler.handleFirestoreError(err, OperationType.LIST, path)
                    return@addSnapshotListener
                }
                val members = snap?.documents.orEmpty()
                    .mapNotNull { it.toRoomMemberEntity(roomId) }
                    .distinctBy { it.userId }
                    .sortedWith(compareBy<RoomMemberEntity> { it.seatIndex }.thenBy { it.joinedAt })
                trySend(members)
            }
        awaitClose { reg.remove() }
    }

    fun observeRoomMessages(roomId: String): Flow<List<RoomChatMessageEntity>> = callbackFlow {
        val path = "rooms/$roomId/messages"
        val reg = db.collection("rooms").document(roomId).collection("messages")
            .orderBy("createdAt", Query.Direction.ASCENDING)
            .limitToLast(150)
            .addSnapshotListener { snap, err ->
                if (err != null) {
                    FirestoreErrorHandler.handleFirestoreError(err, OperationType.LIST, path)
                    return@addSnapshotListener
                }
                val list = snap?.documents.orEmpty()
                    .mapNotNull { it.toRoomChatMessageEntity(roomId) }
                trySend(list)
            }
        awaitClose { reg.remove() }
    }

    fun observeFriendRelations(uid: String): Flow<List<FriendRelationEntity>> = callbackFlow {
        val reg = db.collection("friend_relations")
            .whereArrayContains("participantUids", uid)
            .addSnapshotListener { snap, err ->
                if (err != null) return@addSnapshotListener
                val list = snap?.documents.orEmpty()
                    .mapNotNull { it.toFriendRelationEntity() }
                    .sortedByDescending { it.updatedAt }
                trySend(list)
            }
        awaitClose { reg.remove() }
    }

    fun observeDirectMessages(uid: String): Flow<List<DirectMessageEntity>> = callbackFlow {
        val reg = db.collection("direct_messages")
            .whereArrayContains("participantUids", uid)
            .addSnapshotListener { snap, err ->
                if (err != null) return@addSnapshotListener
                val list = snap?.documents.orEmpty()
                    .mapNotNull { it.toDirectMessageEntity() }
                    .sortedByDescending { it.timestamp }
                trySend(list)
            }
        awaitClose { reg.remove() }
    }

    fun observeNotifications(uid: String): Flow<List<NotificationEntity>> = callbackFlow {
        val reg = db.collection("users").document(uid).collection("notifications")
            .orderBy("createdAt", Query.Direction.DESCENDING)
            .limit(100)
            .addSnapshotListener { snap, err ->
                if (err != null) return@addSnapshotListener
                val docs = snap?.documents.orEmpty()
                val mapped = docs.mapNotNull { doc ->
                    doc.toNotificationEntity()?.also { entity ->
                        notifDocIdsByNumericId[entity.id] = doc.id
                    }
                }
                trySend(mapped)
            }
        awaitClose { reg.remove() }
    }

    fun observeWalletTransactions(uid: String): Flow<List<WalletTransactionEntity>> = callbackFlow {
        val reg = db.collection("users").document(uid).collection("wallet_transactions")
            .orderBy("createdAt", Query.Direction.DESCENDING)
            .limit(40)
            .addSnapshotListener { snap, err ->
                if (err != null) return@addSnapshotListener
                trySend(snap?.documents.orEmpty().mapNotNull { it.toWalletTransactionEntity() })
            }
        awaitClose { reg.remove() }
    }

    fun observeGreedyBetHistory(uid: String): Flow<List<GreedyBetHistoryEntity>> = callbackFlow {
        val reg = db.collection("greedy_bet_history")
            .whereEqualTo("userId", uid)
            .addSnapshotListener { snap, err ->
                if (err != null) return@addSnapshotListener
                val list = snap?.documents.orEmpty()
                    .mapNotNull { it.toGreedyBetHistoryEntity() }
                    .sortedByDescending { it.timestamp }
                    .take(50)
                trySend(list)
            }
        awaitClose { reg.remove() }
    }

    fun observeAllUsersForAdmin(): Flow<List<UserEntity>> = callbackFlow {
        val reg = db.collection("users")
            .limit(200)
            .addSnapshotListener { snap, err ->
                if (err != null) return@addSnapshotListener
                val list = snap?.documents.orEmpty()
                    .mapNotNull { it.toUserEntity() }
                    .sortedByDescending { it.createdAt }
                trySend(list)
            }
        awaitClose { reg.remove() }
    }

    fun observeAllGreedyHistoryForAdmin(): Flow<List<GreedyBetHistoryEntity>> = callbackFlow {
        val reg = db.collection("greedy_bet_history")
            .orderBy("createdAt", Query.Direction.DESCENDING)
            .limit(100)
            .addSnapshotListener { snap, err ->
                if (err != null) return@addSnapshotListener
                trySend(snap?.documents.orEmpty().mapNotNull { it.toGreedyBetHistoryEntity() })
            }
        awaitClose { reg.remove() }
    }

    suspend fun getUser(uid: String): UserEntity? {
        val snap = db.collection("users").document(uid).get().await()
        return snap.toUserEntity()
    }

    suspend fun findPublicUserByIdOrDisplayId(idOrBadge: String): UserEntity? {
        val trimmed = idOrBadge.trim()
        if (trimmed.isEmpty()) return null
        val direct = db.collection("public_users").document(trimmed).get().await()
        direct.toPublicUserEntity()?.let { return it }
        val byBadge = db.collection("public_users")
            .whereEqualTo("kokDisplayId", trimmed)
            .limit(1)
            .get()
            .await()
        return byBadge.documents.firstOrNull()?.toPublicUserEntity()
    }

    suspend fun updateProfile(uid: String, username: String, bio: String, avatarUri: String?): Result<Unit> = runCatching {
        val cleanName = username.trim()
        if (cleanName.length < 2) throw IllegalArgumentException("Username must be at least 2 characters.")
        val cleanBio = bio.trim().take(240)
        val userRef = db.collection("users").document(uid)
        val publicRef = db.collection("public_users").document(uid)
        db.runTransaction { tx ->
            val current = tx.get(userRef).toUserEntity() ?: throw IllegalStateException("User not found.")
            val updates = mutableMapOf<String, Any>(
                "username" to cleanName.take(40),
                "bio" to cleanBio,
                "updatedAt" to FieldValue.serverTimestamp()
            )
            if (avatarUri != null) updates["avatarUri"] = avatarUri.take(1024)
            tx.update(userRef, updates)
            val updated = current.copy(username = cleanName.take(40), bio = cleanBio, avatarUri = avatarUri ?: current.avatarUri)
            tx.set(publicRef, FirestoreModels.publicUserMap(updated))
        }.await()
        Unit
    }.recoverCatching { throw IllegalStateException(FirestoreErrorHandler.toUserMessage(it)) }

    suspend fun updateOnlineStatus(uid: String, status: String) {
        if (status !in setOf(UserEntity.STATUS_ONLINE, UserEntity.STATUS_BUSY, UserEntity.STATUS_OFFLINE)) return
        runCatching {
            val batch = db.batch()
            batch.update(db.collection("users").document(uid), mapOf("onlineStatus" to status, "updatedAt" to FieldValue.serverTimestamp()))
            batch.update(db.collection("public_users").document(uid), mapOf("onlineStatus" to status, "updatedAt" to FieldValue.serverTimestamp()))
            batch.commit().await()
        }
    }

    suspend fun claimDailyWalletBonus(uid: String): Result<Long> = runCatching {
        val bonus = 1_500_000L
        val now = System.currentTimeMillis()
        val cooldownMs = 12L * 60 * 60 * 1000L
        val userRef = db.collection("users").document(uid)
        val txRef = userRef.collection("wallet_transactions").document()
        db.runTransaction { tx ->
            val user = tx.get(userRef).toUserEntity() ?: throw IllegalStateException("User not found.")
            val elapsed = now - user.lastDailyClaimAt
            if (user.lastDailyClaimAt > 0L && elapsed < cooldownMs) {
                val hoursLeft = ((cooldownMs - elapsed) / 3_600_000L).coerceAtLeast(1L)
                throw IllegalStateException("Daily bonus available again in ${hoursLeft}h.")
            }
            val nextCoins = clampAddCoins(user.coins, bonus)
            tx.update(userRef, mapOf("coins" to nextCoins, "lastDailyClaimAt" to now, "updatedAt" to FieldValue.serverTimestamp()))
            tx.set(txRef, mapOf("userId" to uid, "title" to "Daily KOK Bonus", "amount" to bonus, "createdAt" to FieldValue.serverTimestamp()))
        }.await()
        bonus
    }.recoverCatching { throw IllegalStateException(FirestoreErrorHandler.toUserMessage(it)) }

    suspend fun topUpWalletCoins(uid: String, packageTitle: String, coinsToAdd: Long): Result<Long> = runCatching {
        val userRef = db.collection("users").document(uid)
        val txRef = userRef.collection("wallet_transactions").document()
        db.runTransaction { tx ->
            val user = tx.get(userRef).toUserEntity() ?: throw IllegalStateException("User not found.")
            val nextCoins = clampAddCoins(user.coins, coinsToAdd)
            tx.update(userRef, mapOf("coins" to nextCoins, "updatedAt" to FieldValue.serverTimestamp()))
            tx.set(txRef, mapOf("userId" to uid, "title" to packageTitle.take(140), "amount" to coinsToAdd, "createdAt" to FieldValue.serverTimestamp()))
        }.await()
        coinsToAdd
    }.recoverCatching { throw IllegalStateException(FirestoreErrorHandler.toUserMessage(it)) }

    suspend fun redeemInviteCode(uid: String, rawCode: String): Result<Long> = runCatching {
        val normalized = rawCode.trim().uppercase(Locale.US)
        val targetBadge = normalized.removePrefix("KOK-")
        if (targetBadge.length < 6) throw IllegalArgumentException("Enter a valid invite code (e.g. KOK-12345678).")
        val inviter = findPublicUserByIdOrDisplayId(targetBadge)
        if (inviter?.userId == uid) throw IllegalArgumentException("You cannot apply your own invite code.")
        val canonicalCode = "KOK-$targetBadge"
        val reward = 1_000_000_000L
        val userRef = db.collection("users").document(uid)
        val txRef = userRef.collection("wallet_transactions").document()
        val caller = db.runTransaction { tx ->
            val user = tx.get(userRef).toUserEntity() ?: throw IllegalStateException("User not found.")
            if (!user.redeemedInviteCode.isNullOrBlank()) {
                throw IllegalStateException("You already applied invite code ${user.redeemedInviteCode}.")
            }
            if (targetBadge == user.displayIdBadge()) {
                throw IllegalArgumentException("You cannot apply your own invite code.")
            }
            val nextCoins = clampAddCoins(user.coins, reward)
            tx.update(userRef, mapOf("redeemedInviteCode" to canonicalCode, "coins" to nextCoins, "updatedAt" to FieldValue.serverTimestamp()))
            tx.set(txRef, mapOf("userId" to uid, "title" to "Invite Code Bonus ($canonicalCode)", "amount" to reward, "createdAt" to FieldValue.serverTimestamp()))
            user
        }.await()

        if (inviter != null && inviter.userId != uid) {
            runCatching {
                db.collection("users").document(inviter.userId).collection("notifications").add(
                    mapOf(
                        "targetUserId" to inviter.userId,
                        "senderId" to uid,
                        "type" to NotificationEntity.TYPE_ACCOUNT_UPDATE,
                        "title" to "Invite Code Used!",
                        "body" to "${caller.username} joined using $canonicalCode.",
                        "referenceId" to uid,
                        "isRead" to false,
                        "createdAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }
        }
        reward
    }.recoverCatching { throw IllegalStateException(FirestoreErrorHandler.toUserMessage(it)) }

    suspend fun purchaseVipTier(uid: String, targetTier: String, costCoins: Long): Result<String> = runCatching {
        if (targetTier !in setOf(UserEntity.VIP_GOLD, UserEntity.VIP_SVIP)) {
            throw IllegalArgumentException("Invalid VIP tier.")
        }
        val userRef = db.collection("users").document(uid)
        val publicRef = db.collection("public_users").document(uid)
        val txRef = userRef.collection("wallet_transactions").document()
        val notifRef = userRef.collection("notifications").document()
        db.runTransaction { tx ->
            val user = tx.get(userRef).toUserEntity() ?: throw IllegalStateException("User not found.")
            if (user.vipTier == targetTier) throw IllegalStateException("You already have $targetTier active!")
            if (user.coins < costCoins) throw IllegalStateException("Not enough coins!")
            val nextCoins = clampAddCoins(user.coins, -costCoins)
            tx.update(userRef, mapOf("coins" to nextCoins, "vipTier" to targetTier, "updatedAt" to FieldValue.serverTimestamp()))
            tx.set(publicRef, FirestoreModels.publicUserMap(user.copy(vipTier = targetTier)))
            tx.set(txRef, mapOf("userId" to uid, "title" to "Activated $targetTier Membership", "amount" to -costCoins, "createdAt" to FieldValue.serverTimestamp()))
            tx.set(notifRef, mapOf(
                "targetUserId" to uid,
                "senderId" to uid,
                "type" to NotificationEntity.TYPE_ACCOUNT_UPDATE,
                "title" to "$targetTier Activated!",
                "body" to "You unlocked $targetTier badge & exclusive stage aura!",
                "referenceId" to uid,
                "isRead" to false,
                "createdAt" to FieldValue.serverTimestamp()
            ))
        }.await()
        targetTier
    }.recoverCatching { throw IllegalStateException(FirestoreErrorHandler.toUserMessage(it)) }

    suspend fun grantGameRewardCoins(uid: String, rewardTitle: String, coinsWon: Long): Result<Long> = runCatching {
        val userRef = db.collection("users").document(uid)
        val txRef = userRef.collection("wallet_transactions").document()
        db.runTransaction { tx ->
            val user = tx.get(userRef).toUserEntity() ?: throw IllegalStateException("User not found.")
            val nextCoins = clampAddCoins(user.coins, coinsWon)
            tx.update(userRef, mapOf("coins" to nextCoins, "updatedAt" to FieldValue.serverTimestamp()))
            tx.set(txRef, mapOf("userId" to uid, "title" to rewardTitle.take(140), "amount" to coinsWon, "createdAt" to FieldValue.serverTimestamp()))
        }.await()
        coinsWon
    }.recoverCatching { throw IllegalStateException(FirestoreErrorHandler.toUserMessage(it)) }

    suspend fun deleteUserDocuments(uid: String) {
        runCatching { db.collection("public_users").document(uid).delete().await() }
        runCatching { db.collection("users").document(uid).delete().await() }
    }

    fun clampAddCoins(current: Long, delta: Long): Long {
        return BigInteger.valueOf(current)
            .add(BigInteger.valueOf(delta))
            .coerceIn(BigInteger.ZERO, BigInteger.valueOf(Long.MAX_VALUE))
            .toLong()
    }
}
