package com.cactus.localchat.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cactus.localchat.ui.theme.CactusColors
import com.cactus.localchat.ui.theme.CactusMotion
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownColor
import com.mikepenz.markdown.m3.markdownTypography
import kotlinx.coroutines.delay
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.findChildOfType
import org.intellij.markdown.ast.getTextInNode

@Composable
fun CactusMarkdownText(
    markdown: String,
    modifier: Modifier = Modifier,
    textColor: Color = CactusColors.OnBackground,
) {
    Markdown(
        content = markdown,
        colors = markdownColor(
            text = textColor,
            codeBackground = CactusColors.CodeBackground,
            inlineCodeBackground = CactusColors.SurfaceVariant,
            dividerColor = CactusColors.Outline,
            tableBackground = CactusColors.SurfaceVariant,
        ),
        typography = markdownTypography(
            text = MaterialTheme.typography.bodyMedium.copy(color = textColor),
            paragraph = MaterialTheme.typography.bodyMedium.copy(color = textColor),
            code = MaterialTheme.typography.bodySmall.copy(
                fontFamily = FontFamily.Monospace,
                color = CactusColors.Primary,
            ),
            inlineCode = MaterialTheme.typography.bodySmall.copy(
                fontFamily = FontFamily.Monospace,
                color = CactusColors.Primary,
            ),
            h1 = MaterialTheme.typography.titleLarge.copy(color = textColor),
            h2 = MaterialTheme.typography.titleMedium.copy(color = textColor),
            h3 = MaterialTheme.typography.titleSmall.copy(color = textColor),
        ),
        components = markdownComponents(
            codeFence = { model ->
                val (language, rawCode) = extractCodeFence(model.content, model.node)
                SyntaxHighlightedCodeCard(
                    code = rawCode,
                    language = language,
                )
            },
            codeBlock = { model ->
                val rawCode = extractIndentedCodeBlock(model.content, model.node)
                SyntaxHighlightedCodeCard(
                    code = rawCode,
                    language = null,
                )
            },
        ),
        modifier = modifier.animateContentSize(animationSpec = CactusMotion.uiSpring()),
    )
}

@Composable
fun SyntaxHighlightedCodeCard(
    code: String,
    language: String?,
    modifier: Modifier = Modifier,
) {
    val clipboardManager = LocalClipboardManager.current
    var copied by remember(code) { mutableStateOf(false) }
    val copyInteractionSource = remember { MutableInteractionSource() }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1500L)
            copied = false
        }
    }

    val highlighted = remember(code, language) {
        highlightCode(code, language)
    }

    val cardShape = RoundedCornerShape(12.dp)
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .animateContentSize(animationSpec = CactusMotion.uiSpring())
            .specularCardBorder(shape = cardShape),
        shape = cardShape,
        color = CactusColors.CodeBackground,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Surface(
                color = CactusColors.CodeHeaderBackground,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = language?.lowercase()?.ifBlank { "code" } ?: "code",
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontFamily = FontFamily.Monospace,
                            color = CactusColors.OnSurfaceVariant,
                        ),
                    )
                    TextButton(
                        onClick = {
                            clipboardManager.setText(AnnotatedString(code))
                            copied = true
                        },
                        interactionSource = copyInteractionSource,
                        modifier = Modifier
                            .tactileSquish(copyInteractionSource)
                            .testTag("copy_code_button"),
                    ) {
                        AnimatedContent(
                            targetState = copied,
                            transitionSpec = {
                                val fade = tween<Float>(durationMillis = CactusMotion.CopyMorphMs)
                                (fadeIn(fade) + scaleIn(initialScale = 0.85f, animationSpec = fade)) togetherWith
                                    (fadeOut(fade) + scaleOut(targetScale = 0.85f, animationSpec = fade))
                            },
                            label = "copy_icon_morph",
                        ) { isCopied ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = if (isCopied) Icons.Outlined.Check else Icons.Outlined.ContentCopy,
                                    contentDescription = if (isCopied) "Copied" else "Copy",
                                    tint = if (isCopied) CactusColors.StatusInstalled else CactusColors.Primary,
                                    modifier = Modifier.size(15.dp),
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = if (isCopied) "Copied" else "Copy",
                                    style = MaterialTheme.typography.labelMedium.copy(
                                        color = if (isCopied) CactusColors.StatusInstalled else CactusColors.Primary,
                                    ),
                                )
                            }
                        }
                    }
                }
            }

            HorizontalDivider(color = CactusColors.Outline, thickness = 1.dp)

            SelectionContainer {
                Text(
                    text = highlighted,
                    style = TextStyleWithMonospace(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(12.dp),
                )
            }
        }
    }
}

@Composable
private fun TextStyleWithMonospace() = MaterialTheme.typography.bodySmall.copy(
    fontFamily = FontFamily.Monospace,
    fontSize = 13.sp,
    lineHeight = 19.sp,
    color = CactusColors.OnBackground,
)

private fun extractCodeFence(content: String, node: ASTNode): Pair<String?, String> {
    val language = node.findChildOfType(MarkdownTokenTypes.FENCE_LANG)
        ?.getTextInNode(content)
        ?.toString()
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

    val children = node.children
    val firstEolIndex = children.indexOfFirst { it.type == MarkdownTokenTypes.EOL }
    val endFenceIndex = children.indexOfLast { it.type == MarkdownTokenTypes.CODE_FENCE_END }

    val code = if (firstEolIndex >= 0) {
        val bodyEnd = if (endFenceIndex > firstEolIndex) endFenceIndex else children.size
        buildString {
            for (index in (firstEolIndex + 1) until bodyEnd) {
                val child = children[index]
                if (child.type == MarkdownTokenTypes.CODE_FENCE_CONTENT || child.type == MarkdownTokenTypes.EOL) {
                    append(child.getTextInNode(content))
                }
            }
        }.trimEnd('\n', '\r')
    } else {
        node.getTextInNode(content).toString().trim()
    }

    return language to code
}

