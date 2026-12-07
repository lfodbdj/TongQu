package com.antidip.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.hardware.Camera
import android.media.ExifInterface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.antidip.AiJudge
import com.antidip.AppConfig
import com.antidip.Constants
import com.antidip.QuestionBankManager
import com.antidip.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * V2.5 拍照录题（用户要求 2026-11-28）：
 *   快门（应用内相机）→ 直接裁剪 → AI 识别（一次识别多题）→ 家长勾选/修改
 *   → 一律转成填空题批量入库。
 *
 * V2.5 变更（对照 v2.4.1）：
 *  - 改用 Camera1（android.hardware.Camera，框架自带零依赖）做**应用内预览**，
 *    按下快门后立即进入裁剪模式，跳过系统相机的"确定"复核页；
 *  - AI 提示词改为识别照片中**所有**清晰题目（最多 8 道），
 *    [AiJudge.extractQuestionsFromImage] 返回列表；
 *  - 复核表单改为多题卡片列表（勾选 + 科目 + 题干 + 答案），一键批量保存；
 *    「手动添加一道」兜底未配置视觉模型 / 识别失败的场景；
 *  - 一律转填空题：choice 的正确选项文字自动转为填空答案；
 *  - 位图解码/旋转/缩放/JPEG 编码全部在 IO 线程。
 *
 * 权限：CAMERA 为运行时危险权限，进入页面即请求；拒绝则提示并保留"授权"按钮。
 * 本页从成长乐园首页进入；不导出。
 */
class PhotoQuizActivity : AppCompatActivity() {

    private lateinit var bankManager: QuestionBankManager

    // 相机态
    private lateinit var cameraBox: FrameLayout
    private lateinit var previewTexture: TextureView
    private lateinit var btnShutter: Button
    private lateinit var btnGrant: Button
    private var camera: Camera? = null
    /** V2.6：后置摄像头 sensor 方向（不再用 params.setRotation，改为拍后手动旋转）。 */
    private var sensorOrientation = 90
    private val mainHandler = Handler(Looper.getMainLooper())

    // 裁剪态
    private lateinit var photoWrap: FrameLayout
    private lateinit var preview: ImageView
    private lateinit var cropOverlay: CropOverlayView
    private lateinit var cropHint: TextView
    private lateinit var btnCrop: Button
    private var frozenBitmap: Bitmap? = null
    private var currentBitmap: Bitmap? = null

    // 表单态（多题）
    private lateinit var tvStatus: TextView
    private lateinit var btnRetake: Button
    private lateinit var btnExtract: Button
    private lateinit var formTitle: TextView
    private lateinit var formBox: LinearLayout
    private lateinit var btnAddManual: Button
    private lateinit var btnSaveAll: Button
    private val drafts = mutableListOf<Draft>()

    private class Draft(
        val root: LinearLayout,
        val check: CheckBox,
        val spinner: Spinner,
        val content: EditText,
        val answer: EditText,
        /** V2.6 讲解展示行（生成中/已生成）。 */
        val explainLabel: TextView
    ) {
        /** AI 生成的讲解文本（空 = 未生成/失败）。 */
        var explanation: String = ""
    }

    private val grade: Int
        get() = AppConfig.getSelectedGrade(this).let {
            if (it == Constants.ALL_GRADES) 4 else it
        }

