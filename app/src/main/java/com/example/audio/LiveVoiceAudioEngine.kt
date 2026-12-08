package com.example.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import androidx.core.content.ContextCompat
import com.example.BuildConfig
import io.agora.rtc2.ChannelMediaOptions
import io.agora.rtc2.Constants
import io.agora.rtc2.IRtcEngineEventHandler
import io.agora.rtc2.RtcEngine
import io.agora.rtc2.RtcEngineConfig
import io.agora.rtc2.UserInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.sin

sealed interface VoiceConnectionState {
    data object Idle : VoiceConnectionState
    data object Connecting : VoiceConnectionState
    data class Connected(val roomId: String, val remotePeerCount: Int) : VoiceConnectionState
    data class Reconnecting(val roomId: String) : VoiceConnectionState
    data class Unconfigured(val message: String) : VoiceConnectionState
    data class Error(val message: String) : VoiceConnectionState
}

/**
 * Real-time two-way voice audio engine backed by Agora Voice SDK (io.agora.rtc2)
 * and Android AudioManager communication routing, plus local arcade sound effects.
 */
class LiveVoiceAudioEngine(private val context: Context) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val tokenClient = VoiceTokenClient()
    private val engineMutex = Mutex()

    private var rtcEngine: RtcEngine? = null
    private var tokenProvider: (suspend (Boolean) -> String?)? = null
    private var currentRoomId: String? = null
    private var currentUid: String? = null
    private var currentUnmuted: Boolean = false
    private var currentHighQuality: Boolean = true
    private var gameMusicJob: Job? = null

    private val uidToAccount = ConcurrentHashMap<Int, String>()
    private val remoteNumericUids = ConcurrentHashMap.newKeySet<Int>()

    private val _connectionState = MutableStateFlow<VoiceConnectionState>(VoiceConnectionState.Idle)
    val connectionState: StateFlow<VoiceConnectionState> = _connectionState.asStateFlow()

    private val _micLevel = MutableStateFlow(0f)
    val micLevel: StateFlow<Float> = _micLevel.asStateFlow()

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val _remoteSpeakingUids = MutableStateFlow<Set<String>>(emptySet())
    val remoteSpeakingUids: StateFlow<Set<String>> = _remoteSpeakingUids.asStateFlow()

    private val _isSpeakerOn = MutableStateFlow(true)
    val isSpeakerOn: StateFlow<Boolean> = _isSpeakerOn.asStateFlow()

    private val _isGameMusicEnabled = MutableStateFlow(true)
    val isGameMusicEnabled: StateFlow<Boolean> = _isGameMusicEnabled.asStateFlow()

    fun hasRecordPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun configureSession(speakerOn: Boolean) {
        _isSpeakerOn.value = speakerOn
        runCatching {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            applySpeakerRouting(speakerOn)
            rtcEngine?.setEnableSpeakerphone(speakerOn)
        }
    }

    fun setSpeakerOn(enabled: Boolean) {
        _isSpeakerOn.value = enabled
        runCatching {
            applySpeakerRouting(enabled)
            rtcEngine?.setEnableSpeakerphone(enabled)
        }
    }

    @Suppress("DEPRECATION")
    private fun applySpeakerRouting(enabled: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (enabled) {
                val speaker = audioManager.availableCommunicationDevices
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                if (speaker != null) {
                    audioManager.setCommunicationDevice(speaker)
                }
            } else {
                audioManager.clearCommunicationDevice()
            }
        } else {
            audioManager.isSpeakerphoneOn = enabled
        }
    }

    fun joinVoiceChannel(
        roomId: String,
        userId: String,
        unmuted: Boolean,
        highQualityAudio: Boolean,
        idTokenProvider: suspend (forceRefresh: Boolean) -> String?
    ) {
        tokenProvider = idTokenProvider
        currentUnmuted = unmuted
        currentHighQuality = highQualityAudio

        scope.launch {
            engineMutex.withLock {
                if (currentRoomId == roomId && currentUid == userId && rtcEngine != null &&
                    (_connectionState.value is VoiceConnectionState.Connected ||
                        _connectionState.value is VoiceConnectionState.Connecting)
                ) {
                    applyLocalMuteLocked(unmuted)
                    return@withLock
                }

                leaveChannelLocked()
                configureSession(_isSpeakerOn.value)

                val appId = BuildConfig.AGORA_APP_ID.trim()
                val tokenServerUrl = BuildConfig.VOICE_TOKEN_SERVER_URL.trim()
                if (appId.isEmpty() ||
                    appId == "YOUR_AGORA_APP_ID" ||
                    tokenServerUrl.isEmpty() ||
                    tokenServerUrl == "YOUR_VOICE_TOKEN_SERVER_URL"
                ) {
                    _connectionState.value = VoiceConnectionState.Unconfigured(
                        "Live two-way voice requires AGORA_APP_ID and VOICE_TOKEN_SERVER_URL in Secrets."
                    )
                    return@withLock
                }

                _connectionState.value = VoiceConnectionState.Connecting
                val idToken = idTokenProvider(false)
                if (idToken.isNullOrBlank()) {
                    _connectionState.value = VoiceConnectionState.Error("Sign-in token unavailable for voice connection.")
                    return@withLock
                }

                val tokenResult = tokenClient.fetchVoiceToken(roomId, idToken)
                val tokenPayload = tokenResult.getOrElse { err ->
                    _connectionState.value = VoiceConnectionState.Error(
                        err.message ?: "Unable to obtain voice room token."
                    )
                    return@withLock
                }

                val resolvedAppId = tokenPayload.appId.ifBlank { appId }
                val engine = runCatching {
                    val config = RtcEngineConfig().apply {
                        mContext = context.applicationContext
                        mAppId = resolvedAppId
                        mEventHandler = rtcEventHandler
                        mChannelProfile = Constants.CHANNEL_PROFILE_COMMUNICATION
                    }
                    RtcEngine.create(config)
                }.getOrElse { err ->
                    _connectionState.value = VoiceConnectionState.Error(
                        err.message ?: "Failed to initialize Agora voice engine."
                    )
                    return@withLock
                }

                rtcEngine = engine
                currentRoomId = roomId
                currentUid = userId

                runCatching {
                    engine.setChannelProfile(Constants.CHANNEL_PROFILE_COMMUNICATION)
                    engine.enableAudio()
                    engine.setAudioProfile(
                        if (highQualityAudio) Constants.AUDIO_PROFILE_MUSIC_HIGH_QUALITY_STEREO
                        else Constants.AUDIO_PROFILE_SPEECH_STANDARD,
                        Constants.AUDIO_SCENARIO_CHATROOM
                    )
                    engine.enableAudioVolumeIndication(250, 3, true)
                    engine.setDefaultAudioRoutetoSpeakerphone(_isSpeakerOn.value)
                    engine.setEnableSpeakerphone(_isSpeakerOn.value)

                    val canPublish = unmuted && hasRecordPermission()
                    engine.muteLocalAudioStream(!canPublish)

                    val options = ChannelMediaOptions().apply {
                        autoSubscribeAudio = true
                        publishMicrophoneTrack = canPublish
                        channelProfile = Constants.CHANNEL_PROFILE_COMMUNICATION
                        clientRoleType = Constants.CLIENT_ROLE_BROADCASTER
                    }

                    val rc = engine.joinChannelWithUserAccount(
                        tokenPayload.token,
                        roomId,
                        userId,
                        options
                    )
                    if (rc != 0) {
                        _connectionState.value = VoiceConnectionState.Error("Failed to join voice channel (code $rc).")
                    }
                }.onFailure { err ->
                    _connectionState.value = VoiceConnectionState.Error(
                        err.message ?: "Error joining voice channel."
                    )
                }
            }
        }
    }

    fun updateLocalMicMute(unmuted: Boolean) {
        currentUnmuted = unmuted
        scope.launch {
            engineMutex.withLock {
                applyLocalMuteLocked(unmuted)
            }
        }
    }

    private fun applyLocalMuteLocked(unmuted: Boolean) {
        val canPublish = unmuted && hasRecordPermission()
        val engine = rtcEngine
        if (engine != null) {
            runCatching {
                engine.muteLocalAudioStream(!canPublish)
                engine.updateChannelMediaOptions(
                    ChannelMediaOptions().apply {
                        autoSubscribeAudio = true
                        publishMicrophoneTrack = canPublish
                    }
                )
            }
        }
        if (!canPublish) {
            _micLevel.value = 0f
            _isSpeaking.value = false
        }
    }

    private val rtcEventHandler = object : IRtcEngineEventHandler() {
        override fun onJoinChannelSuccess(channel: String?, uid: Int, elapsed: Int) {
            val rid = channel ?: currentRoomId.orEmpty()
            _connectionState.value = VoiceConnectionState.Connected(rid, remoteNumericUids.size)
            runCatching { rtcEngine?.setEnableSpeakerphone(_isSpeakerOn.value) }
        }

        override fun onUserJoined(uid: Int, elapsed: Int) {
            remoteNumericUids.add(uid)
            val rid = currentRoomId ?: return
            if (_connectionState.value is VoiceConnectionState.Connected) {
                _connectionState.value = VoiceConnectionState.Connected(rid, remoteNumericUids.size)
            }
        }

        override fun onUserOffline(uid: Int, reason: Int) {
            remoteNumericUids.remove(uid)
            val account = uidToAccount.remove(uid)
            if (account != null) {
                _remoteSpeakingUids.value = _remoteSpeakingUids.value - account
            }
            val rid = currentRoomId ?: return
            if (_connectionState.value is VoiceConnectionState.Connected) {
                _connectionState.value = VoiceConnectionState.Connected(rid, remoteNumericUids.size)
            }
        }

        override fun onUserInfoUpdated(uid: Int, userInfo: UserInfo?) {
            val account = userInfo?.userAccount?.takeIf { it.isNotBlank() } ?: return
            uidToAccount[uid] = account
        }

        override fun onUserMuteAudio(uid: Int, muted: Boolean) {
            if (muted) {
                val account = uidToAccount[uid]
                if (account != null) {
                    _remoteSpeakingUids.value = _remoteSpeakingUids.value - account
                }
            }
        }

        override fun onAudioVolumeIndication(speakers: Array<out AudioVolumeInfo>?, totalVolume: Int) {
            val list = speakers ?: return
            var localVol = 0
            val activeRemote = mutableSetOf<String>()
            for (info in list) {
                if (info.uid == 0) {
                    localVol = info.volume
                } else if (info.volume >= 18) {
                    uidToAccount[info.uid]?.let { activeRemote.add(it) }
                }
            }
            val scaledLocal = if (currentUnmuted && hasRecordPermission()) {
                (localVol / 255f).coerceIn(0f, 1f)
            } else {
                0f
            }
            _micLevel.value = scaledLocal
            _isSpeaking.value = currentUnmuted && hasRecordPermission() && localVol >= 18
            _remoteSpeakingUids.value = activeRemote
        }

        override fun onConnectionStateChanged(state: Int, reason: Int) {
            val rid = currentRoomId ?: return
            when (state) {
                Constants.CONNECTION_STATE_CONNECTING ->
                    _connectionState.value = VoiceConnectionState.Connecting
                Constants.CONNECTION_STATE_CONNECTED ->
                    _connectionState.value = VoiceConnectionState.Connected(rid, remoteNumericUids.size)
                Constants.CONNECTION_STATE_RECONNECTING ->
                    _connectionState.value = VoiceConnectionState.Reconnecting(rid)
                Constants.CONNECTION_STATE_FAILED ->
                    _connectionState.value = VoiceConnectionState.Error("Voice connection lost (reason $reason).")
            }
        }

        override fun onTokenPrivilegeWillExpire(token: String?) {
            renewAgoraToken()
        }

        override fun onRequestToken() {
            renewAgoraToken()
        }

        override fun onError(err: Int) {
            if (err != 0) {
                _connectionState.value = VoiceConnectionState.Error("Voice SDK error ($err).")
            }
        }
    }

    private fun renewAgoraToken() {
        val rid = currentRoomId ?: return
        val provider = tokenProvider ?: return
        scope.launch {
            val idToken = provider(true) ?: return@launch
            tokenClient.fetchVoiceToken(rid, idToken).onSuccess { refreshed ->
                rtcEngine?.renewToken(refreshed.token)
            }
        }
    }

    private fun leaveChannelLocked() {
        runCatching {
            rtcEngine?.leaveChannel()
            RtcEngine.destroy()
        }
        rtcEngine = null
        currentRoomId = null
        currentUid = null
        uidToAccount.clear()
        remoteNumericUids.clear()
        _remoteSpeakingUids.value = emptySet()
        _micLevel.value = 0f
        _isSpeaking.value = false
        _connectionState.value = VoiceConnectionState.Idle
    }

    fun startGameMusic() {
        if (!_isGameMusicEnabled.value) return
        if (gameMusicJob?.isActive == true) return

        gameMusicJob = scope.launch {
            val sampleRate = 22050
            val loopSamples = buildArcadeLoopBuffer(sampleRate)
            val minBufBytes = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(4096)

            val track = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_GAME)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(minBufBytes * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            }.getOrNull() ?: return@launch

            try {
                if (track.state != AudioTrack.STATE_INITIALIZED) {
                    track.release()
                    return@launch
                }
                track.play()
                val chunkSize = 2048
                var offset = 0
                while (isActive && _isGameMusicEnabled.value) {
                    val count = minOf(chunkSize, loopSamples.size - offset)
                    val written = track.write(loopSamples, offset, count)
                    if (written < 0) break
                    offset += count
                    if (offset >= loopSamples.size) offset = 0
                }
            } finally {
                runCatching {
                    if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        track.pause()
                        track.flush()
                        track.stop()
                    }
                    track.release()
                }
            }
        }
    }

    fun stopGameMusic() {
        gameMusicJob?.cancel()
        gameMusicJob = null
    }

    fun toggleGameMusic(playWhenEnabled: Boolean = true) {
        val next = !_isGameMusicEnabled.value
        _isGameMusicEnabled.value = next
        if (next && playWhenEnabled) {
            startGameMusic()
        } else {
            stopGameMusic()
        }
    }

    private fun buildArcadeLoopBuffer(sampleRate: Int): ShortArray {
        val stepDurationSec = 0.25
        val steps = 16
        val samplesPerStep = (sampleRate * stepDurationSec).toInt()
        val buffer = ShortArray(steps * samplesPerStep)
        val bassRoots = doubleArrayOf(110.00, 87.31, 130.81, 98.00)
        val padTriads = arrayOf(
            doubleArrayOf(220.00, 261.63, 329.63),
            doubleArrayOf(174.61, 220.00, 261.63),
            doubleArrayOf(261.63, 329.63, 392.00),
            doubleArrayOf(196.00, 246.94, 293.66)
        )
        val leadNotes = doubleArrayOf(
            440.00, 523.25, 659.25, 523.25,
            349.23, 440.00, 523.25, 659.25,
            523.25, 659.25, 783.99, 659.25,
            392.00, 493.88, 587.33, 783.99
        )
        for (step in 0 until steps) {
            val chordIdx = step / 4
            val bassHz = bassRoots[chordIdx]
            val triad = padTriads[chordIdx]
            val leadHz = leadNotes[step]
            for (i in 0 until samplesPerStep) {
                val globalIdx = step * samplesPerStep + i
                val t = i.toDouble() / sampleRate
                val stepProgress = i.toDouble() / samplesPerStep
                val leadEnv = if (stepProgress < 0.08) stepProgress / 0.08
                else (1.0 - (stepProgress - 0.08) / 0.92).coerceIn(0.0, 1.0)
                val bassEnv = (1.0 - stepProgress * 0.65).coerceIn(0.25, 1.0)
                val padEnv = 0.82 + 0.18 * sin(2.0 * PI * 0.5 * (globalIdx.toDouble() / sampleRate))
                val bass = sin(2.0 * PI * bassHz * t) * 0.30 * bassEnv
                val pad = (sin(2.0 * PI * triad[0] * t) + sin(2.0 * PI * triad[1] * t) + sin(2.0 * PI * triad[2] * t)) * 0.11 * padEnv
                val lead = (sin(2.0 * PI * leadHz * t) + 0.28 * sin(2.0 * PI * leadHz * 2.0 * t)) * 0.20 * leadEnv
                buffer[globalIdx] = ((bass + pad + lead) * 0.18 * Short.MAX_VALUE)
                    .toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
        }
        return buffer
    }

    fun playAcousticCue(frequencyHz: Double = 587.33, durationMs: Int = 90) {
        scope.launch {
            runCatching {
                val sampleRate = 22050
                val count = (sampleRate * durationMs) / 1000
                val samples = ShortArray(count)
                for (i in 0 until count) {
                    val env = if (i < count / 5) i / (count / 5f)
                    else 1f - ((i - count / 5f) / (count * 0.8f)).coerceIn(0f, 1f)
                    samples[i] = (sin(2.0 * PI * frequencyHz * i / sampleRate) * env * 0.22 * Short.MAX_VALUE).toInt().toShort()
                }
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(samples.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                track.write(samples, 0, samples.size)
                track.play()
                delay(durationMs.toLong() + 60L)
                track.stop()
                track.release()
            }
        }
    }

    fun releaseSession() {
        stopGameMusic()
        scope.launch {
            engineMutex.withLock {
                leaveChannelLocked()
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        audioManager.clearCommunicationDevice()
                    } else {
                        @Suppress("DEPRECATION")
                        audioManager.isSpeakerphoneOn = false
                    }
                    audioManager.mode = AudioManager.MODE_NORMAL
                }
            }
        }
    }
}
