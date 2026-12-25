package dev.plankton.airswipe

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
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
    private lateinit var handLandmarker: HandLandmarker
    private lateinit var sensorManager: SensorManager
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var gyroMagnitude = 0f
    private var pinchActive = false
    private var previousY = Float.NaN
    private var lastSwipeAt = 0L
    private var enabled = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        buildUi()
        initializeHandTracker()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 41)
        }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 28, 24, 20)
        }
        status = TextView(this).apply {
            text = "AirSwipe آماده است؛ دستت را جلوی دوربین بگیر"
            textSize = 16f
            setPadding(0, 0, 0, 16)
        }
        previewView = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.PERFORMANCE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
        val previewParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        )
        val accessibilityButton = Button(this).apply {
            text = "فعال‌سازی دسترسی کنترل سوایپ"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }
        val toggleButton = Button(this).apply {
            text = "توقف / ادامه تشخیص"
            setOnClickListener {
                enabled = !enabled
                status.text = if (enabled) "تشخیص حرکت روشن است" else "تشخیص حرکت متوقف شد"
                previousY = Float.NaN
                pinchActive = false
            }
        }
        root.addView(status)
        root.addView(previewView, previewParams)
        root.addView(toggleButton)
        root.addView(accessibilityButton)
        setContentView(root)
    }

    private fun initializeHandTracker() {
        val baseOptions = BaseOptions.builder().setModelAssetPath("hand_landmarker.task").build()
        val options = HandLandmarker.HandLandmarkerOptions.builder()
            .setBaseOptions(baseOptions)
            .setRunningMode(RunningMode.LIVE_STREAM)
            .setNumHands(1)
            .setMinHandDetectionConfidence(0.55f)
            .setMinHandPresenceConfidence(0.55f)
            .setMinTrackingConfidence(0.55f)
            .setResultListener { result: HandLandmarkerResult, _ -> processHand(result) }
            .setErrorListener { error -> runOnUiThread { status.text = "خطای تشخیص دست: ${error.message}" } }
            .build()
        handLandmarker = HandLandmarker.createFromOptions(this, options)
    }

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()
            val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(cameraExecutor) { proxy ->
                val mediaImage = proxy.image
                if (mediaImage != null && ::handLandmarker.isInitialized) {
                    try {
                        val mpImage = MediaImageBuilder(mediaImage).build()
                        handLandmarker.detectAsync(mpImage, proxy.imageInfo.timestamp / 1_000_000L)
                    } catch (_: Exception) {
                    }
                }
                proxy.close()
            }
            try {
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, preview, analysis)
            } catch (e: Exception) {
                status.text = "راه‌اندازی دوربین ناموفق بود: ${e.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @Synchronized
    private fun processHand(result: HandLandmarkerResult) {
        if (!enabled || result.landmarks().isEmpty()) {
            pinchActive = false
            previousY = Float.NaN
            return
        }
        val points = result.landmarks()[0]
        val thumb = points[4]
        val index = points[8]
        val pinchDistance = hypot(thumb.x() - index.x(), thumb.y() - index.y())
        val isPinching = pinchDistance < 0.055f
        val centerY = (thumb.y() + index.y()) / 2f
        val now = System.currentTimeMillis()

        if (!isPinching) {
            pinchActive = false
            previousY = Float.NaN
            runOnUiThread { status.text = "دست پیدا شد؛ برای شروع شست و اشاره را به هم بچسبان" }
            return
        }

        if (!pinchActive) {
            pinchActive = true
            previousY = centerY
            runOnUiThread { status.text = "گرفتن دست فعال شد؛ به سمت بالا حرکت بده" }
            return
        }

        val upwardDelta = previousY - centerY
        previousY = centerY
        // Gyroscope rejects accidental triggers while the phone itself is being moved.
        if (upwardDelta > 0.035f && gyroMagnitude < 2.5f && now - lastSwipeAt > 320L) {
            lastSwipeAt = now
            val accepted = AirSwipeAccessibilityService.performSwipe()
            runOnUiThread {
                status.text = if (accepted) "سوایپ اجرا شد ✓" else "برای اجرای سوایپ، سرویس دسترس‌پذیری را فعال کن"
            }
        }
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
            gyroMagnitude = hypot(hypot(event.values[0], event.values[1]), event.values[2])
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 41 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startCamera()
        else status.text = "برای تشخیص حرکت دست، مجوز دوربین لازم است"
    }

    override fun onDestroy() {
        cameraExecutor.shutdown()
        if (::handLandmarker.isInitialized) handLandmarker.close()
        super.onDestroy()
    }
}
