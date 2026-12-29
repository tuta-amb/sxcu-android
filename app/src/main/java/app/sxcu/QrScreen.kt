package app.sxcu

import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Gainmap
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.view.View
import android.view.Window
import android.view.WindowManager
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.google.zxing.EncodeHintType
import com.google.zxing.BarcodeFormat
import com.google.zxing.WriterException
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun QrScreen(url: String, window: Window, close: () -> Unit) {
    val encoded = remember(url) { runCatching { qrBitmap(url) } }
    val qr = encoded.getOrNull()
    if (qr != null) LifecycleResumeEffect(window) {
        val oldBrightness = window.attributes.screenBrightness
        val oldMode = window.colorMode
        val oldHeadroom = if (Build.VERSION.SDK_INT >= 35) window.desiredHdrHeadroom else 0f
        val keepOn = window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
        window.attributes = window.attributes.apply { screenBrightness = 1f }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 34) window.colorMode = ActivityInfo.COLOR_MODE_HDR
        if (Build.VERSION.SDK_INT >= 35) window.desiredHdrHeadroom = 8f
        onPauseOrDispose {
            window.attributes = window.attributes.apply { screenBrightness = oldBrightness }
            if (!keepOn) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (Build.VERSION.SDK_INT >= 35) window.desiredHdrHeadroom = oldHeadroom
            window.colorMode = oldMode
        }
    }
    Scaffold(topBar = { TopAppBar(title = { Text("QR code") }, navigationIcon = { ActionIcon(R.drawable.ic_back, "Back", close) }) }) { inset ->
        Box(Modifier.fillMaxSize().padding(inset).padding(12.dp), contentAlignment = Alignment.Center) {
            if (qr == null) Text(if (encoded.exceptionOrNull() is WriterException) "This URL is too long for a QR code. Shorten it first."
                else "Couldn't draw the QR code.")
            else AndroidView(factory = ::QrView, update = { it.bitmap = qr }, modifier = Modifier.fillMaxSize())
        }
    }
}

private class QrView(context: Context) : View(context) {
    var bitmap: Bitmap? = null
        set(value) { field = value; invalidate() }
    private val paint = Paint().apply { isFilterBitmap = false }
    private val dest = Rect()
    init { contentDescription = "QR code for the result URL" }
    override fun onDraw(canvas: Canvas) {
        val qr = bitmap ?: return
        val space = minOf(width, height)
        // Whole device pixels per module when they fit. A tiny window shrinks instead of cropping the quiet zone.
        val size = if (space >= qr.width) space / qr.width * qr.width else space
        val x = (width - size) / 2
        val y = (height - size) / 2
        dest.set(x, y, x + size, y + size)
        canvas.drawBitmap(qr, null, dest, paint)
    }
}

private fun qrBitmap(url: String): Bitmap {
    val qr = QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, 0, 0, mapOf(
        EncodeHintType.CHARACTER_SET to "UTF-8", EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
        EncodeHintType.MARGIN to 4,
    ))
    val pixels = IntArray(qr.width * qr.height) { i ->
        if (qr.get(i % qr.width, i / qr.width)) android.graphics.Color.BLACK else android.graphics.Color.WHITE
    }
    val bitmap = Bitmap.createBitmap(pixels, qr.width, qr.height, Bitmap.Config.ARGB_8888)
    // The SDR bitmap still scans if the device rejects the HDR gain map.
    if (Build.VERSION.SDK_INT >= 34) runCatching {
        val mask = Bitmap.createBitmap(pixels, qr.width, qr.height, Bitmap.Config.ARGB_8888)
        bitmap.gainmap = Gainmap(mask).apply {
            setRatioMin(1f, 1f, 1f)
            setRatioMax(8f, 8f, 8f)
            setMinDisplayRatioForHdrTransition(1f)
            setDisplayRatioForFullHdr(8f)
        }
    }
    return bitmap
}
