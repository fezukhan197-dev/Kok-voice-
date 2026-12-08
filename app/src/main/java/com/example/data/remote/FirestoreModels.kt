package com.example.data.remote

import com.example.data.local.DirectMessageEntity
import com.example.data.local.FriendRelationEntity
import com.example.data.local.GreedyBetHistoryEntity
import com.example.data.local.NotificationEntity
import com.example.data.local.RoomChatMessageEntity
import com.example.data.local.RoomEntity
import com.example.data.local.RoomMemberEntity
import com.example.data.local.UserEntity
import com.example.data.local.WalletTransactionEntity
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import java.util.Locale

object FirestoreModels {
    private val ESTIMATE = DocumentSnapshot.ServerTimestampBehavior.ESTIMATE

    fun stableNumericId(docId: String): Long {
        var hash = 1125899906842597L
        for (ch in docId) {
            hash = hash * 31L + ch.code
        }
        return hash and Long.MAX_VALUE
    }

    private fun DocumentSnapshot.readTimestampMillis(field: String, fallback: Long = System.currentTimeMillis()): Long {
        val raw = get(field, ESTIMATE)
        return when (raw) {
            is Timestamp -> raw.toDate().time
            is Number -> raw.toLong()
            else -> fallback
        }
    }

    fun DocumentSnapshot.toUserEntity(): UserEntity? {
        if (!exists()) return null
        val uid = getString("userId")?.takeIf { it.isNotBlank() } ?: id
        val username = getString("username")?.takeIf { it.isNotBlank() } ?: return null
        return UserEntity(
            userId = uid,
            email = getString("email").orEmpty(),
            username = username,
            bio = getString("bio").orEmpty(),
            avatarUri = getString("avatarUri"),
            passwordHash = "",
            passwordSalt = "",
            onlineStatus = getString("onlineStatus") ?: UserEntity.STATUS_ONLINE,
            followersCount = (getLong("followersCount") ?: 0L).toInt(),
            followingCount = (getLong("followingCount") ?: 0L).toInt(),
            createdAt = readTimestampMillis("createdAt"),
            coins = getLong("coins") ?: UserEntity.WELCOME_BONUS_COINS,
            vipTier = getString("vipTier") ?: UserEntity.VIP_NONE,
            lastDailyClaimAt = getLong("lastDailyClaimAt") ?: 0L,
            redeemedInviteCode = getString("redeemedInviteCode"),
            authProvider = getString("authProvider") ?: UserEntity.PROVIDER_GOOGLE,
            phoneNumber = getString("phoneNumber"),
            kokDisplayId = getString("kokDisplayId").orEmpty()
        )
    }

    fun DocumentSnapshot.toPublicUserEntity(): UserEntity? {
        if (!exists()) return null
        val uid = getString("userId")?.takeIf { it.isNotBlank() } ?: id
        val username = getString("username")?.takeIf { it.isNotBlank() } ?: return null
        return UserEntity(
            userId = uid,
            email = "",
            username = username,
            bio = getString("bio").orEmpty(),
            avatarUri = getString("avatarUri"),
            passwordHash = "",
            passwordSalt = "",
            onlineStatus = getString("onlineStatus") ?: UserEntity.STATUS_ONLINE,
            followersCount = (getLong("followersCount") ?: 0L).toInt(),
            followingCount = (getLong("followingCount") ?: 0L).toInt(),
            createdAt = readTimestampMillis("updatedAt"),
            coins = 0L,
            vipTier = getString("vipTier") ?: UserEntity.VIP_NONE,
            lastDailyClaimAt = 0L,
            redeemedInviteCode = null,
            authProvider = getString("authProvider") ?: UserEntity.PROVIDER_GOOGLE,
            phoneNumber = null,
            kokDisplayId = getString("kokDisplayId").orEmpty()
        )
    }

    fun DocumentSnapshot.toRoomEntity(): RoomEntity? {
        if (!exists()) return null
        val status = getString("status") ?: "LIVE"
        if (status != "LIVE") return null
        val rid = getString("roomId")?.takeIf { it.isNotBlank() } ?: id
        val name = getString("name")?.takeIf { it.isNotBlank() } ?: return null
        return RoomEntity(
            roomId = rid,
            name = name,
            description = getString("description").orEmpty(),
            category = getString("category") ?: RoomEntity.CATEGORY_POPULAR,
            topic = getString("topic") ?: "Social",
            coverUri = getString("coverUri") ?: RoomEntity.COVER_STUDIO,
            ownerId = getString("ownerId").orEmpty(),
            ownerName = getString("ownerName").orEmpty(),
            ownerAvatarUri = getString("ownerAvatarUri"),
            isPrivate = getBoolean("isPrivate") ?: false,
            passwordHash = getString("passwordHash"),
            passwordSalt = getString("passwordSalt"),
            onlineCount = (getLong("onlineCount") ?: 1L).toInt().coerceAtLeast(0),
            createdAt = readTimestampMillis("createdAt"),
            rocketCoins = getLong("rocketCoins") ?: 0L,
            rocketLevel = (getLong("rocketLevel") ?: 0L).toInt()
        )
    }

