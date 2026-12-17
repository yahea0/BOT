package com.yahea.bot.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RemoveRedEye
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import coil.compose.rememberAsyncImagePainter
import com.yahea.bot.data.AttachmentItem
import com.yahea.bot.data.BotEntity
import com.yahea.bot.data.ChatMessageEntity
import com.yahea.bot.data.GroundingSource
import com.yahea.bot.data.KeyStatus
import com.yahea.bot.data.ModelCapabilityResolver
import com.yahea.bot.data.ThinkingLevelOption
import com.yahea.bot.data.ThinkingSupportType
import com.yahea.bot.data.ToolExecutionLog
import com.yahea.bot.ui.MainViewModel
import com.yahea.bot.ui.theme.GlassContainer
import com.yahea.bot.ui.theme.GlassPrimaryButton
import com.yahea.bot.ui.theme.GlassSecondaryButton
import com.yahea.bot.ui.theme.MonoColors
import com.yahea.bot.ui.theme.MonolithGlassBackground
import com.yahea.bot.utils.FileUtils
import kotlinx.serialization.json.Json
import java.io.File

private val uiJson = Json { ignoreUnknownKeys = true }

@Composable
fun ChatScreen(viewModel: MainViewModel) {
    val context = LocalContext.current
    val bots by viewModel.bots.collectAsState()
    val activeBot by viewModel.activeBot.collectAsState()
    val messages by viewModel.messages.collectAsState()
    val apiKeys by viewModel.apiKeys.collectAsState()
    val models by viewModel.models.collectAsState()
    val agentState by viewModel.agentState.collectAsState()
    val isListening by viewModel.isListening.collectAsState()
    val partialTranscript by viewModel.partialTranscript.collectAsState()
    val isSpeaking by viewModel.isSpeaking.collectAsState()
    val isHudRunning by viewModel.isHudRunning.collectAsState()
    val pendingAttachments by viewModel.pendingAttachments.collectAsState()
    val accessibilityEnabled by viewModel.accessibilityEnabled.collectAsState()
    val overlayEnabled by viewModel.overlayEnabled.collectAsState()
    val batteryIgnored by viewModel.batteryOptimizationIgnored.collectAsState()
    val googleLoggedIn by viewModel.googleAccountLoggedIn.collectAsState()
    val toastMsg by viewModel.toastMessage.collectAsState()

    var inputText by remember { mutableStateOf("") }
    var showAttachMenu by remember { mutableStateOf(false) }
    var showKeysModelsSheet by remember { mutableStateOf(false) }
    var showBotsSheet by remember { mutableStateOf(false) }
    var showBotEditorDialog by remember { mutableStateOf<BotEntity?>(null) }
    var showNewBotDialog by remember { mutableStateOf(false) }
    var showPermissionsSheet by remember { mutableStateOf(false) }
    var showGoogleLoginDialog by remember { mutableStateOf(false) }
    var showTerminalWorkspaceDialog by remember { mutableStateOf(false) }
    var previewImageAttachment by remember { mutableStateOf<AttachmentItem?>(null) }
    var confirmDeleteMessage by remember { mutableStateOf<ChatMessageEntity?>(null) }
    var htmlPreviewData by remember { mutableStateOf<Pair<String, String>?>(null) }
    var fullCodeData by remember { mutableStateOf<Triple<String, String, String>?>(null) }

    val snackbarHostState = remember { SnackbarHostState() }
    val listState = rememberLazyListState()

    var pendingCameraFile by remember { mutableStateOf<File?>(null) }

    val imagePickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        uris.forEach { viewModel.addAttachmentFromUri(it) }
    }

    val filePickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        uris.forEach { viewModel.addAttachmentFromUri(it) }
    }

    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { success ->
        val file = pendingCameraFile
        if (success && file != null) {
            viewModel.addCameraCapturedFile(file)
        }
        pendingCameraFile = null
    }

    LaunchedEffect(toastMsg) {
        val m = toastMsg ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(m)
        viewModel.clearToast()
    }

    LaunchedEffect(messages.size, agentState.isRunning, agentState.liveAnswerText.length) {
        val total = messages.size + if (agentState.isRunning) 1 else 0
        if (total > 0) {
            listState.animateScrollToItem((total - 1).coerceAtLeast(0))
        }
    }

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        MonolithGlassBackground(modifier = Modifier.fillMaxSize()) {
            Scaffold(
                containerColor = Color.Transparent,
                snackbarHost = {
                    SnackbarHost(snackbarHostState) { data ->
                        Snackbar(
                            containerColor = Color(0xEB151515),
                            contentColor = MonoColors.PureWhite,
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.padding(12.dp)
                        ) {
                            Text(data.visuals.message, fontSize = 13.sp)
                        }
                    }
                }
            ) { _ ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .imePadding()
                ) {
                    TopGlassBar(
                        activeBot = activeBot,
                        activeKeysCount = apiKeys.count { it.status == KeyStatus.ACTIVE.name },
                        totalKeysCount = apiKeys.size,
                        accessibilityEnabled = accessibilityEnabled,
                        isHudRunning = isHudRunning,
                        onOpenBots = { showBotsSheet = true },
                        onOpenBotSettings = { activeBot?.let { showBotEditorDialog = it } },
                        onOpenKeysModels = { showKeysModelsSheet = true },
                        onToggleHud = { viewModel.toggleFloatingHud() },
                        onOpenPermissions = {
                            viewModel.refreshPermissionsState()
                            showPermissionsSheet = true
                        }
                    )

                    LiveStatusStrip(
                        activeBot = activeBot,
                        agentIsRunning = agentState.isRunning,
                        statusText = agentState.statusText,
                        isListening = isListening,
                        partialTranscript = partialTranscript,
                        isSpeaking = isSpeaking,
                        accessibilityEnabled = accessibilityEnabled,
                        googleLoggedIn = googleLoggedIn,
                        onToggleLiveVision = { viewModel.toggleLiveVision() },
                        onCaptureScreenPrompt = {
                            viewModel.sendMessage(
                                text = inputText.ifBlank { "انظر إلى الشاشة الحالية واشرح لي أو تصرف بما تراه مناسباً." },
                                attachScreen = true
                            )
                            inputText = ""
                        },
                        onOpenTerminal = {
                            viewModel.refreshWorkspaceFiles()
                            viewModel.inspectToolchain()
                            showTerminalWorkspaceDialog = true
                        },
                        onOpenGoogleLogin = { showGoogleLoginDialog = true },
                        onStop = { viewModel.stopAgentOrSpeech() },
                        onOpenPermissions = {
                            viewModel.refreshPermissionsState()
                            showPermissionsSheet = true
                        }
                    )

                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        if (messages.isEmpty() && !agentState.isRunning) {
                            EmptyGlassWelcome(
                                bot = activeBot,
                                hasKeys = apiKeys.isNotEmpty(),
                                onQuickPrompt = { prompt, withScreen ->
                                    viewModel.sendMessage(prompt, attachScreen = withScreen)
                                },
                                onOpenKeys = { showKeysModelsSheet = true }
                            )
                        } else {
                            LazyColumn(
                                state = listState,
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                items(messages, key = { it.id }) { msg ->
                                    MessageGlassBubble(
                                        message = msg,
                                        uploadingAttachmentIds = agentState.uploadingAttachmentIds,
                                        onCopy = { viewModel.copyMessage(msg) },
                                        onRetry = { viewModel.retryMessage(msg) },
                                        onRequestDelete = { confirmDeleteMessage = msg },
                                        onSpeak = { viewModel.speakMessage(msg.text) },
                                        onImageClick = { previewImageAttachment = it },
                                        onCopyCode = { code ->
                                            FileUtils.copyToClipboard(context, "Code", code)
                                            viewModel.showToast("تم نسخ الكود.")
                                        },
                                        onPreviewHtml = { html, title ->
                                            htmlPreviewData = title to html
                                        },
                                        onViewFullCode = { title, code ->
                                            val lang = if (title.contains("HTML", true)) "html" else "txt"
                                            fullCodeData = Triple(title, lang, code)
                                        },
                                        onSaveCodeAsFile = { lang, code ->
                                            viewModel.exportCodeBlockAsFile(lang, code)
                                        },
                                        onSaveAttachment = { att ->
                                            val saved = FileUtils.saveToDeviceDownloadsOrGallery(
                                                context,
                                                att.localPath,
                                                att.displayName,
                                                att.mimeType
                                            )
                                            viewModel.showToast(
                                                if (saved) "تم حفظ ${att.displayName} على الهاتف"
                                                else "تعذر الحفظ على وحدة التخزين"
                                            )
                                        },
                                        onOpenAttachment = { att ->
                                            FileUtils.openOrShareFile(context, att.localPath, att.mimeType, false)
                                        },
                                        onShareAttachment = { att ->
                                            FileUtils.openOrShareFile(context, att.localPath, att.mimeType, true)
                                        },
                                        onOpenUrl = { url ->
                                            runCatching {
                                                context.startActivity(
                                                    Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                )
                                            }
                                        }
                                    )
                                }

                                if (agentState.isRunning) {
                                    item(key = "live-streaming-preview") {
                                        LiveStreamingBubble(
                                            statusText = agentState.statusText,
                                            liveThoughts = agentState.liveThoughtsText,
                                            liveAnswer = agentState.liveAnswerText,
                                            liveTools = agentState.liveToolLogs,
                                            elapsedSeconds = agentState.elapsedSeconds,
                                            onOpenUrl = { url ->
                                                runCatching {
                                                    context.startActivity(
                                                        Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                    )
                                                }
                                            },
                                            onCopyCode = { code ->
                                                FileUtils.copyToClipboard(context, "Code", code)
                                                viewModel.showToast("تم نسخ الكود.")
                                            },
                                            onPreviewHtml = { html, title -> htmlPreviewData = title to html },
                                            onViewFullCode = { title, code -> fullCodeData = Triple(title, "txt", code) },
                                            onSaveCodeAsFile = { lang, code -> viewModel.exportCodeBlockAsFile(lang, code) },
                                            onStop = { viewModel.stopAgentOrSpeech() }
                                        )
                                    }
                                }
                            }
                        }
                    }

                    AnimatedVisibility(visible = !agentState.isRunning && agentState.canResume) {
                        GlassContainer(
                            shape = RoundedCornerShape(18.dp),
                            brightVariant = true,
                            padding = 12.dp,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "توقفت المهمة مؤقتاً",
                                        color = MonoColors.PureWhite,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 13.sp
                                    )
                                    Text(
                                        text = agentState.resumeErrorMessage?.take(140)
                                            ?: "اضغط لاستكمال العمل من حيث انقطع تماماً دون إعادة.",
                                        color = MonoColors.WhiteSecondary,
                                        fontSize = 11.sp,
                                        softWrap = true
                                    )
                                }
                                GlassPrimaryButton(
                                    onClick = { viewModel.resumeInterruptedTask() }
                                ) {
                                    Icon(Icons.Default.PlayArrow, null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("استكمال العمل", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }

                    AnimatedVisibility(visible = pendingAttachments.isNotEmpty()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = 12.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            pendingAttachments.forEach { att ->
                                GlassContainer(
                                    shape = RoundedCornerShape(14.dp),
                                    brightVariant = true,
                                    padding = 8.dp
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Box(
                                            modifier = Modifier.size(36.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            if (att.isPreparing) {
                                                CircularProgressIndicator(
                                                    modifier = Modifier.size(22.dp),
                                                    strokeWidth = 2.dp,
                                                    color = MonoColors.PureWhite
                                                )
                                            } else if (att.isImage && att.localPath.isNotBlank()) {
                                                Image(
                                                    painter = rememberAsyncImagePainter(File(att.localPath)),
                                                    contentDescription = null,
                                                    modifier = Modifier
                                                        .fillMaxSize()
                                                        .clip(RoundedCornerShape(8.dp)),
                                                    contentScale = ContentScale.Crop
                                                )
                                            } else {
                                                Icon(
                                                    Icons.Default.InsertDriveFile,
                                                    contentDescription = null,
                                                    tint = MonoColors.PureWhite,
                                                    modifier = Modifier.size(24.dp)
                                                )
                                            }
                                        }
                                        Spacer(Modifier.width(8.dp))
                                        Column(modifier = Modifier.widthIn(max = 130.dp)) {
                                            Text(
                                                text = att.displayName,
                                                color = MonoColors.PureWhite,
                                                fontSize = 11.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                if (att.isPreparing) {
                                                    Text("جاري التحميل...", color = MonoColors.WhiteSecondary, fontSize = 9.sp)
                                                } else {
                                                    Icon(Icons.Default.CheckCircle, null, tint = MonoColors.PureWhite, modifier = Modifier.size(11.dp))
                                                    Spacer(Modifier.width(3.dp))
                                                    Text(
                                                        "جاهز • ${FileUtils.formatFileSize(att.sizeBytes)}",
                                                        color = MonoColors.WhiteSecondary,
                                                        fontSize = 9.sp
                                                    )
                                                }
                                            }
                                        }
                                        Spacer(Modifier.width(6.dp))
                                        Icon(
                                            Icons.Default.Close,
                                            contentDescription = "إزالة",
                                            tint = MonoColors.WhiteSecondary,
                                            modifier = Modifier
                                                .size(18.dp)
                                                .clickable { viewModel.removePendingAttachment(att.id) }
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        GlassContainer(
                            shape = RoundedCornerShape(26.dp),
                            brightVariant = false,
                            padding = 8.dp,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                verticalAlignment = Alignment.Bottom,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Box {
                                    IconButton(
                                        onClick = { showAttachMenu = true },
                                        modifier = Modifier
                                            .size(40.dp)
                                            .clip(CircleShape)
                                            .background(MonoColors.GlassFrostMid)
                                    ) {
                                        Icon(Icons.Default.Add, contentDescription = "إرفاق", tint = MonoColors.PureWhite)
                                    }

                                    DropdownMenu(
                                        expanded = showAttachMenu,
                                        onDismissRequest = { showAttachMenu = false },
                                        modifier = Modifier.background(Color(0xFF121212))
                                    ) {
                                        DropdownMenuItem(
                                            text = { Text("إرسال صورة من المعرض", color = MonoColors.PureWhite) },
                                            leadingIcon = { Icon(Icons.Default.Image, null, tint = MonoColors.PureWhite) },
                                            onClick = {
                                                showAttachMenu = false
                                                imagePickerLauncher.launch("image/*")
                                            }
                                        )
                                        DropdownMenuItem(
                                            text = { Text("التقاط صورة بالكاميرا", color = MonoColors.PureWhite) },
                                            leadingIcon = { Icon(Icons.Default.CameraAlt, null, tint = MonoColors.PureWhite) },
                                            onClick = {
                                                showAttachMenu = false
                                                val (file, uri) = FileUtils.createCameraTempFileAndUri(context)
                                                pendingCameraFile = file
                                                cameraLauncher.launch(uri)
                                            }
                                        )
                                        DropdownMenuItem(
                                            text = { Text("إرسال ملف (PDF / DOCX / XLSX / HTML / أي ملف)", color = MonoColors.PureWhite) },
                                            leadingIcon = { Icon(Icons.Default.AttachFile, null, tint = MonoColors.PureWhite) },
                                            onClick = {
                                                showAttachMenu = false
                                                filePickerLauncher.launch(arrayOf("*/*"))
                                            }
                                        )
                                    }
                                }

                                Spacer(Modifier.width(8.dp))

                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 40.dp, max = 165.dp)
                                        .verticalScroll(rememberScrollState())
                                        .padding(vertical = 8.dp),
                                    contentAlignment = Alignment.CenterStart
                                ) {
                                    if (inputText.isEmpty()) {
                                        Text(
                                            text = if (isListening) "أتحدث الآن..." else "تحدّث أو اكتب أمراً أو رسالة طويلة...",
                                            color = MonoColors.WhiteMuted,
                                            fontSize = 14.sp
                                        )
                                    }
                                    BasicTextField(
                                        value = inputText,
                                        onValueChange = { inputText = it },
                                        textStyle = TextStyle(
                                            color = MonoColors.PureWhite,
                                            fontSize = 14.sp
                                        ),
                                        cursorBrush = SolidColor(MonoColors.PureWhite),
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }

                                Spacer(Modifier.width(6.dp))

                                IconButton(
                                    onClick = { viewModel.toggleDirectVoiceTalk() },
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (isListening) MonoColors.PureWhite else MonoColors.GlassFrostMid
                                        )
                                ) {
                                    Icon(
                                        imageVector = if (isListening) Icons.Default.GraphicEq else Icons.Default.Mic,
                                        contentDescription = "تحدث مباشر",
                                        tint = if (isListening) MonoColors.PureBlack else MonoColors.PureWhite
                                    )
                                }

                                Spacer(Modifier.width(6.dp))

                                val canSend = inputText.isNotBlank() || pendingAttachments.isNotEmpty()
                                IconButton(
                                    onClick = {
                                        if (agentState.isRunning) {
                                            viewModel.stopAgentOrSpeech()
                                        } else if (canSend) {
                                            viewModel.sendMessage(inputText)
                                            inputText = ""
                                        }
                                    },
                                    enabled = agentState.isRunning || canSend,
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (agentState.isRunning || canSend) MonoColors.PureWhite
                                            else Color(0x28FFFFFF)
                                        )
                                ) {
                                    Icon(
                                        imageVector = if (agentState.isRunning) Icons.Default.Stop else Icons.Default.ArrowUpward,
                                        contentDescription = if (agentState.isRunning) "إيقاف" else "إرسال",
                                        tint = if (agentState.isRunning || canSend) MonoColors.PureBlack else MonoColors.WhiteMuted
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (showKeysModelsSheet) {
                KeysAndModelsSheet(
                    viewModel = viewModel,
                    onOpenGoogleLogin = { showGoogleLoginDialog = true },
                    onDismiss = { showKeysModelsSheet = false }
                )
            }

            if (showBotsSheet) {
                BotsManagerSheet(
                    bots = bots,
                    activeBotId = activeBot?.id,
                    models = models,
                    onSelectBot = {
                        viewModel.selectBot(it)
                        showBotsSheet = false
                    },
                    onCreateNew = {
                        showBotsSheet = false
                        showNewBotDialog = true
                    },
                    onEditBot = { bot ->
                        showBotsSheet = false
                        showBotEditorDialog = bot
                    },
                    onDeleteBot = { viewModel.deleteBot(it) },
                    onClearHistory = { viewModel.clearBotChatHistory() },
                    onDismiss = { showBotsSheet = false }
                )
            }

            if (showNewBotDialog || showBotEditorDialog != null) {
                BotEditorDialog(
                    existingBot = showBotEditorDialog,
                    availableModels = models,
                    onSave = { name, desc, prompt, modelId, tLevel, tBudget, incThoughts, temp, ctxLimit, web, phone, coding, live, voice ->
                        viewModel.saveBot(
                            existingId = showBotEditorDialog?.id,
                            name = name,
                            description = desc,
                            systemPrompt = prompt,
                            modelId = modelId,
                            thinkingLevel = tLevel,
                            thinkingBudget = tBudget,
                            includeThoughts = incThoughts,
                            temperature = temp,
                            contextTokenLimit = ctxLimit,
                            webSearchEnabled = web,
                            phoneControlEnabled = phone,
                            codingToolsEnabled = coding,
                            liveVisionEnabled = live,
                            voiceRepliesEnabled = voice
                        )
                        showNewBotDialog = false
                        showBotEditorDialog = null
                    },
                    onDismiss = {
                        showNewBotDialog = false
                        showBotEditorDialog = null
                    }
                )
            }

            if (showPermissionsSheet) {
                PermissionsSetupSheet(
                    accessibilityEnabled = accessibilityEnabled,
                    overlayEnabled = overlayEnabled,
                    batteryIgnored = batteryIgnored,
                    isHudRunning = isHudRunning,
                    onToggleHud = { viewModel.toggleFloatingHud() },
                    onRefresh = { viewModel.refreshPermissionsState() },
                    onDismiss = { showPermissionsSheet = false }
                )
            }

            if (showGoogleLoginDialog) {
                GoogleAccountLoginDialog(
                    onDone = {
                        viewModel.refreshGoogleAccountSession()
                        showGoogleLoginDialog = false
                        viewModel.showToast("تم حفظ جلسة حساب جوجل للبحث العالمي بنجاح.")
                    },
                    onDismiss = { showGoogleLoginDialog = false }
                )
            }

            if (showTerminalWorkspaceDialog) {
                WorkspaceTerminalDialog(
                    viewModel = viewModel,
                    onPreviewHtml = { title, html -> htmlPreviewData = title to html },
                    onViewCode = { title, code -> fullCodeData = Triple(title, "txt", code) },
                    onDismiss = { showTerminalWorkspaceDialog = false }
                )
            }

            previewImageAttachment?.let { att ->
                ImageLightboxDialog(
                    attachment = att,
                    onSave = {
                        val saved = FileUtils.saveToDeviceDownloadsOrGallery(
                            context,
                            att.localPath,
                            att.displayName,
                            att.mimeType
                        )
                        viewModel.showToast(if (saved) "تم الحفظ في المعرض" else "فشل الحفظ")
                    },
                    onShare = { FileUtils.openOrShareFile(context, att.localPath, att.mimeType, true) },
                    onDismiss = { previewImageAttachment = null }
                )
            }

            confirmDeleteMessage?.let { msgToDelete ->
                DeleteConfirmDialog(
                    onConfirm = {
                        viewModel.deleteMessage(msgToDelete.id)
                        confirmDeleteMessage = null
                    },
                    onDismiss = { confirmDeleteMessage = null }
                )
            }

            htmlPreviewData?.let { (title, html) ->
                HtmlPreviewDialog(
                    htmlContent = html,
                    title = title,
                    onOpenFullCode = {
                        htmlPreviewData = null
                        fullCodeData = Triple("كود $title كاملاً", "html", html)
                    },
                    onDismiss = { htmlPreviewData = null }
                )
            }

            fullCodeData?.let { (title, lang, code) ->
                FullCodeDialog(
                    title = title,
                    code = code,
                    onCopy = {
                        FileUtils.copyToClipboard(context, title, code)
                        viewModel.showToast("تم نسخ الكود كاملاً.")
                    },
                    onSaveAsFile = {
                        viewModel.exportCodeBlockAsFile(lang, code)
                    },
                    onDismiss = { fullCodeData = null }
                )
            }
        }
    }
}

@Composable
private fun DeleteConfirmDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        GlassContainer(
            shape = RoundedCornerShape(22.dp),
            brightVariant = true,
            padding = 18.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("تأكيد حذف الرسالة", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Text(
                    "هل أنت متأكد أنك تريد حذف هذه الرسالة من سجل المحادثة نهائياً؟",
                    color = MonoColors.WhiteSecondary,
                    fontSize = 13.sp
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    GlassSecondaryButton(onClick = onDismiss, modifier = Modifier.weight(1f)) {
                        Text("إلغاء", fontSize = 12.sp)
                    }
                    GlassPrimaryButton(onClick = onConfirm, modifier = Modifier.weight(1f)) {
                        Text("نعم، حذف", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveStreamingBubble(
    statusText: String,
    liveThoughts: String,
    liveAnswer: String,
    liveTools: List<ToolExecutionLog>,
    elapsedSeconds: Long = 0L,
    onOpenUrl: (String) -> Unit,
    onCopyCode: (String) -> Unit,
    onPreviewHtml: (String, String) -> Unit,
    onViewFullCode: (String, String) -> Unit,
    onSaveCodeAsFile: (String, String) -> Unit,
    onStop: () -> Unit
) {
    val infiniteTransition = rememberInfiniteTransition(label = "ai_studio_pulse")
    val pulseScale by infiniteTransition.animateFloat(
        initialValue = 0.78f,
        targetValue = 1.22f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 850, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse_scale"
    )
    val shimmerAlpha by infiniteTransition.animateFloat(
        initialValue = 0.45f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "shimmer_alpha"
    )
    val dot1 by infiniteTransition.animateFloat(
        initialValue = 0.25f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(600), RepeatMode.Reverse), label = "d1"
    )
    val dot2 by infiniteTransition.animateFloat(
        initialValue = 1f, targetValue = 0.25f,
        animationSpec = infiniteRepeatable(tween(600), RepeatMode.Reverse), label = "d2"
    )

    val mins = elapsedSeconds / 60L
    val secs = elapsedSeconds % 60L
    val timerLabel = if (mins > 0) "${mins}د ${secs}ث" else "${secs}ث"

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Start
    ) {
        GlassContainer(
            shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 6.dp, bottomEnd = 20.dp),
            brightVariant = false,
            padding = 12.dp,
            modifier = Modifier.fillMaxWidth(0.95f)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    verticalAlignment = Alignment.Top,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Box(
                        modifier = Modifier
                            .padding(top = 3.dp)
                            .size(14.dp)
                            .scale(pulseScale)
                            .alpha(shimmerAlpha)
                            .clip(CircleShape)
                            .background(MonoColors.PureWhite)
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = statusText,
                            color = MonoColors.PureWhite,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            lineHeight = 17.sp,
                            softWrap = true,
                            modifier = Modifier.alpha(shimmerAlpha)
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.padding(top = 2.dp)
                        ) {
                            Box(Modifier.size(4.dp).alpha(dot1).clip(CircleShape).background(MonoColors.WhiteSecondary))
                            Box(Modifier.size(4.dp).alpha(dot2).clip(CircleShape).background(MonoColors.WhiteSecondary))
                            Box(Modifier.size(4.dp).alpha(dot1).clip(CircleShape).background(MonoColors.WhiteSecondary))
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = "الوقت المنقضي: $timerLabel",
                                color = MonoColors.WhiteMuted,
                                fontSize = 10.sp
                            )
                        }
                    }
                    Spacer(Modifier.width(6.dp))
                    Surface(
                        color = MonoColors.GlassFrostMid,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.clickable { onStop() }
                    ) {
                        Text(
                            "إيقاف",
                            color = MonoColors.PureWhite,
                            fontSize = 10.sp,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }

                if (liveThoughts.isNotBlank()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0x88141414))
                            .border(1.dp, MonoColors.BorderHairline, RoundedCornerShape(12.dp))
                            .padding(8.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Default.Psychology,
                                null,
                                tint = MonoColors.PureWhite,
                                modifier = Modifier
                                    .size(15.dp)
                                    .alpha(shimmerAlpha)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                "جاري التفكير (بث حي)...",
                                color = MonoColors.PureWhite,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.alpha(shimmerAlpha)
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = liveThoughts,
                            color = MonoColors.WhiteSecondary,
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            softWrap = true
                        )
                    }
                }

                if (liveTools.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0x66121212))
                            .border(1.dp, MonoColors.BorderHairline, RoundedCornerShape(12.dp))
                            .padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.PhoneAndroid, null, tint = MonoColors.PureWhite, modifier = Modifier.size(13.dp))
                            Spacer(Modifier.width(5.dp))
                            Text(
                                "الخطوات المنفذة (${liveTools.size}):",
                                color = MonoColors.PureWhite,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        liveTools.takeLast(14).forEachIndexed { idx, log ->
                            val realNum = (liveTools.size - minOf(liveTools.size, 14)) + idx + 1
                            Text(
                                text = "$realNum. ${if (log.success) "✓" else "✕"} ${log.summary}",
                                color = MonoColors.WhiteSecondary,
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                                softWrap = true
                            )
                        }
                    }
                }

                if (liveAnswer.isNotBlank()) {
                    RichMessageContent(
                        rawText = liveAnswer,
                        onOpenUrl = onOpenUrl,
                        onCopyCode = onCopyCode,
                        onPreviewHtml = onPreviewHtml,
                        onViewFullCode = onViewFullCode,
                        onSaveCodeAsFile = onSaveCodeAsFile
                    )
                }
            }
        }
    }
}

