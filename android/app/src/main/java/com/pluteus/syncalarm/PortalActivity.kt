package com.pluteus.syncalarm

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.Surface
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * ポータル表示（試作）：スマホを四角柱に立てかけ、インカメラのアイトラッキング（ML Kit顔検出）で
 * 目の位置を推定し、assets/portal.html がオフアクシス投影で柱の中のキャラクターを描画する。
 */
class PortalActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var pageReady = false
    private var modelName = ""
    private var eyesReg: com.google.firebase.firestore.ListenerRegistration? = null
    private var motionName = ""

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private val processing = AtomicBoolean(false)

    private var sensorOrientation = 270
    private var focalMm = 0f
    private var sensorPhysW = 0f
    private var sensorPhysH = 0f

    private val faceDetector by lazy {
        val opts = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setMinFaceSize(0.12f)
            .build()
        FaceDetection.getClient(opts)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            addJavascriptInterface(object {
                @android.webkit.JavascriptInterface
                fun log(cat: String, msg: String) { LogStore.add(cat, msg) }

                @android.webkit.JavascriptInterface
                fun publishEye(x: Double, y: Double, z: Double, at: Double) {
                    // 四角柱中心座標系の瞳位置を他端末と共有する
                    val uid = Repo.uid() ?: return
                    val dev = Prefs.deviceId(this@PortalActivity)
                    Repo.portalEyesDoc(uid)?.set(
                        mapOf("eyes" to mapOf(dev to mapOf("x" to x, "y" to y, "z" to z, "at" to at.toLong()))),
                        com.google.firebase.firestore.SetOptions.merge()
                    )
                }

                @android.webkit.JavascriptInterface
                fun ready() {
                    pageReady = true
                    runOnUiThread { sendInit() }
                }
            }, "AndroidPortal")
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: android.webkit.WebResourceRequest?
                ): android.webkit.WebResourceResponse? {
                    // JSライブラリはAPK同梱分、モデル・モーションは端末内キャッシュ（オフライン表示）
                    val url = request?.url?.toString() ?: return null
                    return HoloCache.intercept(this@PortalActivity, url)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    // モジュールスクリプトの実行完了前に呼ばれることがあるため、
                    // ページ側の ready() 通知と合わせて数回再送する
                    sendInit()
                    fetchHoloModelMotion()
                    watchRemoteEyes()
                    val h = android.os.Handler(android.os.Looper.getMainLooper())
                    for (delay in listOf(600L, 1600L, 3200L)) {
                        h.postDelayed({ if (!isFinishing) sendInit() }, delay)
                    }
                }
            }
            loadUrl("file:///android_asset/portal.html")
        }
        val closeBtn = Button(this).apply {
            text = "✕"
            textSize = 16f
            setOnClickListener { finish() }
        }
        val root = FrameLayout(this)
        root.addView(webView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val lp = FrameLayout.LayoutParams(120, 120, Gravity.TOP or Gravity.END)
        lp.setMargins(0, 24, 24, 0)
        root.addView(closeBtn, lp)
        setContentView(root)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA &&
            (grantResults.isEmpty() || grantResults[0] != PackageManager.PERMISSION_GRANTED)
        ) {
            Toast.makeText(this, "カメラ許可が必要です", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        }
    }

    override fun onDestroy() {
        eyesReg?.remove()
        eyesReg = null
        super.onDestroy()
    }

    override fun onPause() {
        stopCamera()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    /** 画面の物理サイズと柱の設定をページへ渡す。 */
    private fun sendInit() {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(dm)
        var screenW = if (dm.xdpi > 0) dm.widthPixels / dm.xdpi * 0.0254 else 0.07
        var screenH = if (dm.ydpi > 0) dm.heightPixels / dm.ydpi * 0.0254 else 0.155
        if (screenW > screenH) { val t = screenW; screenW = screenH; screenH = t }
        screenW = screenW.coerceIn(0.04, 0.12)
        screenH = screenH.coerceIn(0.08, 0.25)
        val json = String.format(
            Locale.US,
            "{\"screenW\":%.4f,\"screenH\":%.4f,\"pillarW\":%.3f,\"pillarH\":%.3f,\"leanDeg\":%.1f,\"flipX\":%b,\"modelName\":\"%s\",\"motionName\":\"%s\",\"position\":\"%s\",\"deviceId\":\"%s\"}",
            screenW, screenH,
            Prefs.portalPillarWCm(this) / 100.0,
            Prefs.portalPillarHCm(this) / 100.0,
            Prefs.portalLeanDeg(this).toDouble(),
            Prefs.portalFlipX(this),
            modelName.replace("\"", ""),
            motionName.replace("\"", ""),
            Prefs.holoPosition(this),
            Prefs.deviceId(this)
        )
        webView.evaluateJavascript("window.initPortal && window.initPortal('$json')", null)
        LogStore.add(
            "読込",
            "ポータル表示開始（画面 %.1f×%.1fcm、柱 %.0f×%.0fcm、角度 %.0f°）".format(
                Locale.US, screenW * 100, screenH * 100,
                Prefs.portalPillarWCm(this), Prefs.portalPillarHCm(this), Prefs.portalLeanDeg(this)
            )
        )
    }

    /** ホログラム表示で使っているモデルとモーションを流用する。 */
    /** 他端末の瞳位置（四角柱中心座標系）を受け取ってページへ渡す */
    private fun watchRemoteEyes() {
        if (eyesReg != null) return
        val uid = Repo.uid() ?: return
        eyesReg = Repo.portalEyesDoc(uid)?.addSnapshotListener { snap, _ ->
            val eyes = snap?.get("eyes") as? Map<*, *> ?: return@addSnapshotListener
            val sb = StringBuilder("{")
            var first = true
            for ((k, v) in eyes) {
                val m = v as? Map<*, *> ?: continue
                val x = (m["x"] as? Number)?.toDouble() ?: continue
                val y = (m["y"] as? Number)?.toDouble() ?: continue
                val z = (m["z"] as? Number)?.toDouble() ?: continue
                val at = (m["at"] as? Number)?.toLong() ?: continue
                if (!first) sb.append(",")
                first = false
                sb.append("\"").append(k.toString().replace("\"", "")).append("\":{\"x\":")
                    .append(x).append(",\"y\":").append(y).append(",\"z\":").append(z)
                    .append(",\"at\":").append(at).append("}")
            }
            sb.append("}")
            runOnUiThread {
                webView.evaluateJavascript(
                    "window.setRemoteEyes && window.setRemoteEyes('" + sb.toString() + "')", null)
            }
        }
    }

    private fun fetchHoloModelMotion() {
        val uid = Repo.uid() ?: return
        Repo.settingsDoc(uid)?.get()?.addOnSuccessListener { snap ->
            val m = snap.getString("holoModel") ?: ""
            if (m.isNotEmpty() && !m.startsWith("local:")) modelName = m
            if (pageReady) sendInit()
        }
        Repo.holoDoc(uid)?.get()?.addOnSuccessListener { snap ->
            @Suppress("UNCHECKED_CAST")
            val motion = snap.get("motion") as? Map<String, Any?>
            val name = motion?.get("name") as? String ?: ""
            if (name.isNotEmpty()) motionName = name
            if (pageReady) sendInit()
        }
    }

    // ---------- インカメラ＋顔検出 ----------

    private fun startCamera() {
        if (cameraDevice != null) return
        val cm = getSystemService(CameraManager::class.java) ?: return
        var frontId: String? = null
        for (id in cm.cameraIdList) {
            val ch = cm.getCameraCharacteristics(id)
            if (ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT) {
                frontId = id
                sensorOrientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 270
                focalMm = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                    ?.firstOrNull() ?: 0f
                val phys = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                if (phys != null) { sensorPhysW = phys.width; sensorPhysH = phys.height }
                break
            }
        }
        if (frontId == null) {
            Toast.makeText(this, "インカメラが見つかりません", Toast.LENGTH_LONG).show()
            return
        }
        cameraThread = HandlerThread("portal-camera").apply { start() }
        cameraHandler = Handler(cameraThread!!.looper)

        val ch = cm.getCameraCharacteristics(frontId)
        val sizes = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.YUV_420_888)?.toList() ?: emptyList()
        val size = sizes.minByOrNull { abs(it.width - 640) + abs(it.height - 480) }
        val w = size?.width ?: 640
        val h = size?.height ?: 480
        imageReader = ImageReader.newInstance(w, h, ImageFormat.YUV_420_888, 2)
        imageReader!!.setOnImageAvailableListener({ reader -> onFrame(reader) }, cameraHandler)

        try {
            cm.openCamera(frontId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    cameraDevice = device
                    val surface = imageReader!!.surface
                    @Suppress("DEPRECATION")
                    device.createCaptureSession(
                        listOf(surface),
                        object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                session = s
                                val req = device.createCaptureRequest(
                                    CameraDevice.TEMPLATE_PREVIEW
                                ).apply {
                                    addTarget(surface)
                                    set(
                                        CaptureRequest.CONTROL_AF_MODE,
                                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                                    )
                                }.build()
                                try {
                                    s.setRepeatingRequest(req, null, cameraHandler)
                                } catch (e: Exception) {
                                    LogStore.add("エラー", "ポータル：カメラ開始失敗 " + e.message)
                                }
                            }

                            override fun onConfigureFailed(s: CameraCaptureSession) {
                                LogStore.add("エラー", "ポータル：カメラセッション構成失敗")
                            }
                        },
                        cameraHandler
                    )
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    if (cameraDevice === device) cameraDevice = null
                }

                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    if (cameraDevice === device) cameraDevice = null
                    LogStore.add("エラー", "ポータル：カメラエラー $error")
                }
            }, cameraHandler)
        } catch (e: SecurityException) {
            Toast.makeText(this, "カメラ許可が必要です", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            LogStore.add("エラー", "ポータル：カメラ起動失敗 " + e.message)
        }
    }

    private fun stopCamera() {
        try { session?.close() } catch (e: Exception) {}
        session = null
        try { cameraDevice?.close() } catch (e: Exception) {}
        cameraDevice = null
        try { imageReader?.close() } catch (e: Exception) {}
        imageReader = null
        cameraThread?.quitSafely()
        cameraThread = null
        cameraHandler = null
    }

    private fun onFrame(reader: ImageReader) {
        val image = try {
            reader.acquireLatestImage()
        } catch (e: Exception) {
            null
        } ?: return
        if (!processing.compareAndSet(false, true)) {
            image.close()
            return
        }
        // 端末は縦向き固定（ROTATION_0）。インカメラの回転補正角
        val rotationDegrees = (sensorOrientation + 0) % 360
        val input = InputImage.fromMediaImage(image, rotationDegrees)
        val imgW = image.width
        val imgH = image.height
        faceDetector.process(input)
            .addOnSuccessListener { faces ->
                handleFaces(faces, imgW, imgH, rotationDegrees)
            }
            .addOnFailureListener { e ->
                LogStore.add("エラー", "ポータル：顔検出失敗 " + e.message)
            }
            .addOnCompleteListener {
                image.close()
                processing.set(false)
            }
    }

    private fun handleFaces(
        faces: List<com.google.mlkit.vision.face.Face>,
        imgW: Int, imgH: Int, rotationDegrees: Int
    ) {
        if (!pageReady) return
        val face = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }
        val leftEye = face?.getLandmark(FaceLandmark.LEFT_EYE)?.position
        val rightEye = face?.getLandmark(FaceLandmark.RIGHT_EYE)?.position
        if (face == null || leftEye == null || rightEye == null ||
            focalMm <= 0f || sensorPhysW <= 0f || sensorPhysH <= 0f
        ) {
            sendEye(0.0, 0.0, 0.0, false)
            return
        }
        val rotated = rotationDegrees == 90 || rotationDegrees == 270
        val uprightW = if (rotated) imgH else imgW
        val uprightH = if (rotated) imgW else imgH
        // 正立画像のX軸に対応するセンサー物理幅
        val physForX = if (rotated) sensorPhysH else sensorPhysW
        val physForY = if (rotated) sensorPhysW else sensorPhysH
        val focalPxX = focalMm / physForX * uprightW
        val focalPxY = focalMm / physForY * uprightH
        val eyeDistPx = abs(rightEye.x - leftEye.x).toDouble()
        if (eyeDistPx < 8.0) {
            sendEye(0.0, 0.0, 0.0, false)
            return
        }
        // 瞳孔間距離 63mm を基準に距離を推定
        val ez = focalPxX * 0.063 / eyeDistPx
        if (ez.isNaN() || ez < 0.12 || ez > 3.0) {
            sendEye(0.0, 0.0, 0.0, false)
            return
        }
        val mx = (leftEye.x + rightEye.x) / 2.0
        val my = (leftEye.y + rightEye.y) / 2.0
        val ex = (mx - uprightW / 2.0) * ez / focalPxX
        val ey = (my - uprightH / 2.0) * ez / focalPxY
        sendEye(ex, ey, ez, true)
    }

    private fun sendEye(ex: Double, ey: Double, ez: Double, found: Boolean) {
        val js = String.format(
            Locale.US, "window.setEye && window.setEye(%.4f,%.4f,%.4f,%b)",
            ex, ey, ez, found
        )
        runOnUiThread { webView.evaluateJavascript(js, null) }
    }

    companion object {
        private const val REQ_CAMERA = 4711
    }
}
