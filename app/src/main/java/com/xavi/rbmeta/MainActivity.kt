package com.xavi.rbmeta

import android.Manifest
import android.app.AlertDialog
import android.content.ClipData
import android.content.ContentValues
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.activity.OnBackPressedCallback
import android.graphics.Bitmap
import android.os.Bundle
import android.provider.MediaStore
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.meta.wearable.dat.camera.Camera
import com.meta.wearable.dat.camera.addCamera
import com.meta.wearable.dat.camera.types.AudioCodec
import com.meta.wearable.dat.camera.types.AudioSampleRate
import com.meta.wearable.dat.camera.types.PhotoData
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.StreamState
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.session.DeviceSessionState
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.core.types.RegistrationState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

class MainActivity : ComponentActivity() {
    private lateinit var status: TextView
    private lateinit var linkButton: Button
    private lateinit var photoButton: Button
    private lateinit var videoButton: Button
    private var busy = false
    private lateinit var meetingButton: Button
    private lateinit var preview: ImageView
    private lateinit var previewHint: TextView
    private var stopMeeting: CompletableDeferred<Unit>? = null
    @Volatile private var showVideo = false
    private var registered = false
    private var stopRecording: CompletableDeferred<Unit>? = null
    private var pending: () -> Unit = {}
    private var ready = false