private fun extractIndentedCodeBlock(content: String, node: ASTNode): String {
    val codeLines = node.children
        .filter { it.type == MarkdownTokenTypes.CODE_LINE || it.type == MarkdownTokenTypes.EOL }
    if (codeLines.isEmpty()) {
        return node.getTextInNode(content).toString().trimEnd('\n', '\r')
    }
    return buildString {
        for (child in codeLines) {
            if (child.type == MarkdownTokenTypes.CODE_LINE) {
                val line = child.getTextInNode(content).toString()
                val unindented = when {
                    line.startsWith("    ") -> line.substring(4)
                    line.startsWith("\t") -> line.substring(1)
                    else -> line
                }
                append(unindented)
            } else {
                append(child.getTextInNode(content))
            }
        }
    }.trimEnd('\n', '\r')
}

private val SYNTAX_KEYWORDS = setOf(
    "abstract", "actual", "as", "async", "await", "break", "by", "case", "catch",
    "class", "companion", "const", "constructor", "continue", "data", "def", "default",
    "do", "done", "echo", "elif", "else", "enum", "expect", "export", "extends",
    "false", "False", "fi", "final", "finally", "for", "from", "fun", "function",
    "if", "implements", "import", "in", "init", "inner", "interface", "internal",
    "is", "lambda", "let", "null", "None", "object", "open", "operator", "out",
    "override", "package", "private", "protected", "public", "raise", "return",
    "sealed", "SELECT", "select", "FROM", "WHERE", "suspend", "switch", "then",
    "this", "throw", "true", "True", "try", "typealias", "typeof", "val", "var",
    "vararg", "void", "when", "where", "while", "with", "yield",
)

fun highlightCode(code: String, language: String?): AnnotatedString {
    val lang = language?.lowercase().orEmpty()
    val hashCommentLang = lang in setOf("py", "python", "bash", "sh", "zsh", "yaml", "yml", "toml", "")

    return buildAnnotatedString {
        append(code)
        var i = 0
        val n = code.length
        while (i < n) {
            val ch = code[i]

            // Line comment //
            if (ch == '/' && i + 1 < n && code[i + 1] == '/') {
                val end = code.indexOf('\n', i).let { if (it == -1) n else it }
                addStyle(SpanStyle(color = CactusColors.SyntaxComment), i, end)
                i = end
                continue
            }

            // Block comment /* ... */
            if (ch == '/' && i + 1 < n && code[i + 1] == '*') {
                val end = code.indexOf("*/", i + 2).let { if (it == -1) n else it + 2 }
                addStyle(SpanStyle(color = CactusColors.SyntaxComment), i, end)
                i = end
                continue
            }

            // Hash comment #
            if (ch == '#' && hashCommentLang) {
                val end = code.indexOf('\n', i).let { if (it == -1) n else it }
                addStyle(SpanStyle(color = CactusColors.SyntaxComment), i, end)
                i = end
                continue
            }

            // String literals "..." or '...'
            if (ch == '"' || ch == '\'') {
                val quote = ch
                var j = i + 1
                while (j < n) {
                    val c = code[j]
                    if (c == '\\') {
                        j += 2
                        continue
                    }
                    if (c == quote) {
                        j++
                        break
                    }
                    if (c == '\n') break
                    j++
                }
                addStyle(SpanStyle(color = CactusColors.SyntaxString), i, j.coerceAtMost(n))
                i = j.coerceAtMost(n)
                continue
            }

            // Annotations @Name
            if (ch == '@' && i + 1 < n && (code[i + 1].isLetter() || code[i + 1] == '_')) {
                var j = i + 1
                while (j < n && (code[j].isLetterOrDigit() || code[j] == '_')) {
                    j++
                }
                addStyle(SpanStyle(color = CactusColors.SyntaxAnnotation), i, j)
                i = j
                continue
            }

            // Numeric literals
            if (ch.isDigit() && (i == 0 || !code[i - 1].isLetterOrDigit() && code[i - 1] != '_')) {
                var j = i
                if (ch == '0' && j + 1 < n && (code[j + 1] == 'x' || code[j + 1] == 'X')) {
                    j += 2
                    while (j < n && (code[j].isDigit() || code[j] in 'a'..'f' || code[j] in 'A'..'F' || code[j] == '_')) {
                        j++
                    }
                } else {
                    while (j < n && (code[j].isDigit() || code[j] == '.' || code[j] == '_')) {
                        j++
                    }
                    while (j < n && code[j] in setOf('f', 'F', 'l', 'L', 'u', 'U')) {
                        j++
                    }
                }
                addStyle(SpanStyle(color = CactusColors.SyntaxNumber), i, j)
                i = j
                continue
            }

            // Identifiers & keywords
            if (ch.isLetter() || ch == '_') {
                var j = i + 1
                while (j < n && (code[j].isLetterOrDigit() || code[j] == '_')) {
                    j++
                }
                val word = code.substring(i, j)
                if (word in SYNTAX_KEYWORDS) {
                    addStyle(
                        SpanStyle(
                            color = CactusColors.SyntaxKeyword,
                            fontWeight = FontWeight.Medium,
                        ),
                        i,
                        j,
                    )
                }
                i = j
                continue
            }

            i++
        }
    }
}
