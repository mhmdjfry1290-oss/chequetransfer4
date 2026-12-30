package ir.sazgaran.chequescanner

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.text.InputType
import android.util.Size
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.google.android.gms.tasks.Tasks
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * اسکنر پیوسته: چک را جلوی دوربین بگیرید؛ کد خوانده و به برنامه ویندوزی فرستاده می‌شود.
 * بوق کوتاه = اضافه شد (برو سراغ چک بعدی) / دو بوق = تکراری یا هشدار / بوق بلند = خطا.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var net: Net
    private lateinit var preview: PreviewView
    private lateinit var status: TextView
    private lateinit var card: LinearLayout
    private lateinit var resultTitle: TextView
    private lateinit var resultBody: TextView
    private lateinit var count: TextView
    private lateinit var readLine: TextView

    private val main = Handler(Looper.getMainLooper())
    private val io: ExecutorService = Executors.newSingleThreadExecutor()
    private val cameraExec: ExecutorService = Executors.newSingleThreadExecutor()
    private var camera: Camera? = null
    private var torch = false
    private var tone: ToneGenerator? = null

    // زوم خودکار عمداً خاموش است (کاربر را کلافه می‌کرد)؛ QR بد چاپ‌شده با تصویر پرکنتراست دوباره خوانده می‌شود
    private val scanner: BarcodeScanner by lazy {
        BarcodeScanning.getClient(BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_ALL_FORMATS).build())
    }

    // ارقام فارسی روی چک (چاپ کم‌کیفیت): Tesseract با مدل فارسی، هر ~۱.۵ ثانیه یک بار و در thread جدا
    private val tess: TessReader by lazy { TessReader(this) }
    private val tessExec: ExecutorService = Executors.newSingleThreadExecutor()
    @Volatile private var tessBusy = false
    private var lastTessAt = 0L

    private val textReader: TextRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    // خواندن متن چاپی چک: هر ~۰.۷ ثانیه، و فقط وقتی همان اعداد در دو خواندن پشت سر هم دیده شوند فرستاده می‌شود
    private var lastOcrAt = 0L
    private var lastSendAt = 0L

    // میکروفون: اگر ۳ ثانیه چیزی پیدا نشد، یک بار گوش می‌دهد تا کاربر شماره چک را بگوید
    private var recognizer: SpeechRecognizer? = null
    private var listening = false
    private var cycleStart = 0L
    private var voiceTried = false
    private var micAsked = false
    private lateinit var micBtn: com.google.android.material.button.MaterialButton
    private val askMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startVoice() else show(Kind.ERR, "میکروفون", "برای گفتن شماره چک، اجازه میکروفون لازم است.")
    }
    private val tick = object : Runnable {
        override fun run() {
            autoVoice()
            main.postDelayed(this, 500)
        }
    }
    private var chooseSig = ""
    private var dialogOpen = false
    private var chooseAt = 0L
    private var sentSig = ""
    private var sentSigAt = 0L

    @Volatile private var busy = false      // تا جواب کامپیوتر نیامده، اسکن بعدی فرستاده نمی‌شود
    private var lastCode = ""
    private var lastCodeAt = 0L
    private var lastKey = ""                 // آخرین چک اضافه‌شده (برای «حذف آخری»)

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera() else show(Kind.ERR, "دوربین", "برای اسکن چک، اجازه دوربین لازم است.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        net = Net(this)
        preview = findViewById(R.id.preview)
        status = findViewById(R.id.status)
        card = findViewById(R.id.card)
        resultTitle = findViewById(R.id.resultTitle)
        resultBody = findViewById(R.id.resultBody)
        count = findViewById(R.id.count)
        readLine = findViewById(R.id.readLine)
        try {
            tone = ToneGenerator(AudioManager.STREAM_MUSIC, 100)
        } catch (e: RuntimeException) {
            tone = null
        }

        micBtn = findViewById(R.id.btnMic)
        micBtn.setOnClickListener { if (listening) stopVoice() else micNow() }
        findViewById<View>(R.id.btnManual).setOnClickListener { manualEntry() }
        findViewById<View>(R.id.btnUndo).setOnClickListener { undoLast() }
        findViewById<View>(R.id.btnClear).setOnClickListener { clearMemory() }
        findViewById<View>(R.id.btnTorch).setOnClickListener {
            torch = !torch
            camera?.cameraControl?.enableTorch(torch)
        }
        setupTapToFocus()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            askCamera.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onPause() {
        super.onPause()
        main.removeCallbacks(tick)
        stopVoice()
    }

    override fun onResume() {
        super.onResume()
        newCycle()
        main.removeCallbacks(tick)
        main.postDelayed(tick, 500)
        ping()
    }

    override fun onDestroy() {
        super.onDestroy()
        try { recognizer?.destroy() } catch (e: Throwable) { }
        io.shutdown()
        cameraExec.shutdown()
        tone?.release()
        scanner.close()
        textReader.close()
        tessExec.execute { tess.close() }
        tessExec.shutdown()
    }

    // ---------------- دوربین
    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            val pv = Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setResolutionStrategy(
                            ResolutionStrategy(Size(1920, 1080), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                        ).build()
                )
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(cameraExec) { img -> analyze(img) }
            try {
                provider.unbindAll()
                camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, pv, analysis)
            } catch (e: Exception) {
                show(Kind.ERR, "دوربین", "دوربین باز نشد: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @androidx.annotation.OptIn(ExperimentalGetImage::class)
    private fun analyze(img: ImageProxy) {
        val media = img.image
        if (busy || media == null) {
            img.close()
            return
        }
        val input = InputImage.fromMediaImage(media, img.imageInfo.rotationDegrees)
        // ۱) بارکد / QR  ۲) اگر نبود: متن چاپی چک (شناسه صیادی، شماره چک، شماره حساب)
        scanner.process(input).addOnCompleteListener { t ->
            val raw: String? = if (t.isSuccessful) {
                t.result?.firstNotNullOfOrNull { it.rawValue?.takeIf { v -> useful(v) } }
            } else null
            if (raw != null) {
                img.close()
                onCode(raw)
                return@addOnCompleteListener
            }
            val now = SystemClock.elapsedRealtime()
            if (busy || !net.paired) {
                img.close()
                return@addOnCompleteListener
            }
            // چاپ کم‌کیفیت: تصویر همین الان گرفته می‌شود و در thread جدا
            // (۱) QR/بارکد روی تصویرِ بریده و پرکنتراست  (۲) ارقام فارسی با Tesseract
            if (!tessBusy && now - lastTessAt > 1200) {
                val bmp: Bitmap? = try { img.toBitmap() } catch (e: Throwable) { null }
                if (bmp != null) {
                    tessBusy = true
                    lastTessAt = now
                    val rot = img.imageInfo.rotationDegrees
                    tessExec.execute { lowQualityPass(bmp, rot) }
                }
            }
            // ارقام انگلیسی (ML Kit، سریع)
            if (now - lastOcrAt < 700) {
                img.close()
                return@addOnCompleteListener
            }
            lastOcrAt = now
            textReader.process(input).addOnCompleteListener { tt ->
                img.close()
                if (tt.isSuccessful) tt.result?.text?.let { onText(it, false) }
            }
        }
    }

    /** در thread جدا: تصویر بریده و پرکنتراست → اول QR/بارکد، اگر نبود ارقام فارسی (Tesseract). */
    private fun lowQualityPass(bmp: Bitmap, rot: Int) {
        var prep: Bitmap? = null
        try {
            prep = TessReader.prepare(bmp, rot)
            bmp.recycle()
            val codes = try {
                Tasks.await(scanner.process(InputImage.fromBitmap(prep, 0)), 3, TimeUnit.SECONDS)
            } catch (e: Throwable) { null }
            val raw = codes?.firstNotNullOfOrNull { it.rawValue?.takeIf { v -> useful(v) } }
            if (raw != null) {
                main.post { tessBusy = false; onCode(raw) }
                return
            }
            val txt = if (tess.available) tess.readPrepared(prep) else null
            main.post {
                tessBusy = false
                if (!tess.available) showRead("خواندن ارقام فارسی غیرفعال است (مدل فارسی داخل اپ نیست)")
                if (!txt.isNullOrBlank()) onText(txt, true)
            }
        } catch (e: Throwable) {
            main.post { tessBusy = false }
        } finally {
            try { prep?.recycle() } catch (e: Throwable) { }
            try { if (!bmp.isRecycled) bmp.recycle() } catch (e: Throwable) { }
        }
    }

    /** بارکدی که شاید به کار بیاید: QR اتصال، یا هر کدی که عدد ۵ رقمی یا بیشتر دارد
     *  (QR چک ممکن است شناسه صیادی را همراه اطلاعات دیگر داشته باشد؛ کامپیوتر خودش جدا می‌کند). */
    private fun useful(v: String): Boolean {
        if (v.startsWith("sazgaran-cheque://pair")) return true
        val en = toEn(v)
        return Regex("\\d{5,}").containsMatchIn(en.replace(Regex("(?<=\\d)[ \\-](?=\\d)"), ""))
    }

    private fun toEn(text: String) = text.map {
        when (it) {
            in '۰'..'۹' -> '0' + (it - '۰')
            in '٠'..'٩' -> '0' + (it - '٠')
            else -> it
        }
    }.joinToString("")

    private fun showRead(t: String) {
        readLine.text = t
        readLine.visibility = View.VISIBLE
    }

    /** متن خوانده‌شده از چک: اگر عدد ۵ رقمی یا بیشتر داشت برای کامپیوتر فرستاده می‌شود
     *  (حداکثر هر ۱.۲ ثانیه یک بار؛ همان اعداد تا ۶ ثانیه دوباره فرستاده نمی‌شوند). */
    private fun onText(text: String, persian: Boolean) {
        if (busy) return
        val en = toEn(text).replace(Regex("(?<=\\d)[ \\-.](?=\\d)"), "")
        val nums = Regex("\\d+").findAll(en).map { it.value }.filter { it.length >= 5 }.toSortedSet()
        if (nums.isEmpty()) return
        val sig = nums.joinToString(",")
        val now = SystemClock.elapsedRealtime()
        if (now - lastSendAt < 1200) return
        if (sig == sentSig && now - sentSigAt < 6000) return
        sentSig = sig
        sentSigAt = now
        lastSendAt = now
        showRead((if (persian) "خواندن فارسی: " else "خواندن متن: ") + nums.take(4).joinToString("  "))
        sendText(text)
    }

    private fun sendText(text: String) {
        busy = true
        io.execute {
            val r = runCatching { net.call("/scan", JSONObject().put("ocr", text).put("device", Build.MODEL ?: "")) }
            main.post {
                r.onSuccess { res ->
                    val st = res.optString("status")
                    val key = res.optJSONObject("cheque")?.optString("key") ?: ""
                    when {
                        st == "none" -> {}                                              // عدد آشنایی نبود: بی‌صدا
                        st == "dup" && key.isNotEmpty() && key == lastKey -> {}          // همان چکی که الان اضافه شد
                        res.optBoolean("quiet") -> show(Kind.WARN, res.optString("title"), res.optString("msg"))
                        else -> showScan(res)
                    }
                }.onFailure { showFailure(it) }
                updateStatus(r.isSuccess || r.exceptionOrNull() is ServerError)
                release()
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTapToFocus() {
        preview.setOnTouchListener { v, ev ->
            if (ev.action == MotionEvent.ACTION_UP) {
                val point = preview.meteringPointFactory.createPoint(ev.x, ev.y)
                camera?.cameraControl?.startFocusAndMetering(FocusMeteringAction.Builder(point).build())
                v.performClick()
            }
            true
        }
    }

    // ---------------- کد خوانده شد (روی thread اصلی)
    private fun onCode(raw: String) {
        if (busy) return
        val now = System.currentTimeMillis()
        if (raw == lastCode && now - lastCodeAt < 4000) return   // همان چک هنوز جلوی دوربین است
        lastCode = raw
        lastCodeAt = now

        if (raw.startsWith("sazgaran-cheque://pair")) {
            pair(raw)
            return
        }
        if (!net.paired) {
            beep(Kind.ERR)
            show(Kind.ERR, "وصل نیست", "اول در برنامه ویندوزی «QR اتصال گوشی» را باز کنید و آن را اسکن کنید.")
            return
        }
        send(raw)
    }

    private fun pair(raw: String) {
        if (!net.savePairing(raw)) {
            beep(Kind.ERR)
            show(Kind.ERR, "QR نامعتبر", "این QR اتصال برنامه سازگاران نیست.")
            return
        }
        show(Kind.INFO, "در حال اتصال…", "")
        busy = true
        io.execute {
            val r = runCatching { net.call("/ping") }
            main.post {
                r.onSuccess {
                    beep(Kind.OK)
                    show(Kind.OK, "وصل شد", "به «${net.serverName}» وصل شدید. حالا چک‌ها را یکی‌یکی اسکن کنید.")
                    setCount(it.optInt("count", 0))
                }.onFailure { showFailure(it) }
                updateStatus(r.isSuccess)
                release()
            }
        }
    }

    private fun send(code: String, manual: Boolean = false) {
        busy = true
        show(Kind.INFO, "در حال جست‌وجو…", code)
        io.execute {
            val r = runCatching {
                net.call("/scan", JSONObject().put("code", code).put("device", Build.MODEL ?: "").put("manual", manual))
            }
            main.post {
                r.onSuccess { showScan(it) }.onFailure { showFailure(it) }
                updateStatus(r.isSuccess || r.exceptionOrNull() is ServerError)
                release()
            }
        }
    }

    private fun showScan(res: JSONObject) {
        val st = res.optString("status")
        if (listening) stopVoice()
        newCycle()
        val read = res.optString("read")
        if (read.isNotEmpty()) showRead("خوانده‌شده: $read")
        if (st == "choose") {
            choose(res)
            return
        }
        val ch = res.optJSONObject("cheque")
        val detail = buildString {
            if (ch != null) {
                append("چک ").append(ch.optString("serial")).append(" — ").append(ch.optString("amount")).append(" ریال\n")
                append("سررسید ").append(ch.optString("due"))
                val drawer = ch.optString("drawer")
                if (drawer.isNotEmpty()) append(" — ").append(drawer)
            }
            val msg = res.optString("msg")
            if (msg.isNotEmpty()) {
                if (isNotEmpty()) append("\n")
                append(msg)
            }
        }
        val kind = when (st) {
            "ok" -> Kind.OK
            "warn" -> Kind.WARN
            "dup" -> Kind.DUP
            else -> Kind.ERR
        }
        if (st == "ok" || st == "warn") lastKey = ch?.optString("key") ?: ""
        if (res.has("count")) setCount(res.optInt("count"))
        beep(kind)
        show(kind, res.optString("title").ifEmpty { "نتیجه" }, detail)
    }

    // ---------------- میکروفون
    private fun newCycle() {
        cycleStart = SystemClock.elapsedRealtime()
        voiceTried = false
    }

    /** هر نیم ثانیه: اگر ۳ ثانیه از آخرین نتیجه گذشته و چیزی پیدا نشده، یک بار میکروفون روشن می‌شود. */
    private fun autoVoice() {
        if (!net.paired || busy || dialogOpen || listening || voiceTried) return
        if (SystemClock.elapsedRealtime() - cycleStart < 3000) return
        voiceTried = true
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            if (!micAsked) {
                micAsked = true
                askMic.launch(Manifest.permission.RECORD_AUDIO)
            }
            return
        }
        startVoice()
    }

    private fun micNow() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            askMic.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            startVoice()
        }
    }

    private fun startVoice() {
        if (!net.paired || listening || dialogOpen) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            showRead("تشخیص گفتار روی این گوشی در دسترس نیست (برنامه Google را فعال کنید)")
            return
        }
        val rec = recognizer ?: SpeechRecognizer.createSpeechRecognizer(this).also {
            it.setRecognitionListener(voiceListener)
            recognizer = it
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "fa-IR")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "fa-IR")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
        }
        listening = true
        micBtn.text = "توقف میکروفون"
        vibrate(longArrayOf(0, 40))
        show(Kind.INFO, "🎤 شماره چک را بگویید", "چک پیدا نشد؛ شماره چک یا شناسه صیادی را واضح بگویید.")
        try {
            rec.startListening(intent)
        } catch (e: Throwable) {
            listening = false
            micBtn.text = "میکروفون"
        }
    }

    private fun stopVoice() {
        if (!listening) return
        listening = false
        micBtn.text = "میکروفون"
        try { recognizer?.cancel() } catch (e: Throwable) { }
    }

    private val voiceListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
        override fun onError(error: Int) {
            listening = false
            micBtn.text = "میکروفون"
            if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                show(Kind.INFO, "چیزی شنیده نشد", "چک را جلوی دوربین بگیرید یا «میکروفون» را بزنید و شماره را بگویید.")
            } else if (error != SpeechRecognizer.ERROR_CLIENT) {
                showRead("خطای تشخیص گفتار (کد $error)" + if (error == SpeechRecognizer.ERROR_NETWORK ||
                        error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT) " — اینترنت گوشی لازم است" else "")
            }
        }
        override fun onResults(results: Bundle?) {
            listening = false
            micBtn.text = "میکروفون"
            val heard = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            if (heard.isNullOrEmpty()) {
                show(Kind.INFO, "چیزی شنیده نشد", "دوباره «میکروفون» را بزنید.")
                return
            }
            showRead("شنیده شد: " + heard[0])
            sendVoice(heard)
        }
    }

    private fun sendVoice(heard: List<String>) {
        busy = true
        show(Kind.INFO, "در حال جست‌وجو…", heard.first())
        io.execute {
            val r = runCatching {
                net.call("/scan", JSONObject().put("voice", JSONArray(heard)).put("device", Build.MODEL ?: ""))
            }
            main.post {
                r.onSuccess { res ->
                    if (res.optBoolean("quiet") || res.optString("status") == "none") {
                        beep(Kind.ERR)
                        show(Kind.WARN, res.optString("title").ifEmpty { "پیدا نشد" }, res.optString("msg"))
                        newCycle()
                    } else showScan(res)
                }.onFailure { showFailure(it) }
                release()
            }
        }
    }

    /** چند چک شبیه پیدا شد: کاربر چک درست را انتخاب می‌کند (تا بسته شدن پنجره اسکن متوقف است). */
    private fun choose(res: JSONObject) {
        val items = res.optJSONArray("items") ?: return
        val now = SystemClock.elapsedRealtime()
        val sig = (0 until items.length()).joinToString(",") { items.optJSONObject(it)?.optString("key") ?: "" }
        if (sig == chooseSig && now - chooseAt < 10000) return      // همین پیشنهادها را کاربر الان رد کرد
        val keys = ArrayList<String>()
        val labels = ArrayList<String>()
        for (i in 0 until items.length()) {
            val o = items.optJSONObject(i) ?: continue
            keys.add(o.optString("key"))
            labels.add("چک ${o.optString("serial")} — ${o.optString("amount")} ریال\n" +
                "سررسید ${o.optString("due")} — ${o.optString("drawer")}\n" +
                "شناسه ${o.optString("sayad")}\n(شباهت: ${o.optString("why")})")
        }
        if (keys.isEmpty() || dialogOpen) return
        busy = true
        dialogOpen = true
        beep(Kind.DUP)
        show(Kind.WARN, "کدام چک؟", res.optString("msg"))
        AlertDialog.Builder(this)
            .setTitle("کدام چک؟")
            .setItems(labels.toTypedArray()) { _, which -> pick(keys[which]) }
            .setNegativeButton("هیچ‌کدام") { _, _ -> }
            .setOnDismissListener {
                dialogOpen = false
                chooseSig = sig
                chooseAt = SystemClock.elapsedRealtime()
                release()
            }
            .show()
    }

    private fun pick(key: String) {
        io.execute {
            val r = runCatching { net.call("/pick", JSONObject().put("key", key).put("device", Build.MODEL ?: "")) }
            main.post {
                r.onSuccess { showScan(it) }.onFailure { showFailure(it) }
            }
        }
    }

    /** پاک کردن حافظه اپ: اتصال ذخیره‌شده، آخرین چک و نوشته‌ها (برای اتصال دوباره باید QR را اسکن کرد). */
    private fun clearMemory() {
        AlertDialog.Builder(this)
            .setTitle("پاک کردن حافظه")
            .setMessage("اتصال ذخیره‌شده به کامپیوتر و اطلاعات اسکن‌های اخیر از گوشی پاک شود؟\n" +
                "(لیست چک‌ها در برنامه ویندوزی پاک نمی‌شود.)")
            .setPositiveButton("پاک شود") { _, _ ->
                net.clear()
                lastKey = ""; lastCode = ""; sentSig = ""; chooseSig = ""
                setCount(0)
                readLine.visibility = View.GONE
                updateStatus(false)
                show(Kind.INFO, "حافظه پاک شد", "برای اتصال دوباره، «QR اتصال گوشی» برنامه ویندوزی را اسکن کنید.")
            }
            .setNegativeButton("انصراف", null)
            .show()
    }

    private fun showFailure(e: Throwable) {
        beep(Kind.ERR)
        val title = if (e is ServerError) "خطا" else "قطع ارتباط"
        show(Kind.ERR, title, e.message ?: e.toString())
    }

    /** کمی مکث بعد از هر نتیجه تا چک از جلوی دوربین برداشته شود. */
    private fun release() {
        main.postDelayed({ if (!dialogOpen) busy = false }, 900)
    }

    // ---------------- دکمه‌ها
    private fun manualEntry() {
        val box = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "شناسه صیادی ۱۶ رقمی یا شماره چک"
            textDirection = View.TEXT_DIRECTION_LTR
        }
        AlertDialog.Builder(this)
            .setTitle("ورود دستی")
            .setView(box)
            .setPositiveButton("جست‌وجو") { _, _ ->
                val code = box.text.toString().trim()
                if (code.isNotEmpty() && !busy) {
                    if (!net.paired) {
                        show(Kind.ERR, "وصل نیست", "اول QR اتصال را اسکن کنید.")
                    } else {
                        send(code, true)
                    }
                }
            }
            .setNegativeButton("انصراف", null)
            .show()
    }

    private fun undoLast() {
        if (lastKey.isEmpty()) {
            Toast.makeText(this, "چکی برای حذف نیست.", Toast.LENGTH_SHORT).show()
            return
        }
        val key = lastKey
        AlertDialog.Builder(this)
            .setMessage("آخرین چک اسکن‌شده از لیست انتقال برداشته شود؟")
            .setPositiveButton("بله") { _, _ ->
                io.execute {
                    val r = runCatching { net.call("/undo", JSONObject().put("key", key)) }
                    main.post {
                        r.onSuccess {
                            if (it.optBoolean("ok")) lastKey = ""
                            setCount(it.optInt("count", 0))
                            show(Kind.INFO, "حذف آخری", it.optString("msg"))
                        }.onFailure { showFailure(it) }
                    }
                }
            }
            .setNegativeButton("خیر", null)
            .show()
    }

    private fun ping() {
        if (!net.paired) {
            updateStatus(false)
            return
        }
        io.execute {
            val r = runCatching { net.call("/ping") }
            main.post {
                r.onSuccess { setCount(it.optInt("count", 0)) }
                updateStatus(r.isSuccess)
            }
        }
    }

    // ---------------- نمایش
    private enum class Kind { OK, WARN, DUP, ERR, INFO }

    private fun show(kind: Kind, title: String, body: String) {
        val color = ContextCompat.getColor(this, when (kind) {
            Kind.OK -> R.color.ok
            Kind.WARN -> R.color.warn
            Kind.DUP -> R.color.info
            Kind.ERR -> R.color.err
            Kind.INFO -> R.color.brand_dark
        })
        resultTitle.text = title
        resultTitle.setTextColor(color)
        resultBody.text = body
    }

    private fun setCount(n: Int) {
        count.text = "${toFa(n.toString())} چک"
    }

    private fun updateStatus(connected: Boolean) {
        status.text = when {
            !net.paired -> "وصل نیست — دکمه «اتصال» را بزنید"
            connected -> "وصل به ${net.serverName}"
            else -> "${net.serverName}: پاسخ نمی‌دهد"
        }
    }

    private fun toFa(s: String) = s.map { if (it in '0'..'9') '۰' + (it - '0') else it }.joinToString("")

    private fun beep(kind: Kind) {
        val t = tone
        when (kind) {
            Kind.OK -> { t?.startTone(ToneGenerator.TONE_PROP_BEEP, 150); vibrate(longArrayOf(0, 60)) }
            Kind.WARN, Kind.DUP -> { t?.startTone(ToneGenerator.TONE_PROP_BEEP2, 300); vibrate(longArrayOf(0, 60, 80, 60)) }
            Kind.ERR -> { t?.startTone(ToneGenerator.TONE_SUP_ERROR, 600); vibrate(longArrayOf(0, 400)) }
            Kind.INFO -> {}
        }
    }

    @Suppress("DEPRECATION")
    private fun vibrate(pattern: LongArray) {
        val v: Vibrator? = if (Build.VERSION.SDK_INT >= 31) {
            (getSystemService(VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            getSystemService(VIBRATOR_SERVICE) as? Vibrator
        }
        try {
            v?.vibrate(VibrationEffect.createWaveform(pattern, -1))
        } catch (e: Exception) {
            // بدون لرزش
        }
    }
}
