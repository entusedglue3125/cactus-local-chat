package com.cactus.localchat.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DocumentScanner
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.cactus.localchat.model.MirageFormPreset
import com.cactus.localchat.model.MirageLanguage
import com.cactus.localchat.model.MirageMaskFormat
import com.cactus.localchat.model.MirageTaskConfig
import com.cactus.localchat.model.MirageTaskMode
import com.cactus.localchat.ui.components.specularCardBorder
import com.cactus.localchat.ui.components.tactileSquish
import com.cactus.localchat.ui.state.PendingAttachment
import com.cactus.localchat.ui.theme.CactusColors
import com.cactus.localchat.ui.theme.CactusMotion
import java.io.File

@Composable
fun OcrPreviewSheet(
    attachment: PendingAttachment,
    onToggleDeepDocumentOcr: (Boolean) -> Unit,
    onClearAttachment: () -> Unit,
    onUpdateMirageConfig: (MirageTaskConfig) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val file = File(attachment.imagePath)
    val config = attachment.mirageConfig
    val clearInteraction = remember { MutableInteractionSource() }
    val sheetShape = RoundedCornerShape(14.dp)
    var showTaskOptions by rememberSaveable(attachment.imagePath) { mutableStateOf(false) }

    val chipColors = FilterChipDefaults.filterChipColors(
        containerColor = CactusColors.SurfaceVariant,
        labelColor = CactusColors.OnSurfaceVariant,
        iconColor = CactusColors.OnSurfaceVariant,
        selectedContainerColor = CactusColors.PrimaryContainer,
        selectedLabelColor = CactusColors.Primary,
        selectedLeadingIconColor = CactusColors.Primary,
    )

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .animateContentSize(animationSpec = CactusMotion.uiSpring())
            .specularCardBorder(sheetShape)
            .testTag("ocr_preview_sheet"),
        shape = sheetShape,
        color = CactusColors.Surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                AsyncImage(
                    model = file,
                    contentDescription = "Attached image preview",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(10.dp)),
                )

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = if (attachment.deepDocumentOcr) {
                            "Direct Vision: Gemma 4 E4B"
                        } else {
                            "Mirage (${config.language.badge}): ${config.summaryLabel()}"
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
                }

                if (!attachment.deepDocumentOcr) {
                    IconButton(
                        onClick = { showTaskOptions = !showTaskOptions },
                        modifier = Modifier
                            .size(32.dp)
                            .testTag("mirage_options_toggle"),
                    ) {
                        Icon(
                            imageVector = if (showTaskOptions) Icons.Outlined.ExpandLess else Icons.Outlined.Tune,
                            contentDescription = "Configure Mirage task options",
                            tint = if (showTaskOptions) CactusColors.Primary else CactusColors.OnSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }

                IconButton(
                    onClick = onClearAttachment,
                    interactionSource = clearInteraction,
                    modifier = Modifier
                        .size(32.dp)
                        .tactileSquish(clearInteraction)
                        .testTag("clear_attachment_button"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = "Clear attachment",
                        tint = CactusColors.OnSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            // Select what Cactus should run on the attached capture
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MirageTaskMode.entries.forEach { mode ->
                    val selected = !attachment.deepDocumentOcr && mode in config.selectedTasks
                    FilterChip(
                        selected = selected,
                        onClick = {
                            if (attachment.deepDocumentOcr) {
                                onToggleDeepDocumentOcr(false)
                            }
                            val updatedTasks = if (mode in config.selectedTasks) {
                                (config.selectedTasks - mode).ifEmpty { setOf(mode) }
                            } else {
                                config.selectedTasks + mode
                            }
                            onUpdateMirageConfig(config.copy(selectedTasks = updatedTasks))
                            if (mode == MirageTaskMode.IMAGE_SEGMENTATION ||
                                mode == MirageTaskMode.STRUCTURED_FORM ||
                                mode == MirageTaskMode.OBJECT_DETECTION
                            ) {
                                showTaskOptions = true
                            }
                        },
                        label = {
                            Text(
                                text = mode.shortLabel,
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                            )
                        },
                        colors = chipColors,
                        border = FilterChipDefaults.filterChipBorder(
                            enabled = true,
                            selected = selected,
                            borderColor = CactusColors.Outline,
                            selectedBorderColor = CactusColors.Primary.copy(alpha = 0.5f),
                        ),
                        modifier = Modifier.testTag("mirage_task_${mode.sectionKey}"),
                    )
                }

                FilterChip(
                    selected = attachment.deepDocumentOcr,
                    onClick = { onToggleDeepDocumentOcr(!attachment.deepDocumentOcr) },
                    label = {
                        Text(
                            text = "Deep Document OCR",
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.DocumentScanner,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                    colors = chipColors,
                    border = FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = attachment.deepDocumentOcr,
                        borderColor = CactusColors.Outline,
                        selectedBorderColor = CactusColors.Primary.copy(alpha = 0.5f),
                    ),
                    modifier = Modifier.testTag("deep_document_ocr_chip"),
                )
            }

            AnimatedVisibility(visible = !attachment.deepDocumentOcr && showTaskOptions) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 2.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (MirageTaskMode.SCENE_DESCRIPTION in config.selectedTasks) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "Scene Language",
                                style = MaterialTheme.typography.labelSmall,
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                MirageLanguage.entries.forEach { lang ->
                                    val isLang = config.language == lang
                                    FilterChip(
                                        selected = isLang,
                                        onClick = { onUpdateMirageConfig(config.copy(language = lang)) },
                                        label = {
                                            Text(
                                                text = "${lang.badge} ${lang.displayName}",
                                                style = MaterialTheme.typography.labelSmall,
                                            )
                                        },
                                        colors = chipColors,
                                        border = FilterChipDefaults.filterChipBorder(
                                            enabled = true,
                                            selected = isLang,
                                            borderColor = CactusColors.Outline,
                                            selectedBorderColor = CactusColors.Primary.copy(alpha = 0.5f),
                                        ),
                                        modifier = Modifier.testTag("mirage_lang_${lang.code}"),
                                    )
                                }
                            }
                        }
                    }

                    if (MirageTaskMode.OBJECT_DETECTION in config.selectedTasks) {
                        OutlinedTextField(
                            value = config.detectionKeywords,
                            onValueChange = {
                                onUpdateMirageConfig(config.copy(detectionKeywords = it))
                            },
                            label = { Text("Focus labels / attributes (optional)") },
                            placeholder = { Text("e.g., red mug, receipt, laptop") },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodySmall,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedContainerColor = CactusColors.SurfaceVariant,
                                unfocusedContainerColor = CactusColors.SurfaceVariant,
                                focusedBorderColor = CactusColors.Outline,
                                unfocusedBorderColor = CactusColors.Outline,
                                focusedTextColor = CactusColors.OnBackground,
                                unfocusedTextColor = CactusColors.OnBackground,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("mirage_keywords_input"),
                        )
                    }

                    if (MirageTaskMode.IMAGE_SEGMENTATION in config.selectedTasks) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "Segmentation Mask Format",
                                style = MaterialTheme.typography.labelSmall,
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                MirageMaskFormat.entries.forEach { fmt ->
                                    val isFmt = config.maskFormat == fmt
                                    FilterChip(
                                        selected = isFmt,
                                        onClick = { onUpdateMirageConfig(config.copy(maskFormat = fmt)) },
                                        label = {
                                            Text(
                                                text = fmt.label,
                                                style = MaterialTheme.typography.labelSmall,
                                            )
                                        },
                                        colors = chipColors,
                                        border = FilterChipDefaults.filterChipBorder(
                                            enabled = true,
                                            selected = isFmt,
                                            borderColor = CactusColors.Outline,
                                            selectedBorderColor = CactusColors.Primary.copy(alpha = 0.5f),
                                        ),
                                        modifier = Modifier.testTag("mirage_mask_${fmt.wireValue}"),
                                    )
                                }
                            }
                        }
                    }

                    if (MirageTaskMode.STRUCTURED_FORM in config.selectedTasks) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "Structured Decision / Form Schema",
                                style = MaterialTheme.typography.labelSmall,
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                MirageFormPreset.entries.forEach { preset ->
                                    val selectedPreset = config.formSchemaJson == preset.schemaJson
                                    FilterChip(
                                        selected = selectedPreset,
                                        onClick = {
                                            onUpdateMirageConfig(config.copy(formSchemaJson = preset.schemaJson))
                                        },
                                        label = {
                                            Text(
                                                text = preset.label,
                                                style = MaterialTheme.typography.labelSmall,
                                            )
                                        },
                                        colors = chipColors,
                                        border = FilterChipDefaults.filterChipBorder(
                                            enabled = true,
                                            selected = selectedPreset,
                                            borderColor = CactusColors.Outline,
                                            selectedBorderColor = CactusColors.Primary.copy(alpha = 0.5f),
                                        ),
                                        modifier = Modifier.testTag("mirage_form_preset_${preset.name}"),
                                    )
                                }
                            }
                            OutlinedTextField(
                                value = config.formSchemaJson,
                                onValueChange = {
                                    onUpdateMirageConfig(config.copy(formSchemaJson = it))
                                },
                                label = { Text("Form fields JSON") },
                                minLines = 2,
                                maxLines = 4,
                                textStyle = MaterialTheme.typography.labelSmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                ),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedContainerColor = CactusColors.SurfaceVariant,
                                    unfocusedContainerColor = CactusColors.SurfaceVariant,
                                    focusedBorderColor = CactusColors.Outline,
                                    unfocusedBorderColor = CactusColors.Outline,
                                    focusedTextColor = CactusColors.OnBackground,
                                    unfocusedTextColor = CactusColors.OnBackground,
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("mirage_form_input"),
                            )
                        }
                    }
                }
            }
        }
    }
}