    fun DocumentSnapshot.toRoomMemberEntity(roomId: String): RoomMemberEntity? {
        if (!exists()) return null
        val uid = getString("userId")?.takeIf { it.isNotBlank() } ?: id
        val username = getString("username")?.takeIf { it.isNotBlank() } ?: return null
        return RoomMemberEntity(
            roomId = getString("roomId") ?: roomId,
            userId = uid,
            username = username,
            avatarUri = getString("avatarUri"),
            role = getString("role") ?: RoomMemberEntity.ROLE_MEMBER,
            isMutedBySelf = getBoolean("isMutedBySelf") ?: false,
            isMutedByHost = getBoolean("isMutedByHost") ?: false,
            isSpeaking = getBoolean("isSpeaking") ?: false,
            joinedAt = readTimestampMillis("joinedAt"),
            seatIndex = (getLong("seatIndex") ?: -1L).toInt(),
            vipTier = getString("vipTier") ?: UserEntity.VIP_NONE,
            kokDisplayId = getString("kokDisplayId").orEmpty()
        )
    }

    fun DocumentSnapshot.toRoomChatMessageEntity(roomId: String): RoomChatMessageEntity? {
        if (!exists()) return null
        val text = getString("text") ?: return null
        return RoomChatMessageEntity(
            id = stableNumericId(id),
            roomId = getString("roomId") ?: roomId,
            senderId = getString("senderId").orEmpty(),
            senderName = getString("senderName").orEmpty(),
            text = text,
            timestamp = readTimestampMillis("createdAt")
        )
    }

    fun DocumentSnapshot.toFriendRelationEntity(): FriendRelationEntity? {
        if (!exists()) return null
        val relId = getString("relationId") ?: id
        return FriendRelationEntity(
            relationId = relId,
            requesterId = getString("requesterId").orEmpty(),
            receiverId = getString("receiverId").orEmpty(),
            status = getString("status") ?: FriendRelationEntity.STATUS_PENDING,
            updatedAt = readTimestampMillis("updatedAt")
        )
    }

    fun DocumentSnapshot.toDirectMessageEntity(): DirectMessageEntity? {
        if (!exists()) return null
        return DirectMessageEntity(
            id = stableNumericId(id),
            conversationId = getString("conversationId").orEmpty(),
            senderId = getString("senderId").orEmpty(),
            receiverId = getString("receiverId").orEmpty(),
            text = getString("text").orEmpty(),
            imageUri = getString("imageUri"),
            isRead = getBoolean("isRead") ?: false,
            timestamp = readTimestampMillis("createdAt")
        )
    }

    fun DocumentSnapshot.toNotificationEntity(): NotificationEntity? {
        if (!exists()) return null
        return NotificationEntity(
            id = stableNumericId(id),
            targetUserId = getString("targetUserId").orEmpty(),
            type = getString("type") ?: NotificationEntity.TYPE_ACCOUNT_UPDATE,
            title = getString("title").orEmpty(),
            body = getString("body").orEmpty(),
            referenceId = getString("referenceId"),
            isRead = getBoolean("isRead") ?: false,
            timestamp = readTimestampMillis("createdAt")
        )
    }

    fun DocumentSnapshot.toWalletTransactionEntity(): WalletTransactionEntity? {
        if (!exists()) return null
        return WalletTransactionEntity(
            id = stableNumericId(id),
            userId = getString("userId").orEmpty(),
            title = getString("title").orEmpty(),
            amount = getLong("amount") ?: 0L,
            timestamp = readTimestampMillis("createdAt")
        )
    }

    fun DocumentSnapshot.toGreedyBetHistoryEntity(): GreedyBetHistoryEntity? {
        if (!exists()) return null
        return GreedyBetHistoryEntity(
            id = stableNumericId(id),
            userId = getString("userId").orEmpty(),
            roomId = getString("roomId").orEmpty(),
            gameName = getString("gameName").orEmpty(),
            winningOption = getString("winningOption").orEmpty(),
            winningMultiplier = (getLong("winningMultiplier") ?: 1L).toInt(),
            betsSummary = getString("betsSummary").orEmpty(),
            totalBetCoins = getLong("totalBetCoins") ?: 0L,
            payoutCoins = getLong("payoutCoins") ?: 0L,
            timestamp = readTimestampMillis("createdAt")
        )
    }

    fun userCreateMap(
        uid: String,
        kokDisplayId: String,
        username: String,
        bio: String,
        avatarUri: String?,
        email: String,
        phoneNumber: String?,
        authProvider: String,
        coins: Long,
        vipTier: String
    ): Map<String, Any> {
        return mapOf(
            "userId" to uid,
            "kokDisplayId" to kokDisplayId,
            "username" to username.take(40),
            "bio" to bio.take(240),
            "avatarUri" to avatarUri?.take(1024),
            "email" to email.take(160),
            "phoneNumber" to phoneNumber?.take(32),
            "onlineStatus" to UserEntity.STATUS_ONLINE,
            "followersCount" to 0L,
            "followingCount" to 0L,
            "coins" to coins,
            "vipTier" to vipTier,
            "lastDailyClaimAt" to 0L,
            "authProvider" to authProvider,
            "createdAt" to FieldValue.serverTimestamp(),
            "updatedAt" to FieldValue.serverTimestamp()
        ).filterValues { it != null }.mapValues { it.value!! }
    }

    fun publicUserMap(user: UserEntity): Map<String, Any> {
        return mapOf(
            "userId" to user.userId,
            "kokDisplayId" to user.displayIdBadge(),
            "username" to user.username.take(40),
            "usernameLower" to user.username.trim().lowercase(Locale.US).take(40),
            "bio" to user.bio.take(240),
            "avatarUri" to user.avatarUri?.take(1024),
            "onlineStatus" to user.onlineStatus,
            "followersCount" to user.followersCount.toLong(),
            "followingCount" to user.followingCount.toLong(),
            "vipTier" to user.vipTier,
            "authProvider" to user.authProvider,
            "updatedAt" to FieldValue.serverTimestamp()
        ).filterValues { it != null }.mapValues { it.value!! }
    }
}