@Composable
private fun TopGlassBar(
    activeBot: BotEntity?,
    activeKeysCount: Int,
    totalKeysCount: Int,
    accessibilityEnabled: Boolean,
    isHudRunning: Boolean,
    onOpenBots: () -> Unit,
    onOpenBotSettings: () -> Unit,
    onOpenKeysModels: () -> Unit,
    onToggleHud: () -> Unit,
    onOpenPermissions: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        GlassContainer(
            shape = RoundedCornerShape(18.dp),
            brightVariant = true,
            padding = 9.dp,
            onClick = onOpenBots,
            modifier = Modifier.weight(1f)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(MonoColors.PureWhite),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Default.SmartToy,
                        contentDescription = null,
                        tint = MonoColors.PureBlack,
                        modifier = Modifier.size(17.dp)
                    )
                }
                Spacer(Modifier.width(7.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = activeBot?.name ?: "Monolith BOT",
                        color = MonoColors.PureWhite,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val spec = activeBot?.let {
                        ModelCapabilityResolver.resolveThinkingSpec(it.modelId, null)
                    }
                    val thinkingTag = when (spec?.type) {
                        ThinkingSupportType.LEVEL -> " • ${ThinkingLevelOption.fromApi(activeBot?.thinkingLevel).apiValue}"
                        ThinkingSupportType.BUDGET -> " • ذكاء ${activeBot?.thinkingBudget ?: -1}"
                        else -> ""
                    }
                    Text(
                        text = "${activeBot?.modelId ?: "gemini-3.8-flash"}$thinkingTag",
                        color = MonoColors.WhiteSecondary,
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Icon(Icons.Default.ExpandMore, contentDescription = null, tint = MonoColors.WhiteSecondary, modifier = Modifier.size(16.dp))
            }
        }

        GlassContainer(
            shape = CircleShape,
            padding = 9.dp,
            onClick = onOpenBotSettings
        ) {
            Icon(Icons.Default.Tune, contentDescription = "ذكاء النموذج", tint = MonoColors.PureWhite, modifier = Modifier.size(19.dp))
        }

        GlassContainer(
            shape = RoundedCornerShape(14.dp),
            brightVariant = totalKeysCount == 0,
            padding = 9.dp,
            onClick = onOpenKeysModels
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Key, contentDescription = "المفاتيح", tint = MonoColors.PureWhite, modifier = Modifier.size(17.dp))
                Spacer(Modifier.width(4.dp))
                Text(
                    text = "$activeKeysCount/$totalKeysCount",
                    color = MonoColors.PureWhite,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        GlassContainer(
            shape = CircleShape,
            brightVariant = isHudRunning,
            padding = 9.dp,
            onClick = onToggleHud
        ) {
            Icon(Icons.Default.Layers, contentDescription = "نافذة عائمة", tint = MonoColors.PureWhite, modifier = Modifier.size(19.dp))
        }

        GlassContainer(
            shape = CircleShape,
            brightVariant = accessibilityEnabled,
            padding = 9.dp,
            onClick = onOpenPermissions
        ) {
            Icon(
                if (accessibilityEnabled) Icons.Default.PhoneAndroid else Icons.Default.Settings,
                contentDescription = "الصلاحيات",
                tint = MonoColors.PureWhite,
                modifier = Modifier.size(19.dp)
            )
        }
    }
}

