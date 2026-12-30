package com.levochkaa.openarc.ui.switcher

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.ImageDecoder
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.graphics.scale
import androidx.core.graphics.withTranslation
import androidx.lifecycle.lifecycleScope
import com.levochkaa.openarc.ui.kit.activity
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The app's backdrop behind the front screen and tab switcher: draws a picked wallpaper (blurred in the switcher),
 * falling back to the default deep blue gradient when none is chosen.
 */
class AppBackdrop(
    private val context: Context? = null,
    private val isBlurred: Boolean = false,
) : Drawable() {
    private val base = Paint(Paint.DITHER_FLAG)
    private val glow = Paint(Paint.DITHER_FLAG)
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val bitmapMatrix = Matrix()

    /** Cached picture: avoids repainting gradients or re-blurring on every frame of scrolling cards. */
    private val layer = RenderNode("backdrop").apply { setUseCompositingLayer(true, null) }
    private var recordedVersion = -1L
    private var fallbackBlurredSource: Bitmap? = null
    private var fallbackBlurredBitmap: Bitmap? = null

    init {
        if (context != null) CustomWallpaper.register(this)
    }

    internal fun onWallpaperChanged() {
        fallbackBlurredSource = null
        fallbackBlurredBitmap = null
        layer.discardDisplayList()
        invalidateSelf()
    }

    override fun onBoundsChange(bounds: Rect) {
        layer.discardDisplayList()
        val width = bounds.width().toFloat()
        val height = bounds.height().toFloat()
        if (width <= 0 || height <= 0) return
        base.shader = LinearGradient(0f, 0f, 0f, height, COLORS, STOPS, Shader.TileMode.CLAMP)
        glow.shader = RadialGradient(0f, 0f, 1f, GLOW, GLOW and 0xFFFFFF, Shader.TileMode.CLAMP).apply {
            setLocalMatrix(
                Matrix().apply {
                    setScale(width * 0.8f, height * 0.6f)
                    postTranslate(width, height * 0.54f)
                },
            )
        }
    }

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty) return
        val currentVersion = CustomWallpaper.version
        if (recordedVersion != currentVersion) {
            recordedVersion = currentVersion
            fallbackBlurredSource = null
            fallbackBlurredBitmap = null
            layer.discardDisplayList()
        }
        val wallpaper = context?.let(CustomWallpaper::bitmap)
        if (!canvas.isHardwareAccelerated) {
            paint(canvas, wallpaper)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (isBlurred && wallpaper != null) {
                val blurPx = 28f * context.resources.displayMetrics.density
                layer.setRenderEffect(RenderEffect.createBlurEffect(blurPx, blurPx, Shader.TileMode.CLAMP))
            } else {
                layer.setRenderEffect(null)
            }
        }
        if (!layer.hasDisplayList()) {
            layer.setPosition(0, 0, bounds.width(), bounds.height())
            val recording = layer.beginRecording()
            recording.translate(-bounds.left.toFloat(), -bounds.top.toFloat())
            paint(recording, wallpaper)
            layer.endRecording()
        }
        canvas.withTranslation(bounds.left.toFloat(), bounds.top.toFloat()) { drawRenderNode(layer) }
        if (isBlurred && wallpaper != null) canvas.drawColor(SWITCHER_SCRIM)
    }

    private fun paint(canvas: Canvas, wallpaper: Bitmap?) {
        if (wallpaper == null) {
            canvas.drawRect(bounds, base)
            canvas.drawRect(bounds, glow)
            return
        }
        val drawn = if (isBlurred && Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            downscaledBlur(wallpaper)
        } else {
            wallpaper
        }
        val vw = bounds.width().toFloat()
        val vh = bounds.height().toFloat()
        val bw = drawn.width.toFloat()
        val bh = drawn.height.toFloat()
        val scale = max(vw / bw, vh / bh)
        bitmapMatrix.setScale(scale, scale)
        bitmapMatrix.postTranslate(bounds.left + (vw - bw * scale) / 2f, bounds.top + (vh - bh * scale) / 2f)
        canvas.drawBitmap(drawn, bitmapMatrix, bitmapPaint)
    }

    private fun downscaledBlur(source: Bitmap): Bitmap {
        if (fallbackBlurredSource === source) fallbackBlurredBitmap?.let { return it }
        val w = max(1, source.width / 14)
        val h = max(1, source.height / 14)
        return source.scale(w, h).also {
            fallbackBlurredSource = source
            fallbackBlurredBitmap = it
        }
    }

    override fun setAlpha(alpha: Int) {}

    override fun setColorFilter(filter: ColorFilter?) {}

    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.OPAQUE

    private companion object {
        const val SWITCHER_SCRIM = 0x38000000
        val COLORS = intArrayOf(
            Color.rgb(28, 27, 47), Color.rgb(29, 28, 47), Color.rgb(37, 35, 49),
            Color.rgb(41, 39, 50), Color.rgb(36, 36, 51), Color.rgb(34, 34, 51),
        )
        val STOPS = floatArrayOf(0f, 0.33f, 0.5f, 0.6f, 0.72f, 1f)
        val GLOW = Color.rgb(57, 33, 34)
    }
}