    private val bluetooth =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
            if (ok) initSdk() else say("Falta el permiso de Bluetooth")
        }

    private val cameraPermission =
        registerForActivityResult(Wearables.RequestPermissionContract()) { result ->
            result.onSuccess {
                if (it == PermissionStatus.Granted) pending() else say("Permiso de cámara denegado")
            }.onFailure { e, _ -> say(e.description) }
        }

    private val micPermission =
        registerForActivityResult(Wearables.RequestPermissionContract()) { result ->
            result.onSuccess {
                if (it == PermissionStatus.Granted) pending() else say("Permiso de micrófono denegado")
            }.onFailure { e, _ -> say(e.description) }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        status = TextView(this).apply { textSize = 18f; gravity = Gravity.CENTER }
        linkButton = Button(this).apply {
            text = "Vincular gafas"
            textSize = 12f
            isEnabled = false
            setOnClickListener { Wearables.startRegistration(this@MainActivity) }
        }
        photoButton = Button(this).apply {
            text = "Hacer foto"
            textSize = 26f
            setOnClickListener {
                withPermissions(false) { takePhoto() }
            }
        }
        videoButton = Button(this).apply {
            text = "Grabar vídeo"
            textSize = 26f
            setOnClickListener {
                val current = stopRecording
                if (current != null) current.complete(Unit)
                else withPermissions(true) { recordVideo() }
            }
        }
        meetingButton = Button(this).apply {
            textSize = 20f
            setOnClickListener {
                val current = stopMeeting
                if (current != null) current.complete(Unit)
                else withPermissions(true) { recordMeeting() }
            }
        }
        preview = ImageView(this)
        previewHint = TextView(this).apply { gravity = Gravity.CENTER; setTextColor(Color.WHITE) }
        val box = FrameLayout(this).apply {
            setBackgroundColor(Color.DKGRAY)
            addView(preview, -1, -1)
            addView(previewHint, -1, -1)
            setOnClickListener {
                if (stopMeeting != null) {
                    showVideo = !showVideo
                    updatePreview()
                }
            }
        }
        // Atrás no cierra la app mientras se graba una reunión
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (stopMeeting != null) moveTaskToBack(true) else finish()
            }
        })
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            setPadding(48, 48, 48, 48)
            addView(linkButton, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.END })
            addView(status, -1, 140)
            addView(box, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(photoButton, -1, 180)
            addView(videoButton, -1, 180)
            addView(meetingButton, -1, 180)
        })
        refresh()
        bluetooth.launch(Manifest.permission.BLUETOOTH_CONNECT)
    }

    override fun onStop() {
        super.onStop()
        stopRecording?.complete(Unit)
    }

    private fun refresh() {
        linkButton.isEnabled = ready && !registered
        linkButton.text = if (registered) "Gafas vinculadas ✓" else "Vincular gafas"
        photoButton.isEnabled = registered && !busy
        videoButton.isEnabled = registered && (!busy || stopRecording != null)
        videoButton.text = if (stopRecording != null) "Parar vídeo" else "Grabar vídeo"
        meetingButton.isEnabled = registered && (!busy || stopMeeting != null)
        meetingButton.text =
            if (stopMeeting != null) "Parar Stream&Audio" else "Stream&Audio Recording"
        updatePreview()
    }

    private fun say(text: String) { status.text = text }

    private fun updatePreview() {
        if (!showVideo) preview.setImageDrawable(null)
        previewHint.text = when {
            stopMeeting == null -> "Vídeo desactivado"
            showVideo -> ""
            else -> "Vídeo oculto. Toca para verlo"
        }
    }

    private fun initSdk() {
        if (ready) return
        Wearables.initialize(this).onFailure { e, _ -> say(e.description) }
        ready = true
        lifecycleScope.launch {
            Wearables.registrationState.collect {
                registered = it == RegistrationState.REGISTERED
                if (!busy) say(if (registered) "Listo" else "Pulsa Vincular gafas")
                refresh()
            }
        }
    }

    private fun withPermissions(audio: Boolean, action: () -> Unit) {
        lifecycleScope.launch {
            Wearables.checkPermissionStatus(Permission.CAMERA)
                .onSuccess {
                    if (it != PermissionStatus.Granted) {
                        pending = { withPermissions(audio, action) }
                        cameraPermission.launch(Permission.CAMERA)
                    } else if (!audio) {
                        action()
                    } else {
                        Wearables.checkPermissionStatus(Permission.MICROPHONE)
                            .onSuccess { mic ->
                                if (mic == PermissionStatus.Granted) action()
                                else {
                                    pending = action
                                    micPermission.launch(Permission.MICROPHONE)
                                }
                            }
                            .onFailure { e, _ -> say(e.description) }
                    }
                }
                .onFailure { e, _ -> say(e.description) }
        }
    }

    // Abre sesión y cámara, ejecuta la acción y lo cierra todo
    private fun withCamera(config: StreamConfiguration, action: suspend (DeviceSession, Camera) -> Unit) {
        if (busy) return
        busy = true
        refresh()
        say("Conectando...")
        lifecycleScope.launch {
            var session: DeviceSession? = null
            var cam: Camera? = null
            try {
                Wearables.createSession(AutoDeviceSelector()).fold(
                    onSuccess = { session = it },
                    onFailure = { e, _ -> say(e.description) },
                )
                val s = session ?: return@launch
                val errors = launch { s.errors.collect { say(it.description) } }
                try {
                    s.start()
                    withTimeout(20_000) { s.state.first { it == DeviceSessionState.STARTED } }
                    s.addCamera(config).fold(
                        onSuccess = { cam = it },
                        onFailure = { e, _ -> say(e.description) },
                    )
                    cam?.let { action(s, it) }
                } finally {
                    errors.cancel()
                }
            } catch (e: TimeoutCancellationException) {
                say("Las gafas no responden. Ábrelas y póntelas")
            } catch (e: Exception) {
                say("Error: ${e.message}")
            } finally {
                cam?.stop()
                session?.stop()
                busy = false
                refresh()
            }
        }
    }

    private suspend fun startStream(cam: Camera) {
        cam.stream.start().onFailure { e, _ -> say(e.description) }
        withTimeout(20_000) { cam.stream.state.first { it == StreamState.STREAMING } }
    }

    private fun takePhoto() =
        withCamera(StreamConfiguration(videoQuality = VideoQuality.HIGH, frameRate = 15)) { _, cam ->
            startStream(cam)
            say("Disparando...")
            cam.stream.capturePhoto()
                .onSuccess { save(it) }
                .onFailure { e, _ -> say(e.description) }
        }

    private fun recordVideo() {
        val config = StreamConfiguration(
            videoQuality = VideoQuality.MEDIUM,
            frameRate = 24,
            compressVideo = true,
            audioCodec = AudioCodec.PCM(AudioSampleRate.RATE_16000, 1),
        )
        withCamera(config) { session, cam ->
            val recorder = Recorder(applicationContext)
            val stop = CompletableDeferred<Unit>()
            // Hay que escuchar antes de iniciar el stream
            val video = lifecycleScope.launch(Dispatchers.IO, CoroutineStart.UNDISPATCHED) {
                cam.stream.videoStream.collect { recorder.addVideo(it) }
            }
            val audio = lifecycleScope.launch(Dispatchers.IO, CoroutineStart.UNDISPATCHED) {
                cam.stream.audioStream.collect { recorder.addAudio(it.buffer, it.presentationTimeUs) }
            }
            var watchers = emptyList<kotlinx.coroutines.Job>()
            try {
                startStream(cam)
                stopRecording = stop
                refresh()
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                say("● Grabando")
                // Si las gafas cortan la sesión, guardamos lo grabado
                watchers = listOf(
                    lifecycleScope.launch {
                        session.state.first { it == DeviceSessionState.STOPPED }
                        stop.complete(Unit)
                    },
                    lifecycleScope.launch {
                        cam.stream.state.first { it == StreamState.STOPPED || it == StreamState.CLOSED }
                        stop.complete(Unit)
                    },
                )
                stop.await()
            } finally {
                stopRecording = null
                videoButton.isEnabled = false
                videoButton.text = "Guardando..."
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                watchers.forEach { it.cancel() }
                video.cancelAndJoin()
                audio.cancelAndJoin()
                say("Guardando...")
                say(withContext(Dispatchers.IO) { recorder.finish() })
            }
        }
    }

    private fun recordMeeting() {
        val config = StreamConfiguration(
            videoQuality = VideoQuality.LOW,
            frameRate = 15,
            audioCodec = AudioCodec.PCM(AudioSampleRate.RATE_16000, 1),
        )
        withCamera(config) { session, cam ->
            val recorder = WavRecorder(applicationContext)
            val stop = CompletableDeferred<Unit>()
            showVideo = false
            val audio = lifecycleScope.launch(Dispatchers.IO, CoroutineStart.UNDISPATCHED) {
                cam.stream.audioStream.collect { recorder.add(it.buffer) }
            }
            val video = lifecycleScope.launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) {
                cam.stream.videoStream.collect { frame ->
                    if (showVideo) {
                        val image = toBitmap(frame.buffer, frame.width, frame.height)
                        withContext(Dispatchers.Main) {
                            if (showVideo) preview.setImageBitmap(image)
                        }
                    }
                }
            }
            var watchers = emptyList<kotlinx.coroutines.Job>()
            try {
                startForegroundService(Intent(this, MeetingService::class.java))
                startStream(cam)
                stopMeeting = stop
                refresh()
                say("● Grabando reunión")
                watchers = listOf(
                    lifecycleScope.launch {
                        session.state.first { it == DeviceSessionState.STOPPED }
                        stop.complete(Unit)
                    },
                    lifecycleScope.launch {
                        cam.stream.state.collect {
                            when (it) {
                                StreamState.PAUSED -> say("En pausa (toca la patilla para seguir)")
                                StreamState.STREAMING -> say("● Grabando reunión")
                                StreamState.STOPPED, StreamState.CLOSED -> stop.complete(Unit)
                                else -> Unit
                            }
                        }
                    },
                )
                stop.await()
            } finally {
                stopMeeting = null
                showVideo = false
                updatePreview()
                meetingButton.isEnabled = false
                meetingButton.text = "Guardando..."
                watchers.forEach { it.cancel() }
                // NonCancellable: guardar aunque se cierre la pantalla
                withContext(NonCancellable) {
                    video.cancelAndJoin()
                    audio.cancelAndJoin()
                    val uri = withContext(Dispatchers.IO) { recorder.finish() }
                    stopService(Intent(this@MainActivity, MeetingService::class.java))
                    if (uri == null) say("No se recibió audio")
                    else {
                        say("Audio guardado en Música/RBMeta")
                        askToShare(uri)
                    }
                }
            }
        }
    }

    private fun askToShare(uri: Uri) {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle("¿Compartir audio?")
            .setNegativeButton("No compartir", null)
            .setPositiveButton("Compartir") { _, _ ->
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "audio/wav"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newRawUri("audio", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(send, "Compartir audio"))
            }
            .show()
    }

    private fun save(photo: PhotoData) {
        val heic = photo is PhotoData.HEIC
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME,
                "RBMeta_${System.currentTimeMillis()}.${if (heic) "heic" else "jpg"}")
            put(MediaStore.Images.Media.MIME_TYPE, if (heic) "image/heic" else "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/RBMeta")
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return say("No se pudo guardar")
        contentResolver.openOutputStream(uri)?.use { out ->
            when (photo) {
                is PhotoData.Bitmap -> photo.bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)
                is PhotoData.HEIC -> {
                    val data = photo.data.duplicate()
                    val bytes = ByteArray(data.remaining())
                    data.get(bytes)
                    out.write(bytes)
                }
            }
        }
        say("Foto guardada en Imágenes/RBMeta")
    }
}
