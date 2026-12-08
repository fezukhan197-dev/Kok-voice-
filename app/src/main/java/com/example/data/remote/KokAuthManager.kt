package com.example.data.remote

import android.app.Activity
import android.content.Context
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.NoCredentialException
import com.example.R
import com.example.data.local.UserEntity
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.FirebaseException
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.PhoneAuthCredential
import com.google.firebase.auth.PhoneAuthOptions
import com.google.firebase.auth.PhoneAuthProvider
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.tasks.await
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

sealed interface PhoneStartResult {
    data class CodeSent(val verificationId: String, val resendToken: PhoneAuthProvider.ForceResendingToken) : PhoneStartResult
    data class AutoVerified(val user: FirebaseUser) : PhoneStartResult
}

class KokAuthManager(private val context: Context) {
    val firebaseAuth: FirebaseAuth = FirebaseAuth.getInstance()
    private val credentialManager = CredentialManager.create(context)

    fun authStateFlow(): Flow<FirebaseUser?> = callbackFlow {
        val listener = FirebaseAuth.AuthStateListener { auth ->
            trySend(auth.currentUser)
        }
        firebaseAuth.addAuthStateListener(listener)
        trySend(firebaseAuth.currentUser)
        awaitClose {
            firebaseAuth.removeAuthStateListener(listener)
        }
    }

    fun currentUser(): FirebaseUser? = firebaseAuth.currentUser

    suspend fun signInWithGoogle(activity: Activity, autoSelectOnly: Boolean = false): Result<FirebaseUser> {
        return runCatching {
            val webClientId = context.getString(R.string.default_web_client_id)
            val option = if (autoSelectOnly) {
                GetGoogleIdOption.Builder()
                    .setFilterByAuthorizedAccounts(true)
                    .setServerClientId(webClientId)
                    .setAutoSelectEnabled(true)
                    .build()
            } else {
                GetSignInWithGoogleOption.Builder(webClientId).build()
            }

            val request = GetCredentialRequest.Builder()
                .addCredentialOption(option)
                .build()

            val response = credentialManager.getCredential(
                request = request,
                context = activity
            )

            val googleIdCred = GoogleIdTokenCredential.createFrom(response.credential.data)
            val firebaseCred = GoogleAuthProvider.getCredential(googleIdCred.idToken, null)
            val authResult = firebaseAuth.signInWithCredential(firebaseCred).await()
            val user = authResult.user
                ?: throw IllegalStateException("Google Sign-In completed without a valid account.")
            user
        }.recoverCatching { err ->
            when (err) {
                is GetCredentialCancellationException ->
                    throw IllegalStateException("Google Sign-In was cancelled.")
                is NoCredentialException ->
                    throw IllegalStateException("No Google account is configured on this device.")
                else -> throw IllegalStateException(
                    FirestoreErrorHandler.toUserMessage(err, "Google Sign-In failed.")
                )
            }
        }
    }

    suspend fun verifyOwnerGoogleAccount(activity: Activity): Result<FirebaseUser> {
        val signInRes = signInWithGoogle(activity, autoSelectOnly = false)
        return signInRes.mapCatching { fbUser ->
            val email = fbUser.email?.trim().orEmpty()
            val verified = fbUser.isEmailVerified
            if (!email.equals(UserEntity.MASTER_ADMIN_EMAIL, ignoreCase = true) || !verified) {
                throw SecurityException("Access denied: This Google account is not the verified Owner ID.")
            }
            fbUser
        }
    }

    suspend fun startPhoneVerification(
        activity: Activity,
        phoneE164: String,
        forceResendToken: PhoneAuthProvider.ForceResendingToken? = null
    ): Result<PhoneStartResult> = suspendCancellableCoroutine { cont ->
        val callbacks = object : PhoneAuthProvider.OnVerificationStateChangedCallbacks() {
            override fun onVerificationCompleted(credential: PhoneAuthCredential) {
                firebaseAuth.signInWithCredential(credential)
                    .addOnSuccessListener { result ->
                        val user = result.user
                        if (cont.isActive) {
                            if (user != null) {
                                cont.resume(Result.success(PhoneStartResult.AutoVerified(user)))
                            } else {
                                cont.resume(Result.failure(IllegalStateException("Phone verification failed.")))
                            }
                        }
                    }
                    .addOnFailureListener { err ->
                        if (cont.isActive) {
                            cont.resume(
                                Result.failure(
                                    IllegalStateException(
                                        FirestoreErrorHandler.toUserMessage(err, "Phone verification failed.")
                                    )
                                )
                            )
                        }
                    }
            }

            override fun onVerificationFailed(e: FirebaseException) {
                if (cont.isActive) {
                    cont.resume(
                        Result.failure(
                            IllegalStateException(
                                FirestoreErrorHandler.toUserMessage(e, "Could not send SMS verification code.")
                            )
                        )
                    )
                }
            }

            override fun onCodeSent(
                verificationId: String,
                token: PhoneAuthProvider.ForceResendingToken
            ) {
                if (cont.isActive) {
                    cont.resume(Result.success(PhoneStartResult.CodeSent(verificationId, token)))
                }
            }
        }

        val builder = PhoneAuthOptions.newBuilder(firebaseAuth)
            .setPhoneNumber(phoneE164)
            .setTimeout(60L, TimeUnit.SECONDS)
            .setActivity(activity)
            .setCallbacks(callbacks)

        if (forceResendToken != null) {
            builder.setForceResendingToken(forceResendToken)
        }

        PhoneAuthProvider.verifyPhoneNumber(builder.build())
    }

    suspend fun verifyPhoneSmsCode(verificationId: String, smsCode: String): Result<FirebaseUser> {
        return runCatching {
            val cleaned = smsCode.filter { it.isDigit() }
            if (cleaned.length != 6) {
                throw IllegalArgumentException("Please enter the 6-digit SMS code.")
            }
            val credential = PhoneAuthProvider.getCredential(verificationId, cleaned)
            val result = firebaseAuth.signInWithCredential(credential).await()
            result.user ?: throw IllegalStateException("Phone sign-in failed.")
        }.recoverCatching { err ->
            throw IllegalStateException(
                FirestoreErrorHandler.toUserMessage(err, "Invalid SMS verification code.")
            )
        }
    }

    suspend fun signOut() {
        runCatching { firebaseAuth.signOut() }
        runCatching { credentialManager.clearCredentialState(ClearCredentialStateRequest()) }
    }

    suspend fun deleteAuthAccount(): Result<Unit> {
        return runCatching {
            firebaseAuth.currentUser?.delete()?.await()
            Unit
        }
    }
}
