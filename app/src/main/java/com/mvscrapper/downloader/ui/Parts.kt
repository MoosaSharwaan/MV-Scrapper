package com.mvscrapper.downloader.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage

@Composable
fun ScreenTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier = modifier, fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Ink)
}

/** Small uppercase label, like the blueprint's mono eyebrows. */
@Composable
fun Eyebrow(text: String, color: Color = Mute, modifier: Modifier = Modifier) {
    Text(
        text.uppercase(), modifier = modifier, color = color,
        fontSize = 11.sp, letterSpacing = 1.2.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold,
    )
}

/** One choosable row; the selected one gets the amber outline. */
@Composable
fun OptionRow(title: String, trailing: String, selected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (selected) Raised else Color.Transparent)
            .border(if (selected) 1.5.dp else 1.dp, if (selected) Amber else Line, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, Modifier.weight(1f), color = Ink, fontSize = 15.sp)
        Text(trailing, color = Mute, fontSize = 13.sp, fontFamily = FontFamily.Monospace)
    }
}

/** Video thumbnail with a plain fallback block when there is none. */
@Composable
fun Thumb(url: String?, modifier: Modifier = Modifier, label: String = "") {
    Box(
        modifier.aspectRatio(16f / 9f).clip(RoundedCornerShape(8.dp)).background(Raised),
        contentAlignment = Alignment.Center,
    ) {
        if (label.isNotEmpty()) Text(label, color = Mute, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
        if (url != null) {
            AsyncImage(model = url, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize())
        }
    }
}

/** Two-line text block used in list rows. */
@Composable
fun RowText(title: String, meta: String, modifier: Modifier = Modifier, metaColor: Color = Mute) {
    Column(modifier) {
        Text(title, color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 2)
        if (meta.isNotEmpty()) {
            Spacer(Modifier.height(2.dp))
            Text(meta, color = metaColor, fontSize = 12.sp, fontFamily = FontFamily.Monospace, maxLines = 2)
        }
    }
}

/** Square amber tick box used for multi-select lists. */
@Composable
fun CheckMark(on: Boolean) {
    val shape = RoundedCornerShape(5.dp)
    Box(
        Modifier.size(22.dp).border(2.dp, if (on) Amber else Mute, shape).background(if (on) Amber else Color.Transparent, shape),
        contentAlignment = Alignment.Center,
    ) {
        if (on) Text("✓", color = Color(0xFF1A1204), fontSize = 14.sp)
    }
}

/**
 * "Save to" on the download screens. Starts at your default (Settings → Save location); Change
 * picks another folder for this download only. [value] is a folder URI, or empty for the default folders.
 */
@Composable
fun SaveToRow(value: String, defaultLabel: String, onChange: (String) -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val default = com.mvscrapper.downloader.Prefs.saveFolder.value.orEmpty()
    val pick = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
                onChange(uri.toString())
            } catch (_: SecurityException) {
                android.widget.Toast.makeText(context, "Android didn't allow that folder. Pick another one.", android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }
    val label = if (value.isEmpty()) defaultLabel else com.mvscrapper.downloader.Storage.treeName(context, value)
    Column {
        Eyebrow("Save to")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f), color = Ink, fontSize = 14.sp, maxLines = 2)
            androidx.compose.material3.TextButton(onClick = { pick.launch(null) }) { Text("Change") }
            if (value != default) {
                androidx.compose.material3.TextButton(onClick = { onChange(default) }) { Text("Use default") }
            }
        }
    }
}