@Composable
private fun LiveStatusStrip(
    activeBot: BotEntity?,
    agentIsRunning: Boolean,
    statusText: String,
    isListening: Boolean,
    partialTranscript: String,
    isSpeaking: Boolean,
    accessibilityEnabled: Boolean,
    googleLoggedIn: Boolean,
    onToggleLiveVision: () -> Unit,
    onCaptureScreenPrompt: () -> Unit,
    onOpenTerminal: () -> Unit,
    onOpenGoogleLogin: () -> Unit,
    onStop: () -> Unit,
    onOpenPermissions: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val isLive = activeBot?.liveVisionEnabled == true

        GlassContainer(
            shape = RoundedCornerShape(14.dp),
            brightVariant = isLive,
            padding = 7.dp,
            onClick = onToggleLiveVision
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.RemoveRedEye, null, tint = MonoColors.PureWhite, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(5.dp))
                Text(
                    text = if (isLive) "رؤية لحظية: نشطة" else "رؤية لحظية",
                    color = MonoColors.PureWhite,
                    fontSize = 11.sp,
                    fontWeight = if (isLive) FontWeight.Bold else FontWeight.Normal
                )
            }
        }

        GlassContainer(
            shape = RoundedCornerShape(14.dp),
            padding = 7.dp,
            onClick = onCaptureScreenPrompt
        ) {
            Text("تحليل الشاشة الآن", color = MonoColors.PureWhite, fontSize = 11.sp)
        }

        GlassContainer(
            shape = RoundedCornerShape(14.dp),
            padding = 7.dp,
            onClick = onOpenTerminal
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Terminal, null, tint = MonoColors.PureWhite, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
                Text("الترسانة والذاكرة", color = MonoColors.PureWhite, fontSize = 11.sp)
            }
        }

        GlassContainer(
            shape = RoundedCornerShape(14.dp),
            brightVariant = googleLoggedIn,
            padding = 7.dp,
            onClick = onOpenGoogleLogin
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Public, null, tint = MonoColors.PureWhite, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
                Text(
                    if (googleLoggedIn) "بحث Google: بحسابك ✓" else "ربط حساب Google",
                    color = MonoColors.PureWhite,
                    fontSize = 11.sp
                )
            }
        }

        if (!accessibilityEnabled) {
            GlassContainer(
                shape = RoundedCornerShape(14.dp),
                brightVariant = true,
                padding = 7.dp,
                onClick = onOpenPermissions
            ) {
                Text("تفعيل التحكم بالهاتف ↗", color = MonoColors.PureWhite, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            }
        }

        if (agentIsRunning || isListening || isSpeaking) {
            GlassContainer(
                shape = RoundedCornerShape(14.dp),
                brightVariant = true,
                padding = 7.dp,
                onClick = onStop
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (agentIsRunning) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(13.dp),
                            strokeWidth = 2.dp,
                            color = MonoColors.PureWhite
                        )
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(
                        text = when {
                            isListening && partialTranscript.isNotBlank() -> "يسمع: $partialTranscript"
                            isListening -> "يستمع لصوتك..."
                            isSpeaking -> "يتحدث الآن (اضغط للإيقاف)"
                            else -> "$statusText • إيقاف"
                        },
                        color = MonoColors.PureWhite,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        maxLines = 2,
                        softWrap = true,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.widthIn(max = 260.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyGlassWelcome(
    bot: BotEntity?,
    hasKeys: Boolean,
    onQuickPrompt: (String, Boolean) -> Unit,
    onOpenKeys: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        GlassContainer(
            shape = CircleShape,
            brightVariant = true,
            padding = 22.dp
        ) {
            Icon(
                Icons.Default.SmartToy,
                contentDescription = null,
                tint = MonoColors.PureWhite,
                modifier = Modifier.size(44.dp)
            )
        }
        Spacer(Modifier.height(16.dp))
        Text(
            text = bot?.name ?: "Monolith BOT",
            color = MonoColors.PureWhite,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = bot?.description?.ifBlank { null }
                ?: "ترسانة ذكاء اصطناعي متكاملة: Python 3، مختبر WebView، TypeScript، SQLite، ذاكرة دائمة، بحث عالمي، والتحكم بالهاتف.",
            color = MonoColors.WhiteSecondary,
            fontSize = 13.sp
        )
        Spacer(Modifier.height(18.dp))

        if (!hasKeys) {
            GlassContainer(
                shape = RoundedCornerShape(18.dp),
                brightVariant = true,
                padding = 14.dp,
                onClick = onOpenKeys,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Key, null, tint = MonoColors.PureWhite)
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text("ابدأ بإضافة مفاتيح Gemini", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        Text("يدعم لصق أكثر من 100 مفتاح دفعة واحدة مع تدوير ذكي تلقائي.", color = MonoColors.WhiteSecondary, fontSize = 12.sp)
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
        }

        val suggestions = listOf(
            "افحص جاهزية أدوات التطوير في بيئتي وأعطني التقرير" to false,
            "صمم لي لعبة HTML5 تفاعلية في workspace واختبرها عبر WebView وأرسلها لي" to false,
            "شغّل تحليلاً رياضياً بـ Python مع رسم بياني بـ Matplotlib وافحصه" to false,
            "انظر للشاشة الآن وأخبرني ماذا يظهر عليها" to true
        )
        suggestions.forEach { (prompt, withScreen) ->
            GlassContainer(
                shape = RoundedCornerShape(16.dp),
                padding = 12.dp,
                onClick = { onQuickPrompt(prompt, withScreen) },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
            ) {
                Text(prompt, color = MonoColors.PureWhite, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun MessageGlassBubble(
    message: ChatMessageEntity,
    uploadingAttachmentIds: Map<String, String>,
    onCopy: () -> Unit,
    onRetry: () -> Unit,
    onRequestDelete: () -> Unit,
    onSpeak: () -> Unit,
    onImageClick: (AttachmentItem) -> Unit,
    onCopyCode: (String) -> Unit,
    onPreviewHtml: (String, String) -> Unit,
    onViewFullCode: (String, String) -> Unit,
    onSaveCodeAsFile: (String, String) -> Unit,
    onSaveAttachment: (AttachmentItem) -> Unit,
    onOpenAttachment: (AttachmentItem) -> Unit,
    onShareAttachment: (AttachmentItem) -> Unit,
    onOpenUrl: (String) -> Unit
) {
    val isUser = message.role == "user"
    var showThoughts by remember { mutableStateOf(false) }
    var showTools by remember { mutableStateOf(false) }

    val attachments = remember(message.attachmentsJson) {
        runCatching { uiJson.decodeFromString<List<AttachmentItem>>(message.attachmentsJson) }.getOrDefault(emptyList())
    }
    val sources = remember(message.groundingSourcesJson) {
        runCatching { uiJson.decodeFromString<List<GroundingSource>>(message.groundingSourcesJson) }.getOrDefault(emptyList())
    }
    val toolLogs = remember(message.toolLogsJson) {
        runCatching { uiJson.decodeFromString<List<ToolExecutionLog>>(message.toolLogsJson) }.getOrDefault(emptyList())
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
    ) {
        GlassContainer(
            shape = RoundedCornerShape(
                topStart = 20.dp,
                topEnd = 20.dp,
                bottomStart = if (isUser) 20.dp else 6.dp,
                bottomEnd = if (isUser) 6.dp else 20.dp
            ),
            brightVariant = isUser,
            padding = 12.dp,
            modifier = Modifier.widthIn(max = 345.dp)
        ) {
            Column {
                if (!isUser && !message.thoughtsText.isNullOrBlank()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(MonoColors.GlassFrostSubtle)
                            .clickable { showThoughts = !showThoughts }
                            .padding(horizontal = 8.dp, vertical = 5.dp)
                    ) {
                        Icon(Icons.Default.Psychology, null, tint = MonoColors.WhiteSecondary, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(5.dp))
                        Text("عملية التفكير", color = MonoColors.WhiteSecondary, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            if (showThoughts) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            null,
                            tint = MonoColors.WhiteSecondary,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                    AnimatedVisibility(visible = showThoughts) {
                        Text(
                            text = message.thoughtsText,
                            color = MonoColors.WhiteMuted,
                            fontSize = 11.sp,
                            modifier = Modifier
                                .padding(top = 6.dp, bottom = 8.dp)
                                .border(1.dp, MonoColors.BorderHairline, RoundedCornerShape(10.dp))
                                .padding(8.dp)
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                }

                if (!isUser && toolLogs.isNotEmpty()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(MonoColors.GlassFrostSubtle)
                            .clickable { showTools = !showTools }
                            .padding(horizontal = 8.dp, vertical = 5.dp)
                    ) {
                        Icon(Icons.Default.PhoneAndroid, null, tint = MonoColors.WhiteSecondary, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(5.dp))
                        Text("الخطوات المنفذة (${toolLogs.size})", color = MonoColors.WhiteSecondary, fontSize = 11.sp)
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            if (showTools) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            null,
                            tint = MonoColors.WhiteSecondary,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                    AnimatedVisibility(visible = showTools) {
                        Column(
                            modifier = Modifier.padding(top = 6.dp, bottom = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            toolLogs.forEachIndexed { idx, log ->
                                Text(
                                    text = "${idx + 1}. ${if (log.success) "✓" else "✕"} ${log.summary}",
                                    color = MonoColors.WhiteSecondary,
                                    fontSize = 11.sp
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                }

                if (attachments.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        attachments.forEach { att ->
                            val uploadStatus = uploadingAttachmentIds[att.id]
                            val isUploading = uploadStatus != null && uploadStatus != "تم"

                            if (att.isImage && File(att.localPath).exists()) {
                                Column {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(max = 220.dp)
                                            .clip(RoundedCornerShape(14.dp))
                                            .clickable { onImageClick(att) }
                                    ) {
                                        Image(
                                            painter = rememberAsyncImagePainter(File(att.localPath)),
                                            contentDescription = att.displayName,
                                            modifier = Modifier.fillMaxWidth(),
                                            contentScale = ContentScale.Crop
                                        )
                                        if (isUploading) {
                                            Box(
                                                modifier = Modifier
                                                    .matchParentSize()
                                                    .background(Color(0xA6000000)),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                                    CircularProgressIndicator(
                                                        modifier = Modifier.size(28.dp),
                                                        strokeWidth = 2.5.dp,
                                                        color = MonoColors.PureWhite
                                                    )
                                                    Spacer(Modifier.height(6.dp))
                                                    Text(uploadStatus ?: "جاري الرفع...", color = MonoColors.PureWhite, fontSize = 11.sp)
                                                }
                                            }
                                        }
                                    }
                                    Row(
                                        modifier = Modifier.padding(top = 4.dp),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Text(
                                            "حفظ الصورة",
                                            color = MonoColors.WhiteSecondary,
                                            fontSize = 11.sp,
                                            modifier = Modifier.clickable { onSaveAttachment(att) }
                                        )
                                        Text(
                                            "مشاركة",
                                            color = MonoColors.WhiteSecondary,
                                            fontSize = 11.sp,
                                            modifier = Modifier.clickable { onShareAttachment(att) }
                                        )
                                    }
                                }
                            } else {
                                val isHtmlFile = FileUtils.isHtmlAttachment(
                                    FileUtils.AttachmentItemLike(att.displayName, att.mimeType)
                                )
                                Surface(
                                    color = MonoColors.GlassFrostSubtle,
                                    shape = RoundedCornerShape(12.dp),
                                    border = BorderStroke(1.dp, MonoColors.BorderHairline)
                                ) {
                                    Column(modifier = Modifier.fillMaxWidth().padding(10.dp)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            if (isUploading) {
                                                CircularProgressIndicator(
                                                    modifier = Modifier.size(20.dp),
                                                    strokeWidth = 2.dp,
                                                    color = MonoColors.PureWhite
                                                )
                                            } else {
                                                Icon(Icons.Default.InsertDriveFile, null, tint = MonoColors.PureWhite, modifier = Modifier.size(20.dp))
                                            }
                                            Spacer(Modifier.width(8.dp))
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(att.displayName, color = MonoColors.PureWhite, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                Text(
                                                    if (isUploading) (uploadStatus ?: "جاري الرفع...") else FileUtils.formatFileSize(att.sizeBytes),
                                                    color = MonoColors.WhiteMuted,
                                                    fontSize = 10.sp
                                                )
                                            }
                                            IconButton(onClick = { onOpenAttachment(att) }, modifier = Modifier.size(28.dp)) {
                                                Icon(Icons.AutoMirrored.Filled.OpenInNew, "فتح", tint = MonoColors.PureWhite, modifier = Modifier.size(16.dp))
                                            }
                                            IconButton(onClick = { onSaveAttachment(att) }, modifier = Modifier.size(28.dp)) {
                                                Icon(Icons.Default.Download, "حفظ", tint = MonoColors.PureWhite, modifier = Modifier.size(16.dp))
                                            }
                                            IconButton(onClick = { onShareAttachment(att) }, modifier = Modifier.size(28.dp)) {
                                                Icon(Icons.Default.Share, "مشاركة", tint = MonoColors.PureWhite, modifier = Modifier.size(16.dp))
                                            }
                                        }

                                        if (isHtmlFile) {
                                            Spacer(Modifier.height(6.dp))
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                Surface(
                                                    color = MonoColors.PureWhite,
                                                    shape = RoundedCornerShape(8.dp),
                                                    modifier = Modifier.clickable {
                                                        val html = FileUtils.readFileTextSafe(att.localPath)
                                                        if (html.isNotBlank()) onPreviewHtml(html, att.displayName)
                                                    }
                                                ) {
                                                    Row(
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                                    ) {
                                                        Icon(Icons.Default.PlayArrow, null, tint = MonoColors.PureBlack, modifier = Modifier.size(13.dp))
                                                        Spacer(Modifier.width(3.dp))
                                                        Text("معاينة الصفحة", color = MonoColors.PureBlack, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                                    }
                                                }
                                                Surface(
                                                    color = MonoColors.GlassFrostMid,
                                                    shape = RoundedCornerShape(8.dp),
                                                    border = BorderStroke(1.dp, MonoColors.BorderSoft),
                                                    modifier = Modifier.clickable {
                                                        val html = FileUtils.readFileTextSafe(att.localPath)
                                                        if (html.isNotBlank()) onViewFullCode("كود ${att.displayName}", html)
                                                    }
                                                ) {
                                                    Row(
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                                    ) {
                                                        Icon(Icons.Default.Code, null, tint = MonoColors.PureWhite, modifier = Modifier.size(13.dp))
                                                        Spacer(Modifier.width(3.dp))
                                                        Text("الكود كاملاً", color = MonoColors.PureWhite, fontSize = 10.sp)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }

                if (message.text.isNotBlank()) {
                    RichMessageContent(
                        rawText = message.text,
                        onOpenUrl = onOpenUrl,
                        onCopyCode = onCopyCode,
                        onPreviewHtml = onPreviewHtml,
                        onViewFullCode = onViewFullCode,
                        onSaveCodeAsFile = onSaveCodeAsFile
                    )
                }

                if (sources.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        sources.forEach { src ->
                            Surface(
                                color = MonoColors.GlassFrostSubtle,
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, MonoColors.BorderHairline),
                                modifier = Modifier.clickable { onOpenUrl(src.uri) }
                            ) {
                                Text(
                                    text = src.title.take(28),
                                    color = Color(0xFF7CE8FF),
                                    fontSize = 10.sp,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = FileUtils.formatDateTime(message.timestampMs),
                        color = MonoColors.WhiteMuted,
                        fontSize = 10.sp
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            Icons.Default.Refresh,
                            contentDescription = "إعادة المحاولة",
                            tint = MonoColors.WhiteSecondary,
                            modifier = Modifier
                                .size(16.dp)
                                .clickable { onRetry() }
                        )
                        if (!isUser) {
                            Icon(
                                Icons.AutoMirrored.Filled.VolumeUp,
                                contentDescription = "نطق",
                                tint = MonoColors.WhiteSecondary,
                                modifier = Modifier
                                    .size(16.dp)
                                    .clickable { onSpeak() }
                            )
                        }
                        Icon(
                            Icons.Default.ContentCopy,
                            contentDescription = "نسخ",
                            tint = MonoColors.WhiteSecondary,
                            modifier = Modifier
                                .size(15.dp)
                                .clickable { onCopy() }
                        )
                        Icon(
                            Icons.Default.DeleteOutline,
                            contentDescription = "حذف",
                            tint = MonoColors.WhiteSecondary,
                            modifier = Modifier
                                .size(16.dp)
                                .clickable { onRequestDelete() }
                        )
                    }
                }
            }
        }
    }
}
