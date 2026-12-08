package com.example.data.remote

import com.example.data.local.FriendRelationEntity
import com.example.data.local.NotificationEntity
import com.example.data.local.RoomEntity
import com.example.data.local.UserEntity
import com.example.data.remote.FirestoreModels.toFriendRelationEntity
import com.example.data.remote.FirestoreModels.toRoomEntity
import com.example.data.remote.FirestoreModels.toUserEntity
import com.example.data.repository.KokRepository
import com.example.util.SecurityHelper
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.firestore.FieldValue
import kotlinx.coroutines.tasks.await
import kotlin.math.abs

class FirestoreSocialAndAdminOperations(private val sync: FirestoreSyncDataSource) {
    private val db = sync.db

    suspend fun inviteUserToRoom(uid: String, roomId: String, targetUserIdOrBadge: String): Result<Unit> = runCatching {
        val sender = sync.getUser(uid) ?: throw IllegalStateException("Sender not found.")
        val target = sync.findPublicUserByIdOrDisplayId(targetUserIdOrBadge)
            ?: throw IllegalStateException("User ID $targetUserIdOrBadge not found.")
        val room = db.collection("rooms").document(roomId).get().await().toRoomEntity()
            ?: throw IllegalStateException("Room not found.")
        db.collection("users").document(target.userId).collection("notifications").add(
            mapOf(
                "targetUserId" to target.userId,
                "senderId" to uid,
                "type" to NotificationEntity.TYPE_ROOM_INVITE,
                "title" to "Room Invitation from ${sender.username}".take(140),
                "body" to "Join \"${room.name}\" (${room.roomId}) now!".take(500),
                "referenceId" to room.roomId,
                "isRead" to false,
                "createdAt" to FieldValue.serverTimestamp()
            )
        ).await()
        Unit
    }.recoverCatching { throw IllegalStateException(FirestoreErrorHandler.toUserMessage(it)) }

    suspend fun sendFriendRequest(uid: String, targetUserIdOrBadge: String): Result<Unit> = runCatching {
        val sender = sync.getUser(uid) ?: throw IllegalStateException("Sender not found.")
        val target = sync.findPublicUserByIdOrDisplayId(targetUserIdOrBadge)
            ?: throw IllegalStateException("User not found.")
        if (target.userId == uid) throw IllegalArgumentException("You cannot send a friend request to yourself.")

        val existingSnap = db.collection("friend_relations")
            .whereArrayContains("participantUids", uid)
            .get()
            .await()
        val existing = existingSnap.documents
            .mapNotNull { it.toFriendRelationEntity() }
            .firstOrNull {
                (it.requesterId == uid && it.receiverId == target.userId) ||
                    (it.requesterId == target.userId && it.receiverId == uid)
            }
        if (existing != null && existing.status == FriendRelationEntity.STATUS_ACCEPTED) {
            throw IllegalStateException("You are already friends with ${target.username}.")
        }
        if (existing != null && existing.status == FriendRelationEntity.STATUS_PENDING) {
            throw IllegalStateException("A friend request is already pending.")
        }

        val relationId = "${uid}_${target.userId}"
        db.collection("friend_relations").document(relationId).set(
            mapOf(
                "relationId" to relationId,
                "participantUids" to listOf(uid, target.userId),
                "requesterId" to uid,
                "receiverId" to target.userId,
                "status" to FriendRelationEntity.STATUS_PENDING,
                "updatedAt" to FieldValue.serverTimestamp()
            )
        ).await()

        db.collection("users").document(target.userId).collection("notifications").add(
            mapOf(
                "targetUserId" to target.userId,
                "senderId" to uid,
                "type" to NotificationEntity.TYPE_FRIEND_REQUEST,
                "title" to "New Friend Request",
                "body" to "${sender.username} (ID: ${sender.displayIdBadge()}) wants to connect with you.".take(500),
                "referenceId" to relationId,
                "isRead" to false,
                "createdAt" to FieldValue.serverTimestamp()
            )
        ).await()
        Unit
    }.recoverCatching { throw IllegalStateException(FirestoreErrorHandler.toUserMessage(it)) }

