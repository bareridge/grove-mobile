package com.jjrpf.grovemobile.app

import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** The widest a column of cards reads well; on a tablet or a phone on its side the page is centred at this width. */
const val READABLE_WIDTH_DP = 720

/** Keeps a page's content at a readable width, centred in the space it has (a no-op on a phone held upright); the parent centres it. */
fun Modifier.readableWidth(): Modifier = this.widthIn(max = READABLE_WIDTH_DP.dp)
