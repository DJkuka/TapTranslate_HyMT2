package com.tap_to_translate.snap_translate.hymt2

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.view.ContextThemeWrapper
import com.tap_to_translate.snap_translate.hymt2.ocr.RtDetrLiveBridge
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.Executors

/**
 * Creates a composite of the last MediaProjection frame and the host's
 * translated-text layer. The toolbar is a sibling of that layer and is
 * deliberately not drawn into the exported image.
 */
object TranslationScreenshotManager {
    private const val TAG = "TapTranslateScreenshot"
    private const val PREFS = "taptranslate_screenshot_settings"
    private const val KEY_TREE_URI = "screenshot_tree_uri"
    private const val KEY_FORMAT = "screenshot_format"
    private const val FORMAT_PNG = "png"
    private const val FORMAT_JPEG = "jpeg"
    private const val KEY_JPEG_QUALITY = "screenshot_jpeg_quality"
    private const val DEFAULT_JPEG_QUALITY = 92
    private const val KEY_CROP_CONFIGURED_PORTRAIT = "manual_crop_configured_portrait"
    private const val KEY_CROP_TOP_PORTRAIT = "manual_crop_top_portrait"
    private const val KEY_CROP_BOTTOM_PORTRAIT = "manual_crop_bottom_portrait"
    private const val KEY_CROP_CONFIGURED_LANDSCAPE = "manual_crop_configured_landscape"
    private const val KEY_CROP_TOP_LANDSCAPE = "manual_crop_top_landscape"
    private const val KEY_CROP_BOTTOM_LANDSCAPE = "manual_crop_bottom_landscape"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "TapTranslateScreenshot").apply { isDaemon = true }
    }

    private data class PendingCapture(
        val context: Context,
        val treeUri: Uri,
        val format: String,
        val jpegQuality: Int,
        val overlay: WeakReference<View>?,
        val forceCropCalibration: Boolean,
        var timeout: Runnable? = null,
        @Volatile var timedOut: Boolean = false
    )

    // Weak service keys: a pending capture must not keep a stopped service alive.
    private val pendingCaptures = Collections.synchronizedMap(
        WeakHashMap<Any, PendingCapture>()
    )
    @Volatile private var activeOverlayRef: WeakReference<View>? = null

    /** Remember the current translation window without keeping it alive. */
    @JvmStatic
    fun registerOverlay(resultOverlay: Any?) {
        val view = resultOverlay as? View ?: return
        activeOverlayRef = WeakReference(view)
    }

    private fun isOverlayVisible(view: View): Boolean =
        view.isAttachedToWindow && view.visibility == View.VISIBLE

    /** Entry point used by the native result-overlay click listener. */
    @JvmStatic
    fun captureFromOverlay(resultOverlay: Any) {
        val root = resultOverlay as? View
        if (root == null) {
            toast(null, "Не удалось получить окно перевода")
            return
        }
        try {
            registerOverlay(resultOverlay)
            val service = findScreenTranslateService(resultOverlay)
            if (service == null) {
                toast(root.context, "Не удалось получить службу перевода")
                return
            }
            // Use the same fresh-frame path as the independent camera button.
            // This lets us hide the editor toolbar and floating controls before
            // MediaProjection captures the page.
            captureFromService(service)
        } catch (t: Throwable) {
            Log.e(TAG, "Screenshot capture from editor failed", t)
            toast(root.context, "Не удалось подготовить скриншот: " + (t.message ?: "ошибка"))
        }
    }

    /**
     * Entry point for the independent floating screenshot button.
     *
     * The host keeps its latest ImageReader bitmap in xh.c.j, but that bitmap
     * is only populated after a capture has been requested. Request a fresh
     * MediaProjection frame here; the xh.a callback is patched to hand that
     * frame to consumePendingFrame() before the host starts OCR.
     */
    @JvmStatic
    fun captureFromService(service: Any) {
        captureFromServiceInternal(service, false)
    }

    /** Long-press action: capture a frame and reopen the manual crop guides. */
    @JvmStatic
    fun calibrateCropFromService(service: Any) {
        captureFromServiceInternal(service, true)
    }

    private fun captureFromServiceInternal(service: Any, forceCropCalibration: Boolean) {
        val context = service as? Context
        if (context == null) {
            toast(null, "Не удалось получить службу перевода")
            return
        }

        try {
            val appContext = context.applicationContext
            val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val treeValue = prefs.getString(KEY_TREE_URI, null)
            if (treeValue.isNullOrBlank()) {
                toast(context, "Сначала выберите папку для скриншотов в настройках")
                return
            }

            val capture = resolveCaptureController(service)
                ?: throw IllegalStateException("Не удалось получить контроллер захвата экрана")

            synchronized(pendingCaptures) {
                val previous = pendingCaptures[service]
                if (previous != null && !previous.timedOut) {
                    toast(context, "Предыдущий снимок ещё готовится")
                    return
                }
                previous?.timeout?.let { mainHandler.removeCallbacks(it) }
                if (previous != null) pendingCaptures.remove(service)
            }

            val activeOverlay = activeOverlayRef?.get()
                ?.takeIf { isOverlayVisible(it) }
                ?.let { WeakReference(it) }
            val request = PendingCapture(
                appContext,
                Uri.parse(treeValue),
                prefs.getString(KEY_FORMAT, FORMAT_PNG) ?: FORMAT_PNG,
                prefs.getInt(KEY_JPEG_QUALITY, DEFAULT_JPEG_QUALITY).coerceIn(50, 100),
                activeOverlay,
                forceCropCalibration
            )
            synchronized(pendingCaptures) {
                pendingCaptures[service] = request
            }

            val timeout = Runnable {
                val stillPending = synchronized(pendingCaptures) {
                    pendingCaptures[service] === request
                }
                if (stillPending) {
                    request.timedOut = true
                    restoreCaptureUi(request)
                    Log.w(TAG, "Timed out waiting for the independent MediaProjection frame")
                    toast(appContext, "Кадр экрана пока не получен. Повторите снимок")
                }
            }
            request.timeout = timeout
            mainHandler.postDelayed(timeout, 60_000L)

            try {
                val requestFrame = Runnable {
                    val stillPending = synchronized(pendingCaptures) {
                        pendingCaptures[service] === request && !request.timedOut
                    }
                    if (!stillPending) return@Runnable
                    try {
                        requestFreshFrame(capture)
                        Log.i(TAG, "Fresh frame requested after two rendered frames with floating controls hidden")
                    } catch (t: Throwable) {
                        Log.e(TAG, "Could not request clean screenshot frame", t)
                        mainHandler.removeCallbacks(timeout)
                        synchronized(pendingCaptures) {
                            if (pendingCaptures[service] === request) pendingCaptures.remove(service)
                        }
                        restoreCaptureUi(request)
                        toast(context, "Не удалось запросить снимок: " + (t.message ?: "ошибка"))
                    }
                }
                val prepareCapture = Runnable {
                    activeOverlay?.get()?.let {
                        TranslationRegionEditor.setCaptureUiHidden(it, true)
                    }
                    FloatingScreenshotButton.onCaptureStarted(context, requestFrame)
                }
                if (Looper.myLooper() == Looper.getMainLooper()) prepareCapture.run()
                else mainHandler.post(prepareCapture)
                toast(context, "Создаю снимок экрана…")
            } catch (t: Throwable) {
                restoreCaptureUi(request)
                mainHandler.removeCallbacks(timeout)
                synchronized(pendingCaptures) {
                    if (pendingCaptures[service] === request) pendingCaptures.remove(service)
                }
                throw t
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Floating screenshot request failed", t)
            toast(context, "Не удалось запросить снимок: " + (t.message ?: "ошибка"))
        }
    }

    /**
     * Called by the host's ImageReader callback before it dispatches the frame
     * to vh.j/OCR. Returning true consumes the frame as a source-only screenshot.
     */
    @JvmStatic
    fun consumePendingFrame(service: Any?, source: Bitmap?): Boolean {
        if (service == null || source == null || source.isRecycled) return false

        val request = synchronized(pendingCaptures) {
            pendingCaptures.remove(service)
        } ?: return false
        request.timeout?.let { mainHandler.removeCallbacks(it) }

        // ImageReader reuses its bitmap. Take an immutable snapshot before returning
        // from the host callback, then draw the overlay on the main thread.
        val snapshot = try {
            source.copy(Bitmap.Config.ARGB_8888, false)
                ?: throw IOException("Не удалось скопировать исходный кадр")
        } catch (t: Throwable) {
            Log.e(TAG, "Could not snapshot source frame", t)
            restoreCaptureUi(request)
            toast(request.context, "Не удалось подготовить скриншот: " + (t.message ?: "ошибка"))
            return true
        }

        restoreCaptureUi(request)
        val finishCapture = Runnable {
            var output: Bitmap? = null
            try {
                val overlay = request.overlay?.get()
                val textLayer = overlay
                    ?.takeIf { isOverlayVisible(it) }
                    ?.let { readField(it, "n") as? View }
                    ?.takeIf {
                        it.visibility == View.VISIBLE && it.width > 0 && it.height > 0
                    }

                val fullFrame = composeFullFrame(snapshot, textLayer)
                val landscape = fullFrame.width >= fullFrame.height
                if (request.forceCropCalibration ||
                    !hasCropProfile(request.context, landscape)
                ) {
                    // First use, or a deliberate long-press, opens the two-guide
                    // editor. The full composite is transferred to that editor.
                    val opened = showManualCropEditor(request, fullFrame, landscape)
                    if (!opened) {
                        if (!fullFrame.isRecycled) fullFrame.recycle()
                        throw IOException("Не удалось открыть настройку границ обрезки")
                    }
                    output = null
                    return@Runnable
                }

                output = applyManualCrop(request.context, fullFrame, landscape)
                if (!fullFrame.isRecycled && output !== fullFrame) fullFrame.recycle()
                val prepared = output
                    ?: throw IOException("Не удалось собрать изображение")
                ioExecutor.execute {
                    saveToTree(
                        request.context,
                        prepared,
                        request.treeUri,
                        request.format,
                        request.jpegQuality
                    )
                }
                output = null // ownership transferred to the save task
            } catch (t: Throwable) {
                Log.e(TAG, "Could not prepare screenshot frame", t)
                output?.let { if (!it.isRecycled) it.recycle() }
                toast(request.context, "Не удалось подготовить скриншот: " + (t.message ?: "ошибка"))
            } finally {
                if (!snapshot.isRecycled) snapshot.recycle()
            }
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            finishCapture.run()
        } else {
            mainHandler.post(finishCapture)
        }
        // Consume only this explicitly requested frame; do not start OCR/translation.
        return true
    }

    private fun restoreCaptureUi(request: PendingCapture) {
        val restore = Runnable {
            try {
                request.overlay?.get()?.let {
                    TranslationRegionEditor.setCaptureUiHidden(it, false)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Could not restore editor toolbar after screenshot", t)
            } finally {
                FloatingScreenshotButton.onCaptureFinished(request.context)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) restore.run()
        else mainHandler.post(restore)
    }

    private fun resolveCaptureController(service: Any): Any? {
        readField(service, "c")?.let { return it }
        return try {
            val hostClass = Class.forName(
                "com.tap_to_translate.snap_translate.domain.main.service.ScreenTranslateService"
            )
            val factory = hostClass.getDeclaredMethod("e", hostClass).apply {
                isAccessible = true
            }
            factory.invoke(null, service)
        } catch (t: Throwable) {
            Log.e(TAG, "Could not initialize the host capture controller", t)
            null
        }
    }

    private fun requestFreshFrame(capture: Any) {
        val cropRectClass = Class.forName("com.google.android.gms.internal.ads.mk0")
        val method = capture.javaClass.getDeclaredMethod("d", cropRectClass).apply {
            isAccessible = true
        }
        // null retains the host's current capture bounds; no new crop is applied.
        method.invoke(capture, null)
    }

    /** Resume a pending source-only screenshot after Android grants projection access. */
    @JvmStatic
    fun onProjectionPermissionReady(service: Any?) {
        if (service == null) return
        val request = synchronized(pendingCaptures) { pendingCaptures[service] } ?: return
        try {
            val capture = resolveCaptureController(service)
                ?: throw IllegalStateException("Контроллер захвата экрана недоступен")
            FloatingScreenshotButton.onCaptureStarted(request.context, Runnable {
                val stillPending = synchronized(pendingCaptures) {
                    pendingCaptures[service] === request && !request.timedOut
                }
                if (!stillPending) return@Runnable
                try {
                    requestFreshFrame(capture)
                    Log.i(TAG, "Resumed screenshot after two rendered frames with controls hidden")
                } catch (t: Throwable) {
                    Log.e(TAG, "Could not resume screenshot after projection permission", t)
                    request.timeout?.let { mainHandler.removeCallbacks(it) }
                    synchronized(pendingCaptures) {
                        if (pendingCaptures[service] === request) pendingCaptures.remove(service)
                    }
                    restoreCaptureUi(request)
                    toast(request.context, "Не удалось продолжить снимок: " + (t.message ?: "ошибка"))
                }
            })
        } catch (t: Throwable) {
            Log.e(TAG, "Could not prepare screenshot after projection permission", t)
            request.timeout?.let { mainHandler.removeCallbacks(it) }
            synchronized(pendingCaptures) {
                if (pendingCaptures[service] === request) pendingCaptures.remove(service)
            }
            restoreCaptureUi(request)
            toast(request.context, "Не удалось продолжить снимок: " + (t.message ?: "ошибка"))
        }
    }

    private fun findScreenTranslateService(root: Any): Any? {
        val visited = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<Any, Boolean>()
        )

        fun visit(value: Any?, depth: Int): Any? {
            if (value == null || depth > 5 || !visited.add(value)) return null
            if (value.javaClass.name ==
                "com.tap_to_translate.snap_translate.domain.main.service.ScreenTranslateService"
            ) return value

            for (field in value.javaClass.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
                val fieldType = field.type
                if (fieldType.isPrimitive ||
                    fieldType == String::class.java ||
                    android.view.View::class.java.isAssignableFrom(fieldType) ||
                    Context::class.java.isAssignableFrom(fieldType) ||
                    Bitmap::class.java.isAssignableFrom(fieldType)
                ) continue

                try {
                    field.isAccessible = true
                    val nested = field.get(value)
                    val found = visit(nested, depth + 1)
                    if (found != null) return found
                } catch (_: Throwable) {
                    // Continue scanning other captured callback fields.
                }
            }
            return null
        }

        return visit(root, 0)
    }

    private fun readField(instance: Any?, name: String): Any? {
        if (instance == null) return null
        return try {
            instance.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(instance)
        } catch (_: Throwable) {
            try {
                instance.javaClass.getField(name).get(instance)
            } catch (_: Throwable) {
                null
            }
        }
    }

    // Crop bounds are normalized to the captured image and stored per orientation.
    private data class CropProfile(
        val top: Float,
        val bottom: Float
    )

    private fun cropKeys(landscape: Boolean): Triple<String, String, String> =
        if (landscape) {
            Triple(KEY_CROP_CONFIGURED_LANDSCAPE, KEY_CROP_TOP_LANDSCAPE, KEY_CROP_BOTTOM_LANDSCAPE)
        } else {
            Triple(KEY_CROP_CONFIGURED_PORTRAIT, KEY_CROP_TOP_PORTRAIT, KEY_CROP_BOTTOM_PORTRAIT)
        }

    private fun hasCropProfile(context: Context, landscape: Boolean): Boolean {
        val keys = cropKeys(landscape)
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(keys.first, false)
    }

    private fun readCropProfile(context: Context, landscape: Boolean): CropProfile {
        val keys = cropKeys(landscape)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val top = prefs.getFloat(keys.second, 0f).coerceIn(0f, 0.95f)
        val bottom = prefs.getFloat(keys.third, 1f).coerceIn(top + 0.05f, 1f)
        return CropProfile(top, bottom)
    }

    private fun saveCropProfile(context: Context, landscape: Boolean, profile: CropProfile) {
        val keys = cropKeys(landscape)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(keys.first, true)
            .putFloat(keys.second, profile.top.coerceIn(0f, 0.95f))
            .putFloat(keys.third, profile.bottom.coerceIn(profile.top + 0.05f, 1f))
            .apply()
        Log.i(TAG, "Saved manual crop profile: landscape=$landscape top=${profile.top} bottom=${profile.bottom}")
    }

    /** Compose the raw frame and translated text before applying saved crop bounds. */
    private fun composeFullFrame(source: Bitmap, textLayer: View?): Bitmap {
        val sourceCopy = source.copy(Bitmap.Config.ARGB_8888, false)
            ?: throw IOException("Не удалось скопировать исходный кадр")
        try {
            val width = readHostDimension("a", sourceCopy.width).coerceIn(1, sourceCopy.width)
            val height = readHostDimension("b", sourceCopy.height).coerceIn(1, sourceCopy.height)
            val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(output)
            val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
            val fullRect = Rect(0, 0, width, height)
            canvas.drawBitmap(sourceCopy, Rect(0, 0, width, height), fullRect, bitmapPaint)

            // The crop editor and normal capture both use the same composited
            // frame, so the saved guides affect screenshots with or without OCR.
            if (textLayer != null) {
                val overlayBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                try {
                    val overlayCanvas = Canvas(overlayBitmap)
                    val position = IntArray(2)
                    textLayer.getLocationOnScreen(position)
                    overlayCanvas.save()
                    overlayCanvas.translate(position[0].toFloat(), position[1].toFloat())
                    textLayer.draw(overlayCanvas)
                    overlayCanvas.restore()

                    val clipped = RtDetrLiveBridge.clipBubbleOverlay(overlayBitmap, 0, 0)
                    Log.i(TAG, "Screenshot translation layer rendered; BubblePop masks applied=$clipped")
                    canvas.drawBitmap(overlayBitmap, 0f, 0f, bitmapPaint)
                } finally {
                    if (!overlayBitmap.isRecycled) overlayBitmap.recycle()
                }
            }
            return output
        } finally {
            if (!sourceCopy.isRecycled) sourceCopy.recycle()
        }
    }

    private fun cropBitmap(source: Bitmap, profile: CropProfile): Bitmap {
        val top = (profile.top * source.height).toInt().coerceIn(0, source.height - 1)
        val bottom = (profile.bottom * source.height).toInt().coerceIn(top + 1, source.height)
        if (top == 0 && bottom == source.height) return source
        return Bitmap.createBitmap(source, 0, top, source.width, bottom - top)
    }

    private fun applyManualCrop(context: Context, source: Bitmap, landscape: Boolean): Bitmap {
        val profile = readCropProfile(context, landscape)
        val cropped = cropBitmap(source, profile)
        Log.i(
            TAG,
            "Applied manual crop: landscape=$landscape top=${profile.top} " +
                "bottom=${profile.bottom} size=${cropped.width}x${cropped.height}"
        )
        return cropped
    }

    private fun dp(context: Context, value: Float): Int =
        (value * context.resources.displayMetrics.density).toInt().coerceAtLeast(1)

    private fun showManualCropEditor(
        request: PendingCapture,
        preview: Bitmap,
        landscape: Boolean
    ): Boolean {
        val context = ContextThemeWrapper(request.context, android.R.style.Theme_Material_NoActionBar)
        val manager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            ?: return false
        val initial = if (hasCropProfile(request.context, landscape)) {
            readCropProfile(request.context, landscape)
        } else {
            CropProfile(0f, 1f)
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(dp(context, 12f), dp(context, 8f), dp(context, 12f), dp(context, 8f))
        }
        val heading = TextView(context).apply {
            text = "Настройка границ скриншота"
            setTextColor(Color.WHITE)
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(context, 4f), dp(context, 8f), dp(context, 4f), dp(context, 4f))
        }
        val hint = TextView(context).apply {
            text = "Переместите верхнюю и нижнюю метки к границам изображения. Эти границы будут применяться к следующим снимкам."
            setTextColor(0xFFDDDDDD.toInt())
            textSize = 13f
            setPadding(dp(context, 4f), dp(context, 2f), dp(context, 4f), dp(context, 8f))
        }
        root.addView(heading, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        root.addView(hint, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        val guides = CropGuidesView(context, preview, initial.top, initial.bottom)
        root.addView(guides, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(context, 8f), 0, dp(context, 4f))
        }
        val type = if (Build.VERSION.SDK_INT >= 26) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val layout = WindowManager.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_SECURE,
            PixelFormat.OPAQUE
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            title = "TapTranslate manual screenshot crop"
        }

        var attached = false
        var finished = false
        fun closeEditor() {
            if (finished) return
            finished = true
            if (attached) {
                try {
                    manager.removeView(root)
                } catch (t: Throwable) {
                    Log.w(TAG, "Could not close manual crop overlay", t)
                }
            }
        }
        fun cancelPreview() {
            if (finished) return
            closeEditor()
            if (!preview.isRecycled) preview.recycle()
            toast(request.context, "Настройка обрезки отменена")
        }
        fun savePreview() {
            if (finished) return
            val profile = guides.getProfile()
            try {
                saveCropProfile(request.context, landscape, profile)
                val result = cropBitmap(preview, profile)
                if (result !== preview && !preview.isRecycled) preview.recycle()
                closeEditor()
                ioExecutor.execute {
                    saveToTree(
                        request.context,
                        result,
                        request.treeUri,
                        request.format,
                        request.jpegQuality
                    )
                }
                toast(request.context, "Границы сохранены. Применяю обрезку к снимкам")
            } catch (t: Throwable) {
                Log.e(TAG, "Could not save manually cropped screenshot", t)
                toast(request.context, "Ошибка обрезки: ${t.message ?: "неизвестная ошибка"}")
            }
        }

        fun addAction(label: String, weight: Float, action: () -> Unit) {
            val button = Button(context).apply {
                text = label
                isAllCaps = false
                setOnClickListener { action() }
            }
            actions.addView(button, LinearLayout.LayoutParams(0, dp(context, 48f), weight).apply {
                marginStart = dp(context, 3f)
                marginEnd = dp(context, 3f)
            })
        }
        addAction("Сброс", 0.85f) { guides.setBounds(0f, 1f) }
        addAction("Отмена", 1f) { cancelPreview() }
        addAction("Сохранить", 1.2f) { savePreview() }
        root.addView(actions, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        return try {
            manager.addView(root, layout)
            attached = true
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Could not attach manual crop overlay", t)
            if (!preview.isRecycled) preview.recycle()
            toast(request.context, "Не удалось открыть разметку границ: ${t.message ?: "ошибка"}")
            false
        }
    }

    private class CropGuidesView(
        context: Context,
        private val bitmap: Bitmap,
        initialTop: Float,
        initialBottom: Float
    ) : View(context) {
        private val density = resources.displayMetrics.density
        private val imageRect = RectF()
        private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val shadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99000000.toInt() }
        private val topPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF39D98A.toInt()
            strokeWidth = 3.5f * density
            style = Paint.Style.STROKE
        }
        private val bottomPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFC857.toInt()
            strokeWidth = 3.5f * density
            style = Paint.Style.STROKE
        }
        private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 12f * density
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        private var top = initialTop.coerceIn(0f, 0.95f)
        private var bottom = initialBottom.coerceIn(top + 0.05f, 1f)
        private var dragTop = false
        private var dragBottom = false
        private val minGap = 0.12f
        private val hitDistance = 44f * density

        init {
            isClickable = true
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        }

        fun setBounds(newTop: Float, newBottom: Float) {
            top = newTop.coerceIn(0f, 0.95f)
            bottom = newBottom.coerceIn(top + minGap, 1f)
            invalidate()
        }

        fun getProfile(): CropProfile = CropProfile(top, bottom)

        private fun calculateImageRect(): RectF {
            val availableWidth = (width - paddingLeft - paddingRight).toFloat().coerceAtLeast(1f)
            val availableHeight = (height - paddingTop - paddingBottom).toFloat().coerceAtLeast(1f)
            val scale = minOf(
                availableWidth / bitmap.width.toFloat(),
                availableHeight / bitmap.height.toFloat()
            )
            val imageWidth = bitmap.width * scale
            val imageHeight = bitmap.height * scale
            val left = paddingLeft + (availableWidth - imageWidth) / 2f
            val topEdge = paddingTop + (availableHeight - imageHeight) / 2f
            return RectF(left, topEdge, left + imageWidth, topEdge + imageHeight)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawColor(Color.BLACK)
            val rect = calculateImageRect()
            imageRect.set(rect)
            canvas.drawBitmap(bitmap, null, rect, bitmapPaint)

            val topY = rect.top + top * rect.height()
            val bottomY = rect.top + bottom * rect.height()
            canvas.drawRect(rect.left, rect.top, rect.right, topY, shadePaint)
            canvas.drawRect(rect.left, bottomY, rect.right, rect.bottom, shadePaint)
            canvas.drawLine(rect.left, topY, rect.right, topY, topPaint)
            canvas.drawLine(rect.left, bottomY, rect.right, bottomY, bottomPaint)

            val cx = rect.right - 22f * density
            canvas.drawCircle(cx, topY, 12f * density, topPaint)
            canvas.drawCircle(cx, bottomY, 12f * density, bottomPaint)
            canvas.drawCircle(cx, topY, 5f * density, handlePaint)
            canvas.drawCircle(cx, bottomY, 5f * density, handlePaint)
            canvas.drawText("ВЕРХ", rect.left + 8f * density,
                (topY - 8f * density).coerceAtLeast(rect.top + 18f * density), labelPaint)
            canvas.drawText("НИЗ", rect.left + 8f * density,
                (bottomY - 8f * density).coerceAtMost(rect.bottom - 6f * density), labelPaint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!imageRect.contains(event.x, event.y)) return false
                    val topY = imageRect.top + top * imageRect.height()
                    val bottomY = imageRect.top + bottom * imageRect.height()
                    val topDistance = kotlin.math.abs(event.y - topY)
                    val bottomDistance = kotlin.math.abs(event.y - bottomY)
                    if (minOf(topDistance, bottomDistance) > hitDistance) return false
                    dragTop = topDistance <= bottomDistance
                    dragBottom = !dragTop
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragTop && !dragBottom) return false
                    val fraction = ((event.y - imageRect.top) / imageRect.height()).coerceIn(0f, 1f)
                    if (dragTop) top = fraction.coerceIn(0f, bottom - minGap)
                    if (dragBottom) bottom = fraction.coerceIn(top + minGap, 1f)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val wasDragging = dragTop || dragBottom
                    dragTop = false
                    dragBottom = false
                    if (wasDragging) performClick()
                    return wasDragging
                }
            }
            return false
        }

        override fun performClick(): Boolean {
            super.performClick()
            return true
        }
    }

    private fun readHostDimension(fieldName: String, fallback: Int): Int {
        return try {
            val owner = Class.forName("ca.g2")
            owner.getDeclaredField(fieldName).apply { isAccessible = true }.getInt(null)
        } catch (t: Throwable) {
            Log.w(TAG, "Using bitmap dimension fallback for ca.g2." + fieldName, t)
            fallback
        }
    }

    private fun saveToTree(
        context: Context,
        bitmap: Bitmap,
        treeUri: Uri,
        format: String,
        jpegQuality: Int
    ) {
        var created: Uri? = null
        try {
            synchronized(this) {
                val resolver = context.contentResolver
                val treeId = DocumentsContract.getTreeDocumentId(treeUri)
                val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeId)
                val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeId)
                val isJpeg = format.equals(FORMAT_JPEG, ignoreCase = true)
                val extension = if (isJpeg) "jpg" else "png"
                val mimeType = if (isJpeg) "image/jpeg" else "image/png"
                val number = nextFreeNumber(resolver, childrenUri)
                val fileName = String.format(Locale.US, "%03d.%s", number, extension)

                created = DocumentsContract.createDocument(
                    resolver, parentUri, mimeType, fileName
                ) ?: throw IOException("Провайдер папки не создал файл " + fileName)

                val stream = resolver.openOutputStream(created!!, "w")
                    ?: throw IOException("Не удалось открыть файл " + fileName)
                val compressed = stream.use {
                    if (isJpeg) bitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality, it)
                    else bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                }
                if (!compressed) throw IOException("Не удалось записать изображение")

                toast(context, "Скриншот сохранён: " + fileName)
                Log.i(TAG, "Saved " + fileName + " to " + treeUri)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Could not save screenshot", t)
            try {
                created?.let { DocumentsContract.deleteDocument(context.contentResolver, it) }
            } catch (_: Throwable) {
            }
            toast(context, "Ошибка сохранения скриншота: " + (t.message ?: "проверьте папку"))
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    private fun nextFreeNumber(
        resolver: ContentResolver,
        childrenUri: Uri
    ): Long {
        val used = HashSet<Long>()
        val pattern = Regex("^(\\d+)\\.(png|jpe?g)$", RegexOption.IGNORE_CASE)
        resolver.query(
            childrenUri,
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            val column = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            if (column >= 0) {
                while (cursor.moveToNext()) {
                    val name = cursor.getString(column) ?: continue
                    val match = pattern.matchEntire(name) ?: continue
                    match.groupValues[1].toLongOrNull()?.let { used.add(it) }
                }
            }
        } ?: throw IOException("Не удалось прочитать список файлов в выбранной папке")

        val highestUsed = used.maxOrNull() ?: 0L
        if (highestUsed >= Int.MAX_VALUE) throw IOException("Слишком много скриншотов")
        return highestUsed + 1L
    }

    private fun toast(context: Context?, message: String) {
        if (context == null) {
            Log.w(TAG, message)
            return
        }
        mainHandler.post {
            Toast.makeText(context.applicationContext, message, Toast.LENGTH_SHORT).show()
        }
    }
}
