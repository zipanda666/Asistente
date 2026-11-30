package pe.utp.asistente

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.view.KeyEvent
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var vista: PreviewView
    private lateinit var overlay: OverlayView
    private lateinit var estado: TextView
    private lateinit var bAuto: Button
    private lateinit var catalogo: Catalogo
    private var detector: Detector? = null

    private var tts: TextToSpeech? = null
    private var ttsListo = false
    private var pendiente: String? = null
    private var reconocedor: SpeechRecognizer? = null

    private val hiloCamara = Executors.newSingleThreadExecutor()
    @Volatile private var auto = false
    @Volatile private var pedirUna = false
    @Volatile private var buscando: String? = null
    @Volatile private var ultimoTexto = ""
    private val ultimoAnuncio = HashMap<String, Long>()

    private val permisos = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        if (r[Manifest.permission.CAMERA] == true) iniciarCamara()
        else hablar("Necesito el permiso de la cámara para funcionar. Actívelo en los ajustes de la aplicación.")
    }

    private val permisoMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) escuchar()
        else hablar("Sin el permiso del micrófono no puedo escuchar. Actívelo en Ajustes, Aplicaciones, Asistente, Permisos.")
    }

    // Plan B: ventana de dictado de Google, cuando el reconocimiento "en segundo plano" no está disponible
    private val dictado = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val l = r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
        if (r.resultCode == RESULT_OK && !l.isNullOrEmpty()) interpretar(l[0])
        else hablar("No escuché nada. Intente de nuevo.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        vista = findViewById(R.id.vista); overlay = findViewById(R.id.overlay); estado = findViewById(R.id.estado)
        bAuto = findViewById(R.id.bAuto)
        findViewById<Button>(R.id.bVer).setOnClickListener { pedirUna = true }
        bAuto.setOnClickListener { alternarAuto() }
        findViewById<Button>(R.id.bHablar).setOnClickListener { escuchar() }
        findViewById<Button>(R.id.bAyuda).setOnClickListener { ayuda() }

        tts = TextToSpeech(this, this)
        catalogo = Catalogo(this)
        try {
            detector = Detector(this, catalogo.claves())
        } catch (e: Exception) {
            mostrar("No se pudo cargar el modelo: ${e.message}")
            return
        }
        permisos.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
    }

    // ---------- Voz de salida ----------
    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) { mostrar("No hay voz de síntesis disponible."); return }
        val t = tts ?: return
        for (loc in listOf(Locale("es", "PE"), Locale("es", "MX"), Locale("es", "ES"), Locale("es"))) {
            val r = t.setLanguage(loc)
            if (r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED) break
        }
        ttsListo = true
        hablar(pendiente ?: "Listo. Presione el botón Hablar, o la tecla de bajar volumen, y diga qué hay. Diga ayuda para escuchar las opciones.")
        pendiente = null
    }

    private fun mostrar(t: String) { runOnUiThread { estado.text = t } }

    private fun hablar(texto: String, interrumpir: Boolean = true) {
        ultimoTexto = texto; mostrar(texto)
        if (!ttsListo) { pendiente = texto; return }
        tts?.speak(texto, if (interrumpir) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, "msg")
    }

    // ---------- Cámara + detección ----------
    private fun iniciarCamara() {
        val futuro = ProcessCameraProvider.getInstance(this)
        futuro.addListener({
            val proveedor = futuro.get()
            val preview = Preview.Builder().build().also { it.setSurfaceProvider(vista.surfaceProvider) }
            val analisis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()
            analisis.setAnalyzer(hiloCamara) { img ->
                try {
                    val det = detector
                    if (det != null) {
                        var bmp = img.toBitmap()
                        val rot = img.imageInfo.rotationDegrees
                        if (rot != 0) {
                            val m = Matrix().apply { postRotate(rot.toFloat()) }
                            bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                        }
                        val dets = det.detectar(bmp)
                        for (d in dets) d.etiqueta = catalogo.item(d.clase)?.nombre ?: d.clase
                        runOnUiThread { overlay.actualizar(dets, bmp.width, bmp.height) }
                        procesar(dets)
                    }
                } catch (e: Exception) {
                    mostrar("Error al analizar la imagen: ${e.message}")
                } finally {
                    img.close()
                }
            }
            proveedor.unbindAll()
            proveedor.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analisis)
        }, ContextCompat.getMainExecutor(this))
    }

    private fun posicion(d: Deteccion): String {
        val cx = (d.x1 + d.x2) / 2
        return if (cx < 0.33f) "a la izquierda" else if (cx > 0.66f) "a la derecha" else "al frente"
    }

    private fun cercania(d: Deteccion): String {
        val area = (d.x2 - d.x1) * (d.y2 - d.y1)
        return if (area > 0.35f) "muy cerca" else if (area > 0.10f) "cerca" else "lejos"
    }

    private fun frase(d: Deteccion): String {
        val p = catalogo.item(d.clase)?.precioKg
        val precio = if (p != null) ", aproximadamente ${Catalogo.precioHablado(p)} el kilo" else ""
        return "${d.etiqueta} ${posicion(d)}, ${cercania(d)}$precio"
    }

    private fun procesar(dets: List<Deteccion>) {
        val grandes = dets.sortedByDescending { (it.x2 - it.x1) * (it.y2 - it.y1) }
        if (pedirUna) {
            pedirUna = false
            if (grandes.isEmpty()) hablar("No veo ninguna fruta. Mueva despacio la cámara.")
            else hablar((if (grandes.size > 1) "Veo ${grandes.size} objetos. " else "") +
                    grandes.take(3).joinToString(". ") { frase(it) } + ".")
            return
        }
        if (!auto || (tts?.isSpeaking == true)) return
        val objetivo = buscando
        val lista = if (objetivo != null) grandes.filter { norm(it.etiqueta).contains(objetivo) } else grandes
        val ahora = System.currentTimeMillis()
        val nuevos = lista.filter { ahora - (ultimoAnuncio[it.clase + posicion(it)] ?: 0L) > 8000 }.take(2)
        if (nuevos.isNotEmpty()) {
            nuevos.forEach { ultimoAnuncio[it.clase + posicion(it)] = ahora }
            hablar(nuevos.joinToString(". ") { frase(it) } + ".", false)
            if (objetivo != null) buscando = null
        }
    }

    private fun alternarAuto() {
        auto = !auto; if (!auto) buscando = null
        ultimoAnuncio.clear()
        runOnUiThread { bAuto.text = if (auto) "Detener automático" else "Modo automático" }
        hablar(if (auto) "Modo automático activado." else "Modo automático detenido.")
    }

    private fun ayuda() = hablar(
        "Puede decir: qué hay, para describir lo que ve la cámara. Busca y el nombre de una fruta, " +
                "por ejemplo busca plátano. Automático, para avisar mientras mueve la cámara. Detener. Repetir. Y ayuda. " +
                "También puede usar la tecla de bajar volumen para hablar.")

    // ---------- Comandos de voz ----------
    private fun norm(s: String) = Normalizer.normalize(s.lowercase(Locale.ROOT), Normalizer.Form.NFD)
        .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "").trim()

    private fun interpretar(texto: String) {
        val t = norm(texto)
        val busca = Regex("(?:busca|buscar|encuentra|donde esta)\\s+(?:el |la |los |las |un |una )?(.+)").find(t)
        when {
            Regex("que hay|que ves|que veo|que tengo|describe|mira").containsMatchIn(t) -> pedirUna = true
            busca != null -> { buscando = busca.groupValues[1].trim(); auto = true
                runOnUiThread { bAuto.text = "Detener automático" }
                hablar("Buscando ${busca.groupValues[1].trim()}. Mueva despacio la cámara.") }
            Regex("automatico|continuo|activa").containsMatchIn(t) -> if (!auto) alternarAuto()
            Regex("detener|deten|parar|para|basta|silencio").containsMatchIn(t) -> { tts?.stop(); if (auto) alternarAuto() }
            Regex("repite|repetir|otra vez").containsMatchIn(t) -> hablar(ultimoTexto)
            Regex("ayuda|opciones|comandos").containsMatchIn(t) -> ayuda()
            else -> hablar("No entendí $texto. Diga ayuda para escuchar las opciones.")
        }
    }

    private fun intentoVoz() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "es-PE")
        .putExtra(RecognizerIntent.EXTRA_PROMPT, "Diga un comando")

    private fun escucharConDialogo() {
        try { dictado.launch(intentoVoz()) }
        catch (e: ActivityNotFoundException) {
            hablar("Este teléfono no tiene servicio de reconocimiento de voz. Instale o active la aplicación de Google y vuelva a intentar.")
        }
    }

    private fun escuchar() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permisoMic.launch(Manifest.permission.RECORD_AUDIO); return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { escucharConDialogo(); return }
        tts?.stop()
        reconocedor?.destroy()
        reconocedor = SpeechRecognizer.createSpeechRecognizer(this).also { rec ->
            rec.setRecognitionListener(object : RecognitionListener {
                override fun onResults(r: android.os.Bundle?) {
                    val l = r?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    if (!l.isNullOrEmpty()) interpretar(l[0]) else hablar("No escuché nada. Intente de nuevo.")
                }
                override fun onError(error: Int) {
                    when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                            hablar("No escuché nada. Intente de nuevo.")
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> permisoMic.launch(Manifest.permission.RECORD_AUDIO)
                        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER ->
                            hablar("No hay internet para reconocer la voz. Conéctese e intente de nuevo.")
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> hablar("El reconocimiento está ocupado. Intente de nuevo.")
                        else -> {   // 5 cliente, 3 audio, 12/13 idioma no disponible, etc.: se prueba con la ventana de Google
                            mostrar("Error de voz código $error")
                            escucharConDialogo()
                        }
                    }
                }
                override fun onReadyForSpeech(p: android.os.Bundle?) { mostrar("Escuchando…") }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(v: Float) {}
                override fun onBufferReceived(b: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(p: android.os.Bundle?) {}
                override fun onEvent(t: Int, p: android.os.Bundle?) {}
            })
            rec.startListening(intentoVoz())
        }
    }

    // Tecla de bajar volumen = hablar (útil sin ver la pantalla)
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) { escuchar(); return true }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        super.onDestroy()
        reconocedor?.destroy(); tts?.shutdown(); detector?.cerrar(); hiloCamara.shutdown()
    }
}