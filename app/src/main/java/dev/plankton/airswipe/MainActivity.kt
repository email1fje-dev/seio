package dev.plankton.airswipe

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.provider.Settings
import android.util.Size
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.mediapipe.framework.image.MediaImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult
import java.util.concurrent.Executors
import kotlin.math.hypot

class MainActivity : AppCompatActivity(), SensorEventListener {
    private lateinit var previewView: PreviewView
    private lateinit var status: TextView
    private lateinit var detail: TextView
    private lateinit var handLandmarker: HandLandmarker
    private lateinit var sensorManager: SensorManager
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var motionMagnitude = 0f
    @Volatile private var enabled = true
    private var pinchActive = false
    private var previousY = Float.NaN
    private var smoothedY = Float.NaN
    private var accumulatedUp = 0f
    private var lastFrameAt = 0L
    private var lastSwipeAt = 0L
    private var lastUiAt = 0L
    private var pinchFrames = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(13, 17, 28)
        window.navigationBarColor = Color.rgb(13, 17, 28)
        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        buildUi()
        try {
            initializeHandTracker()
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                startCamera()
            } else {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), CAMERA_REQUEST)
            }
        } catch (e: Exception) {
            setStatus("راه‌اندازی تشخیص ناموفق بود", e.message ?: "مدل دست در دسترس نیست")
        }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(18))
            setBackgroundColor(Color.rgb(13, 17, 28))
        }
        val title = TextView(this).apply {
            text = "AIRSWIPE"
            textSize = 27f
            setTextColor(Color.WHITE)
            letterSpacing = 0.12f
            gravity = Gravity.CENTER
        }
        val subtitle = TextView(this).apply {
            text = "کنترل حرکت با ژست دست"
            textSize = 14f
            setTextColor(Color.rgb(164, 174, 195))
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(16))
        }
        status = TextView(this).apply {
            text = "در حال آماده‌سازی…"
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(12), dp(12), dp(4))
        }
        detail = TextView(this).apply {
            text = "شست و اشاره را به هم بچسبان و دستت را به بالا حرکت بده"
            textSize = 13f
            setTextColor(Color.rgb(164, 174, 195))
            gravity = Gravity.CENTER
            setPadding(dp(12), 0, dp(12), dp(12))
        }
        previewView = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.PERFORMANCE
            scaleType = PreviewView.ScaleType.FILL_CENTER
            setBackgroundColor(Color.rgb(24, 31, 47))
        }
        val previewParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ).apply { topMargin = dp(8); bottomMargin = dp(14) }

        val toggleButton = Button(this).apply {
            text = "توقف تشخیص"
            setOnClickListener {
                enabled = !enabled
                resetGesture()
                text = if (enabled) "توقف تشخیص" else "ادامه تشخیص"
                setStatus(if (enabled) "تشخیص روشن است" else "تشخیص متوقف شد",
                    if (enabled) "برای شروع، شست و اشاره را به هم بچسبان" else "دوربین موقتاً نادیده گرفته می‌شود")
            }
        }
        val accessibilityButton = Button(this).apply {
            text = "تنظیم دسترسی اجرای سوایپ"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }
        root.addView(title)
        root.addView(subtitle)
        root.addView(status)
        root.addView(detail)
        root.addView(previewView, previewParams)
        root.addView(toggleButton)
        root.addView(accessibilityButton)
        setContentView(root)
    }

    private fun initializeHandTracker() {
        val base = BaseOptions.builder().setModelAssetPath("hand_landmarker.task").build()
        val options = HandLandmarker.HandLandmarkerOptions.builder()
            .setBaseOptions(base)
            .setRunningMode(RunningMode.LIVE_STREAM)
            .setNumHands(1)
            .setMinHandDetectionConfidence(0.65f)
            .setMinHandPresenceConfidence(0.60f)
            .setMinTrackingConfidence(0.60f)
            .setResultListener { result: HandLandmarkerResult, _ -> processHand(result) }
            .setErrorListener { error ->
                runOnUiThread { setStatus("خطای تشخیص دست", error.message ?: "خطای نامشخص") }
            }
            .build()
        handLandmarker = HandLandmarker.createFromOptions(this, options)
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }
                val analysisBuilder = ImageAnalysis.Builder()
                    .setTargetResolution(Size(640, 480))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                val analysis = analysisBuilder.build()
                analysis.setAnalyzer(cameraExecutor) { proxy ->
                    try {
                        val image = proxy.image
                        if (image != null && ::handLandmarker.isInitialized) {
                            handLandmarker.detectAsync(
                                MediaImageBuilder(image).build(),
                                proxy.imageInfo.timestamp / 1_000_000L
                            )
                        }
                    } catch (_: Exception) {
                        // A dropped camera frame must never stall the analyzer.
                    } finally {
                        proxy.close()
                    }
                }
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, preview, analysis)
                setStatus("دوربین آماده است", "دستت را روبه‌روی دوربین نگه دار")
            } catch (e: Exception) {
                setStatus("راه‌اندازی دوربین ناموفق بود", e.message ?: "خطای دوربین")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @Synchronized
    private fun processHand(result: HandLandmarkerResult) {
        if (!enabled || result.landmarks().isEmpty()) {
            resetGesture()
            updateStatusThrottled("دستی دیده نمی‌شود", "دستت را داخل کادر دوربین بیاور")
            return
        }

        val points = result.landmarks()[0]
        val thumb = points[4]
        val index = points[8]
        val distance = hypot(thumb.x() - index.x(), thumb.y() - index.y())
        val pinching = if (pinchActive) distance < PINCH_RELEASE else distance < PINCH_START
        val now = System.currentTimeMillis()

        if (!pinching) {
            resetGesture()
            updateStatusThrottled("دست شناسایی شد", "برای شروع، شست و اشاره را به هم بچسبان")
            return
        }

        pinchFrames++
        if (!pinchActive) {
            if (pinchFrames < REQUIRED_PINCH_FRAMES) return
            pinchActive = true
            val y = (thumb.y() + index.y()) * 0.5f
            previousY = y
            smoothedY = y
            accumulatedUp = 0f
            lastFrameAt = now
            updateStatusThrottled("ژست فعال شد", "درحالی‌که دو انگشت چسبیده‌اند، دستت را به بالا ببر")
            return
        }

        val rawY = (thumb.y() + index.y()) * 0.5f
        smoothedY = if (smoothedY.isNaN()) rawY else smoothedY * 0.68f + rawY * 0.32f
        val delta = previousY - smoothedY
        val dt = (now - lastFrameAt).coerceAtLeast(1L)
        previousY = smoothedY
        lastFrameAt = now

        if (delta > 0f) accumulatedUp += delta
        val velocity = (delta / dt) * 1000f
        val stablePhone = motionMagnitude < MAX_DEVICE_MOTION
        if (stablePhone && accumulatedUp >= MIN_UPWARD_TRAVEL && velocity >= MIN_UPWARD_VELOCITY &&
            now - lastSwipeAt >= SWIPE_COOLDOWN) {
            lastSwipeAt = now
            val duration = (210f - velocity * 180f).toLong().coerceIn(85L, 190L)
            val success = AirSwipeAccessibilityService.performSwipe(duration)
            accumulatedUp = 0f
            updateStatusThrottled(
                if (success) "سوایپ اجرا شد ✓" else "سرویس دسترسی فعال نیست",
                if (success) "حرکت دست با موفقیت به اسکرول تبدیل شد" else "دسترسی AirSwipe را در تنظیمات روشن کن"
            )
        } else {
            updateStatusThrottled("در حال دنبال‌کردن دست…", "انگشت‌ها را چسبیده نگه دار و به بالا حرکت بده")
        }
    }

    @Synchronized
    private fun resetGesture() {
        pinchActive = false
        previousY = Float.NaN
        smoothedY = Float.NaN
        accumulatedUp = 0f
        lastFrameAt = 0L
        pinchFrames = 0
    }

    private fun updateStatusThrottled(first: String, second: String) {
        val now = System.currentTimeMillis()
        if (now - lastUiAt < 180L) return
        lastUiAt = now
        runOnUiThread { setStatus(first, second) }
    }

    private fun setStatus(first: String, second: String) {
        if (!::status.isInitialized) return
        status.text = first
        detail.text = second
    }

    override fun onResume() {
        super.onResume()
        sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    override fun onPause() {
        sensorManager.unregisterListener(this)
        super.onPause()
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type == Sensor.TYPE_GYROSCOPE) {
            motionMagnitude = hypot(hypot(event.values[0], event.values[1]), event.values[2])
        } else if (event.sensor.type == Sensor.TYPE_ACCELEROMETER) {
            val a = hypot(hypot(event.values[0], event.values[1]), event.values[2])
            // Gravity is approximately 9.81 m/s²; retain only noticeable device movement.
            val dynamic = kotlin.math.abs(a - SensorManager.GRAVITY_EARTH)
            motionMagnitude = maxOf(motionMagnitude * 0.75f, dynamic * 0.35f)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == CAMERA_REQUEST && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else if (requestCode == CAMERA_REQUEST) {
            setStatus("مجوز دوربین داده نشد", "برای تشخیص ژست دست، اجازه دوربین لازم است")
        }
    }

    override fun onDestroy() {
        cameraExecutor.shutdown()
        if (::handLandmarker.isInitialized) handLandmarker.close()
        super.onDestroy()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val CAMERA_REQUEST = 41
        private const val PINCH_START = 0.045f
        private const val PINCH_RELEASE = 0.075f
        private const val REQUIRED_PINCH_FRAMES = 2
        private const val MIN_UPWARD_TRAVEL = 0.075f
        private const val MIN_UPWARD_VELOCITY = 0.22f
        private const val MAX_DEVICE_MOTION = 2.8f
        private const val SWIPE_COOLDOWN = 420L
    }
}
