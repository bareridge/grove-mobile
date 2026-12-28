package com.jjrpf.grovemobile.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import kotlin.math.max
import kotlin.math.min

/** One thing drawn on a picture, in the picture's own pixels. */
internal sealed class PictureMark {
    /** A line drawn by hand. */
    data class Pen(val points: List<Pair<Float, Float>>) : PictureMark()
    /** A solid box: what is under it is gone once flattened. */
    data class Cover(val from: Pair<Float, Float>, val to: Pair<Float, Float>) : PictureMark()
}

/** Draws [marks] onto [canvas], a picture [width] pixels wide. */
internal fun drawMarks(canvas: Canvas, width: Int, marks: List<PictureMark>) {
    val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.RED; style = Paint.Style.STROKE; strokeWidth = max(4f, width / 120f); strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    // No smoothing on a cover's edge: not one pixel of what is under it may show through.
    val cover = Paint().apply { color = Color.BLACK; style = Paint.Style.FILL }
    for (m in marks) when (m) {
        is PictureMark.Pen -> m.points.zipWithNext().forEach { (a, b) -> canvas.drawLine(a.first, a.second, b.first, b.second, pen) }
        is PictureMark.Cover -> canvas.drawRect(
            kotlin.math.floor(min(m.from.first, m.to.first)), kotlin.math.floor(min(m.from.second, m.to.second)),
            kotlin.math.ceil(max(m.from.first, m.to.first)), kotlin.math.ceil(max(m.from.second, m.to.second)), cover,
        )
    }
}

/** [picture] with [marks] drawn into its pixels. */
internal fun flattened(picture: Bitmap, marks: List<PictureMark>): Bitmap {
    val out = picture.copy(Bitmap.Config.ARGB_8888, true)
    drawMarks(Canvas(out), out.width, marks)
    return out
}

/** Draw on picture [number], or cover parts of it. [onDone] gets the flattened picture, or null when nothing changed. */
@Composable
internal fun MarkUp(number: Int, png: ByteArray?, onDone: (ByteArray?) -> Unit, bars: WindowInsets = WindowInsets.systemBars) {
    val bitmap = remember(png) { png?.let { BitmapFactory.decodeByteArray(it, 0, it.size) } }
    var covering by remember { mutableStateOf(true) }
    var marks by remember { mutableStateOf(listOf<PictureMark>()) }
    BackHandler { onDone(null) }
    Column(Modifier.fillMaxSize().background(Bg).windowInsetsPadding(bars)) {
        LargeHeader(own("Mark up")) { ToolButton(own("Cancel"), { onDone(null) }) { Icon(IconKind.Close, OnBg) } }
        Box(Modifier.weight(1f).fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
            if (bitmap == null) Text("That picture can't be read.", color = Quiet)
            else Box(
                Modifier.aspectRatio(bitmap.width.toFloat() / bitmap.height)
                    .semantics { contentDescription = "Picture $number: drag to ${if (covering) "cover" else "draw"}" }
                    .pointerInput(covering, bitmap) {
                        val scale = { bitmap.width.toFloat() / size.width }
                        detectDragGestures(
                            onDragStart = { at ->
                                val p = at.x * scale() to at.y * scale()
                                marks = marks + if (covering) PictureMark.Cover(p, p) else PictureMark.Pen(listOf(p))
                            },
                            onDrag = { change, _ ->
                                val p = change.position.x * scale() to change.position.y * scale()
                                val last = when (val l = marks.last()) {
                                    is PictureMark.Cover -> l.copy(to = p)
                                    is PictureMark.Pen -> PictureMark.Pen(l.points + p)
                                }
                                marks = marks.dropLast(1) + last
                                change.consume()
                            },
                        )
                    }
                    .drawWithContent {
                        drawContent()
                        drawIntoCanvas { c ->
                            val canvas = c.nativeCanvas
                            canvas.save()
                            val s = size.width / bitmap.width
                            canvas.scale(s, s)
                            drawMarks(canvas, bitmap.width, marks)
                            canvas.restore()
                        }
                    },
            ) { Image(remember(bitmap) { bitmap.asImageBitmap() }, null, Modifier.fillMaxSize()) }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PillButton("Cover", { covering = true }, Modifier.weight(1f), primary = covering)
            PillButton("Draw", { covering = false }, Modifier.weight(1f), primary = !covering)
            PillButton("Undo", { marks = marks.dropLast(1) }, Modifier.weight(1f), enabled = marks.isNotEmpty())
            PillButton("Done", { onDone(if (bitmap != null && marks.isNotEmpty()) pngOf(flattened(bitmap, marks)) else null) }, Modifier.weight(1f))
        }
    }
}
