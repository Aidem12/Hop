package io.github.aidem12.hop.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/** The few icons Hop uses, as 24 × 24 paths (Material shapes), so no icon library is needed. */
object Icons {
    private fun icon(name: String, path: String): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).addPath(addPathNodes(path), fill = SolidColor(Color.Black)).build()

    val Phone = icon("phone", "M17,1.01L7,1c-1.1,0 -2,.9 -2,2v18c0,1.1 .9,2 2,2h10c1.1,0 2,-.9 2,-2V3c0,-1.1 -.9,-1.99 -2,-1.99zM17,19H7V5h10v14z")
    val Computer = icon("computer", "M20,18c1.1,0 1.99,-.9 1.99,-2L22,6c0,-1.1 -.9,-2 -2,-2H4c-1.1,0 -2,.9 -2,2v10c0,1.1 .9,2 2,2H0v2h24v-2h-4zM4,6h16v10H4V6z")
    val Deck = icon("deck", "M21,6H3c-1.1,0 -2,.9 -2,2v8c0,1.1 .9,2 2,2h18c1.1,0 2,-.9 2,-2V8c0,-1.1 -.9,-2 -2,-2zM21,16H3V8h18v8zM6,15h2v-2h2v-2H8V9H6v2H4v2h2zM14.5,12m-1.5,0a1.5,1.5 0,1 1,3 0a1.5,1.5 0,1 1,-3 0M18.5,9m-1.5,0a1.5,1.5 0,1 1,3 0a1.5,1.5 0,1 1,-3 0")
    val File = icon("file", "M14,2H6c-1.1,0 -1.99,.9 -1.99,2L4,20c0,1.1 .89,2 1.99,2H18c1.1,0 2,-.9 2,-2V8l-6,-6zM6,20V4h7v5h5v11H6z")
    val Check = icon("check", "M9,16.17L4.83,12l-1.42,1.41L9,19 21,7l-1.41,-1.41z")
    val Send = icon("send", "M2.01,21L23,12 2.01,3 2,10l15,2 -15,2z")
    val Expand = icon("expand", "M15,3l2.3,2.3 -2.89,2.87 1.42,1.42L18.7,6.7 21,9V3zM3,9l2.3,-2.3 2.87,2.89 1.42,-1.42L6.7,5.3 9,3H3zM9,21l-2.3,-2.3 2.89,-2.87 -1.42,-1.42L5.3,17.3 3,15v6zM21,15l-2.3,2.3 -2.87,-2.89 -1.42,1.42 2.89,2.87L15,21h6z")
    val More = icon("more", "M12,8c1.1,0 2,-.9 2,-2s-.9,-2 -2,-2 -2,.9 -2,2 .9,2 2,2zM12,10c-1.1,0 -2,.9 -2,2s.9,2 2,2 2,-.9 2,-2 -.9,-2 -2,-2zM12,16c-1.1,0 -2,.9 -2,2s.9,2 2,2 2,-.9 2,-2 -.9,-2 -2,-2z")
    val Swap = icon("swap", "M6.99,11L3,15l3.99,4v-3H14v-2H6.99v-3zM21,9l-3.99,-4v3H10v2h7.01v3L21,9z")
    val Trash = icon("trash", "M16,9v10H8V9h8M14.5,3h-5l-1,1H5v2h14V4h-3.5l-1,-1zM18,7H6v12c0,1.1 .9,2 2,2h8c1.1,0 2,-.9 2,-2V7z")
    val Add = icon("add", "M19,13h-6v6h-2v-6H5v-2h6V5h2v6h6v2z")
    val Close = icon("close", "M19,6.41L17.59,5 12,10.59 6.41,5 5,6.41 10.59,12 5,17.59 6.41,19 12,13.41 17.59,19 19,17.59 13.41,12z")
    val Refresh = icon("refresh", "M17.65,6.35C16.2,4.9 14.21,4 12,4c-4.42,0 -7.99,3.58 -7.99,8s3.57,8 7.99,8c3.73,0 6.84,-2.55 7.73,-6h-2.08c-.82,2.33 -3.04,4 -5.65,4 -3.31,0 -6,-2.69 -6,-6s2.69,-6 6,-6c1.66,0 3.14,.69 4.22,1.78L13,11h7V4l-2.35,2.35z")
    val Wifi = icon("wifi", "M1,9l2,2c4.97,-4.97 13.03,-4.97 18,0l2,-2C16.93,2.93 7.08,2.93 1,9zM9,17l3,3 3,-3c-1.65,-1.66 -4.34,-1.66 -6,0zM5,13l2,2c2.76,-2.76 7.24,-2.76 10,0l2,-2C15.14,9.14 8.87,9.14 5,13z")
    val Bluetooth = icon("bluetooth", "M17.71,7.71L12,2h-1v7.59L6.41,5 5,6.41 10.59,12 5,17.59 6.41,19 11,14.41V22h1l5.71,-5.71 -4.3,-4.29 4.3,-4.29zM13,5.83l1.88,1.88L13,9.59V5.83zM14.88,16.29L13,18.17v-3.76l1.88,1.88z")

    fun of(kind: String) = when (kind) { "deck" -> Deck; "pc" -> Computer; else -> Phone }
}
