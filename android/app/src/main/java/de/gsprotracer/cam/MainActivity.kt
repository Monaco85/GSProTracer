package de.gsprotracer.cam

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class MainActivity : Activity(), HighSpeedRecorder.Listener, PcLink.Listener {

    private lateinit var texture: TextureView
    private lateinit var status: TextView
    private lateinit var ipField: EditText
    private lateinit var btnRotate: Button
    private lateinit var btnLock: Button
    private lateinit var btnDim: Button
    private lateinit var flash: View
    private lateinit var btnDetect: Button
    private lateinit var ballMarker: View

    private lateinit var recorder: HighSpeedRecorder
    private lateinit var link: PcLink
    private lateinit var clipDir: File

    private var camText = "Kamera startet …"
    private var linkText = "PC: –"
    private var clipText = ""
    private var uploadText = ""
    private var locked = false
    private var dimmed = false
    private var resumed = false
    private var updateBusy = false
    @Volatile private var ballType = ""
    @Volatile private var triggerSource = "legacy"
    private val clubAddress = ClubAddress()
    private fun cameraEnabled() = triggerSource == "camera" || (triggerSource == "legacy" && ballType == "foam")
    private val departure = BallDeparture()
    private val patch = IntArray(BallDeparture.PATCH_SIZE * BallDeparture.PATCH_SIZE)
    private var markBall = false
    private var ballPoint: PointF? = null
    private var frameAt = 0L
    private var sampledAt = 0L
    private var captureRaw: Bitmap? = null
    private var captureFrame: Bitmap? = null
    private val clipModes = ConcurrentHashMap<String, String>()

    private val prefs by lazy { getSharedPreferences("settings", Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Einmalig nach dem Update: zurueck auf Querformat (240 fps) - danach gilt wieder die eigene Wahl
        if (!prefs.getBoolean("landscape_v2", false)) {
            prefs.edit().putBoolean("portrait", false).putInt("maxFps", HighSpeedRecorder.TARGET_FPS)
                .putBoolean("landscape_v2", true).apply()
        }
        applyOrientation()
        clipDir = File(getExternalFilesDir(null) ?: filesDir, "clips").apply { mkdirs() }

        buildUi()
        recorder = HighSpeedRecorder(this, this)
        recorder.extraRotation = prefs.getInt("rotation", 0)
        // gespeicherter Fokuspunkt (Ball) - wird nach dem Kamerastart angewendet
        if (prefs.contains("focus_x")) {
            recorder.restoreFocusPoint(android.graphics.PointF(prefs.getFloat("focus_x", .5f), prefs.getFloat("focus_y", .5f)))
        }
        updateFocusButton()
        recorder.maxFps = prefs.getInt("maxFps", HighSpeedRecorder.TARGET_FPS)
        recorder.zoomRatio = prefs.getFloat("zoom", 1f)
        link = PcLink(this)
        link.host = prefs.getString("host", "") ?: ""
        link.captureCode = prefs.getString("code", "") ?: ""
        link.uploadPort = prefs.getInt("upload_port", 8090)
        link.role = prefs.getString("role", "hinten") ?: "hinten"
        updateRoleButton()
        link.start(clipDir)

        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { configureTransform(w, h); startCameraIfReady() }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                resetDeparture()
                configureTransform(w, h)
            }
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) { frameAt = SystemClock.uptimeMillis() }
        }
        updateRotateButton()
        updateFpsButton()
        applyOrientation()
        refreshStatus()
        val ticker = object : Runnable {
            override fun run() { refreshStatus(); status.postDelayed(this, 1000) }
        }
        status.post(ticker)
        texture.post(previewTick)
        texture.post(captureTick)
    }

    // ------------------------------------------------------------------ UI

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        texture = TextureView(this)
        root.addView(texture, FrameLayout.LayoutParams(1, 1, Gravity.CENTER))
        // Antippen = an dieser Stelle (Ball) fest scharfstellen
        texture.setOnTouchListener { v, e ->
            if (e.action == MotionEvent.ACTION_UP) {
                focusAtScreen(e.x, e.y)
                if (markBall) selectBall(e.x, e.y)
                v.performClick()
            }
            true
        }
        root.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            // groesstes 16:9- (quer) bzw. 9:16-Rechteck (hochkant) -> komplettes Bild sichtbar
            val w = r - l; val h = b - t
            val (aw, ah) = if (h > w) Pair(9, 16) else Pair(16, 9)
            val (tw, th) = if (w * ah > h * aw) Pair(h * aw / ah, h) else Pair(w, w * ah / aw)
            val lp = texture.layoutParams as FrameLayout.LayoutParams
            if (lp.width != tw || lp.height != th) {
                lp.width = tw; lp.height = th
                texture.post { texture.layoutParams = lp }
            }
        }

        flash = View(this).apply {
            background = GradientDrawable().apply { setStroke(18, Color.rgb(63, 185, 122)); setColor(Color.TRANSPARENT) }
            alpha = 0f
        }
        root.addView(flash, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        ballMarker = object : View(this) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 3f
            }
            override fun onDraw(canvas: Canvas) {
                val p = ballPoint ?: return
                paint.color = if (departure.ready || clubAddress.state == ClubAddress.State.ADDRESSED) Color.GREEN else Color.YELLOW
                canvas.drawCircle(texture.left + p.x * texture.width, texture.top + p.y * texture.height,
                    11f * resources.displayMetrics.density, paint)
            }
        }
        root.addView(ballMarker, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        status = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            setBackgroundColor(Color.argb(150, 0, 0, 0))
            setPadding(16, 10, 16, 10)
        }
        root.addView(status, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.argb(150, 0, 0, 0))
            setPadding(8, 4, 8, 4)
            gravity = Gravity.CENTER_VERTICAL
        }
        ipField = EditText(this).apply {
            hint = "PC-IP z.B. 192.168.1.20"
            setText(prefs.getString("host", ""))
            setTextColor(Color.WHITE); setHintTextColor(Color.GRAY)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            minWidth = 380
            setOnEditorActionListener { _, _, _ -> applyHost(); true }
        }
        bar.addView(ipField)
        fun button(text: String, onClick: () -> Unit) = Button(this).apply {
            this.text = text; isAllCaps = false; setOnClickListener { onClick() }
        }.also { bar.addView(it) }
        button("Verbinden") { applyHost() }
        btnDetect = button("Ball markieren") { startDeparture() }.apply { visibility = View.GONE }
        button("Testclip") {
            if (link.connected) onTrigger(newShotId("test"), 2.0, 0.8, 0.0)
            else ui { clipText = "Zuerst mit dem Connector verbinden." }
        }
        btnRole = button("Kamera: hinten") { toggleRole() }
        btnOrient = button("") { toggleOrientation() }
        btnRotate = button("Drehung") { cycleRotation() }
        btnLock = button("Belichtung/Fokus sperren") { toggleLock() }
        btnFocus = button("Fokus: automatisch") { focusButton() }
        btnFps = button("") { toggleFps() }
        btnZoom = button("Weitwinkel") { toggleZoom() }.apply { visibility = View.GONE }
        btnDim = button("Display dimmen") { toggleDim() }
        button("Update") { showUpdateDialog() }
        val scroller = android.widget.HorizontalScrollView(this).apply { addView(bar) }
        root.addView(scroller, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        setContentView(root)
    }

    private fun applyHost() {
        val h = ipField.text.toString().trim()
        if (!h.matches(Regex("[A-Za-z0-9.-]+"))) {
            ui { clipText = "IPv4-Adresse oder PC-Namen eingeben." }
            return
        }
        val code = EditText(this).apply {
            hint = "8 Zeichen aus den Connector-Einstellungen"
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            setText(if (h == link.host) link.captureCode else "")
        }
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle("Verbindungscode")
            .setView(code)
            .setPositiveButton("Verbinden", null)
            .setNegativeButton("Abbrechen", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val value = code.text.toString().trim().uppercase(Locale.ROOT)
                if (!value.matches(Regex("[A-F0-9]{8}"))) {
                    code.error = "Code aus den Connector-Einstellungen eingeben"
                    return@setOnClickListener
                }
                prefs.edit().putString("host", h).putString("code", value).apply()
                link.captureCode = value
                link.host = h
                link.reconnect()
                resetDeparture()
                (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                    .hideSoftInputFromWindow(ipField.windowToken, 0)
                ipField.clearFocus()
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private lateinit var btnFocus: Button

    /** Ins Vorschaubild tippen = dort (Ball) fest scharfstellen. */
    private fun focusAtScreen(x: Float, y: Float) {
        if (texture.width == 0 || texture.height == 0 || !::recorder.isInitialized) return
        val p = recorder.toSensorPoint(x / texture.width, y / texture.height, recorder.screenRotation())
        applyFocus(p)
    }

    private fun applyFocus(p: android.graphics.PointF?) {
        if (p == null) prefs.edit().remove("focus_x").remove("focus_y").apply()
        else prefs.edit().putFloat("focus_x", p.x).putFloat("focus_y", p.y).apply()
        recorder.setFocusPoint(p)
        updateFocusButton()
    }

    private fun focusButton() {
        if (recorder.focusPoint != null) applyFocus(null)            // zurueck auf Autofokus
        else android.widget.Toast.makeText(this, "Zum Scharfstellen im Bild auf den Ball tippen", android.widget.Toast.LENGTH_LONG).show()
    }

    private fun updateFocusButton() {
        if (::btnFocus.isInitialized && ::recorder.isInitialized) btnFocus.text =
            if (recorder.focusPoint != null) "Fokus: fest auf Ball ✕" else "Fokus: automatisch"
    }

    override fun onFocusCommand(x: Double, y: Double, auto: Boolean) = ui {
        if (auto) applyFocus(null)
        else applyFocus(recorder.toSensorPoint(x.toFloat(), y.toFloat(), recorder.videoRotation()))
    }

    private lateinit var btnRole: Button

    /** Zwei Handys: eins hinten (Linien, Analyse), eins seitlich im 90-Grad-Winkel. */
    private fun toggleRole() {
        val r = if (link.role == "hinten") "seitlich" else "hinten"
        prefs.edit().putString("role", r).apply()
        link.role = r
        updateRoleButton()
        link.send(statusJson().put("type", "hello"))      // PC sofort informieren
    }

    private fun updateRoleButton() {
        if (::btnRole.isInitialized && ::link.isInitialized) btnRole.text = "Kamera: ${link.role}"
    }

    private lateinit var btnOrient: Button
    private fun isPortrait() = prefs.getBoolean("portrait", false)

    /** Quer (Standard) oder hochkant. Das Video folgt automatisch der Bildschirm-Ausrichtung. */
    private fun applyOrientation() {
        requestedOrientation = if (isPortrait()) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        if (::btnOrient.isInitialized) btnOrient.text = if (isPortrait()) "Format: hochkant" else "Format: quer"
    }

    private fun toggleOrientation() {
        resetDeparture()
        prefs.edit().putBoolean("portrait", !isPortrait()).apply()
        applyOrientation()
        texture.postDelayed({ configureTransform(texture.width, texture.height) }, 400)
    }

    private fun cycleRotation() {
        val r = (prefs.getInt("rotation", 0) + 90) % 360
        prefs.edit().putInt("rotation", r).apply()
        recorder.extraRotation = r
        updateRotateButton()
    }

    private fun updateRotateButton() {
        btnRotate.text = "Video drehen: ${prefs.getInt("rotation", 0)}°"
    }

    private fun toggleLock() {
        locked = !locked
        recorder.setLocked(locked)
        btnLock.text = if (locked) "Sperre lösen" else "Belichtung/Fokus sperren"
    }

    private lateinit var btnFps: Button
    private lateinit var btnZoom: Button

    private fun updateFpsButton() {
        btnFps.text = if (recorder.maxFps >= 240) "Modus: 240 fps / 720p" else "Modus: 120 fps / 1080p"
    }

    /** 240 fps (720p) <-> 120 fps (1080p). Der 1080p-Modus kann einen groesseren Bildausschnitt haben. */
    private fun toggleFps() {
        val v = if (recorder.maxFps >= 240) 120 else 240
        prefs.edit().putInt("maxFps", v).apply()
        recorder.maxFps = v
        updateFpsButton()
        restartCamera()
    }

    private fun restartCamera() {
        resetDeparture()
        recorder.stop()
        camRunning = false
        camText = "Kamera startet neu …"
        texture.postDelayed({ startCameraIfReady() }, 500)
    }

    /** Weitwinkel nur, wenn das Handy einen Zoom < 1,0 fuer Fremd-Apps anbietet. */
    private fun updateZoomButton() {
        val r = recorder.zoomRange
        if (r == null || r.lower >= 0.99f) { btnZoom.visibility = View.GONE; return }
        btnZoom.visibility = View.VISIBLE
        btnZoom.text = if (recorder.zoomRatio < 0.99f) "Zoom: %.1fx (weit)".format(recorder.zoomRatio) else "Zoom: 1x → weiter"
    }

    private fun toggleZoom() {
        val r = recorder.zoomRange ?: return
        resetDeparture()
        val z = if (recorder.zoomRatio < 0.99f) 1f else r.lower
        prefs.edit().putFloat("zoom", z).apply()
        recorder.setZoom(z)
        recorder.zoomRatio = z
        updateZoomButton()
    }

    private fun toggleDim() {
        dimmed = !dimmed
        val lp = window.attributes
        lp.screenBrightness = if (dimmed) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
        btnDim.text = if (dimmed) "Display hell" else "Display dimmen"
    }

    private fun showUpdateDialog() {
        if (updateBusy) {
            ui { clipText = "Die Update-Suche läuft bereits." }
            return
        }
        val updater = Updater(this)
        val status = TextView(this).apply { text = "Installiert: ${updater.installedName()}" }
        val tokenField = EditText(this).apply {
            hint = "GitHub-Token (nur beim privaten Repository)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
            setText(updater.token)
        }
        val padding = (20 * resources.displayMetrics.density).toInt()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, 0)
            addView(status)
            addView(tokenField)
        }
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle("Kamera-App aktualisieren")
            .setView(content)
            .setPositiveButton("Nach Update suchen", null)
            .setNegativeButton("Schließen", null)
            .create()
        dialog.setOnShowListener {
            val action = dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
            var downloaded: File? = null
            action.setOnClickListener {
                val ready = downloaded
                if (ready != null) {
                    runCatching { updater.install(this, ready) }.onSuccess { started ->
                        if (!started) status.text = "Installation aus dieser Quelle erlauben, dann erneut tippen."
                    }.onFailure { status.text = "Android-Installer konnte nicht gestartet werden." }
                    return@setOnClickListener
                }
                val input = tokenField.text.toString()
                updateBusy = true
                action.isEnabled = false
                status.text = "Suche nach neuer Version …"
                Thread({
                    val result = runCatching {
                        updater.token = input
                        val release = updater.latest()
                        if (release.build <= updater.installedBuild()) null
                        else updater.download(release) { progress ->
                            runOnUiThread { if (dialog.isShowing) status.text = "Lade Version ${release.build}: $progress %" }
                        }
                    }
                    runOnUiThread {
                        updateBusy = false
                        if (!dialog.isShowing || isDestroyed) return@runOnUiThread
                        action.isEnabled = true
                        result.onSuccess { apk ->
                            downloaded = apk
                            if (apk == null) status.text = "Die installierte Version ist aktuell."
                            else {
                                status.text = "Update heruntergeladen. Android fragt vor der Installation nach."
                                action.text = "Installieren"
                            }
                        }.onFailure { status.text = it.message ?: "Update fehlgeschlagen." }
                    }
                }, "camera-update").start()
            }
        }
        dialog.show()
    }

    @Suppress("DEPRECATION")
    private fun displayRotation(): Int =
        if (Build.VERSION.SDK_INT >= 30) display?.rotation ?: 1 else windowManager.defaultDisplay.rotation

    /** Kamera liefert Bilder in Sensor-Ausrichtung -> fuer Querformat drehen (Camera2Basic-Logik). */
    private fun configureTransform(viewW: Int, viewH: Int) {
        if (viewW == 0 || viewH == 0) return
        val rotation = displayRotation()
        recorder.displayRotationDeg = rotation * 90
        val size = recorder.mode?.size ?: HighSpeedRecorder.TARGET_SIZE
        val matrix = Matrix()
        val viewRect = RectF(0f, 0f, viewW.toFloat(), viewH.toFloat())
        val bufferRect = RectF(0f, 0f, size.height.toFloat(), size.width.toFloat())
        val cx = viewRect.centerX(); val cy = viewRect.centerY()
        if (rotation == 1 || rotation == 3) {
            bufferRect.offset(cx - bufferRect.centerX(), cy - bufferRect.centerY())
            matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
            val scale = maxOf(viewH.toFloat() / size.height, viewW.toFloat() / size.width)
            matrix.postScale(scale, scale, cx, cy)
            matrix.postRotate(90f * (rotation - 2), cx, cy)
        } else if (rotation == 2) {
            matrix.postRotate(180f, cx, cy)
        }
        viewMatrix = Matrix(matrix)
        texture.setTransform(matrix)
    }

    // ------------------------------------------------------------------ Live-Bild fuer den PC (~5 fps)

    private var viewMatrix = Matrix()
    @Volatile private var previewUntil = 0L
    private val previewWorker = java.util.concurrent.Executors.newSingleThreadExecutor()

    private val previewTick = object : Runnable {
        override fun run() {
            if (android.os.SystemClock.uptimeMillis() < previewUntil && !link.previewBusy) sendPreviewFrame()
            texture.postDelayed(this, 200)
        }
    }

    /**
     * TextureView.getBitmap() liefert das Bild ohne die Drehung der Ansicht (Erfahrung aus Tennisrecord).
     * Deshalb dieselbe Matrix von Hand anwenden, danach die eingestellte Video-Drehung.
     */
    private fun sendPreviewFrame() {
        if (!texture.isAvailable || texture.width == 0) return
        val portrait = texture.height > texture.width
        val w = if (portrait) 360 else 640
        val h = if (portrait) 640 else 360
        val sx = w.toFloat() / texture.width
        val sy = h.toFloat() / texture.height
        val m = Matrix().apply { setScale(1 / sx, 1 / sy); postConcat(viewMatrix); postScale(sx, sy) }
        val raw = texture.getBitmap(w, h) ?: return
        val rot = recorder.extraRotation
        previewWorker.execute {
            try {
                val upright = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
                android.graphics.Canvas(upright).drawBitmap(raw, m, android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
                raw.recycle()
                val out = if (rot != 0) {
                    val r = android.graphics.Bitmap.createBitmap(upright, 0, 0, w, h, Matrix().apply { postRotate(rot.toFloat()) }, true)
                    // (Zusatzdrehung nur fuer kopfueber/seitlich montiertes Handy)
                    upright.recycle(); r
                } else upright
                val bos = java.io.ByteArrayOutputStream()
                out.compress(android.graphics.Bitmap.CompressFormat.JPEG, 70, bos)
                out.recycle()
                link.postPreview(bos.toByteArray())
            } catch (_: Exception) {
            }
        }
    }

    override fun onPreviewRequest() {
        previewUntil = android.os.SystemClock.uptimeMillis() + 5000
    }

    private fun newShotId(prefix: String) = "$prefix-${UUID.randomUUID().toString().replace("-", "")}"

    private fun startDeparture() {
        if (markBall || ballPoint != null) {
            resetDeparture()
            ui { clipText = "Kameraauslösung abgebrochen." }
            return
        }
        if (!cameraEnabled() || !link.connected || recorder.bufferedSeconds() < 1.0) {
            ui { clipText = "Auf die Verbindung und mindestens eine Sekunde Kamerapuffer warten." }
            return
        }
        markBall = true
        btnDetect.text = "Abbrechen"
        ui { clipText = if (triggerSource == "camera")
            "Ohne Schläger die Stelle direkt hinter dem Ball antippen, an der der Schlägerkopf stehen wird."
            else "Ruhenden Ball in der Vorschau antippen." }
    }

    private fun selectBall(x: Float, y: Float) {
        val point = PointF(x / texture.width, y / texture.height)
        if (point.x !in 0.07f..0.93f || point.y !in 0.07f..0.93f) {
            ui { clipText = "Ball mit etwas Abstand zum Bildrand platzieren und erneut antippen." }
            return
        }
        ballPoint = point
        markBall = false
        departure.reset()
        ballMarker.invalidate()
        ui { clipText = if (triggerSource == "camera") "Markierte Stelle kurz frei lassen."
            else "Ball ruhig liegen lassen. Sobald der Kreis grün ist, schlagen." }
    }

    private fun resetDeparture() {
        markBall = false
        ballPoint = null
        departure.reset()
        clubAddress.reset()
        btnDetect.text = if (triggerSource == "camera") "Ansprechposition markieren" else "Ball markieren"
        ballMarker.invalidate()
    }

    private val captureTick = object : Runnable {
        override fun run() {
            val point = ballPoint
            if (point != null && resumed && link.connected && cameraEnabled()
                && texture.isAvailable && frameAt > sampledAt) {
                sampledAt = frameAt
                sampleBall(point)
            }
            texture.postDelayed(this, 100)
        }
    }

    private fun sampleBall(point: PointF) {
        val portrait = texture.height > texture.width
        val w = if (portrait) 360 else 640
        val h = if (portrait) 640 else 360
        if (captureRaw?.width != w) {
            captureRaw?.recycle()
            captureFrame?.recycle()
            captureRaw = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            captureFrame = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        }
        val raw = texture.getBitmap(captureRaw!!) ?: return
        val frame = captureFrame!!
        val sx = w.toFloat() / texture.width
        val sy = h.toFloat() / texture.height
        val matrix = Matrix().apply { setScale(1 / sx, 1 / sy); postConcat(viewMatrix); postScale(sx, sy) }
        frame.eraseColor(Color.BLACK)
        Canvas(frame).drawBitmap(raw, matrix, null)
        val side = BallDeparture.PATCH_SIZE
        frame.getPixels(patch, 0, side, (point.x * w).toInt() - side / 2,
            (point.y * h).toInt() - side / 2, side, side)
        if (triggerSource == "camera") {
            val before = clubAddress.state
            val current = clubAddress.sample(patch)
            if (before == current) return
            ballMarker.invalidate()
            when (current) {
                ClubAddress.State.WAITING -> ui { clipText = "Schlägerkopf hinter dem Ball kurz ruhig halten." }
                ClubAddress.State.ADDRESSED -> ui { clipText = "Ansprechen erkannt. Jetzt ausholen." }
                ClubAddress.State.TAKEAWAY -> {
                    val id = newShotId("camera")
                    resetDeparture()
                    link.send(JSONObject().put("type", "camera_started").put("shot_id", id))
                    onTrigger(id, 2.0, 7.0, 0.0)
                }
                ClubAddress.State.CALIBRATING -> Unit
            }
            return
        }
        val wasReady = departure.ready
        if (departure.detect(patch)) {
            resetDeparture()
            onTrigger(newShotId("foam"), 3.0, 0.8, 0.0)
        } else if (!wasReady && departure.ready) {
            ballMarker.invalidate()
            ui { clipText = "Bereit. Luftball schlagen." }
        }
    }

    // ------------------------------------------------------------------ Lifecycle

    override fun onResume() {
        super.onResume()
        resumed = true
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        } else startCameraIfReady()
    }

    override fun onPause() {
        resumed = false
        resetDeparture()
        recorder.stop()
        camRunning = false
        super.onPause()
    }

    override fun onDestroy() {
        texture.removeCallbacks(previewTick)
        texture.removeCallbacks(captureTick)
        captureRaw?.recycle()
        captureFrame?.recycle()
        previewWorker.shutdownNow()
        recorder.release()
        link.shutdown()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startCameraIfReady()
        else { camText = "Ohne Kamera-Berechtigung geht es nicht."; refreshStatus() }
    }

    private var camRunning = false
    private fun startCameraIfReady() {
        if (!resumed || camRunning || !texture.isAvailable) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        camRunning = true
        configureTransform(texture.width, texture.height)
        recorder.start(texture.surfaceTexture)
    }

    // ------------------------------------------------------------------ Status

    private fun batteryTemp(): Double? {
        val i: Intent? = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val t = i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        return if (t == Int.MIN_VALUE) null else t / 10.0
    }

    private fun refreshStatus() {
        val m = recorder.mode
        val fpsLine = if (m != null) "gemessen %.0f fps · Puffer %.1f s".format(recorder.measuredFps, recorder.bufferedSeconds()) else ""
        val temp = batteryTemp()?.let { "Akku %.0f °C".format(it) + if (it >= 43) "  ⚠ zu warm!" else "" } ?: ""
        val pending = link.pendingCount()
        status.text = listOf(
            linkText,
            when (ballType) {
                "foam" -> "Luftball · " + if (cameraEnabled()) "Kameraauslösung" else "Garmin R10"
                "original" -> "Originalball · " + if (cameraEnabled()) "Kameraauslösung" else "Garmin R10"
                else -> ""
            },
            camText, fpsLine, temp,
            if (pending > 0) "Uploads offen: $pending" else "",
            uploadText, clipText
        ).filter { it.isNotBlank() }.joinToString("\n")
    }

    private fun ui(block: () -> Unit) = runOnUiThread { block(); refreshStatus() }

    private fun flashBorder() {
        flash.animate().cancel()
        flash.alpha = 1f
        flash.animate().alpha(0f).setDuration(900).start()
    }

    // ------------------------------------------------------------------ HighSpeedRecorder.Listener

    override fun onCameraStatus(text: String) = ui {
        camText = text
        configureTransform(texture.width, texture.height) // Groesse steht erst jetzt fest (720p oder 1080p)
        updateZoomButton()
    }
    override fun onCameraError(text: String) = ui { camText = "⚠ $text"; camRunning = false }

    override fun onClipReady(clip: HighSpeedRecorder.ClipInfo) {
        val mode = clipModes.remove(clip.shotId) ?: return
        try {
            link.queueUpload(clip, "${Build.MANUFACTURER} ${Build.MODEL}", mode)
        } catch (_: Exception) {
            ui { clipText = "Clip gespeichert, Metadaten konnten nicht geschrieben werden." }
            return
        }
        ui { clipText = "Clip ${clip.shotId}: %.2f s gespeichert".format(clip.durationSec) }
    }

    override fun onClipFailed(shotId: String, reason: String) {
        clipModes.remove(shotId)
        ui { clipText = "Clip $shotId: $reason" }
    }

    override fun onTrigger(shotId: String, pre: Double, post: Double, delay: Double) {
        val mode = when {
            shotId.startsWith("r10-") -> "original"
            shotId.startsWith("foam-") -> "foam"
            else -> ballType
        }
        if (mode.isBlank()) return
        clipModes[shotId] = mode
        recorder.requestClip(shotId, pre, post, delay, clipDir)
        ui { flashBorder(); clipText = "Clip wird geschnitten …" }
    }

    override fun onCaptureConfig(ballType: String, triggerSource: String) {
        if (this.ballType == ballType && this.triggerSource == triggerSource) return
        this.ballType = ballType
        this.triggerSource = triggerSource
        ui {
            resetDeparture()
            btnDetect.visibility = if (cameraEnabled()) View.VISIBLE else View.GONE
        }
    }

    override fun onLinkState(connected: Boolean, text: String) = ui {
        linkText = text
        if (!connected) {
            ballType = ""
            resetDeparture()
            btnDetect.visibility = View.GONE
        }
    }
    override fun onUploadState(pending: Int, lastMessage: String) = ui { uploadText = lastMessage }

    override fun statusJson(): JSONObject {
        val m = recorder.mode
        return JSONObject()
            .put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("fps", m?.fps ?: 0)
            .put("measured_fps", recorder.measuredFps)
            .put("high_speed", m?.highSpeed ?: false)
            .put("width", m?.size?.width ?: 0)
            .put("height", m?.size?.height ?: 0)
            .put("buffer_s", recorder.bufferedSeconds())
            .put("temp", batteryTemp() ?: 0.0)
            .put("pending", link.pendingCount())
            .put("camera_info", recorder.cameraInfo)
            .put("format", if (isPortrait()) "hochkant" else "quer")
            .put("role", if (::link.isInitialized) link.role else "hinten")
            .put("focus", if (recorder.focusPoint != null) "ball" else "auto")
            .put("af", recorder.afState)
    }
}
