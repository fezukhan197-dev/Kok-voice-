package com.example.data.remote

import com.example.data.local.GreedyBetHistoryEntity
import com.example.data.local.NotificationEntity
import com.example.data.local.RoomEntity
import com.example.data.local.RoomMemberEntity
import com.example.data.local.UserEntity
import com.example.data.remote.FirestoreModels.toRoomEntity
import com.example.data.remote.FirestoreModels.toRoomMemberEntity
import com.example.data.remote.FirestoreModels.toUserEntity
import com.example.data.repository.GiftSendResult
import com.example.data.repository.GreedyRoundOutcome
import com.example.data.repository.KokRepository
import com.example.util.SecurityHelper
import com.google.firebase.firestore.FieldValue
import kotlinx.coroutines.tasks.await
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.util.Locale
import kotlin.math.roundToInt

class FirestoreRoomOperations(private val sync: FirestoreSyncDataSource) {
    private val db = sync.db

    suspend fun createRoom(
        uid: String,
        name: String,
        description: String,
        category: String,
        topic: String,
        coverUri: String?,
        isPrivate: Boolean,
        password: String
    ): Result<RoomEntity> = runCatching {
        val cleanName = name.trim()
        if (cleanName.length < 3) throw IllegalArgumentException("Room name must be at least 3 characters.")
        if (isPrivate && password.trim().length < 4) {
            throw IllegalArgumentException("Private room password must be at least 4 characters.")
        }

        val owner = sync.getUser(uid) ?: throw IllegalStateException("User profile not found.")
        var roomId = SecurityHelper.generateRoomId()
        repeat(5) {
            val snap = db.collection("rooms").document(roomId).get().await()
            if (!snap.exists()) return@repeat
            roomId = SecurityHelper.generateRoomId()
        }

        val salt = if (isPrivate) SecurityHelper.generateSalt() else null
        val hash = if (isPrivate && salt != null) SecurityHelper.hashPassword(password.trim(), salt) else null
        val cleanDesc = description.trim().ifBlank { "Live voice hangout in $cleanName" }.take(240)
        val cleanCover = coverUri ?: RoomEntity.COVER_STUDIO

        val roomRef = db.collection("rooms").document(roomId)
        val memberRef = roomRef.collection("members").document(uid)
        val notifRef = db.collection("users").document(uid).collection("notifications").document()

        val roomMap = mutableMapOf<String, Any>(
            "roomId" to roomId,
            "name" to cleanName.take(60),
            "description" to cleanDesc,
            "category" to category,
            "topic" to topic.take(40),
            "coverUri" to cleanCover.take(1024),
            "ownerId" to uid,
            "ownerName" to owner.username.take(40),
            "ownerKokDisplayId" to owner.displayIdBadge(),
            "isPrivate" to isPrivate,
            "onlineCount" to 1L,
            "rocketCoins" to 0L,
            "rocketLevel" to 0L,
            "status" to "LIVE",
            "createdAt" to FieldValue.serverTimestamp(),
            "updatedAt" to FieldValue.serverTimestamp()
        )
        owner.avatarUri?.let { roomMap["ownerAvatarUri"] = it.take(1024) }
        hash?.let { roomMap["passwordHash"] = it }
        salt?.let { roomMap["passwordSalt"] = it }

        val ownerMemberMap = mutableMapOf<String, Any>(
            "roomId" to roomId,
            "userId" to uid,
            "kokDisplayId" to owner.displayIdBadge(),
            "username" to owner.username.take(40),
            "role" to RoomMemberEntity.ROLE_OWNER,
            "isMutedBySelf" to false,
            "isMutedByHost" to false,
            "isSpeaking" to false,
            "seatIndex" to -1L,
            "vipTier" to owner.vipTier,
            "joinedAt" to FieldValue.serverTimestamp(),
            "updatedAt" to FieldValue.serverTimestamp()
        )
        owner.avatarUri?.let { ownerMemberMap["avatarUri"] = it.take(1024) }

        val batch = db.batch()
        batch.set(roomRef, roomMap)
        batch.set(memberRef, ownerMemberMap)
        batch.set(
            notifRef,
            mapOf(
                "targetUserId" to uid,
                "senderId" to uid,
                "type" to NotificationEntity.TYPE_ROOM_ACTIVITY,
                "title" to "Room Live: ${cleanName.take(40)}",
                "body" to "Room $roomId is now live for everyone.",
                "referenceId" to roomId,
                "isRead" to false,
                "createdAt" to FieldValue.serverTimestamp()
            )
        )
        batch.commit().await()

        RoomEntity(
            roomId = roomId,
            name = cleanName.take(60),
            description = cleanDesc,
            category = category,
            topic = topic.take(40),
            coverUri = cleanCover,
            ownerId = uid,
            ownerName = owner.username,
            ownerAvatarUri = owner.avatarUri,
            isPrivate = isPrivate,
            passwordHash = hash,
            passwordSalt = salt,
            onlineCount = 1
        )
    }.recoverCatching { throw IllegalStateException(FirestoreErrorHandler.toUserMessage(it)) }