object CustomWallpaper {
    private const val FILE_NAME = "custom_wallpaper.jpg"
    private const val MAX_EDGE = 2048

    private val listeners = CopyOnWriteArrayList<WeakReference<AppBackdrop>>()
    private var cachedVersion = -1L
    private var cachedBitmap: Bitmap? = null

    @Volatile
    var version: Long = 0L
        private set

    fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    fun exists(context: Context): Boolean = file(context).isFile

    internal fun register(backdrop: AppBackdrop) {
        listeners += WeakReference(backdrop)
    }

    internal fun bitmap(context: Context): Bitmap? {
        val v = version
        if (cachedVersion != v) {
            val target = file(context)
            cachedBitmap = if (target.isFile) BitmapFactory.decodeFile(target.path) else null
            cachedVersion = v
        }
        return cachedBitmap
    }

    fun pick(context: Context, onChanged: () -> Unit) {
        val activity = context.activity
        var launcher: ActivityResultLauncher<Array<String>>? = null
        launcher = activity.activityResultRegistry.register(
            "openarc.wallpaper.${System.nanoTime()}",
            ActivityResultContracts.OpenDocument(),
        ) { uri ->
            launcher?.unregister()
            if (uri == null) return@register
            activity.lifecycleScope.launch(Dispatchers.IO) {
                val decoded = try {
                    val source = ImageDecoder.createSource(activity.contentResolver, uri)
                    val bmp = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                        val maxSide = max(info.size.width, info.size.height)
                        if (maxSide > MAX_EDGE) {
                            val scale = MAX_EDGE.toFloat() / maxSide
                            decoder.setTargetSize(
                                max(1, (info.size.width * scale).roundToInt()),
                                max(1, (info.size.height * scale).roundToInt()),
                            )
                        }
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    }
                    val target = file(activity)
                    val tmp = File(activity.filesDir, "$FILE_NAME.tmp")
                    FileOutputStream(tmp).use { out -> bmp.compress(Bitmap.CompressFormat.JPEG, 92, out) }
                    if (!tmp.renameTo(target)) tmp.copyTo(target, overwrite = true).also { tmp.delete() }
                    bmp
                } catch (_: Exception) {
                    null
                } ?: return@launch
                withContext(Dispatchers.Main) {
                    cachedBitmap = decoded
                    version += 1
                    cachedVersion = version
                    notifyChanged()
                    onChanged()
                }
            }
        }
        launcher.launch(arrayOf("image/*"))
    }

    fun clear(context: Context, onChanged: () -> Unit) {
        file(context).delete()
        cachedBitmap = null
        version += 1
        cachedVersion = version
        notifyChanged()
        onChanged()
    }

    private fun notifyChanged() {
        for (ref in listeners) {
            val item = ref.get()
            if (item == null) listeners.remove(ref) else item.onWallpaperChanged()
        }
    }
}
