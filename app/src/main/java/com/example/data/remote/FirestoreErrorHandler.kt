package com.example.data.remote

import android.util.Log
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

enum class OperationType(val value: String) {
    CREATE("create"),
    UPDATE("update"),
    DELETE("delete"),
    LIST("list"),
    GET("get"),
    WRITE("write"),
}

object FirestoreErrorHandler {
    fun handleFirestoreError(
        exception: Throwable,
        operationType: OperationType,
        path: String?
    ): String {
        val causes = generateSequence(exception) { it.cause }
        val rootError = causes.firstOrNull { it is FirebaseFirestoreException }
            ?: causes.firstOrNull { it !is CancellationException }
            ?: exception

        val currentUser = runCatching { FirebaseAuth.getInstance().currentUser }.getOrNull()
        val providerInfoList = currentUser?.providerData?.map { provider ->
            JSONObject().apply {
                put("providerId", provider.providerId)
                put("email", provider.email)
            }
        } ?: emptyList()

        val authInfoJson = JSONObject().apply {
            put("userId", currentUser?.uid)
            put("email", currentUser?.email)
            put("emailVerified", currentUser?.isEmailVerified)
            put("tenantId", currentUser?.tenantId)
            put("providerInfo", JSONArray(providerInfoList))
        }

        val errorInfoJson = JSONObject().apply {
            put("error", rootError.message ?: rootError.toString())
            put("operationType", operationType.value)
            put("path", path)
            put("authInfo", authInfoJson)
        }

        val jsonString = errorInfoJson.toString()
        runCatching { Log.e("FirestoreError", "Firestore Error: $jsonString") }
        return jsonString
    }

    fun toUserMessage(
        throwable: Throwable,
        fallback: String = "Cloud operation failed.",
        operationType: OperationType = OperationType.WRITE,
        path: String? = null
    ): String {
        val root = generateSequence(throwable) { it.cause }
            .firstOrNull { it is FirebaseFirestoreException || it is FirebaseAuthException || it is FirebaseNetworkException }
            ?: throwable

        if (root is FirebaseFirestoreException) {
            handleFirestoreError(root, operationType, path)
        }

        return when (root) {
            is SecurityException -> root.message ?: "Access denied."
            is IllegalArgumentException -> root.message ?: fallback
            is IllegalStateException -> root.message ?: fallback
            is FirebaseFirestoreException -> when (root.code) {
                FirebaseFirestoreException.Code.PERMISSION_DENIED ->
                    "You do not have permission for this action. Please verify your signed-in account."
                FirebaseFirestoreException.Code.UNAVAILABLE,
                FirebaseFirestoreException.Code.DEADLINE_EXCEEDED ->
                    "Network unavailable. Changes could not sync with cloud."
                FirebaseFirestoreException.Code.ABORTED ->
                    "Another member updated this seat or room at the same time. Please try again."
                FirebaseFirestoreException.Code.NOT_FOUND ->
                    "The requested record was closed or no longer exists."
                FirebaseFirestoreException.Code.ALREADY_EXISTS ->
                    "This record already exists."
                else -> fallback
            }
            is FirebaseAuthException -> when (root.errorCode) {
                "ERROR_NETWORK_REQUEST_FAILED" -> "Network error during authentication. Check your connection."
                "ERROR_INVALID_VERIFICATION_CODE" -> "Invalid verification code. Please check the SMS code."
                "ERROR_SESSION_EXPIRED" -> "Verification session expired. Request a new code."
                "ERROR_TOO_MANY_REQUESTS" -> "Too many attempts. Please wait a moment and try again."
                else -> root.localizedMessage ?: "Authentication failed."
            }
            is FirebaseNetworkException -> "Network connection required to sign in."
            else -> root.localizedMessage?.takeIf { it.isNotBlank() } ?: fallback
        }
    }
}
