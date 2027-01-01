package com.margacis2.kotatsu

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.NavigateBefore
import androidx.compose.material.icons.automirrored.rounded.NavigateNext
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
internal fun PanelOverlayCanvas(
    panels: List<NormalizedPanelRect>,
    activePanelIndex: Int,
    pageAspectRatio: Float,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        if (size.width <= 0f || size.height <= 0f || panels.isEmpty()) return@Canvas
        val boxAspect = size.width / size.height
        val renderedW: Float
        val renderedH: Float
        if (pageAspectRatio < boxAspect) {
            renderedH = size.height
            renderedW = size.height * pageAspectRatio
        } else {
            renderedW = size.width
            renderedH = size.width / pageAspectRatio
        }
        val offsetX = (size.width - renderedW) / 2f
        val offsetY = (size.height - renderedH) / 2f

        panels.forEachIndexed { idx, rect ->
            val isActive = idx == activePanelIndex
            val left = offsetX + rect.left * renderedW
            val top = offsetY + rect.top * renderedH
            val w = rect.width * renderedW
            val h = rect.height * renderedH
            drawRect(
                color = if (isActive) Color(0xFF00E5FF) else Color(0xAAFFB300),
                topLeft = Offset(left, top),
                size = Size(w, h),
                style = Stroke(width = if (isActive) 4f else 2f)
            )
        }
    }
}

@Composable
internal fun PanelControlsAndEditorBar(
    panels: List<NormalizedPanelRect>,
    activePanelIndex: Int,
    isRightToLeft: Boolean,
    showBoundaryOverlay: Boolean,
    isEditingPanels: Boolean,
    onPrevPanel: () -> Unit,
    onNextPanel: () -> Unit,
    onToggleDirection: () -> Unit,
    onToggleOverlay: () -> Unit,
    onToggleEdit: () -> Unit,
    onExitPanelView: () -> Unit,
    onUpdatePanels: (List<NormalizedPanelRect>, Int) -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        color = Color(0xE6141414),
        shape = RoundedCornerShape(12.dp),
        modifier = modifier.padding(12.dp)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                IconButton(onClick = onPrevPanel) {
                    Icon(Icons.AutoMirrored.Rounded.NavigateBefore, "Previous panel", tint = Color.White)
                }
                Text(
                    text = if (panels.isEmpty()) "No panels" else "Panel ${activePanelIndex + 1} / ${panels.size}",
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.labelLarge
                )
                IconButton(onClick = onNextPanel) {
                    Icon(Icons.AutoMirrored.Rounded.NavigateNext, "Next panel", tint = Color.White)
                }
                FilterChip(
                    selected = isRightToLeft,
                    onClick = onToggleDirection,
                    label = { Text(if (isRightToLeft) "RTL" else "LTR") }
                )
                FilterChip(
                    selected = showBoundaryOverlay,
                    onClick = onToggleOverlay,
                    label = { Text("Overlay") }
                )
                FilterChip(
                    selected = isEditingPanels,
                    onClick = onToggleEdit,
                    label = { Text("Edit") }
                )
                OutlinedButton(onClick = onExitPanelView) {
                    Text("Full Page", color = Color.White)
                }
            }

            if (isEditingPanels) {
                val active = panels.getOrNull(activePanelIndex)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    OutlinedButton(onClick = {
                        val added = NormalizedPanelRect(0.15f, 0.15f, 0.85f, 0.85f, 1f)
                        val updated = panels + added
                        onUpdatePanels(updated, updated.lastIndex)
                    }) {
                        Icon(Icons.Rounded.Add, null, tint = Color.White, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Add", color = Color.White)
                    }
                    if (active != null) {
                        OutlinedButton(
                            enabled = activePanelIndex > 0,
                            onClick = {
                                val m = panels.toMutableList()
                                val tmp = m[activePanelIndex - 1]
                                m[activePanelIndex - 1] = m[activePanelIndex]
                                m[activePanelIndex] = tmp
                                onUpdatePanels(m, activePanelIndex - 1)
                            }
                        ) { Text("Order -", color = Color.White) }
                        OutlinedButton(
                            enabled = activePanelIndex < panels.lastIndex,
                            onClick = {
                                val m = panels.toMutableList()
                                val tmp = m[activePanelIndex + 1]
                                m[activePanelIndex + 1] = m[activePanelIndex]
                                m[activePanelIndex] = tmp
                                onUpdatePanels(m, activePanelIndex + 1)
                            }
                        ) { Text("Order +", color = Color.White) }
                        OutlinedButton(onClick = {
                            val shrunk = active.copy(
                                left = (active.left + 0.03f).coerceAtMost(active.right - 0.08f),
                                top = (active.top + 0.03f).coerceAtMost(active.bottom - 0.08f),
                                right = (active.right - 0.03f).coerceAtLeast(active.left + 0.08f),
                                bottom = (active.bottom - 0.03f).coerceAtLeast(active.top + 0.08f)
                            )
                            val m = panels.toMutableList().apply { set(activePanelIndex, shrunk) }
                            onUpdatePanels(m, activePanelIndex)
                        }) { Text("Shrink", color = Color.White) }
                        OutlinedButton(onClick = {
                            val expanded = active.copy(
                                left = (active.left - 0.03f).coerceAtLeast(0f),
                                top = (active.top - 0.03f).coerceAtLeast(0f),
                                right = (active.right + 0.03f).coerceAtMost(1f),
                                bottom = (active.bottom + 0.03f).coerceAtMost(1f)
                            )
                            val m = panels.toMutableList().apply { set(activePanelIndex, expanded) }
                            onUpdatePanels(m, activePanelIndex)
                        }) { Text("Expand", color = Color.White) }
                        IconButton(
                            enabled = panels.size > 1,
                            onClick = {
                                val m = panels.toMutableList().apply { removeAt(activePanelIndex) }
                                onUpdatePanels(m, activePanelIndex.coerceIn(0, m.lastIndex))
                            }
                        ) {
                            Icon(Icons.Rounded.DeleteOutline, "Delete panel", tint = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }
}
