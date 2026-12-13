package com.cactus.localchat.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DocumentScanner
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.runtime.remember
import com.cactus.localchat.ui.components.specularCardBorder
import com.cactus.localchat.ui.components.tactileSquish
import com.cactus.localchat.ui.state.PendingAttachment
import com.cactus.localchat.ui.theme.CactusColors
import java.io.File

@Composable
fun OcrPreviewSheet(
    attachment: PendingAttachment,
    onToggleDeepDocumentOcr: (Boolean) -> Unit,
    onClearAttachment: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val file = File(attachment.imagePath)
    val clearInteraction = remember { MutableInteractionSource() }
    val sheetShape = RoundedCornerShape(14.dp)

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .specularCardBorder(sheetShape)
            .testTag("ocr_preview_sheet"),
        shape = sheetShape,
        color = CactusColors.Surface,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AsyncImage(
                model = file,
                contentDescription = "Attached image preview",
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(10.dp)),
            )

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = if (attachment.deepDocumentOcr) {
                        "Direct Vision: Gemma 4 E4B"
                    } else {
                        "Fast OCR: Cactus Mirage"
                    },
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = file.name.ifBlank { attachment.imagePath },
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                FilterChip(
                    selected = attachment.deepDocumentOcr,
                    onClick = { onToggleDeepDocumentOcr(!attachment.deepDocumentOcr) },
                    label = {
                        Text(
                            text = "Deep Document OCR",
                            style = MaterialTheme.typography.labelMedium,
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.DocumentScanner,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = CactusColors.SurfaceVariant,
                        labelColor = CactusColors.OnSurfaceVariant,
                        iconColor = CactusColors.OnSurfaceVariant,
                        selectedContainerColor = CactusColors.PrimaryContainer,
                        selectedLabelColor = CactusColors.Primary,
                        selectedLeadingIconColor = CactusColors.Primary,
                    ),
                    border = FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = attachment.deepDocumentOcr,
                        borderColor = CactusColors.Outline,
                        selectedBorderColor = CactusColors.Primary.copy(alpha = 0.5f),
                    ),
                    modifier = Modifier.testTag("deep_document_ocr_chip"),
                )
            }

            Spacer(modifier = Modifier.width(4.dp))

            IconButton(
                onClick = onClearAttachment,
                interactionSource = clearInteraction,
                modifier = Modifier
                    .tactileSquish(clearInteraction)
                    .testTag("clear_attachment_button"),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Close,
                    contentDescription = "Clear attachment",
                    tint = CactusColors.OnSurfaceVariant,
                )
            }
        }
    }
}