    private val subjectLabels = listOf("数学", "语文", "英语", "科学", "道法")
    private val subjectValues = listOf("math", "chinese", "english", "science", "moral")

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startCamera()
        } else {
            tvStatus.text = getString(R.string.photo_perm_denied)
            btnGrant.visibility = View.VISIBLE
        }
    }

    /**
     * V2.6 兜底：应用内相机连续返回空白帧（个别 ROM 的 Camera1 兼容问题）时，
     * 自动切换到系统相机拍一张（v2.4.1 验证过该路径稳定），拍完同样进入裁剪。
     */
    private var systemPhotoFile: java.io.File? = null
    private val systemCapture = registerForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { ok ->
        val f = systemPhotoFile
        if (!ok || f == null || !f.exists()) {
            tvStatus.text = getString(R.string.photo_capture_cancel)
            return@registerForActivityResult
        }
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) {
                runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull()
            }
            if (bmp == null) {
                tvStatus.text = getString(R.string.photo_read_fail)
                return@launch
            }
            frozenBitmap = bmp
            enterCropMode(bmp)
        }
    }

    /** 打开系统相机兜底拍摄。 */
    private fun launchSystemCamera() {
        val dir = java.io.File(cacheDir, "question_photos").apply { mkdirs() }
        val f = java.io.File(dir, "q_${System.currentTimeMillis()}.jpg")
        systemPhotoFile = f
        val uri = androidx.core.content.FileProvider.getUriForFile(
            this, "$packageName.fileprovider", f
        )
        try {
            systemCapture.launch(uri)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "system camera unavailable", e)
            Toast.makeText(this, R.string.photo_no_camera, Toast.LENGTH_LONG).show()
        }
    }

    private fun dp(v: Int): Int = (resources.displayMetrics.density * v).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        bankManager = QuestionBankManager(this)

        val root = ScrollView(this).apply { setBackgroundColor(getColor(R.color.background)) }
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(28))
        }
        root.addView(inner, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        setContentView(root)

        inner.addView(TextView(this).apply {
            text = getString(R.string.photo_title)
            textSize = 22f
            paint.isFakeBoldText = true
            setTextColor(getColor(R.color.on_surface))
        })
        inner.addView(TextView(this).apply {
            text = getString(R.string.photo_sub)
            textSize = 13f
            setTextColor(getColor(R.color.text_secondary))
            setPadding(0, dp(6), 0, dp(12))
        })

        tvStatus = TextView(this).apply {
            textSize = 14f
            setTextColor(getColor(R.color.text_secondary))
            text = getString(R.string.photo_hint_capture)
            setPadding(0, dp(4), 0, dp(10))
        }
        inner.addView(tvStatus)

        // 相机预览（TextureView 在 ScrollView 中不挖洞、可正常滚动）
        cameraBox = FrameLayout(this)
        previewTexture = TextureView(this)
        cameraBox.addView(previewTexture, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, dp(320)
        ))
        inner.addView(cameraBox, margin(6))

        btnShutter = Button(this).apply {
            text = getString(R.string.photo_capture)
            styleLime()
            setOnClickListener { takePicture() }
        }
        inner.addView(btnShutter, margin(6))

        btnGrant = Button(this).apply {
            text = getString(R.string.photo_perm_needed)
            styleLime()
            visibility = View.GONE
            setOnClickListener {
                permLauncher.launch(Manifest.permission.CAMERA)
            }
        }
        inner.addView(btnGrant, margin(6))

        // 裁剪区（快门后立即显示冻结帧 + 裁剪浮层）
        preview = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(getColor(R.color.surface))
                setStroke(dp(1), getColor(R.color.divider))
            }
        }
        cropOverlay = CropOverlayView(this).apply { visibility = View.GONE }
        photoWrap = FrameLayout(this).apply { visibility = View.GONE }
        photoWrap.addView(preview, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ))
        photoWrap.addView(cropOverlay, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))
        inner.addView(photoWrap, margin(10))

        cropHint = TextView(this).apply {
            text = getString(R.string.photo_crop_hint)
            textSize = 13f
            setTextColor(getColor(R.color.text_secondary))
            setPadding(0, dp(8), 0, dp(4))
            visibility = View.GONE
        }
        inner.addView(cropHint)
        btnCrop = Button(this).apply {
            text = getString(R.string.photo_btn_crop)
            styleLime()
            visibility = View.GONE
            setOnClickListener { confirmCrop() }
        }
        inner.addView(btnCrop, margin(4))

        btnRetake = Button(this).apply {
            text = getString(R.string.photo_retake)
            styleLime()
            visibility = View.GONE
            setOnClickListener { backToCamera() }
        }
        inner.addView(btnRetake, margin(4))

        btnExtract = Button(this).apply {
            text = getString(R.string.photo_extract)
            styleLime()
            isEnabled = false
            setOnClickListener { runExtract() }
        }
        inner.addView(btnExtract, margin(6))

        // 多题复核表单
        formTitle = TextView(this).apply {
            text = getString(R.string.photo_form_title)
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.on_surface))
            setPadding(0, dp(12), 0, dp(4))
            visibility = View.GONE
        }
        inner.addView(formTitle)
        formBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        inner.addView(formBox)
        btnAddManual = Button(this).apply {
            text = getString(R.string.photo_add_manual)
            styleLime()
            visibility = View.GONE
            setOnClickListener { addDraft(null) }
        }
        inner.addView(btnAddManual, margin(6))
        btnSaveAll = Button(this).apply {
            text = getString(R.string.photo_save_selected)
            styleLime()
            visibility = View.GONE
            setOnClickListener { saveSelected() }
        }
        inner.addView(btnSaveAll, margin(14))
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    override fun onResume() {
        super.onResume()
        if (hasCameraPermission()) {
            startCamera()
        } else if (camera == null) {
            permLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onPause() {
        super.onPause()
        releaseCamera()
    }

    // ---------------- Camera1 应用内相机 ----------------

    private fun startCamera() {
        btnGrant.visibility = View.GONE
        try {
            val cam = Camera.open(0)
            val info = Camera.CameraInfo()
            Camera.getCameraInfo(0, info)
            sensorOrientation = info.orientation
            val params = cam.parameters
            val best = params.supportedPreviewSizes
                .filter { it.width <= 1920 }
                .maxByOrNull { it.width * it.height }
            best?.let { params.setPreviewSize(it.width, it.height) }
            // V2.6 修复「快门后白屏」：EMUI 上 params.setRotation() 与
            // setDisplayOrientation + TextureView 预览同时使用时，JPEG 会返回
            // 全白帧（真机实测：预览正常、拍出的图 min=max=255 无噪声、AI 识别
            // 无内容）。改为不设 rotation，拍摄后按 sensor 方向手动旋转；
            // 同时显式指定 JPEG 尺寸，避免默认超大输出触发兼容问题。
            val picSize = params.supportedPictureSizes
                .filter { it.width <= 2560 && it.height <= 2560 }
                .maxByOrNull { it.width * it.height }
                ?: params.supportedPictureSizes.maxByOrNull { it.width * it.height }
            picSize?.let { params.setPictureSize(it.width, it.height) }
            if (params.supportedFocusModes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                params.focusMode = Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE
            }
            cam.parameters = params
            cam.setDisplayOrientation(90)
            camera = cam
            android.util.Log.d(
                TAG,
                "camera opened: preview=${best?.width}x${best?.height} " +
                    "picture=${picSize?.width}x${picSize?.height} orientation=${info.orientation}"
            )
            if (previewTexture.isAvailable) {
                attachPreviewAndStart()
            } else {
                previewTexture.surfaceTextureListener = surfaceListener
            }
        } catch (e: Exception) {
            camera = null
            android.util.Log.w(TAG, "open camera failed", e)
            tvStatus.text = getString(R.string.photo_camera_failed)
        }
    }

    private val surfaceListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(st: android.graphics.SurfaceTexture, w: Int, h: Int) {
            attachPreviewAndStart()
        }
        override fun onSurfaceTextureSizeChanged(st: android.graphics.SurfaceTexture, w: Int, h: Int) = Unit
        override fun onSurfaceTextureDestroyed(st: android.graphics.SurfaceTexture): Boolean {
            releaseCamera()
            return true
        }
        override fun onSurfaceTextureUpdated(st: android.graphics.SurfaceTexture) = Unit
    }

    private fun attachPreviewAndStart() {
        val cam = camera ?: return
        try {
            cam.setPreviewTexture(previewTexture.surfaceTexture)
            cam.startPreview()
        } catch (e: Exception) {
            tvStatus.text = getString(R.string.photo_camera_failed)
        }
    }

    private fun releaseCamera() {
        try {
            camera?.stopPreview()
        } catch (e: Exception) { /* 预览可能未启动 */ }
        try {
            camera?.release()
        } catch (e: Exception) { /* 已释放 */ }
        camera = null
    }

    /** 快门：拍一张 → 直接进入裁剪（跳过系统相机复核页，用户要求 2026-11-28）。 */
    private fun takePicture() {
        val cam = camera ?: run {
            // 预览 surface 被销毁后 camera 会被回收（见 onSurfaceTextureDestroyed），
            // 此时相机不可用：重新打开，避免"点了没反应/白屏"。
            if (hasCameraPermission()) startCamera() else permLauncher.launch(Manifest.permission.CAMERA)
            return
        }
        btnShutter.isEnabled = false
        captureOnce(cam, retry = 1)
    }

    /**
     * 拍摄一次并解码；V2.6：若解码结果近似纯色（白/黑帧，说明相机还没吐出
     * 有效帧或 JPEG 异常），自动重试 [retry] 次，仍失败则提示用户。
     */
    private fun captureOnce(cam: Camera, retry: Int) {
        try {
            cam.takePicture(null, null, Camera.PictureCallback { data, _ ->
                if (data == null || data.isEmpty()) {
                    if (retry > 0) {
                        mainHandler.postDelayed({ captureOnce(cam, retry - 1) }, 500)
                    } else {
                        btnShutter.isEnabled = true
                        tvStatus.text = getString(R.string.photo_read_fail)
                        runCatching { cam.startPreview() }
                    }
                    return@PictureCallback
                }
                lifecycleScope.launch {
                    val bmp = withContext(Dispatchers.IO) { decodeUpright(data) }
                    if (bmp == null) {
                        btnShutter.isEnabled = true
                        tvStatus.text = getString(R.string.photo_read_fail)
                        runCatching { cam.startPreview() }
                        return@launch
                    }
                    if (isBlankFrame(bmp) && retry > 0) {
                        // 空白帧（真机 EMUI 首帧常见）：等一拍再重拍一次
                        android.util.Log.w(TAG, "blank frame detected, retry=$retry")
                        withContext(Dispatchers.Main) {
                            mainHandler.postDelayed({ captureOnce(cam, retry - 1) }, 500)
                        }
                        return@launch
                    }
                    if (isBlankFrame(bmp)) {
                        // 多次仍为空白帧 → 该 ROM 的 Camera1 不兼容，切系统相机兜底
                        android.util.Log.w(TAG, "blank frame persists, falling back to system camera")
                        btnShutter.isEnabled = true
                        releaseCamera()
                        tvStatus.text = getString(R.string.photo_fallback_system)
                        launchSystemCamera()
                        return@launch
                    }
                    btnShutter.isEnabled = true
                    frozenBitmap = bmp
                    enterCropMode(bmp)
                }
            })
        } catch (e: Exception) {
            android.util.Log.w(TAG, "takePicture failed", e)
            btnShutter.isEnabled = true
            if (retry > 0) {
                mainHandler.postDelayed({ captureOnce(cam, retry - 1) }, 500)
            } else {
                tvStatus.text = getString(R.string.photo_read_fail)
            }
        }
    }

    /**
     * 近似纯色判定（空白帧检测）：网格采样，若亮度极差 < 6 且均值很亮或很暗
     * 视为无效帧。真实照片必带有噪声与纹理（极差远大于 6）。
     */
    private fun isBlankFrame(bmp: Bitmap): Boolean {
        var min = 255; var max = 0
        val stepX = (bmp.width / 32).coerceAtLeast(1)
        val stepY = (bmp.height / 32).coerceAtLeast(1)
        var y = 0
        while (y < bmp.height) {
            var x = 0
            while (x < bmp.width) {
                val p = bmp.getPixel(x, y)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val lum = (r * 30 + g * 59 + b * 11) / 100
                if (lum < min) min = lum
                if (lum > max) max = lum
                x += stepX
            }
            y += stepY
        }
        return (max - min) < 6
    }

    /** 解码 + 转正（IO 线程调用）：优先用 EXIF 方向，否则按 sensor 方向旋转。 */
    private fun decodeUpright(data: ByteArray): Bitmap? {
        return try {
            val src = BitmapFactory.decodeByteArray(data, 0, data.size) ?: return null
            val exif = try {
                ExifInterface(ByteArrayInputStream(data))
            } catch (e: Exception) {
                null
            }
            val orientation = exif?.getAttributeInt(
                ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
            ) ?: ExifInterface.ORIENTATION_NORMAL
            var degrees = when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
            // V2.6：不再调用 params.setRotation()，JPEG 以 sensor 原始方向输出
            // （通常横向）→ 若 EXIF 未给旋转信息，则按 sensor 方向补旋转。
            if (degrees == 0 && sensorOrientation != 0) {
                degrees = sensorOrientation
            }
            if (degrees == 0) {
                src
            } else {
                val m = Matrix().apply { postRotate(degrees.toFloat()) }
                Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
            }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "decode failed", e)
            null
        }
    }

    // ---------------- 裁剪 ----------------

    /** 进入裁剪模式：显示冻结帧 + 裁剪浮层，隐藏表单与识别按钮。 */
    private fun enterCropMode(bmp: Bitmap) {
        currentBitmap = bmp
        preview.setImageBitmap(bmp)
        cameraBox.visibility = View.GONE
        btnShutter.visibility = View.GONE
        preview.visibility = View.VISIBLE
        photoWrap.visibility = View.VISIBLE
        cropOverlay.visibility = View.VISIBLE
        cropOverlay.resetRect()
        cropHint.visibility = View.VISIBLE
        btnCrop.visibility = View.VISIBLE
        btnRetake.visibility = View.GONE
        btnExtract.isEnabled = false
        formTitle.visibility = View.GONE
        formBox.visibility = View.GONE
        btnAddManual.visibility = View.GONE
        btnSaveAll.visibility = View.GONE
        tvStatus.text = getString(R.string.photo_crop_hint)
    }

    /** 确认裁剪：浮层矩形经 imageMatrix 逆映射回位图坐标后裁剪 → 表单态。 */
    private fun confirmCrop() {
        val src = frozenBitmap ?: return
        val bw = src.width
        val bh = src.height
        val inv = Matrix()
        preview.imageMatrix.invert(inv)
        val dst = RectF()
        inv.mapRect(dst, cropOverlay.rect)
        val left = dst.left.toInt().coerceIn(0, bw - 1)
        val top = dst.top.toInt().coerceIn(0, bh - 1)
        val right = dst.right.toInt().coerceIn(left + 1, bw)
        val bottom = dst.bottom.toInt().coerceIn(top + 1, bh)
        if (right - left < 40 || bottom - top < 40) {
            Toast.makeText(this, R.string.photo_crop_too_small, Toast.LENGTH_SHORT).show()
            return
        }
        val cropped = Bitmap.createBitmap(src, left, top, right - left, bottom - top)
        currentBitmap = cropped
        preview.setImageBitmap(cropped)
        cropOverlay.visibility = View.GONE
        cropHint.visibility = View.GONE
        btnCrop.visibility = View.GONE
        btnRetake.visibility = View.VISIBLE
        btnExtract.isEnabled = true
        tvStatus.text = getString(R.string.photo_crop_ok)
    }

    /** 重拍：回到相机预览（裁剪/表单态 → 相机态）。 */
    private fun backToCamera() {
        frozenBitmap = null
        currentBitmap = null
        photoWrap.visibility = View.GONE
        preview.visibility = View.GONE
        cropOverlay.visibility = View.GONE
        cropHint.visibility = View.GONE
        btnCrop.visibility = View.GONE
        btnRetake.visibility = View.GONE
        btnExtract.isEnabled = false
        formTitle.visibility = View.GONE
        formBox.visibility = View.GONE
        formBox.removeAllViews()
        drafts.clear()
        btnAddManual.visibility = View.GONE
        btnSaveAll.visibility = View.GONE
        tvStatus.text = getString(R.string.photo_hint_capture)
        cameraBox.visibility = View.VISIBLE
        btnShutter.visibility = View.VISIBLE
        if (camera == null && hasCameraPermission()) {
            startCamera()
        } else {
            attachPreviewAndStart()
        }
    }

    // ---------------- AI 识别（多题） ----------------

    private fun runExtract() {
        val bmp = currentBitmap ?: return
        if (AiJudge.loadConfig(this) == null) {
            tvStatus.text = getString(R.string.photo_ai_not_configured)
            showForm(emptyList())
            return
        }
        btnExtract.isEnabled = false
        btnRetake.isEnabled = false
        tvStatus.text = getString(R.string.photo_extracting)
        lifecycleScope.launch {
            val parsed = try {
                val b64 = encodeBitmapJpegBase64(bmp)
                AiJudge.extractQuestionsFromImage(this@PhotoQuizActivity, b64)
            } catch (e: Exception) {
                emptyList()
            }
            btnExtract.isEnabled = true
            btnRetake.isEnabled = true
            if (parsed.isEmpty()) {
                tvStatus.text = getString(R.string.photo_none_found)
                showForm(emptyList())
                return@launch
            }
            tvStatus.text = getString(R.string.photo_found_fmt, parsed.size)
            showForm(parsed)
        }
    }

    /** 当前位图 → 缩放（最长边 1600）→ JPEG(85) → Base64。IO 线程执行。 */
    private suspend fun encodeBitmapJpegBase64(bmp: Bitmap): String =
        withContext(Dispatchers.IO) {
            val maxEdge = 1600
            val longest = maxOf(bmp.width, bmp.height)
            val src = if (longest > maxEdge) {
                val scale = maxEdge.toFloat() / longest
                Bitmap.createScaledBitmap(
                    bmp,
                    (bmp.width * scale).toInt().coerceAtLeast(1),
                    (bmp.height * scale).toInt().coerceAtLeast(1),
                    true
                )
            } else {
                bmp
            }
            val out = ByteArrayOutputStream()
            src.compress(Bitmap.CompressFormat.JPEG, 85, out)
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }

    // ---------------- 多题复核表单 ----------------

    /** 展示多题卡片（[parsed] 为空时放一张空白卡供手动填写）。 */
    private fun showForm(parsed: List<AiJudge.ParsedQuestion>) {
        formBox.removeAllViews()
        drafts.clear()
        formTitle.visibility = View.VISIBLE
        formBox.visibility = View.VISIBLE
        btnAddManual.visibility = View.VISIBLE
        btnSaveAll.visibility = View.VISIBLE
        if (parsed.isEmpty()) {
            addDraft(null)
        } else {
            parsed.forEach { addDraft(it) }
        }
    }

    /** 加一张题卡（[p] 非空时用识别结果预填；choice 自动转填空答案）。 */
    private fun addDraft(p: AiJudge.ParsedQuestion?) {
        val idx = drafts.size + 1
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(getColor(R.color.surface))
                setStroke(dp(1), getColor(R.color.divider))
            }
        }
        val headRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val check = CheckBox(this).apply {
            text = "题 $idx"
            isChecked = true
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.on_surface))
        }
        headRow.addView(check)
        headRow.addView(TextView(this).apply {
            text = getString(R.string.photo_subject)
            textSize = 12f
            setTextColor(getColor(R.color.text_secondary))
            setPadding(dp(12), 0, dp(6), 0)
        })
        val spinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@PhotoQuizActivity,
                android.R.layout.simple_spinner_item, subjectLabels
            ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        }
        headRow.addView(spinner, LinearLayout.LayoutParams(0,
            LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(headRow)

        card.addView(TextView(this).apply {
            text = getString(R.string.photo_content)
            textSize = 12f
            setTextColor(getColor(R.color.text_secondary))
            setPadding(0, dp(8), 0, dp(2))
        })
        val contentEt = editText(getString(R.string.photo_content_hint))
        card.addView(contentEt)
        card.addView(TextView(this).apply {
            text = getString(R.string.photo_answer)
            textSize = 12f
            setTextColor(getColor(R.color.text_secondary))
            setPadding(0, dp(8), 0, dp(2))
        })
        val answerEt = editText(getString(R.string.photo_answer_hint))
        card.addView(answerEt)

        // V2.6 自动题目讲解（用户要求 2026-12-07）：识别后自动生成，展示在题卡内
        val explainLabel = TextView(this).apply {
            textSize = 12.5f
            setTextColor(getColor(R.color.primary))
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(0xFFF4FAEF.toInt())
            }
            visibility = View.GONE
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(10)
            layoutParams = lp
        }
        card.addView(explainLabel)

        // V2.6：手动补录/重生成讲解入口（AI 未配置时不显示）
        var draftRef: Draft? = null
        val btnExplain = TextView(this).apply {
            text = getString(R.string.photo_gen_explain)
            textSize = 12f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.primary))
            setPadding(0, dp(8), 0, 0)
            visibility = if (AiJudge.loadConfig(this@PhotoQuizActivity) != null) {
                View.VISIBLE
            } else {
                View.GONE
            }
            setOnClickListener { draftRef?.let { generateExplanation(it) } }
        }
        card.addView(btnExplain)

        if (p != null) {
            val subjIdx = subjectValues.indexOf(p.subject).coerceAtLeast(0)
            spinner.setSelection(subjIdx)
            contentEt.setText(p.content)
            // 一律转填空题（用户要求 2026-11-28）：choice → 正确选项文字作答案
            val answerText = if (p.type == "choice") {
                val i = "ABCD".indexOf(p.answer.trim().uppercase())
                if (i in p.options.indices) p.options[i] else p.answer
            } else {
                p.answer
            }
            answerEt.setText(answerText)
        }
        formBox.addView(card, margin(6))
        val draft = Draft(card, check, spinner, contentEt, answerEt, explainLabel)
        draftRef = draft
        drafts.add(draft)
        if (p != null) generateExplanation(draft)
    }

    /**
     * V2.6 自动生成题目讲解（用户要求 2026-12-07）：识别出的每道题并行请求，
     * 完成即就地更新题卡；失败则静默隐藏（不影响录入流程）。手动添加的题在
     * 首次保存前不请求（题干/答案由家长输入）。
     */
    private fun generateExplanation(draft: Draft) {
        val content = draft.content.text?.toString()?.trim().orEmpty()
        val answer = draft.answer.text?.toString()?.trim().orEmpty()
        if (content.isEmpty() || answer.isEmpty()) return
        if (AiJudge.loadConfig(this) == null) return
        val subject = subjectValues.getOrElse(draft.spinner.selectedItemPosition) { "math" }
        draft.explainLabel.visibility = View.VISIBLE
        draft.explainLabel.text = getString(R.string.photo_explaining)
        draft.explainLabel.setTextColor(getColor(R.color.text_secondary))
        lifecycleScope.launch {
            val text = try {
                AiJudge.explainQuestion(this@PhotoQuizActivity, content, answer, subject)
            } catch (e: Exception) {
                null
            }
            if (text.isNullOrBlank()) {
                draft.explainLabel.visibility = View.GONE
                return@launch
            }
            draft.explanation = text
            draft.explainLabel.visibility = View.VISIBLE
            draft.explainLabel.setTextColor(getColor(R.color.primary))
            draft.explainLabel.text = getString(R.string.photo_explain_fmt, text)
        }
    }

    /** 保存所有勾选且填写完整的题目（一律 fill，按题干+年级去重）。 */
    private fun saveSelected() {
        val targets = drafts.filter { it.check.isChecked }
        if (targets.isEmpty()) {
            Toast.makeText(this, R.string.photo_need_checked, Toast.LENGTH_SHORT).show()
            return
        }
        for (d in targets) {
            if (d.content.text?.toString()?.trim().isNullOrEmpty()) {
                Toast.makeText(this, R.string.photo_need_content, Toast.LENGTH_SHORT).show()
                return
            }
            if (d.answer.text?.toString()?.trim().isNullOrEmpty()) {
                Toast.makeText(this, R.string.photo_need_answer, Toast.LENGTH_SHORT).show()
                return
            }
        }
        btnSaveAll.isEnabled = false
        lifecycleScope.launch {
            var saved = 0
            var skipped = 0
            for (d in targets) {
                val subject = subjectValues.getOrElse(d.spinner.selectedItemPosition) { "math" }
                val ok = bankManager.addSingleQuestion(
                    subject = subject,
                    grade = grade,
                    type = "fill",
                    content = d.content.text?.toString()?.trim().orEmpty(),
                    options = emptyList(),
                    answer = d.answer.text?.toString()?.trim().orEmpty(),
                    // V2.6：AI 讲解随题目入库（错题本可展示）
                    explanation = d.explanation
                )
                if (ok) {
                    saved++
                    // V2.6（用户要求 2026-12-07）：保存即自动加入错题本，
                    // 便于孩子之后在错题本里复习（无需家长手动加）。
                    val contentText = d.content.text?.toString()?.trim().orEmpty()
                    val answerText = d.answer.text?.toString()?.trim().orEmpty()
                    com.antidip.data.ProgressStore.addWrongEntry(
                        this@PhotoQuizActivity,
                        com.antidip.ProgressRules.WrongEntry(
                            content = contentText,
                            answer = answerText,
                            subject = subject,
                            grade = grade,
                            wrongCount = 1,
                            lastWrongAt = System.currentTimeMillis()
                        )
                    )
                } else {
                    skipped++
                }
            }
            btnSaveAll.isEnabled = true
            Toast.makeText(
                this@PhotoQuizActivity,
                getString(R.string.photo_saved_fmt, saved, skipped),
                Toast.LENGTH_LONG
            ).show()
            if (saved > 0) finish()
        }
    }

    // ---------------- 通用小件 ----------------

    private fun editText(hintText: String): EditText = EditText(this).apply {
        hint = hintText
        setTextColor(getColor(R.color.on_surface))
        setHintTextColor(getColor(R.color.text_secondary))
        background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(getColor(R.color.surface))
            setStroke(dp(1), getColor(R.color.divider))
        }
        setPadding(dp(12), dp(10), dp(12), dp(10))
    }

    private fun margin(dpV: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(dpV) }

    private fun Button.styleLime() {
        setTextColor(0xFF121212.toInt())
        textSize = 16f
        paint.isFakeBoldText = true
        background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xFF9BEA00.toInt(), 0xFFB3EE00.toInt())
        ).apply { cornerRadius = dp(26).toFloat() }
        setPadding(dp(16), dp(14), dp(16), dp(14))
        gravity = Gravity.CENTER
    }

    override fun onDestroy() {
        super.onDestroy()
        releaseCamera()
    }

    private companion object {
        private const val TAG = "PhotoQuiz"
    }
}