    suspend fun respondToFriendRequest(uid: String, relationId: String, accept: Boolean): Result<Unit> = runCatching {
        val relRef = db.collection("friend_relations").document(relationId)
        val relation = db.runTransaction { tx ->
            val rel = tx.get(relRef).toFriendRelationEntity()
                ?: throw IllegalStateException("Friend request not found.")
            if (rel.receiverId != uid) {
                throw IllegalStateException("Only the recipient can respond to this request.")
            }
            val newStatus = if (accept) FriendRelationEntity.STATUS_ACCEPTED else FriendRelationEntity.STATUS_DECLINED
            tx.update(relRef, mapOf("status" to newStatus, "updatedAt" to FieldValue.serverTimestamp()))
            rel
        }.await()

        if (accept && relation.status != FriendRelationEntity.STATUS_ACCEPTED) {
            val receiver = sync.getUser(uid)
            runCatching {
                db.collection("users").document(relation.requesterId).collection("notifications").add(
                    mapOf(
                        "targetUserId" to relation.requesterId,
                        "senderId" to uid,
                        "type" to NotificationEntity.TYPE_FRIEND_REQUEST,
                        "title" to "Friend Request Accepted",
                        "body" to "${receiver?.username ?: uid} accepted your friend request.".take(500),
                        "referenceId" to uid,
                        "isRead" to false,
                        "createdAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }
        }
        Unit
    }.recoverCatching { throw IllegalStateException(FirestoreErrorHandler.toUserMessage(it)) }

    suspend fun sendDirectMessage(uid: String, receiverId: String, text: String, imageUri: String?): Result<Unit> = runCatching {
        val cleanText = text.trim()
        if (cleanText.isEmpty() && imageUri.isNullOrBlank()) {
            throw IllegalArgumentException("Message cannot be empty.")
        }
        val sender = sync.getUser(uid) ?: throw IllegalStateException("Sender not found.")
        val receiver = sync.findPublicUserByIdOrDisplayId(receiverId)
            ?: throw IllegalStateException("Recipient not found.")
        if (receiver.userId == uid) throw IllegalArgumentException("Cannot message yourself.")

        val convId = SecurityHelper.conversationIdFor(uid, receiver.userId)
        val dmMap = mutableMapOf<String, Any>(
            "conversationId" to convId,
            "participantUids" to listOf(uid, receiver.userId),
            "senderId" to uid,
            "receiverId" to receiver.userId,
            "text" to cleanText.take(1000),
            "isRead" to false,
            "createdAt" to FieldValue.serverTimestamp()
        )
        imageUri?.takeIf { it.isNotBlank() }?.let { dmMap["imageUri"] = it.take(1024) }
        db.collection("direct_messages").add(dmMap).await()

        val preview = if (!imageUri.isNullOrBlank() && cleanText.isEmpty()) "Sent a photo" else cleanText
        db.collection("users").document(receiver.userId).collection("notifications").add(
            mapOf(
                "targetUserId" to receiver.userId,
                "senderId" to uid,
                "type" to NotificationEntity.TYPE_MESSAGE,
                "title" to "Message from ${sender.username}".take(140),
                "body" to preview.take(500),
                "referenceId" to uid,
                "isRead" to false,
                "createdAt" to FieldValue.serverTimestamp()
            )
        ).await()
        Unit
    }.recoverCatching { throw IllegalStateException(FirestoreErrorHandler.toUserMessage(it)) }

    suspend fun markConversationRead(uid: String, otherUserId: String) {
        runCatching {
            val convId = SecurityHelper.conversationIdFor(uid, otherUserId)
            val unread = db.collection("direct_messages")
                .whereArrayContains("participantUids", uid)
                .whereEqualTo("conversationId", convId)
                .whereEqualTo("receiverId", uid)
                .whereEqualTo("isRead", false)
                .get()
                .await()
            if (!unread.isEmpty) {
                val batch = db.batch()
                unread.documents.forEach { doc -> batch.update(doc.reference, "isRead", true) }
                batch.commit().await()
            }
        }
    }

    suspend fun markAllNotificationsRead(uid: String) {
        runCatching {
            val unread = db.collection("users").document(uid).collection("notifications")
                .whereEqualTo("isRead", false)
                .get()
                .await()
            if (!unread.isEmpty) {
                val batch = db.batch()
                unread.documents.forEach { doc -> batch.update(doc.reference, "isRead", true) }
                batch.commit().await()
            }
        }
    }

    suspend fun markNotificationRead(uid: String, numericId: Long) {
        val docId = sync.notifDocIdsByNumericId[numericId] ?: return
        runCatching {
            db.collection("users").document(uid).collection("notifications")
                .document(docId)
                .update("isRead", true)
                .await()
        }
    }

    private fun requireVerifiedAdmin(fbUser: FirebaseUser?) {
        if (!sync.isVerifiedMasterAdmin(fbUser)) {
            throw SecurityException("Access denied: Owner ID only.")
        }
    }

    suspend fun adminAdjustUserCoins(fbUser: FirebaseUser?, targetUserId: String, deltaCoins: Long, note: String): Result<String> = runCatching {
        requireVerifiedAdmin(fbUser)
        val userRef = db.collection("users").document(targetUserId)
        val txRef = userRef.collection("wallet_transactions").document()
        val (username, actualDelta) = db.runTransaction { tx ->
            val target = tx.get(userRef).toUserEntity()
                ?: throw IllegalArgumentException("User ID $targetUserId not found.")
            val nextCoins = sync.clampAddCoins(target.coins, deltaCoins)
            val delta = nextCoins - target.coins
            if (delta != 0L) {
                tx.update(userRef, mapOf("coins" to nextCoins, "updatedAt" to FieldValue.serverTimestamp()))
                tx.set(txRef, mapOf("userId" to targetUserId, "title" to "Admin: $note".take(140), "amount" to delta, "createdAt" to FieldValue.serverTimestamp()))
            }
            target.username to delta
        }.await()
        val sign = if (actualDelta >= 0) "+" else "-"
        "$username: $sign${KokRepository.formatMillions(abs(actualDelta))} coins updated."
    }.recoverCatching { throw IllegalStateException(FirestoreErrorHandler.toUserMessage(it)) }

    suspend fun adminSetUserVip(fbUser: FirebaseUser?, targetUserId: String, targetTier: String): Result<String> = runCatching {
        requireVerifiedAdmin(fbUser)
        if (targetTier !in setOf(UserEntity.VIP_NONE, UserEntity.VIP_GOLD, UserEntity.VIP_SVIP)) {
            throw IllegalArgumentException("Invalid VIP tier.")
        }
        val userRef = db.collection("users").document(targetUserId)
        val publicRef = db.collection("public_users").document(targetUserId)
        val username = db.runTransaction { tx ->
            val target = tx.get(userRef).toUserEntity()
                ?: throw IllegalArgumentException("User ID $targetUserId not found.")
            tx.update(userRef, mapOf("vipTier" to targetTier, "updatedAt" to FieldValue.serverTimestamp()))
            tx.set(publicRef, FirestoreModels.publicUserMap(target.copy(vipTier = targetTier)))
            target.username
        }.await()
        "$username set to $targetTier."
    }.recoverCatching { throw IllegalStateException(FirestoreErrorHandler.toUserMessage(it)) }

    suspend fun adminBoostRoomRocket(fbUser: FirebaseUser?, roomId: String, addCoins: Long): Result<String> = runCatching {
        requireVerifiedAdmin(fbUser)
        val roomRef = db.collection("rooms").document(roomId)
        val msgRef = roomRef.collection("messages").document()
        val (roomName, newCoins, newLevel) = db.runTransaction { tx ->
            val room = tx.get(roomRef).toRoomEntity()
                ?: throw IllegalArgumentException("Room $roomId not found.")
            val nextCoins = (room.rocketCoins + addCoins).coerceAtLeast(0L)
            val nextLevel = RoomEntity.ROCKET_MILESTONES.count { nextCoins >= it }
            tx.update(roomRef, mapOf("rocketCoins" to nextCoins, "rocketLevel" to nextLevel.toLong(), "updatedAt" to FieldValue.serverTimestamp()))
            tx.set(msgRef, mapOf(
                "roomId" to roomId,
                "senderId" to "SYSTEM",
                "senderName" to "ADMIN BOOST",
                "text" to "Master Admin boosted Rocket to ${KokRepository.formatMillions(nextCoins)} (Lv.$nextLevel)!",
                "createdAt" to FieldValue.serverTimestamp()
            ))
            Triple(room.name, nextCoins, nextLevel)
        }.await()
        "$roomName: Rocket Lv.$newLevel (${KokRepository.formatMillions(newCoins)})."
    }.recoverCatching { throw IllegalStateException(FirestoreErrorHandler.toUserMessage(it)) }

    suspend fun adminResetRoomRocket(fbUser: FirebaseUser?, roomId: String): Result<String> = runCatching {
        requireVerifiedAdmin(fbUser)
        val roomRef = db.collection("rooms").document(roomId)
        val room = roomRef.get().await().toRoomEntity()
            ?: throw IllegalArgumentException("Room $roomId not found.")
        roomRef.update(mapOf("rocketCoins" to 0L, "rocketLevel" to 0L, "updatedAt" to FieldValue.serverTimestamp())).await()
        "${room.name}: Rocket reset to Lv.0."
    }.recoverCatching { throw IllegalStateException(FirestoreErrorHandler.toUserMessage(it)) }

    suspend fun adminCloseRoom(fbUser: FirebaseUser?, roomId: String): Result<String> = runCatching {
        requireVerifiedAdmin(fbUser)
        val roomRef = db.collection("rooms").document(roomId)
        val room = roomRef.get().await().toRoomEntity()
            ?: throw IllegalArgumentException("Room $roomId not found.")
        val members = roomRef.collection("members").get().await()
        val messages = roomRef.collection("messages").get().await()
        val batch = db.batch()
        members.documents.forEach { batch.delete(it.reference) }
        messages.documents.forEach { batch.delete(it.reference) }
        batch.delete(roomRef)
        batch.commit().await()
        "Room \"${room.name}\" (${room.roomId}) closed."
    }.recoverCatching { throw IllegalStateException(FirestoreErrorHandler.toUserMessage(it)) }

    suspend fun adminSendGlobalBroadcast(fbUser: FirebaseUser?, title: String, message: String): Result<Int> = runCatching {
        requireVerifiedAdmin(fbUser)
        val senderUid = fbUser!!.uid
        val cleanTitle = title.trim().ifBlank { "KOK Official Announcement" }.take(140)
        val cleanBody = message.trim()
        if (cleanBody.length < 3) throw IllegalArgumentException("Please enter an announcement message (min 3 chars).")
        val usersSnap = db.collection("public_users")
            .whereGreaterThan("userId", "")
            .limit(200)
            .get()
            .await()
        val recipientIds = usersSnap.documents.map { it.id }.distinct()
        recipientIds.chunked(400).forEach { chunk ->
            val batch = db.batch()
            chunk.forEach { targetId ->
                val ref = db.collection("users").document(targetId).collection("notifications").document()
                batch.set(ref, mapOf(
                    "targetUserId" to targetId,
                    "senderId" to senderUid,
                    "type" to NotificationEntity.TYPE_ACCOUNT_UPDATE,
                    "title" to cleanTitle,
                    "body" to cleanBody.take(500),
                    "referenceId" to "ADMIN_BROADCAST",
                    "isRead" to false,
                    "createdAt" to FieldValue.serverTimestamp()
                ))
            }
            batch.commit().await()
        }
        recipientIds.size
    }.recoverCatching { throw IllegalStateException(FirestoreErrorHandler.toUserMessage(it)) }

    suspend fun adminClearGreedyHistory(fbUser: FirebaseUser?): Result<Unit> = runCatching {
        requireVerifiedAdmin(fbUser)
        val docs = db.collection("greedy_bet_history").limit(400).get().await().documents
        docs.chunked(400).forEach { chunk ->
            val batch = db.batch()
            chunk.forEach { batch.delete(it.reference) }
            batch.commit().await()
        }
        Unit
    }.recoverCatching { throw IllegalStateException(FirestoreErrorHandler.toUserMessage(it)) }
}
