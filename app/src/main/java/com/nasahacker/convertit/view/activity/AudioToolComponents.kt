package com.nasahacker.convertit.view.activity

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Shared controls implementing the approved compact audio-tool layouts. */
@Composable
internal fun AudioPickerTile(title: String, subtitle: String, enabled: Boolean, speech: Boolean = false, onClick: () -> Unit) {
    val ink = MaterialTheme.colorScheme.onSurface
    Surface(Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button,onClick = onClick),
        shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp,MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp,vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Canvas(Modifier.size(44.dp)) {
                val w = size.width; val h = size.height; val stroke = 3.dp.toPx()
                if (speech) {
                    val heights = listOf(.26f,.56f,.88f,.48f,.24f)
                    heights.forEachIndexed { index, fraction ->
                        val x = w*(.12f + index*.19f)
                        drawLine(ink,Offset(x,h*(1-fraction)/2),Offset(x,h*(1+fraction)/2),stroke,StrokeCap.Round)
                    }
                } else {
                    val path = androidx.compose.ui.graphics.Path().apply {
                        moveTo(w*.67f,h*.18f); lineTo(w*.35f,h*.18f); lineTo(w*.14f,h*.38f)
                        lineTo(w*.14f,h*.84f); lineTo(w*.57f,h*.84f)
                        moveTo(w*.14f,h*.38f); lineTo(w*.35f,h*.38f); lineTo(w*.35f,h*.18f)
                        moveTo(w*.67f,h*.18f); lineTo(w*.67f,h*.46f)
                    }
                    drawPath(path,ink,style = Stroke(stroke,cap = StrokeCap.Round,join = androidx.compose.ui.graphics.StrokeJoin.Round))
                    drawLine(ink,Offset(w*.66f,h*.71f),Offset(w*.94f,h*.71f),stroke,StrokeCap.Round)
                    drawLine(ink,Offset(w*.8f,h*.57f),Offset(w*.8f,h*.85f),stroke,StrokeCap.Round)
                }
            }
            Text(title,style = MaterialTheme.typography.titleMedium,textAlign = TextAlign.Center,maxLines = 2,overflow = TextOverflow.Ellipsis)
            if (subtitle.isNotBlank()) Text(subtitle,style = MaterialTheme.typography.bodySmall,color = MaterialTheme.colorScheme.onSurfaceVariant,textAlign = TextAlign.Center)
        }
    }
}

@Composable
internal fun ParameterRow(label: String, value: String, enabled: Boolean = true, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled,role = Role.Button,onClick = onClick)
        .heightIn(min = 56.dp).padding(vertical = 12.dp),verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(label,Modifier.weight(1f),style = MaterialTheme.typography.bodyLarge)
        Text(value,Modifier.weight(1f),textAlign = TextAlign.End,style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,maxLines = 2,overflow = TextOverflow.Ellipsis)
        Icon(Icons.Default.KeyboardArrowDown,contentDescription = null,tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
internal fun <T> ParameterChoice(label: String, options: List<T>, selected: T, enabled: Boolean,
    display: (T)->String = { it.toString() }, change: (T)->Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        ParameterRow(label,display(selected),enabled && options.isNotEmpty()) { expanded = true }
        DropdownMenu(expanded = expanded,onDismissRequest = { expanded = false }) {
            options.forEach { option ->
                DropdownMenuItem(text = { Text(display(option)) },onClick = { change(option); expanded = false })
            }
        }
    }
}

@Composable
internal fun EngineTile(title: String, subtitle: String, selected: Boolean, enabled: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Surface(modifier.selectable(selected = selected,enabled = enabled,role = Role.RadioButton,onClick = onClick),
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(if (selected) 2.dp else 1.dp,if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant),
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = .48f) else MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().heightIn(min = 90.dp).padding(horizontal = 8.dp,vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,verticalArrangement = Arrangement.Center) {
            Text(title,style = MaterialTheme.typography.titleSmall,textAlign = TextAlign.Center)
            Spacer(Modifier.height(6.dp))
            Text(subtitle,style = MaterialTheme.typography.bodySmall,color = MaterialTheme.colorScheme.onSurfaceVariant,textAlign = TextAlign.Center)
        }
    }
}

@Composable
internal fun PrimaryAction(label: String, enabled: Boolean, onClick: () -> Unit) {
    Button(onClick = onClick,enabled = enabled,modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),shape = RoundedCornerShape(18.dp)) {
        Text(label,style = MaterialTheme.typography.titleMedium)
    }
}

internal fun backendLabel(value: com.nasahacker.convertit.nativecore.SpeechCore.Acceleration): String = when (value) {
    com.nasahacker.convertit.nativecore.SpeechCore.Acceleration.AUTO -> "自动选择"
    com.nasahacker.convertit.nativecore.SpeechCore.Acceleration.CPU -> "CPU"
    com.nasahacker.convertit.nativecore.SpeechCore.Acceleration.QNN_HTP -> "高通 NPU"
    com.nasahacker.convertit.nativecore.SpeechCore.Acceleration.QNN_GPU -> "高通 GPU"
    com.nasahacker.convertit.nativecore.SpeechCore.Acceleration.VULKAN -> "Vulkan GPU"
}
