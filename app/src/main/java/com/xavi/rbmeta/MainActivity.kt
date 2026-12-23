package com.xavi.rbmeta

import android.Manifest
import android.content.ContentValues
import android.graphics.Bitmap
import android.os.Bundle
import android.provider.MediaStore
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.meta.wearable.dat.camera.addCamera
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
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

class MainActivity : ComponentActivity() {
    private lateinit var status: TextView
    private lateinit var linkButton: Button
    private lateinit var photoButton: Button
    private var ready = false

    private val bluetooth =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
            if (ok) initSdk() else say("Falta el permiso de Bluetooth")
        }

    private val camera =
        registerForActivityResult(Wearables.RequestPermissionContract()) { result ->
            result.onSuccess {
                if (it == PermissionStatus.Granted) takePhoto() else say("Permiso de cámara denegado")
            }.onFailure { e, _ -> say(e.description) }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        status = TextView(this).apply { textSize = 18f; gravity = Gravity.CENTER }
        linkButton = Button(this).apply {
            text = "Vincular gafas"
            isEnabled = false
            setOnClickListener { Wearables.startRegistration(this@MainActivity) }
        }
        photoButton = Button(this).apply {
            text = "Hacer foto"
            textSize = 28f
            isEnabled = false
            setOnClickListener { checkAndShoot() }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
            addView(status, -1, -2)
            addView(linkButton, -1, -2)
            addView(photoButton, -1, 400)
        })
        bluetooth.launch(Manifest.permission.BLUETOOTH_CONNECT)
    }

    private fun say(text: String) { status.text = text }

    private fun initSdk() {
        if (ready) return
        Wearables.initialize(this).onFailure { e, _ -> say(e.description) }
        ready = true
        linkButton.isEnabled = true
        lifecycleScope.launch {
            Wearables.registrationState.collect {
                val registered = it == RegistrationState.REGISTERED
                photoButton.isEnabled = registered
                say(if (registered) "Gafas vinculadas" else "Pulsa Vincular gafas")
            }
        }
    }

    private fun checkAndShoot() {
        lifecycleScope.launch {
            Wearables.checkPermissionStatus(Permission.CAMERA)
                .onSuccess {
                    if (it == PermissionStatus.Granted) takePhoto() else camera.launch(Permission.CAMERA)
                }
                .onFailure { e, _ -> say(e.description) }
        }
    }

    // Abre la sesión, dispara y la cierra: ahorra batería de las gafas
    private fun takePhoto() {
        photoButton.isEnabled = false
        say("Conectando...")
        lifecycleScope.launch {
            var session: DeviceSession? = null
            try {
                Wearables.createSession(AutoDeviceSelector()).fold(
                    onSuccess = { session = it },
                    onFailure = { e, _ -> say(e.description) },
                )
                val s = session ?: return@launch
                launch { s.errors.collect { say(it.description) } }.also { errors ->
                    try {
                        shoot(s)
                    } finally {
                        errors.cancel()
                    }
                }
            } catch (e: TimeoutCancellationException) {
                say("Las gafas no responden. Ábrelas y póntelas")
            } catch (e: Exception) {
                say("Error: ${e.message}")
            } finally {
                session?.stop()
                photoButton.isEnabled = true
            }
        }
    }

    private suspend fun shoot(session: DeviceSession) {
        session.start()
        withTimeout(20_000) { session.state.first { it == DeviceSessionState.STARTED } }
        var added: com.meta.wearable.dat.camera.Camera? = null
        session.addCamera(StreamConfiguration(videoQuality = VideoQuality.HIGH, frameRate = 15)).fold(
            onSuccess = { added = it },
            onFailure = { e, _ -> say(e.description) },
        )
        val cam = added ?: return
        try {
            cam.stream.start().onFailure { e, _ -> say(e.description) }
            withTimeout(20_000) { cam.stream.state.first { it == StreamState.STREAMING } }
            say("Disparando...")
            cam.stream.capturePhoto()
                .onSuccess { save(it) }
                .onFailure { e, _ -> say(e.description) }
        } finally {
            cam.stop()
        }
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
