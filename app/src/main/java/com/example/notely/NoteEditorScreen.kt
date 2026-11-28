package com.example.notely

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NoteEditorScreen(
    noteToEdit: Note?,
    isAutoSaveEnabled: Boolean,
    onAutoSave: (String, String, String, String, String) -> Unit,
    onSave: (String, String, String, String, String) -> Unit,
    onNavigateBack: (String, String, String, String, String) -> Unit,
    onDiscard: () -> Unit
) {
    var title by remember { mutableStateOf(noteToEdit?.title ?: "") }
    var tags by remember { mutableStateOf(noteToEdit?.tags ?: "") }
    var currentFontName by remember { mutableStateOf(noteToEdit?.fontName ?: "Default") }
    var showFontMenu by remember { mutableStateOf(false) }
    var showDiscardDialog by remember { mutableStateOf(false) }

    val availableFonts = listOf("Default", "Modern", "Elegant", "Handwriting", "Code")
    val canBold = remember(currentFontName) { supportsBold(currentFontName) }
    val canItalic = remember(currentFontName) { supportsItalic(currentFontName) }

    val richTextState = remember {
        RichTextState(
            initialText = noteToEdit?.content ?: "",
            initialStyles = noteToEdit?.styleMetadata ?: ""
        )
    }

    var textFieldValue by remember { mutableStateOf(TextFieldValue(richTextState.text)) }

    val secureKeyboardOptions = KeyboardOptions(
        capitalization = KeyboardCapitalization.Sentences,
        autoCorrectEnabled = false,
        keyboardType = KeyboardType.Text,
        imeAction = ImeAction.Default
    )

    // --- AUTO-SAVE LOGIC ---
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                if (isAutoSaveEnabled && (title.isNotBlank() || tags.isNotBlank() || textFieldValue.text.isNotBlank())) {
                    onAutoSave(title, richTextState.text, currentFontName, tags, StyleSerializer.serialize(richTextState.spans))
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(title, textFieldValue.text, tags, currentFontName, richTextState.spans) {
        delay(3.seconds)
        if (isAutoSaveEnabled && (title.isNotBlank() || tags.isNotBlank() || textFieldValue.text.isNotBlank())) {
            onAutoSave(title, richTextState.text, currentFontName, tags, StyleSerializer.serialize(richTextState.spans))
        }
    }

    val hasContent = title.isNotBlank() || tags.isNotBlank() || textFieldValue.text.isNotBlank()

    // --- KEYBOARD & CURSOR SCROLL STATE ---
    val scrollState = rememberScrollState()
    val density = LocalDensity.current
    var viewportCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var textFieldCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var viewportHeightPx by remember { mutableIntStateOf(0) }
    var previousViewportHeightPx by remember { mutableIntStateOf(0) }
    var textLayoutResult by remember { mutableStateOf<TextLayoutResult?>(null) }
    var isContentFocused by remember { mutableStateOf(false) }

    suspend fun ensureCursorVisible(animate: Boolean) {
        val layoutResult = textLayoutResult ?: return
        val viewport = viewportCoordinates ?: return
        val textField = textFieldCoordinates ?: return
        if (!viewport.isAttached || !textField.isAttached) return
        if (layoutResult.layoutInput.text.text != textFieldValue.text) return

        val viewportHeight = viewport.size.height.toFloat()
        if (viewportHeight <= 0f) return

        val textLength = layoutResult.layoutInput.text.length
        val cursorOffset = textFieldValue.selection.end.coerceIn(0, textLength)
        val cursorRect = layoutResult.getCursorRect(cursorOffset)

        val textFieldTopInViewport = viewport.localPositionOf(textField, Offset.Zero).y
        val cursorTopInViewport = textFieldTopInViewport + cursorRect.top
        val cursorBottomInViewport = textFieldTopInViewport + cursorRect.bottom

        val preferredMarginPx = with(density) { 24.dp.toPx() }
        val maxSafeMarginPx = ((viewportHeight - cursorRect.height) / 2f).coerceAtLeast(0f)
        val verticalMarginPx = preferredMarginPx.coerceAtMost(maxSafeMarginPx)

        val bottomOverflow = (cursorBottomInViewport + verticalMarginPx) - viewportHeight
        val topOverflow = cursorTopInViewport - verticalMarginPx

        val delta = when {
            bottomOverflow > 0f -> bottomOverflow
            topOverflow < 0f -> topOverflow
            else -> 0f
        }

        if (delta != 0f) {
            val targetScroll = (scrollState.value + delta).roundToInt().coerceIn(0, scrollState.maxValue)
            if (targetScroll != scrollState.value) {
                if (animate) {
                    scrollState.animateScrollTo(targetScroll)
                } else {
                    scrollState.scrollTo(targetScroll)
                }
            }
        }
    }

    LaunchedEffect(viewportHeightPx) {
        val shrank = previousViewportHeightPx > 0 && viewportHeightPx < previousViewportHeightPx
        previousViewportHeightPx = viewportHeightPx
        if (shrank && isContentFocused) {
            ensureCursorVisible(animate = false)
        }
    }

    LaunchedEffect(textFieldValue.selection, textLayoutResult, isContentFocused) {
        if (isContentFocused) {
            ensureCursorVisible(animate = true)
        }
    }

    // --- BACK NAVIGATION LOGIC ---
    val handleBackPress = {
        if (!hasContent) {
            // Note is completely empty, silently exit without prompting or saving
            onDiscard()
        } else if (isAutoSaveEnabled) {
            // Note has content and auto-save is enabled, proceed with auto-routing
            onNavigateBack(title, richTextState.text, currentFontName, tags, StyleSerializer.serialize(richTextState.spans))
        } else {
            // Note has content but auto-save is disabled, prompt user
            showDiscardDialog = true
        }
    }

    BackHandler {
        handleBackPress()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (noteToEdit == null) "New Note" else "Edit Note") },
                navigationIcon = {
                    IconButton(onClick = { handleBackPress() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
                    }
                },
                actions = {
                    if (canBold) {
                        IconButton(onClick = {
                            richTextState.toggleSelection(
                                start = textFieldValue.selection.min,
                                end = textFieldValue.selection.max,
                                toggleBold = true,
                                toggleItalic = false
                            )
                        }) {
                            val tint = if (richTextState.isTypingBold) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                            Text("B", modifier = Modifier.clearAndSetSemantics { contentDescription = if (richTextState.isTypingBold) "Disable Bold" else "Enable Bold" }, fontWeight = FontWeight.Bold, fontSize = MaterialTheme.typography.titleLarge.fontSize, color = tint)
                        }
                    }

                    if (canItalic) {
                        IconButton(onClick = {
                            richTextState.toggleSelection(
                                start = textFieldValue.selection.min,
                                end = textFieldValue.selection.max,
                                toggleBold = false,
                                toggleItalic = true
                            )
                        }) {
                            val tint = if (richTextState.isTypingItalic) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                            Text("I", modifier = Modifier.clearAndSetSemantics { contentDescription = if (richTextState.isTypingItalic) "Disable Italic" else "Enable Italic" }, fontStyle = FontStyle.Italic, fontSize = MaterialTheme.typography.titleLarge.fontSize, fontFamily = FontFamily.Serif, color = tint)
                        }
                    }

                    Box {
                        IconButton(onClick = { showFontMenu = true }) { Icon(Icons.Default.MoreVert, "Fonts") }
                        DropdownMenu(expanded = showFontMenu, onDismissRequest = { showFontMenu = false }) {
                            availableFonts.forEach { font ->
                                DropdownMenuItem(
                                    text = { Text(text = font, fontFamily = getFontFamily(font)) },
                                    onClick = {
                                        currentFontName = font
                                        showFontMenu = false
                                        if (!supportsBold(font)) richTextState.isTypingBold = false
                                        if (!supportsItalic(font)) richTextState.isTypingItalic = false
                                    }
                                )
                            }
                        }
                    }

                    IconButton(
                        onClick = {
                            onSave(title, richTextState.text, currentFontName, tags, StyleSerializer.serialize(richTextState.spans))
                        },
                        enabled = hasContent
                    ) {
                        Icon(Icons.Default.Check, "Save")
                    }
                }
            )
        }
    ) { padding ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding)
                .imePadding()
                .onGloballyPositioned { coords ->
                    viewportCoordinates = coords
                    viewportHeightPx = coords.size.height
                }
        ) {
            val minBodyHeight = (maxHeight - 160.dp).coerceAtLeast(200.dp)

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .padding(16.dp)
            ) {
                TextField(
                    value = title,
                    onValueChange = { title = it },
                    placeholder = { Text("Title", style = MaterialTheme.typography.headlineSmall) },
                    textStyle = MaterialTheme.typography.headlineSmall.copy(fontFamily = getFontFamily(currentFontName)),
                    modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = secureKeyboardOptions.copy(imeAction = ImeAction.Next),
                    colors = TextFieldDefaults.colors(focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent, focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent)
                )

                TextField(
                    value = tags,
                    onValueChange = { tags = it },
                    placeholder = { Text("Tags (comma separated)", style = MaterialTheme.typography.bodyMedium) },
                    textStyle = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = secureKeyboardOptions.copy(imeAction = ImeAction.Next),
                    colors = TextFieldDefaults.colors(focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent, focusedIndicatorColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.5f), unfocusedIndicatorColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.2f)),
                    singleLine = true
                )

                Spacer(modifier = Modifier.height(8.dp))

                BasicTextField(
                    value = textFieldValue,
                    onValueChange = { newValue ->
                        if (newValue.text != textFieldValue.text) {
                            val cursorIndex = newValue.selection.start
                            richTextState.onTextChange(newValue.text, cursorIndex)
                        }
                        textFieldValue = newValue
                    },
                    visualTransformation = remember(richTextState.spans, richTextState.text) {
                        val annotatedString = richTextState.getAnnotatedString()
                        VisualTransformation { _ -> TransformedText(annotatedString, OffsetMapping.Identity) }
                    },
                    keyboardOptions = secureKeyboardOptions,
                    textStyle = TextStyle(
                        fontFamily = getFontFamily(currentFontName),
                        fontSize = MaterialTheme.typography.bodyLarge.fontSize,
                        lineHeight = MaterialTheme.typography.bodyLarge.lineHeight,
                        color = MaterialTheme.colorScheme.onSurface
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    onTextLayout = { textLayoutResult = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = minBodyHeight)
                        .onFocusChanged { isContentFocused = it.isFocused },
                    decorationBox = { innerTextField ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp)
                        ) {
                            if (textFieldValue.text.isEmpty()) {
                                Text(
                                    text = "Start typing...",
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .onGloballyPositioned { textFieldCoordinates = it }
                            ) {
                                innerTextField()
                            }
                        }
                    }
                )
            }
        }

        if (showDiscardDialog) {
            AlertDialog(
                onDismissRequest = { showDiscardDialog = false },
                title = { Text("Unsaved Changes") },
                text = { Text("Auto-save is disabled. Do you want to save your changes before exiting?") },
                confirmButton = {
                    TextButton(onClick = {
                        showDiscardDialog = false
                        onSave(title, richTextState.text, currentFontName, tags, StyleSerializer.serialize(richTextState.spans))
                    }) { Text("Save") }
                },
                dismissButton = {
                    TextButton(onClick = {
                        showDiscardDialog = false
                        onDiscard()
                    }) { Text("Discard", color = MaterialTheme.colorScheme.error) }
                }
            )
        }
    }
}