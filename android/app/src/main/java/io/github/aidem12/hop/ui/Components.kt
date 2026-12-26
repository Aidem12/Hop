package io.github.aidem12.hop.ui

import android.graphics.Bitmap
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Tap and long press: the item dips while the finger is on it and springs back, like in Tidy. */
fun Modifier.pressable(scale: Float = .97f, onLongClick: (() -> Unit)? = null, longLabel: String? = null, onClick: () -> Unit): Modifier = composed {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val dip by animateFloatAsState(if (pressed) scale else 1f, spring(dampingRatio = .5f, stiffness = 520f), label = "press")
    graphicsLayer { scaleX = dip; scaleY = dip }
        .combinedClickable(interactionSource = source, indication = null, role = Role.Button, onLongClick = onLongClick, onLongClickLabel = longLabel, onClick = onClick)
}

@Composable
fun Title(text: String, sub: String? = null) {
    Text(text, fontSize = 30.sp, lineHeight = 36.sp, fontWeight = FontWeight.ExtraBold, modifier = Modifier.padding(start = 4.dp, top = 12.dp))
    if (sub != null) Text(sub, color = Palette.Sub, fontSize = 15.sp, lineHeight = 21.sp, modifier = Modifier.padding(start = 4.dp, top = 2.dp))
}

@Composable
fun Caption(text: String) = Text(text, color = Palette.Sub, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 4.dp, top = 24.dp))

@Composable
fun Card(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) =
    Column(modifier.padding(top = 10.dp).fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Palette.Surface).padding(16.dp), content = content)

@Composable
fun Note(text: String) = Text(text, color = Palette.Sub, fontSize = 14.sp, lineHeight = 20.sp)

/** An icon or a small [picture], a name and what there is to say about it. */
@Composable
fun Item(icon: ImageVector, title: String, sub: String?, on: Boolean = false, picture: Bitmap? = null, end: @Composable () -> Unit = {}, onClick: (() -> Unit)? = null) {
    val shape = RoundedCornerShape(18.dp)
    Row(Modifier.padding(top = 10.dp).fillMaxWidth().then(if (onClick != null) Modifier.pressable(onClick = onClick) else Modifier)
        .clip(shape).background(Palette.Surface).then(if (on) Modifier.border(1.5.dp, Palette.Accent, shape) else Modifier).padding(14.dp, 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Thumb(icon, picture)
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (sub != null) Text(sub, color = Palette.Sub, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        end()
    }
}

/** The small picture of a file, or its [icon]. */
@Composable
fun Thumb(icon: ImageVector, picture: Bitmap?) = Box(Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)).background(Palette.Raised), contentAlignment = Alignment.Center) {
    if (picture != null) Image(remember(picture) { picture.asImageBitmap() }, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    else Icon(icon, null, tint = Color.White, modifier = Modifier.size(24.dp))
}

/** A small button with only an icon; [label] is for those who cannot see it. */
@Composable
fun Tool(icon: ImageVector, label: String, onClick: () -> Unit) =
    Icon(icon, null, tint = Palette.Sub, modifier = Modifier.pressable(.85f, onClick = onClick).semantics { contentDescription = label }.padding(11.dp).size(22.dp))

/** The action of the screen in green ([main]), or another one in gray. */
@Composable
fun Go(text: String, icon: ImageVector? = null, main: Boolean = false, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val color = if (main) Palette.OnAccent else Color.White
    Row(modifier.padding(top = 12.dp).fillMaxWidth().heightIn(min = 52.dp).pressable(onClick = onClick).clip(RoundedCornerShape(26.dp)).background(if (main) Palette.Accent else Palette.Raised)
        .padding(20.dp, 10.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) { Icon(icon, null, tint = color, modifier = Modifier.size(22.dp)); Spacer(Modifier.width(8.dp)) }
        Text(text, color = color, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
    }
}

@Composable
fun Track(part: Float) {
    val at by animateFloatAsState(part.coerceIn(0f, 1f), label = "progress")
    Box(Modifier.padding(top = 14.dp, bottom = 8.dp).fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(Palette.Raised)) {
        Box(Modifier.fillMaxWidth(at).fillMaxHeight().background(Palette.Accent))
    }
}

/** WiFi or Bluetooth: green the one in use, or the one that would be used now; grey the other; red when it cannot be used. */
@Composable
fun Way(way: String, on: Boolean = true, off: Boolean = false) = Icon(if (way == "bluetooth") Icons.Bluetooth else Icons.Wifi, (if (way == "bluetooth") "Bluetooth" else "WiFi") + if (off) " ✕" else "",
    tint = if (off) Palette.Red else if (on) Palette.Accent else Palette.Sub.copy(alpha = .55f), modifier = Modifier.padding(start = 8.dp).size(20.dp))

@Composable
fun Badge(bluetooth: Boolean, above: Dp = 12.dp) {
    val color = Palette.GreenText
    Row(Modifier.padding(top = above).clip(RoundedCornerShape(14.dp)).background(Palette.Green).padding(10.dp, 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(if (bluetooth) Icons.Bluetooth else Icons.Wifi, null, tint = color, modifier = Modifier.size(16.dp))
        Text(if (bluetooth) "Bluetooth" else "WiFi", color = color, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 6.dp))
    }
}