    suspend fun joinRoom(
        uid: String,
        roomId: String,
        passwordAttempt: String?,
        bypassPasswordAsAdmin: Boolean,
        isVerifiedAdmin: Boolean
    ): Result<RoomEntity> = runCatching {
        val user = sync.getUser(uid) ?: throw IllegalStateException("User profile not found.")
        val roomRef = db.collection("rooms").document(roomId)
        val membersCol = roomRef.collection("members")
        val existingIds = membersCol.get().await().documents.map { it.id }.distinct()
        val memberRefs = existingIds.filter { it != uid }.map { membersCol.document(it) }
        val selfMemberRef = membersCol.document(uid)

        val resultRoom = db.runTransaction { tx ->
            val roomSnap = tx.get(roomRef)
            val room = roomSnap.toRoomEntity()
                ?: throw IllegalStateException("Room closed or unavailable.")

            val selfSnap = tx.get(selfMemberRef)
            val otherMembers = memberRefs.mapNotNull { tx.get(it).toRoomMemberEntity(roomId) }

            if (!selfSnap.exists()) {
                val adminBypass = bypassPasswordAsAdmin && isVerifiedAdmin && user.isMasterAdmin()
                if (room.isPrivate && room.ownerId != uid && !adminBypass) {
                    val attempt = passwordAttempt?.trim().orEmpty()
                    val salt = room.passwordSalt.orEmpty()
                    val hash = room.passwordHash.orEmpty()
                    if (attempt.isBlank() || !SecurityHelper.verifyPassword(attempt, salt, hash)) {
                        throw IllegalArgumentException("Invalid room password.")
                    }
                }

                val role = if (room.ownerId == uid) RoomMemberEntity.ROLE_OWNER else RoomMemberEntity.ROLE_MEMBER
                val takenSeats = otherMembers.mapNotNull { m ->
                    if (m.seatIndex in 0..7) m.seatIndex else null
                }.toSet()
                val assignedSeat = if (role == RoomMemberEntity.ROLE_OWNER) {
                    -1
                } else {
                    (0..7).firstOrNull { it !in takenSeats } ?: -1
                }

                val newMemberMap = mutableMapOf<String, Any>(
                    "roomId" to roomId,
                    "userId" to uid,
                    "kokDisplayId" to user.displayIdBadge(),
                    "username" to user.username.take(40),
                    "role" to role,
                    "isMutedBySelf" to false,
                    "isMutedByHost" to false,
                    "isSpeaking" to false,
                    "seatIndex" to assignedSeat.toLong(),
                    "vipTier" to user.vipTier,
                    "joinedAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                user.avatarUri?.let { newMemberMap["avatarUri"] = it.take(1024) }
                tx.set(selfMemberRef, newMemberMap)

                val uniqueCount = (otherMembers.map { it.userId }.toSet() + uid).size
                tx.update(roomRef, mapOf("onlineCount" to uniqueCount.toLong(), "updatedAt" to FieldValue.serverTimestamp()))
                room.copy(onlineCount = uniqueCount)
            } else {
                val selfMember = selfSnap.toRoomMemberEntity(roomId)!!
                val takenSeats = otherMembers.mapNotNull { m ->
                    if (m.seatIndex in 0..7) m.seatIndex else null
                }.toSet()
                val resolvedSeat = if (selfMember.role != RoomMemberEntity.ROLE_OWNER && selfMember.seatIndex in takenSeats) {
                    (0..7).firstOrNull { it !in takenSeats } ?: -1
                } else {
                    selfMember.seatIndex
                }
                val updates = mutableMapOf<String, Any>(
                    "username" to user.username.take(40),
                    "vipTier" to user.vipTier,
                    "seatIndex" to resolvedSeat.toLong(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                user.avatarUri?.let { updates["avatarUri"] = it.take(1024) }
                tx.update(selfMemberRef, updates)

                val uniqueCount = (otherMembers.map { it.userId }.toSet() + uid).size
                if (room.onlineCount != uniqueCount) {
                    tx.update(roomRef, mapOf("onlineCount" to uniqueCount.toLong(), "updatedAt" to FieldValue.serverTimestamp()))
                }
                room.copy(onlineCount = uniqueCount)
            }
        }.await()

        if (resultRoom.ownerId != uid) {
            runCatching {
                db.collection("users").document(resultRoom.ownerId).collection("notifications").add(
                    mapOf(
                        "targetUserId" to resultRoom.ownerId,
                        "senderId" to uid,
                        "type" to NotificationEntity.TYPE_ROOM_ACTIVITY,
                        "title" to "${user.username} joined ${resultRoom.name}",
                        "body" to "User ${user.displayIdBadge()} entered your voice room.",
                        "referenceId" to roomId,
                        "isRead" to false,
                        "createdAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }
        }
        resultRoom
    }.recoverCatching { throw IllegalStateException(FirestoreErrorHandler.toUserMessage(it)) }

    suspend fun moveToSeat(uid: String, roomId: String, targetSeatIndex: Int): Result<Unit> = runCatching {
        if (targetSeatIndex !in -1..7) throw IllegalArgumentException("Invalid seat.")
        val roomRef = db.collection("rooms").document(roomId)
        val membersCol = roomRef.collection("members")
        val memberIds = membersCol.get().await().documents.map { it.id }.distinct()
        val memberRefs = memberIds.filter { it != uid }.map { membersCol.document(it) }
        val selfRef = membersCol.document(uid)

        db.runTransaction { tx ->
            val selfSnap = tx.get(selfRef)
            if (!selfSnap.exists()) throw IllegalStateException("Join the room before selecting a seat.")
            if (targetSeatIndex in 0..7) {
                val occupied = memberRefs.any { ref ->
                    tx.get(ref).toRoomMemberEntity(roomId)?.seatIndex == targetSeatIndex
                }
                if (occupied) throw IllegalStateException("Seat ${targetSeatIndex + 1} is already occupied.")
            }
            tx.update(selfRef, mapOf("seatIndex" to targetSeatIndex.toLong(), "updatedAt" to FieldValue.serverTimestamp()))
        }.await()
        Unit
    }.recoverCatching { throw IllegalStateException(FirestoreErrorHandler.toUserMessage(it)) }

    suspend fun leaveRoom(uid: String, roomId: String) {
        runCatching {
            val roomRef = db.collection("rooms").document(roomId)
            val membersCol = roomRef.collection("members")
            val memberIds = membersCol.get().await().documents.map { it.id }.distinct()
            val otherRefs = memberIds.filter { it != uid }.map { membersCol.document(it) }
            val selfRef = membersCol.document(uid)

            db.runTransaction { tx ->
                val roomSnap = tx.get(roomRef)
                if (!roomSnap.exists()) return@runTransaction
                val selfSnap = tx.get(selfRef)
                val remaining = otherRefs.count { tx.get(it).exists() }
                if (selfSnap.exists()) {
                    tx.delete(selfRef)
                }
                tx.update(roomRef, mapOf("onlineCount" to remaining.toLong(), "updatedAt" to FieldValue.serverTimestamp()))
            }.await()
        }
    }

    suspend fun deleteRoom(uid: String, roomId: String): Result<Unit> = runCatching {
        val roomRef = db.collection("rooms").document(roomId)
        val room = roomRef.get().await().toRoomEntity()
            ?: throw IllegalStateException("Room not found.")
        if (room.ownerId != uid) {
            throw IllegalStateException("Only the room owner can delete this room.")
        }
        val members = roomRef.collection("members").get().await()
        val messages = roomRef.collection("messages").get().await()
        val batch = db.batch()
        members.documents.forEach { batch.delete(it.reference) }
        messages.documents.forEach { batch.delete(it.reference) }
        batch.delete(roomRef)
        batch.commit().await()
        Unit
    }.recoverCatching { throw IllegalStateException(FirestoreErrorHandler.toUserMessage(it)) }

    suspend fun setSelfMuted(uid: String, roomId: String, muted: Boolean) {
        runCatching {
            db.collection("rooms").document(roomId)
                .collection("members").document(uid)
                .update(mapOf("isMutedBySelf" to muted, "updatedAt" to FieldValue.serverTimestamp()))
                .await()
        }
    }

    suspend fun setSpeaking(uid: String, roomId: String, speaking: Boolean) {
        runCatching {
            db.collection("rooms").document(roomId)
                .collection("members").document(uid)
                .update(mapOf("isSpeaking" to speaking, "updatedAt" to FieldValue.serverTimestamp()))
                .await()
        }
    }

    suspend fun toggleHostMuteMember(uid: String, roomId: String, targetUserId: String): Result<Unit> = runCatching {
        val membersCol = db.collection("rooms").document(roomId).collection("members")
        val actorRef = membersCol.document(uid)
        val targetRef = membersCol.document(targetUserId)
        db.runTransaction { tx ->
            val actor = tx.get(actorRef).toRoomMemberEntity(roomId)
                ?: throw IllegalStateException("Join the room first.")
            if (actor.role != RoomMemberEntity.ROLE_OWNER && actor.role != RoomMemberEntity.ROLE_ADMIN) {
                throw IllegalStateException("Only owners or admins can mute members.")
            }
            val target = tx.get(targetRef).toRoomMemberEntity(roomId)
                ?: throw IllegalStateException("Member not in room.")
            if (target.role == RoomMemberEntity.ROLE_OWNER) {
                throw IllegalStateException("Cannot mute the room owner.")
            }
            tx.update(targetRef, mapOf("isMutedByHost" to !target.isMutedByHost, "updatedAt" to FieldValue.serverTimestamp()))
        }.await()
        Unit
    }.recoverCatching { throw IllegalStateException(FirestoreErrorHandler.toUserMessage(it)) }

    suspend fun toggleAdminRole(uid: String, roomId: String, targetUserId: String): Result<Unit> = runCatching {
        val membersCol = db.collection("rooms").document(roomId).collection("members")
        val actorRef = membersCol.document(uid)
        val targetRef = membersCol.document(targetUserId)
        db.runTransaction { tx ->
            val actor = tx.get(actorRef).toRoomMemberEntity(roomId)
            if (actor?.role != RoomMemberEntity.ROLE_OWNER) {
                throw IllegalStateException("Only the room owner can manage administrators.")
            }
            val target = tx.get(targetRef).toRoomMemberEntity(roomId)
                ?: throw IllegalStateException("Member not in room.")
            if (target.role == RoomMemberEntity.ROLE_OWNER) return@runTransaction
            val newRole = if (target.role == RoomMemberEntity.ROLE_ADMIN) RoomMemberEntity.ROLE_MEMBER else RoomMemberEntity.ROLE_ADMIN
            tx.update(targetRef, mapOf("role" to newRole, "isMutedByHost" to target.isMutedByHost, "updatedAt" to FieldValue.serverTimestamp()))
        }.await()
        Unit
    }.recoverCatching { throw IllegalStateException(FirestoreErrorHandler.toUserMessage(it)) }

    suspend fun kickMember(uid: String, roomId: String, targetUserId: String): Result<Unit> = runCatching {
        val roomRef = db.collection("rooms").document(roomId)
        val membersCol = roomRef.collection("members")
        val allIds = membersCol.get().await().documents.map { it.id }.distinct()
        val otherRefs = allIds.filter { it != targetUserId }.map { membersCol.document(it) }
        val actorRef = membersCol.document(uid)
        val targetRef = membersCol.document(targetUserId)

        val (actorName, roomName) = db.runTransaction { tx ->
            val room = tx.get(roomRef).toRoomEntity() ?: throw IllegalStateException("Room not found.")
            val actor = tx.get(actorRef).toRoomMemberEntity(roomId)
            if (actor == null || (actor.role != RoomMemberEntity.ROLE_OWNER && actor.role != RoomMemberEntity.ROLE_ADMIN)) {
                throw IllegalStateException("Only owners or admins can remove members.")
            }
            val target = tx.get(targetRef).toRoomMemberEntity(roomId)
                ?: throw IllegalStateException("Member not found.")
            if (target.role == RoomMemberEntity.ROLE_OWNER) {
                throw IllegalStateException("Cannot remove the room owner.")
            }
            val remaining = otherRefs.count { tx.get(it).exists() }
            tx.delete(targetRef)
            tx.update(roomRef, mapOf("onlineCount" to remaining.toLong(), "updatedAt" to FieldValue.serverTimestamp()))
            actor.username to room.name
        }.await()

        runCatching {
            db.collection("users").document(targetUserId).collection("notifications").add(
                mapOf(
                    "targetUserId" to targetUserId,
                    "senderId" to uid,
                    "type" to NotificationEntity.TYPE_ROOM_ACTIVITY,
                    "title" to "Removed from $roomName",
                    "body" to "You were removed from the voice room by $actorName.",
                    "referenceId" to roomId,
                    "isRead" to false,
                    "createdAt" to FieldValue.serverTimestamp()
                )
            ).await()
        }
        Unit
    }.recoverCatching { throw IllegalStateException(FirestoreErrorHandler.toUserMessage(it)) }

    suspend fun sendRoomChatMessage(uid: String, roomId: String, text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        runCatching {
            val user = sync.getUser(uid) ?: return
            db.collection("rooms").document(roomId).collection("messages").add(
                mapOf(
                    "roomId" to roomId,
                    "senderId" to uid,
                    "senderName" to user.username.take(40),
                    "text" to clean.take(500),
                    "createdAt" to FieldValue.serverTimestamp()
                )
            ).await()
        }
    }

    suspend fun sendRoomGift(
        uid: String,
        roomId: String,
        giftName: String,
        unitCostCoins: Long,
        quantity: Int,
        recipientName: String
    ): Result<GiftSendResult> = runCatching {
        val qty = quantity.coerceIn(1, 50)
        val totalCost = unitCostCoins * qty
        val userRef = db.collection("users").document(uid)
        val roomRef = db.collection("rooms").document(roomId)
        val walletTxRef = userRef.collection("wallet_transactions").document()
        val giftMsgRef = roomRef.collection("messages").document()
        val rocketMsgRef = roomRef.collection("messages").document()
        val rewardTxRef = userRef.collection("wallet_transactions").document()

        db.runTransaction { tx ->
            val sender = tx.get(userRef).toUserEntity() ?: throw IllegalStateException("User not found.")
            val room = tx.get(roomRef).toRoomEntity() ?: throw IllegalStateException("Room not found.")
            if (sender.coins < totalCost) {
                throw IllegalStateException("Insufficient coins! Need ${KokRepository.formatMillions(totalCost)} coins.")
            }

            val afterGiftCoins = sync.clampAddCoins(sender.coins, -totalCost)
            val prevLevel = room.rocketLevel
            val newRocketCoins = room.rocketCoins + totalCost
            val newRocketLevel = RoomEntity.ROCKET_MILESTONES.count { newRocketCoins >= it }
            var milestoneReached: Long? = null
            var bonusAwarded = 0L
            if (newRocketLevel > prevLevel) {
                milestoneReached = RoomEntity.ROCKET_MILESTONES.getOrNull(newRocketLevel - 1)
                bonusAwarded = when (newRocketLevel) {
                    1 -> 5_000_000L
                    2 -> 10_000_000L
                    3 -> 20_000_000L
                    4 -> 35_000_000L
                    else -> 75_000_000L
                }
            }
            val finalCoins = if (bonusAwarded > 0L) sync.clampAddCoins(afterGiftCoins, bonusAwarded) else afterGiftCoins

            tx.update(userRef, mapOf("coins" to finalCoins, "updatedAt" to FieldValue.serverTimestamp()))
            tx.update(roomRef, mapOf("rocketCoins" to newRocketCoins, "rocketLevel" to newRocketLevel.toLong(), "updatedAt" to FieldValue.serverTimestamp()))
            tx.set(walletTxRef, mapOf("userId" to uid, "title" to "Sent $qty× $giftName in ${room.name}".take(140), "amount" to -totalCost, "createdAt" to FieldValue.serverTimestamp()))
            tx.set(giftMsgRef, mapOf(
                "roomId" to roomId,
                "senderId" to uid,
                "senderName" to sender.username.take(40),
                "text" to "Sent $qty× $giftName (${KokRepository.formatMillions(totalCost)}) to $recipientName!".take(500),
                "createdAt" to FieldValue.serverTimestamp()
            ))
            if (milestoneReached != null) {
                tx.set(rewardTxRef, mapOf("userId" to uid, "title" to "Rocket Level $newRocketLevel Launch Reward", "amount" to bonusAwarded, "createdAt" to FieldValue.serverTimestamp()))
                tx.set(rocketMsgRef, mapOf(
                    "roomId" to roomId,
                    "senderId" to "SYSTEM",
                    "senderName" to "ROCKET LAUNCH",
                    "text" to "Rocket Level $newRocketLevel launched at ${KokRepository.formatMillions(milestoneReached)}! +${KokRepository.formatMillions(bonusAwarded)} reward!",
                    "createdAt" to FieldValue.serverTimestamp()
                ))
            }

            GiftSendResult(newRocketCoins, newRocketLevel, milestoneReached, bonusAwarded)
        }.await()
    }.recoverCatching { throw IllegalStateException(FirestoreErrorHandler.toUserMessage(it)) }

    suspend fun resolveGreedyRound(
        uid: String,
        roomId: String,
        gameName: String,
        placedBets: Map<String, Long>,
        winningOption: String,
        winningMultiplier: Int
    ): Result<GreedyRoundOutcome> = runCatching {
        if (placedBets.isEmpty()) {
            return@runCatching GreedyRoundOutcome(gameName, winningOption, winningMultiplier, 0L, 0L, 0L)
        }
        if (placedBets.values.any { it < GreedyBetHistoryEntity.MIN_BET_COINS }) {
            throw IllegalArgumentException("Minimum bet is 10K coins per option.")
        }

        val totalBetBig = placedBets.values.fold(BigInteger.ZERO) { acc, v -> acc.add(BigInteger.valueOf(v)) }
        val maxCoinsCap = BigInteger.valueOf(Long.MAX_VALUE)
        val totalBet = totalBetBig.min(maxCoinsCap).toLong()
        val winningStake = placedBets[winningOption] ?: 0L
        val payoutBig = BigInteger.valueOf(winningStake).multiply(BigInteger.valueOf(winningMultiplier.toLong()))
        val payout = payoutBig.min(maxCoinsCap).toLong()
        val netDeltaBig = payoutBig.subtract(totalBetBig)
        val netDelta = netDeltaBig.coerceIn(BigInteger.valueOf(Long.MIN_VALUE / 2L), maxCoinsCap).toLong()
        val summary = placedBets.entries.joinToString(", ") { (opt, amt) -> "$opt: ${KokRepository.formatMillions(amt)}" }.take(240)

        val userRef = db.collection("users").document(uid)
        val walletTxRef = userRef.collection("wallet_transactions").document()
        val historyRef = db.collection("greedy_bet_history").document()
        val msgRef = db.collection("rooms").document(roomId).collection("messages").document()

        db.runTransaction { tx ->
            val user = tx.get(userRef).toUserEntity() ?: throw IllegalStateException("User not found.")
            if (totalBetBig > BigInteger.valueOf(user.coins.coerceAtLeast(0L))) {
                throw IllegalStateException("Insufficient coins for placed bets!")
            }
            val nextBalance = BigInteger.valueOf(user.coins).add(netDeltaBig).coerceIn(BigInteger.ZERO, maxCoinsCap).toLong()
            if (nextBalance != user.coins) {
                tx.update(userRef, mapOf("coins" to nextBalance, "updatedAt" to FieldValue.serverTimestamp()))
                tx.set(walletTxRef, mapOf("userId" to uid, "title" to "$gameName ($winningOption ${winningMultiplier}x)".take(140), "amount" to netDelta, "createdAt" to FieldValue.serverTimestamp()))
            }
            tx.set(historyRef, mapOf(
                "userId" to uid,
                "roomId" to roomId,
                "gameName" to gameName.take(60),
                "winningOption" to winningOption.take(60),
                "winningMultiplier" to winningMultiplier.toLong(),
                "betsSummary" to summary,
                "totalBetCoins" to totalBet,
                "payoutCoins" to payout,
                "createdAt" to FieldValue.serverTimestamp()
            ))
            if (payout > 0L) {
                tx.set(msgRef, mapOf(
                    "roomId" to roomId,
                    "senderId" to uid,
                    "senderName" to user.username.take(40),
                    "text" to "Won ${KokRepository.formatMillions(payout)} on $winningOption (${winningMultiplier}x) in $gameName!".take(500),
                    "createdAt" to FieldValue.serverTimestamp()
                ))
            }
        }.await()

        GreedyRoundOutcome(gameName, winningOption, winningMultiplier, totalBet, payout, netDelta)
    }.recoverCatching { throw IllegalStateException(FirestoreErrorHandler.toUserMessage(it)) }

    suspend fun resolveRocketCrashRound(
        uid: String,
        roomId: String,
        bet1Coins: Long,
        cashOut1Multiplier: Double?,
        bet2Coins: Long,
        cashOut2Multiplier: Double?,
        crashedAtMultiplier: Double
    ): Result<GreedyRoundOutcome> = runCatching {
        val totalBetBig = BigInteger.valueOf(bet1Coins.coerceAtLeast(0L)).add(BigInteger.valueOf(bet2Coins.coerceAtLeast(0L)))
        if (totalBetBig <= BigInteger.ZERO) {
            return@runCatching GreedyRoundOutcome(
                "Rocket Crash X",
                String.format(Locale.US, "%.2fx", crashedAtMultiplier),
                crashedAtMultiplier.roundToInt().coerceAtLeast(1),
                0L, 0L, 0L
            )
        }
        if ((bet1Coins > 0L && bet1Coins < GreedyBetHistoryEntity.MIN_BET_COINS) ||
            (bet2Coins > 0L && bet2Coins < GreedyBetHistoryEntity.MIN_BET_COINS)
        ) {
            throw IllegalArgumentException("Minimum bet per slot is 10K coins.")
        }

        val maxCap = BigInteger.valueOf(Long.MAX_VALUE)
        fun calcSlotPayout(stake: Long, mult: Double?): BigInteger {
            if (stake <= 0L || mult == null || mult < 1.0) return BigInteger.ZERO
            return BigDecimal.valueOf(stake).multiply(BigDecimal.valueOf(mult)).setScale(0, RoundingMode.DOWN).toBigInteger()
        }
        val totalPayoutBig = calcSlotPayout(bet1Coins, cashOut1Multiplier).add(calcSlotPayout(bet2Coins, cashOut2Multiplier))
        val totalPayout = totalPayoutBig.min(maxCap).toLong()
        val totalBet = totalBetBig.min(maxCap).toLong()
        val netDeltaBig = totalPayoutBig.subtract(totalBetBig)
        val netDelta = netDeltaBig.coerceIn(BigInteger.valueOf(Long.MIN_VALUE / 2L), maxCap).toLong()

        val slotLabels = buildList {
            if (bet1Coins > 0L) add(if (cashOut1Multiplier != null) String.format(Locale.US, "B1 %.2fx", cashOut1Multiplier) else "B1 Lost")
            if (bet2Coins > 0L) add(if (cashOut2Multiplier != null) String.format(Locale.US, "B2 %.2fx", cashOut2Multiplier) else "B2 Lost")
        }
        val optionLabel = slotLabels.joinToString(" • ").ifBlank { String.format(Locale.US, "Crashed %.2fx", crashedAtMultiplier) }.take(60)
        val bestMult = listOfNotNull(cashOut1Multiplier, cashOut2Multiplier).maxOrNull() ?: crashedAtMultiplier
        val displayMult = bestMult.roundToInt().coerceAtLeast(1)
        val summary = buildList {
            if (bet1Coins > 0L) add("Bet1: ${KokRepository.formatMillions(bet1Coins)}")
            if (bet2Coins > 0L) add("Bet2: ${KokRepository.formatMillions(bet2Coins)}")
        }.joinToString(", ").take(240)

        val userRef = db.collection("users").document(uid)
        val walletTxRef = userRef.collection("wallet_transactions").document()
        val historyRef = db.collection("greedy_bet_history").document()
        val msgRef = db.collection("rooms").document(roomId).collection("messages").document()

        db.runTransaction { tx ->
            val user = tx.get(userRef).toUserEntity() ?: throw IllegalStateException("User not found.")
            if (totalBetBig > BigInteger.valueOf(user.coins.coerceAtLeast(0L))) {
                throw IllegalStateException("Insufficient coins for Rocket Crash X bets!")
            }
            val nextBalance = BigInteger.valueOf(user.coins).add(netDeltaBig).coerceIn(BigInteger.ZERO, maxCap).toLong()
            if (nextBalance != user.coins) {
                tx.update(userRef, mapOf("coins" to nextBalance, "updatedAt" to FieldValue.serverTimestamp()))
                tx.set(walletTxRef, mapOf("userId" to uid, "title" to "Rocket Crash X ($optionLabel)".take(140), "amount" to netDelta, "createdAt" to FieldValue.serverTimestamp()))
            }
            tx.set(historyRef, mapOf(
                "userId" to uid,
                "roomId" to roomId,
                "gameName" to "Rocket Crash X",
                "winningOption" to optionLabel,
                "winningMultiplier" to displayMult.toLong(),
                "betsSummary" to summary,
                "totalBetCoins" to totalBet,
                "payoutCoins" to totalPayout,
                "createdAt" to FieldValue.serverTimestamp()
            ))
            if (totalPayout > 0L) {
                tx.set(msgRef, mapOf(
                    "roomId" to roomId,
                    "senderId" to uid,
                    "senderName" to user.username.take(40),
                    "text" to "Pulled ${KokRepository.formatMillions(totalPayout)} ($optionLabel) in Rocket Crash X!".take(500),
                    "createdAt" to FieldValue.serverTimestamp()
                ))
            }
        }.await()

        GreedyRoundOutcome("Rocket Crash X", optionLabel, displayMult, totalBet, totalPayout, netDelta)
    }.recoverCatching { throw IllegalStateException(FirestoreErrorHandler.toUserMessage(it)) }
}
