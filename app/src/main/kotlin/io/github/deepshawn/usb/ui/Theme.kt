package io.github.deepshawn.usb.ui

import android.animation.ValueAnimator
import android.app.ActivityManager
import android.graphics.Bitmap
import android.os.Build
import android.view.View
import android.widget.ImageView
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun UsbTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val colors = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme(
            primary = Color(0xffbfc2ff), primaryContainer = Color(0xff313676),
            secondaryContainer = Color(0xff154c48), surface = Color(0xff11131e),
            background = Color(0xff11131e), surfaceContainerLow = Color(0xff1d202d),
        )
        else -> lightColorScheme(
            primary = Color(0xff393fae), onPrimary = Color.White,
            primaryContainer = Color(0xffc2c7ff), onPrimaryContainer = Color(0xff171b5e),
            secondaryContainer = Color(0xff9cead7), onSecondaryContainer = Color(0xff073930),
            background = Color(0xfff4f5fc), surface = Color(0xfff4f5fc),
            onSurface = Color(0xff191b31), surfaceContainerLow = Color.White,
        )
    }
    MaterialExpressiveTheme(colorScheme = colors, content = content)
}

private object GlassHeader {
    init { System.loadLibrary("usb_glass") }
    external fun render(width: Int, height: Int, base: Int, primary: Int, secondary: Int): IntArray?
}

@Composable
internal fun Header(enabled: Boolean, content: @Composable RowScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val glass = enabled && ValueAnimator.areAnimatorsEnabled() &&
        context.getSystemService(ActivityManager::class.java)?.isLowRamDevice == false
    var size by remember { mutableStateOf(IntSize.Zero) }
    val base = colors.surfaceContainerLow.toArgb()
    val primary = colors.primaryContainer.toArgb()
    val secondary = colors.secondaryContainer.toArgb()
    val bitmap by produceState<Bitmap?>(null, glass, size, base, primary, secondary) {
        value = null
        if (glass && size.width > 0 && size.height > 0) {
            value = withContext(Dispatchers.Default) {
                val width = size.width.coerceIn(64, 1024)
                val height = size.height.coerceIn(32, 384)
                try {
                    GlassHeader.render(width, height, base, primary, secondary)?.let {
                        Bitmap.createBitmap(it, width, height, Bitmap.Config.ARGB_8888)
                    }
                } catch (_: LinkageError) { null }
            }
        }
    }
    Surface(shape = MaterialTheme.shapes.extraLarge, color = colors.surfaceContainerLow) {
        Box(Modifier.fillMaxWidth().onSizeChanged { size = it }) {
            if (glass && bitmap != null) {
                AndroidView(
                    factory = { ImageView(it).apply {
                        scaleType = ImageView.ScaleType.FIT_XY
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    } },
                    modifier = Modifier.matchParentSize(),
                    update = { it.setImageBitmap(bitmap) },
                )
            }
            Row(
                Modifier.fillMaxWidth().padding(20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                content = content,
            )
        }
    }
}
