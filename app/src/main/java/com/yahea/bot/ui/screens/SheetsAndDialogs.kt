package com.yahea.bot.ui.screens

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Alarm
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.rememberAsyncImagePainter
import com.yahea.bot.automation.ProactiveScheduler
import com.yahea.bot.automation.TermuxBridgeManager
import com.yahea.bot.data.AttachmentItem
import com.yahea.bot.data.BotEntity
import com.yahea.bot.data.GeminiModelEntity
import com.yahea.bot.data.KeyStatus
import com.yahea.bot.data.MemoryEntity
import com.yahea.bot.data.ModelCapabilityResolver
import com.yahea.bot.data.PendingAttachment
import com.yahea.bot.data.ScheduledTaskEntity
import com.yahea.bot.data.TaskStepItem
import com.yahea.bot.data.ThinkingLevelOption
import com.yahea.bot.data.ThinkingSupportType
import com.yahea.bot.ui.MainViewModel
import com.yahea.bot.ui.theme.GlassContainer
import com.yahea.bot.ui.theme.GlassPrimaryButton
import com.yahea.bot.ui.theme.GlassSecondaryButton
import com.yahea.bot.ui.theme.MonoColors
import com.yahea.bot.utils.FileUtils
import kotlinx.serialization.json.Json
import java.io.File
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt

private val sheetsJson = Json { ignoreUnknownKeys = true }

@Composable
private fun monoFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = MonoColors.PureWhite,
    unfocusedTextColor = MonoColors.PureWhite,
    focusedBorderColor = MonoColors.PureWhite,
    unfocusedBorderColor = MonoColors.BorderSoft,
    focusedLabelColor = MonoColors.PureWhite,
    unfocusedLabelColor = MonoColors.WhiteSecondary,
    cursorColor = MonoColors.PureWhite
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KeysAndModelsSheet(
    viewModel: MainViewModel,
    onOpenGoogleLogin: () -> Unit = {},
    onDismiss: () -> Unit
) {
    val apiKeys by viewModel.apiKeys.collectAsState()
    val models by viewModel.models.collectAsState()
    val isFetching by viewModel.isFetchingModels.collectAsState()
    val isTesting by viewModel.isTestingKeys.collectAsState()
    val currentRelay by viewModel.customRelayUrl.collectAsState()
    val googleLoggedIn by viewModel.googleAccountLoggedIn.collectAsState()

    var bulkKeysInput by remember { mutableStateOf("") }
    var modelSearch by remember { mutableStateOf("") }
    var relayInput by remember(currentRelay) { mutableStateOf(currentRelay) }
    var selectedTab by remember { mutableIntStateOf(0) }

    val keyFilePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) viewModel.importKeysFromFileUri(uri)
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Color(0xF50A0A0A),
        contentColor = MonoColors.PureWhite
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.90f)
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text("مفاتيح Gemini والنماذج والبحث", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = MonoColors.PureWhite)
                Spacer(Modifier.weight(1f))
                IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, null, tint = MonoColors.PureWhite) }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                GlassContainer(brightVariant = selectedTab == 0, padding = 10.dp, onClick = { selectedTab = 0 }, modifier = Modifier.weight(1f)) {
                    Text("المفاتيح (${apiKeys.size})", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 12.sp, modifier = Modifier.align(Alignment.Center))
                }
                GlassContainer(brightVariant = selectedTab == 1, padding = 10.dp, onClick = { selectedTab = 1 }, modifier = Modifier.weight(1f)) {
                    Text("النماذج (${models.size})", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 12.sp, modifier = Modifier.align(Alignment.Center))
                }
                GlassContainer(brightVariant = selectedTab == 2, padding = 10.dp, onClick = { selectedTab = 2 }, modifier = Modifier.weight(1f)) {
                    Text("Google والسرعة", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 12.sp, modifier = Modifier.align(Alignment.Center))
                }
            }

            Spacer(Modifier.height(12.dp))

            when (selectedTab) {
                0 -> {
                    val activeCount = apiKeys.count { it.status == KeyStatus.ACTIVE.name }
                    val cdCount = apiKeys.count { it.status == KeyStatus.COOLDOWN_RPM.name }
                    val exhCount = apiKeys.count { it.status == KeyStatus.EXHAUSTED_RPD.name }
                    val invCount = apiKeys.count { it.status == KeyStatus.INVALID.name }

                    GlassContainer(padding = 10.dp, modifier = Modifier.fillMaxWidth()) {
                        Text("نشط: $activeCount  •  استراحة: $cdCount  •  نفد يومياً: $exhCount  •  تالف: $invCount", color = MonoColors.WhiteSecondary, fontSize = 12.sp)
                    }
                    Spacer(Modifier.height(10.dp))

                    OutlinedTextField(
                        value = bulkKeysInput,
                        onValueChange = { bulkKeysInput = it },
                        label = { Text("ألصق مفتاحاً أو أكثر من 100 مفتاح دفعة واحدة") },
                        placeholder = { Text("AIzaSy...\nAIzaSy...\n...") },
                        minLines = 3,
                        maxLines = 5,
                        colors = monoFieldColors(),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        GlassPrimaryButton(
                            onClick = {
                                viewModel.importBulkKeys(bulkKeysInput)
                                bulkKeysInput = ""
                            },
                            enabled = bulkKeysInput.isNotBlank(),
                            modifier = Modifier.weight(1f)
                        ) { Text("حفظ المفاتيح", fontWeight = FontWeight.Bold, fontSize = 12.sp) }
                        GlassSecondaryButton(onClick = { keyFilePicker.launch(arrayOf("text/plain", "*/*")) }) {
                            Icon(Icons.Default.UploadFile, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("ملف .txt", fontSize = 12.sp)
                        }
                    }
                    Spacer(Modifier.height(8.dp))

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                        GlassSecondaryButton(onClick = { viewModel.testAllKeys() }, enabled = !isTesting && apiKeys.isNotEmpty(), modifier = Modifier.weight(1f)) {
                            if (isTesting) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = MonoColors.PureWhite)
                            else Text("فحص الكل", fontSize = 11.sp)
                        }
                        GlassSecondaryButton(onClick = { viewModel.resetKeyCooldowns() }, enabled = apiKeys.isNotEmpty(), modifier = Modifier.weight(1f)) {
                            Text("تصفير الاستراحة", fontSize = 11.sp)
                        }
                        GlassSecondaryButton(onClick = { viewModel.deleteInvalidKeys() }, enabled = invCount > 0, modifier = Modifier.weight(1f)) {
                            Text("حذف التالف", fontSize = 11.sp)
                        }
                    }
                    Spacer(Modifier.height(10.dp))

                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
                        items(apiKeys, key = { it.id }) { key ->
                            GlassContainer(padding = 10.dp, modifier = Modifier.fillMaxWidth()) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(key.label, color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                        val statusAr = when (key.status) {
                                            KeyStatus.ACTIVE.name -> "نشط ومتاح"
                                            KeyStatus.COOLDOWN_RPM.name -> "استراحة مؤقتة (تحويل تلقائي)"
                                            KeyStatus.EXHAUSTED_RPD.name -> "نفدت الحصة اليومية"
                                            else -> "تالف / غير صالح"
                                        }
                                        Text("$statusAr • نجاح: ${key.successCount} • فشل: ${key.failCount}", color = MonoColors.WhiteSecondary, fontSize = 11.sp)
                                        if (!key.lastError.isNullOrBlank()) {
                                            Text(key.lastError, color = MonoColors.WhiteMuted, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                    IconButton(onClick = { viewModel.deleteKey(key.id) }) {
                                        Icon(Icons.Default.Delete, "حذف", tint = MonoColors.WhiteSecondary, modifier = Modifier.size(18.dp))
                                    }
                                }
                            }
                        }
                    }
                }

                1 -> {
                    GlassPrimaryButton(onClick = { viewModel.fetchAvailableModels() }, enabled = !isFetching, modifier = Modifier.fillMaxWidth()) {
                        if (isFetching) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = MonoColors.PureBlack)
                            Spacer(Modifier.width(8.dp))
                            Text("جاري الاتصال بـ Gemini واستجلاب النماذج...", fontWeight = FontWeight.Bold)
                        } else {
                            Icon(Icons.Default.CloudDownload, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("استجلاب النماذج المتوفرة من Gemini", fontWeight = FontWeight.Bold)
                        }
                    }
                    Spacer(Modifier.height(8.dp))

                    OutlinedTextField(
                        value = modelSearch,
                        onValueChange = { modelSearch = it },
                        label = { Text("ابحث عن نموذج بالاسم...") },
                        leadingIcon = { Icon(Icons.Default.Search, null, tint = MonoColors.WhiteSecondary) },
                        singleLine = true,
                        colors = monoFieldColors(),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(10.dp))

                    val filteredModels = remember(models, modelSearch) {
                        if (modelSearch.isBlank()) models
                        else models.filter {
                            it.modelId.contains(modelSearch, ignoreCase = true) || it.displayName.contains(modelSearch, ignoreCase = true)
                        }
                    }

                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
                        items(filteredModels, key = { it.modelId }) { m ->
                            val spec = ModelCapabilityResolver.resolveThinkingSpec(m)
                            GlassContainer(padding = 12.dp, modifier = Modifier.fillMaxWidth()) {
                                Column {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(m.displayName, color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.weight(1f))
                                        if (spec.type != ThinkingSupportType.NONE) {
                                            Surface(color = MonoColors.PureWhite, shape = RoundedCornerShape(8.dp)) {
                                                Text(
                                                    if (spec.type == ThinkingSupportType.LEVEL) "مستويات تفكير" else "ميزانية تفكير",
                                                    color = MonoColors.PureBlack,
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                )
                                            }
                                        }
                                    }
                                    Text(m.modelId, color = MonoColors.WhiteSecondary, fontSize = 11.sp)
                                    Spacer(Modifier.height(4.dp))
                                    Text("السياق: ${m.inputTokenLimit} • الإخراج: ${m.outputTokenLimit}", color = MonoColors.WhiteMuted, fontSize = 11.sp)
                                }
                            }
                        }
                    }
                }

                else -> {
                    Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        GlassContainer(brightVariant = true, padding = 14.dp, modifier = Modifier.fillMaxWidth()) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Default.Public, null, tint = MonoColors.PureWhite, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text("البحث العالمي عبر حسابك في Google", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                }
                                Text(
                                    if (googleLoggedIn) "حالة الجلسة: حسابك الشخصي مرتبط بنجاح ✓ يستخدم المساعد متصفح Google المدمج مع المحركات البديلة."
                                    else "سجّل الدخول بحسابك الشخصي في Google لكي يبحث المساعد عبر محرك بحث Google العالمي مباشرة.",
                                    color = MonoColors.WhiteSecondary,
                                    fontSize = 12.sp
                                )
                                GlassPrimaryButton(onClick = onOpenGoogleLogin, modifier = Modifier.fillMaxWidth()) {
                                    Text(if (googleLoggedIn) "إدارة / تحديث جلسة Google" else "تسجيل الدخول بحساب Google للبحث", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                                }
                            }
                        }

                        GlassContainer(padding = 14.dp, modifier = Modifier.fillMaxWidth()) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Default.Speed, null, tint = MonoColors.PureWhite, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text("مسرّع الشبكات الضعيفة المدمج (نشط دائماً)", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                }
                                Text(
                                    "• إشارات Ping كل 15 ثانية لمنع انقطاع البث.\n" +
                                        "• استئناف وإكمال تلقائي صامت عند تقطّع الردود الطويلة.\n" +
                                        "• محرك FileIngestionEngine لمعالجة جميع أنواع وأحجام الملفات وZIP تلقائياً.\n" +
                                        "• ضغط لقطات الشاشة بتقنية WebP (~20KB) وتفضيل IPv4 FastDNS.",
                                    color = MonoColors.WhiteSecondary,
                                    fontSize = 12.sp,
                                    lineHeight = 18.sp
                                )
                            }
                        }

                        GlassContainer(padding = 14.dp, modifier = Modifier.fillMaxWidth()) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("وسيط تسريع اختياري (Cloudflare Worker / Edge Relay)", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                OutlinedTextField(
                                    value = relayInput,
                                    onValueChange = { relayInput = it },
                                    label = { Text("https://my-gemini-relay.workers.dev") },
                                    singleLine = true,
                                    colors = monoFieldColors(),
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    GlassPrimaryButton(onClick = { viewModel.saveCustomRelayUrl(relayInput) }, modifier = Modifier.weight(1f)) {
                                        Text("حفظ الوسيط", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    }
                                    GlassSecondaryButton(onClick = { relayInput = ""; viewModel.saveCustomRelayUrl("") }) {
                                        Text("اتصال مباشر", fontSize = 12.sp)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun GoogleAccountLoginDialog(
    onDone: () -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        GlassContainer(shape = RoundedCornerShape(22.dp), padding = 12.dp, modifier = Modifier.fillMaxWidth(0.96f).fillMaxSize(0.92f)) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                    Text("ربط حساب Google للبحث", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    GlassPrimaryButton(onClick = { CookieManager.getInstance().flush(); onDone() }) {
                        Text("تم الحفظ ✓", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.width(6.dp))
                    IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, "إغلاق", tint = MonoColors.PureWhite) }
                }

                Box(modifier = Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color.White)) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            val cm = CookieManager.getInstance()
                            cm.setAcceptCookie(true)
                            WebView(ctx).apply {
                                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                                cm.setAcceptThirdPartyCookies(this, true)
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.userAgentString = "Mozilla/5.0 (Linux; Android 13; RMX3363) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
                                webChromeClient = WebChromeClient()
                                webViewClient = WebViewClient()
                                loadUrl("https://accounts.google.com/ServiceLogin?continue=https://www.google.com")
                            }
                        }
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WorkspaceTerminalDialog(
    viewModel: MainViewModel,
    onPreviewHtml: (title: String, html: String) -> Unit,
    onViewCode: (title: String, code: String) -> Unit,
    onPreviewImage: (AttachmentItem) -> Unit = {},
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val files by viewModel.workspaceFiles.collectAsState()
    val termOut by viewModel.terminalOutput.collectAsState()
    val isRunning by viewModel.isRunningTerminal.collectAsState()
    val toolchainReport by viewModel.toolchainReport.collectAsState()
    val isInstalling by viewModel.isInstallingTool.collectAsState()
    val termuxReport by viewModel.termuxStatusReport.collectAsState()
    val termuxOut by viewModel.termuxOutput.collectAsState()
    val termuxRunning by viewModel.isRunningTermux.collectAsState()
    val termuxChecking by viewModel.isCheckingTermux.collectAsState()
    val termuxInstalling by viewModel.isInstallingTermuxSuite.collectAsState()
    val termuxInstalled by viewModel.termuxInstalled.collectAsState()
    val termuxPermGranted by viewModel.termuxPermissionGranted.collectAsState()
    val memories by viewModel.memories.collectAsState()
    val scheduledTasks by viewModel.scheduledTasks.collectAsState()
    val bots by viewModel.bots.collectAsState()
    val activeBot by viewModel.activeBot.collectAsState()
    val exactAlarmGranted by viewModel.exactAlarmGranted.collectAsState()
    val activePlan by viewModel.activeTaskPlan.collectAsState()

    var cmdInput by remember { mutableStateOf("") }
    var termuxCmdInput by remember { mutableStateOf("") }
    var memorySearchQuery by remember { mutableStateOf("") }
    var selectedTab by remember { mutableIntStateOf(0) }

    var editingMemory by remember { mutableStateOf<MemoryEntity?>(null) }
    var showNewMemoryDialog by remember { mutableStateOf(false) }

    var editingSchedule by remember { mutableStateOf<ScheduledTaskEntity?>(null) }
    var showNewScheduleDialog by remember { mutableStateOf(false) }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        GlassContainer(shape = RoundedCornerShape(22.dp), padding = 14.dp, modifier = Modifier.fillMaxWidth(0.96f).fillMaxSize(0.92f)) {
            Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Terminal, null, tint = MonoColors.PureWhite, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("الترسانة، خزنة الذاكرة والمجدول", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    IconButton(onClick = {
                        viewModel.refreshWorkspaceFiles()
                        viewModel.inspectToolchain()
                        viewModel.refreshPermissionsState()
                        if (selectedTab == 1) viewModel.refreshTermuxStatus(runLiveProbe = true)
                    }) { Icon(Icons.Default.Refresh, "تحديث", tint = MonoColors.PureWhite) }
                    IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, "إغلاق", tint = MonoColors.PureWhite) }
                }

                // 5 تبويبات متكاملة
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) {
                    TabPill("طرفية", selectedTab == 0, Modifier.weight(1f)) { selectedTab = 0 }
                    TabPill(if (termuxInstalled && termuxPermGranted) "Termux ✓" else "Termux", selectedTab == 1, Modifier.weight(1f)) {
                        selectedTab = 1
                        if (termuxInstalled && termuxPermGranted) viewModel.refreshTermuxStatus(runLiveProbe = true)
                    }
                    TabPill("أدوات", selectedTab == 2, Modifier.weight(1f)) { selectedTab = 2; viewModel.inspectToolchain() }
                    TabPill("ذاكرة (${memories.size})", selectedTab == 3, Modifier.weight(1.1f)) { selectedTab = 3 }
                    TabPill("مجدول (${scheduledTasks.count { it.enabled }})", selectedTab == 4, Modifier.weight(1.1f)) {
                        selectedTab = 4
                        viewModel.refreshPermissionsState()
                    }
                }

                when (selectedTab) {
                    0 -> {
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedTextField(
                                    value = cmdInput,
                                    onValueChange = { cmdInput = it },
                                    label = { Text("Shell (cd, ls, curl...)") },
                                    singleLine = true,
                                    colors = monoFieldColors(),
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.weight(1f)
                                )
                                GlassPrimaryButton(
                                    onClick = { viewModel.runQuickTerminalCommand(cmdInput); cmdInput = "" },
                                    enabled = cmdInput.isNotBlank() && !isRunning
                                ) {
                                    if (isRunning) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = MonoColors.PureBlack)
                                    else Text("Run", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                                }
                                GlassSecondaryButton(onClick = { viewModel.resetTerminalSession() }) { Text("Reset", fontSize = 11.sp) }
                            }

                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(145.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Color(0xF5050505))
                                    .border(1.dp, MonoColors.BorderSoft, RoundedCornerShape(12.dp))
                                    .verticalScroll(rememberScrollState())
                                    .padding(10.dp)
                            ) {
                                Text(termOut, color = MonoColors.PureWhite, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                            }
                        }

                        Text("ملفات مساحة العمل (${files.size}):", color = MonoColors.WhiteSecondary, fontWeight = FontWeight.Bold, fontSize = 13.sp)

                        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
                            items(files, key = { it.absolutePath }) { f ->
                                val isHtml = f.name.endsWith(".html", true) || f.name.endsWith(".htm", true)
                                val isImg = f.extension.lowercase() in setOf("png", "jpg", "jpeg", "webp", "gif")
                                GlassContainer(padding = 10.dp, modifier = Modifier.fillMaxWidth()) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(f.name, color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(FileUtils.formatFileSize(f.length()), color = MonoColors.WhiteMuted, fontSize = 10.sp)
                                        }
                                        if (isImg) {
                                            IconButton(onClick = {
                                                onPreviewImage(AttachmentItem(f.absolutePath, f.absolutePath, f.name, FileUtils.guessMimeType(f.name), f.length(), true))
                                            }) { Icon(Icons.Default.Image, "معاينة", tint = MonoColors.PureWhite, modifier = Modifier.size(18.dp)) }
                                        }
                                        if (isHtml) {
                                            IconButton(onClick = {
                                                val txt = FileUtils.readFileTextSafe(f.absolutePath)
                                                if (txt.isNotBlank()) onPreviewHtml(f.name, txt)
                                            }) { Icon(Icons.Default.PlayArrow, "معاينة", tint = MonoColors.PureWhite) }
                                        }
                                        IconButton(onClick = {
                                            val txt = FileUtils.readFileTextSafe(f.absolutePath)
                                            onViewCode(f.name, txt)
                                        }) { Icon(Icons.Default.Download, "عرض الكود", tint = MonoColors.PureWhite, modifier = Modifier.size(18.dp)) }
                                        IconButton(onClick = { viewModel.deleteWorkspaceFile(f) }) {
                                            Icon(Icons.Default.Delete, "حذف", tint = MonoColors.WhiteSecondary, modifier = Modifier.size(18.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }

                    1 -> {
                        Column(modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            GlassContainer(brightVariant = termuxInstalled && termuxPermGranted, padding = 12.dp, modifier = Modifier.fillMaxWidth()) {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text("حالة جسر Termux الكامل", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 13.sp, modifier = Modifier.weight(1f))
                                        if (termuxChecking || termuxInstalling) {
                                            CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 2.dp, color = MonoColors.PureWhite)
                                        }
                                    }
                                    Text(termuxReport, color = MonoColors.WhiteSecondary, fontSize = 11.sp, lineHeight = 16.sp)
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                                        GlassPrimaryButton(
                                            onClick = { viewModel.refreshTermuxStatus(runLiveProbe = true) },
                                            enabled = !termuxChecking,
                                            modifier = Modifier.weight(1f)
                                        ) { Text("فحص الاتصال", fontSize = 11.sp, fontWeight = FontWeight.Bold) }
                                        GlassSecondaryButton(onClick = { viewModel.copyTermuxEnableCommand() }) {
                                            Icon(Icons.Default.ContentCopy, null, modifier = Modifier.size(14.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text("أمر التفعيل", fontSize = 11.sp)
                                        }
                                        GlassSecondaryButton(onClick = { viewModel.openTermuxApp() }) {
                                            Icon(Icons.AutoMirrored.Filled.OpenInNew, null, modifier = Modifier.size(14.dp))
                                        }
                                    }
                                }
                            }

                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    OutlinedTextField(
                                        value = termuxCmdInput,
                                        onValueChange = { termuxCmdInput = it },
                                        label = { Text("Termux bash (git, python3, ffmpeg...)") },
                                        singleLine = true,
                                        colors = monoFieldColors(),
                                        shape = RoundedCornerShape(14.dp),
                                        modifier = Modifier.weight(1f)
                                    )
                                    GlassPrimaryButton(
                                        onClick = { viewModel.runQuickTermuxCommand(termuxCmdInput); termuxCmdInput = "" },
                                        enabled = termuxCmdInput.isNotBlank() && !termuxRunning
                                    ) {
                                        if (termuxRunning) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = MonoColors.PureBlack)
                                        else Text("Run", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                                    }
                                    GlassSecondaryButton(onClick = { viewModel.resetTermuxSession() }) { Text("Reset", fontSize = 11.sp) }
                                }

                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(145.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(Color(0xF5050505))
                                        .border(1.dp, MonoColors.BorderSoft, RoundedCornerShape(12.dp))
                                        .verticalScroll(rememberScrollState())
                                        .padding(10.dp)
                                ) {
                                    Text(termuxOut, color = MonoColors.PureWhite, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                                }
                            }

                            Text("تثبيت حزم الترسانة تلقائياً داخل Termux:", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                            GlassPrimaryButton(
                                onClick = { viewModel.installTermuxSuite("all") },
                                enabled = !termuxInstalling,
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("تثبيت الترسانة الكاملة (all)", fontSize = 12.sp, fontWeight = FontWeight.Bold) }

                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                val suites = listOf(
                                    "core" to "الأساسية (zip/7z/jq/curl)",
                                    "dev" to "البرمجة (git/py/node/clang/rust/go)",
                                    "web" to "الويب (ts/esbuild/eslint/prettier/ruff)",
                                    "media" to "الوسائط (ffmpeg/imagemagick)",
                                    "ocr" to "OCR عربي+إنجليزي (tesseract)",
                                    "android_build" to "بناء APK (aapt2/d8/apksigner)",
                                    "network" to "الشبكة (ssh/rsync/adb)",
                                    "search" to "البحث السريع (rg/fd/linters)"
                                )
                                suites.forEach { (suiteKey, label) ->
                                    GlassSecondaryButton(
                                        onClick = { viewModel.installTermuxSuite(suiteKey) },
                                        enabled = !termuxInstalling
                                    ) { Text(label, fontSize = 10.sp) }
                                }
                            }
                        }
                    }

                    2 -> {
                        Column(modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            GlassContainer(padding = 12.dp, modifier = Modifier.fillMaxWidth()) {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(Icons.Default.Build, null, tint = MonoColors.PureWhite, modifier = Modifier.size(17.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("الحالة الفعلية الموثقة للأدوات المدمجة", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                    }
                                    Text(toolchainReport, color = MonoColors.WhiteSecondary, fontSize = 12.sp, lineHeight = 18.sp)
                                }
                            }

                            if (isInstalling) {
                                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(4.dp)) {
                                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = MonoColors.PureWhite)
                                    Spacer(Modifier.width(8.dp))
                                    Text("جاري تنزيل وتثبيت الأداة محلياً...", color = MonoColors.PureWhite, fontSize = 12.sp)
                                }
                            }

                            GlassPrimaryButton(onClick = { viewModel.installToolchainAsset("install_all") }, enabled = !isInstalling, modifier = Modifier.fillMaxWidth()) {
                                Text("تثبيت/إصلاح كل الأدوات المدمجة", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                            GlassSecondaryButton(onClick = { viewModel.installToolchainAsset("install_pyodide") }, enabled = !isInstalling, modifier = Modifier.fillMaxWidth()) {
                                Text("تنزيل نواة Python 3 (Pyodide 0.27.5 WASM)", fontSize = 12.sp)
                            }
                            GlassSecondaryButton(onClick = { viewModel.installToolchainAsset("install_typescript") }, enabled = !isInstalling, modifier = Modifier.fillMaxWidth()) {
                                Text("تنزيل TypeScript 5.6 + مكتبات ES2022 وDOM", fontSize = 12.sp)
                            }
                            GlassSecondaryButton(onClick = { viewModel.installToolchainAsset("install_esbuild") }, enabled = !isInstalling, modifier = Modifier.fillMaxWidth()) {
                                Text("تنزيل محزّم esbuild-wasm (0.28.2)", fontSize = 12.sp)
                            }
                            GlassSecondaryButton(onClick = { viewModel.installToolchainAsset("install_android_jar") }, enabled = !isInstalling, modifier = Modifier.fillMaxWidth()) {
                                Text("تنزيل android.jar (API 33)", fontSize = 12.sp)
                            }
                        }
                    }

                    // === تبويب خزنة الذاكرة اليدوية (نصوص + صور + أي ملف) ===
                    3 -> {
                        GlassPrimaryButton(
                            onClick = { showNewMemoryDialog = true },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.Add, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("إضافة نص / صورة / ملف إلى الذاكرة الدائمة", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }

                        OutlinedTextField(
                            value = memorySearchQuery,
                            onValueChange = { memorySearchQuery = it },
                            label = { Text("ابحث في الذاكرة والمرفقات...") },
                            leadingIcon = { Icon(Icons.Default.Search, null, tint = MonoColors.WhiteSecondary) },
                            singleLine = true,
                            colors = monoFieldColors(),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        )

                        val filteredMemories = remember(memories, memorySearchQuery) {
                            val q = memorySearchQuery.trim()
                            if (q.isEmpty()) memories
                            else memories.filter {
                                it.title.contains(q, true) ||
                                    it.content.contains(q, true) ||
                                    it.tags.contains(q, true) ||
                                    it.category.contains(q, true) ||
                                    it.attachmentName.orEmpty().contains(q, true)
                            }
                        }

                        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
                            activePlan?.let { plan ->
                                item(key = "active-plan") {
                                    val steps = runCatching { sheetsJson.decodeFromString<List<TaskStepItem>>(plan.stepsJson) }.getOrDefault(emptyList())
                                    GlassContainer(brightVariant = true, padding = 12.dp, modifier = Modifier.fillMaxWidth()) {
                                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Text("خطة المهام: ${plan.goal}", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 13.sp, modifier = Modifier.weight(1f))
                                                Text("مسح", color = MonoColors.WhiteSecondary, fontSize = 11.sp, modifier = Modifier.clickable { viewModel.clearActiveTaskPlan() })
                                            }
                                            steps.forEach { st ->
                                                val icon = when (st.status) {
                                                    "done" -> "[✓]"
                                                    "in_progress" -> "[▶]"
                                                    "blocked" -> "[!]"
                                                    else -> "[ ]"
                                                }
                                                Text("${st.index}. $icon ${st.title}", color = MonoColors.WhiteSecondary, fontSize = 11.sp)
                                            }
                                        }
                                    }
                                }
                            }

                            if (filteredMemories.isEmpty()) {
                                item(key = "empty-mem") {
                                    GlassContainer(padding = 14.dp, modifier = Modifier.fillMaxWidth()) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Icon(Icons.Default.Psychology, null, tint = MonoColors.WhiteSecondary)
                                            Spacer(Modifier.width(8.dp))
                                            Text("لا توجد عناصر مطابقة في خزنة الذاكرة. اضغط الزر أعلاه لإضافة صور أو ملفات أو معلومات يدوياً.", color = MonoColors.WhiteSecondary, fontSize = 12.sp)
                                        }
                                    }
                                }
                            } else {
                                items(filteredMemories, key = { it.id }) { mem ->
                                    val hasFile = !mem.attachmentPath.isNullOrBlank() && File(mem.attachmentPath).exists()
                                    GlassContainer(padding = 10.dp, modifier = Modifier.fillMaxWidth()) {
                                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Row(verticalAlignment = Alignment.Top) {
                                                if (hasFile && mem.attachmentIsImage) {
                                                    Image(
                                                        painter = rememberAsyncImagePainter(File(mem.attachmentPath!!)),
                                                        contentDescription = mem.attachmentName,
                                                        contentScale = ContentScale.Crop,
                                                        modifier = Modifier
                                                            .size(58.dp)
                                                            .clip(RoundedCornerShape(10.dp))
                                                            .border(1.dp, MonoColors.BorderSoft, RoundedCornerShape(10.dp))
                                                            .clickable {
                                                                onPreviewImage(
                                                                    AttachmentItem(
                                                                        id = "mem_${mem.id}",
                                                                        localPath = mem.attachmentPath,
                                                                        displayName = mem.attachmentName ?: mem.title,
                                                                        mimeType = mem.attachmentMime ?: "image/webp",
                                                                        sizeBytes = mem.attachmentSize,
                                                                        isImage = true
                                                                    )
                                                                )
                                                            }
                                                    )
                                                    Spacer(Modifier.width(10.dp))
                                                }
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(
                                                        "[#${mem.id} • ${mem.category} • ${mem.importance}/10] ${mem.title}",
                                                        color = MonoColors.PureWhite,
                                                        fontWeight = FontWeight.Bold,
                                                        fontSize = 12.sp
                                                    )
                                                    Spacer(Modifier.height(3.dp))
                                                    Text(mem.content, color = MonoColors.WhiteSecondary, fontSize = 11.sp, maxLines = 4, overflow = TextOverflow.Ellipsis)
                                                    if (mem.tags.isNotBlank()) {
                                                        Text("#${mem.tags}", color = MonoColors.WhiteMuted, fontSize = 10.sp)
                                                    }
                                                }
                                            }

                                            if (hasFile && !mem.attachmentIsImage) {
                                                Surface(
                                                    color = MonoColors.GlassFrostSubtle,
                                                    shape = RoundedCornerShape(10.dp),
                                                    border = BorderStroke(1.dp, MonoColors.BorderHairline)
                                                ) {
                                                    Row(
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)
                                                    ) {
                                                        Icon(Icons.Default.InsertDriveFile, null, tint = MonoColors.PureWhite, modifier = Modifier.size(16.dp))
                                                        Spacer(Modifier.width(6.dp))
                                                        Text(
                                                            "${mem.attachmentName ?: File(mem.attachmentPath!!).name} • ${FileUtils.formatFileSize(mem.attachmentSize)}",
                                                            color = MonoColors.PureWhite,
                                                            fontSize = 11.sp,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis,
                                                            modifier = Modifier.weight(1f)
                                                        )
                                                        IconButton(
                                                            onClick = { FileUtils.openOrShareFile(context, mem.attachmentPath!!, mem.attachmentMime.orEmpty(), false) },
                                                            modifier = Modifier.size(26.dp)
                                                        ) { Icon(Icons.AutoMirrored.Filled.OpenInNew, "فتح", tint = MonoColors.PureWhite, modifier = Modifier.size(15.dp)) }
                                                        IconButton(
                                                            onClick = { FileUtils.openOrShareFile(context, mem.attachmentPath!!, mem.attachmentMime.orEmpty(), true) },
                                                            modifier = Modifier.size(26.dp)
                                                        ) { Icon(Icons.Default.Share, "مشاركة", tint = MonoColors.PureWhite, modifier = Modifier.size(15.dp)) }
                                                    }
                                                }
                                            }

                                            Row(
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                modifier = Modifier.fillMaxWidth()
                                            ) {
                                                if (hasFile) {
                                                    Surface(
                                                        color = MonoColors.PureWhite,
                                                        shape = RoundedCornerShape(8.dp),
                                                        modifier = Modifier.clickable {
                                                            viewModel.attachMemoryFileToChat(mem)
                                                            onDismiss()
                                                        }
                                                    ) {
                                                        Text(
                                                            "إرفاق بالمحادثة",
                                                            color = MonoColors.PureBlack,
                                                            fontSize = 10.sp,
                                                            fontWeight = FontWeight.Bold,
                                                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                                                        )
                                                    }
                                                }
                                                Spacer(Modifier.weight(1f))
                                                IconButton(onClick = { editingMemory = mem }, modifier = Modifier.size(28.dp)) {
                                                    Icon(Icons.Default.Edit, "تعديل", tint = MonoColors.PureWhite, modifier = Modifier.size(16.dp))
                                                }
                                                IconButton(onClick = { viewModel.deleteMemory(mem.id) }, modifier = Modifier.size(28.dp)) {
                                                    Icon(Icons.Default.Delete, "حذف", tint = MonoColors.WhiteSecondary, modifier = Modifier.size(16.dp))
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // === تبويب المجدول التلقائي (إرسال رسائل ومهام تلقائياً كل كم ساعة) ===
                    else -> {
                        if (!exactAlarmGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            GlassContainer(brightVariant = true, padding = 10.dp, modifier = Modifier.fillMaxWidth()) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Icon(Icons.Default.Alarm, null, tint = MonoColors.PureWhite, modifier = Modifier.size(18.dp))
                                    Text(
                                        "فعّل صلاحية المنبهات الدقيقة لتصل الرسائل في وقتها بالثانية.",
                                        color = MonoColors.WhiteSecondary,
                                        fontSize = 11.sp,
                                        modifier = Modifier.weight(1f)
                                    )
                                    GlassPrimaryButton(onClick = {
                                        runCatching {
                                            context.startActivity(
                                                Intent(
                                                    Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                                                    Uri.parse("package:${context.packageName}")
                                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            )
                                        }
                                    }) { Text("تفعيل", fontSize = 10.sp, fontWeight = FontWeight.Bold) }
                                }
                            }
                        }

                        GlassPrimaryButton(
                            onClick = { showNewScheduleDialog = true },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.Schedule, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("إضافة مهمة / رسالة تلقائية جديدة", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }

                        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
                            if (scheduledTasks.isEmpty()) {
                                item(key = "empty-sched") {
                                    GlassContainer(padding = 14.dp, modifier = Modifier.fillMaxWidth()) {
                                        Text(
                                            "لا توجد مهام مجدولة بعد. يمكنك جعل المساعد يراسلك تلقائياً كل ساعة أو كل 3/6/12 ساعة أو يومياً بأخبار التقنية أو ملخص إشعاراتك أو فحص البطارية أو تذكيرات ذكية!",
                                            color = MonoColors.WhiteSecondary,
                                            fontSize = 12.sp,
                                            lineHeight = 18.sp
                                        )
                                    }
                                }
                            } else {
                                items(scheduledTasks, key = { it.id }) { task ->
                                    GlassContainer(brightVariant = task.enabled, padding = 12.dp, modifier = Modifier.fillMaxWidth()) {
                                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(task.title, color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                                    Text(
                                                        ProactiveScheduler.formatIntervalLabel(task.intervalMinutes, task.isOneShot) +
                                                            " • التشغيلات: ${task.runCount}",
                                                        color = MonoColors.WhiteSecondary,
                                                        fontSize = 11.sp
                                                    )
                                                }
                                                Switch(
                                                    checked = task.enabled,
                                                    onCheckedChange = { viewModel.toggleScheduledTask(task.id, it) },
                                                    colors = SwitchDefaults.colors(
                                                        checkedThumbColor = MonoColors.PureBlack,
                                                        checkedTrackColor = MonoColors.PureWhite,
                                                        uncheckedThumbColor = MonoColors.WhiteSecondary,
                                                        uncheckedTrackColor = Color(0xFF222222)
                                                    )
                                                )
                                            }
                                            Text(task.prompt, color = MonoColors.WhiteSecondary, fontSize = 11.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
                                            val nextText = if (task.enabled && task.nextRunAtMs > 0) {
                                                "التشغيل القادم: ${FileUtils.formatDateTime(task.nextRunAtMs)}"
                                            } else {
                                                task.lastStatus
                                            }
                                            Text(nextText, color = MonoColors.WhiteMuted, fontSize = 10.sp)

                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                                GlassSecondaryButton(onClick = { viewModel.runScheduledTaskNow(task); onDismiss() }) {
                                                    Icon(Icons.Default.PlayArrow, null, modifier = Modifier.size(14.dp))
                                                    Spacer(Modifier.width(3.dp))
                                                    Text("تشغيل الآن", fontSize = 10.sp)
                                                }
                                                Spacer(Modifier.weight(1f))
                                                IconButton(onClick = { editingSchedule = task }, modifier = Modifier.size(28.dp)) {
                                                    Icon(Icons.Default.Edit, "تعديل", tint = MonoColors.PureWhite, modifier = Modifier.size(16.dp))
                                                }
                                                IconButton(onClick = { viewModel.deleteScheduledTask(task.id) }, modifier = Modifier.size(28.dp)) {
                                                    Icon(Icons.Default.Delete, "حذف", tint = MonoColors.WhiteSecondary, modifier = Modifier.size(16.dp))
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showNewMemoryDialog || editingMemory != null) {
        MemoryEditorDialog(
            existing = editingMemory,
            viewModel = viewModel,
            onDismiss = {
                showNewMemoryDialog = false
                editingMemory = null
            }
        )
    }

    if (showNewScheduleDialog || editingSchedule != null) {
        ScheduledTaskEditorDialog(
            existing = editingSchedule,
            bots = bots,
            defaultBotId = activeBot?.id ?: "default-monolith-agent",
            onSave = { title, prompt, botId, intervalMin, isOneShot, notify, speak ->
                viewModel.saveScheduledTask(
                    existingId = editingSchedule?.id,
                    botId = botId,
                    title = title,
                    prompt = prompt,
                    intervalMinutes = intervalMin,
                    isOneShot = isOneShot,
                    enabled = editingSchedule?.enabled ?: true,
                    sendNotification = notify,
                    speakOutLoud = speak
                )
                showNewScheduleDialog = false
                editingSchedule = null
            },
            onDismiss = {
                showNewScheduleDialog = false
                editingSchedule = null
            }
        )
    }
}

@Composable
private fun TabPill(label: String, active: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    GlassContainer(
        brightVariant = active,
        shape = RoundedCornerShape(12.dp),
        padding = 7.dp,
        onClick = onClick,
        modifier = modifier
    ) {
        Text(
            text = label,
            color = MonoColors.PureWhite,
            fontSize = 10.sp,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.align(Alignment.Center)
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MemoryEditorDialog(
    existing: MemoryEntity?,
    viewModel: MainViewModel,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var title by remember { mutableStateOf(existing?.title.orEmpty()) }
    var content by remember { mutableStateOf(existing?.content.orEmpty()) }
    var category by remember { mutableStateOf(existing?.category ?: "fact") }
    var tags by remember { mutableStateOf(existing?.tags.orEmpty()) }
    var importance by remember { mutableFloatStateOf((existing?.importance ?: 7).toFloat()) }

    var newAttachment by remember { mutableStateOf<PendingAttachment?>(null) }
    var removeExistingAttachment by remember { mutableStateOf(false) }
    var isPicking by remember { mutableStateOf(false) }
    var pendingCamFile by remember { mutableStateOf<File?>(null) }

    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            isPicking = true
            viewModel.prepareMemoryAttachmentFromUri(uri) { ready ->
                isPicking = false
                if (ready != null) {
                    newAttachment = ready
                    removeExistingAttachment = false
                    if (title.isBlank()) title = ready.displayName.substringBeforeLast('.')
                    if (category == "fact") category = "image"
                }
            }
        }
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            isPicking = true
            viewModel.prepareMemoryAttachmentFromUri(uri) { ready ->
                isPicking = false
                if (ready != null) {
                    newAttachment = ready
                    removeExistingAttachment = false
                    if (title.isBlank()) title = ready.displayName
                    if (category == "fact") category = if (ready.isImage) "image" else "file"
                }
            }
        }
    }

    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val f = pendingCamFile
        pendingCamFile = null
        if (ok && f != null) {
            isPicking = true
            viewModel.prepareMemoryCameraAttachment(f) { ready ->
                isPicking = false
                if (ready != null) {
                    newAttachment = ready
                    removeExistingAttachment = false
                    if (title.isBlank()) title = "صورة محفوظة ${System.currentTimeMillis() % 10000}"
                    category = "image"
                }
            }
        }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        GlassContainer(shape = RoundedCornerShape(22.dp), padding = 16.dp, modifier = Modifier.fillMaxWidth(0.94f).fillMaxHeight(0.88f)) {
            Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (existing == null) "إضافة عنصر إلى الذاكرة" else "تعديل عنصر الذاكرة", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 16.sp, modifier = Modifier.weight(1f))
                    IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, null, tint = MonoColors.PureWhite) }
                }

                OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("العنوان") }, singleLine = true, colors = monoFieldColors(), shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = content, onValueChange = { content = it }, label = { Text("المعلومة أو الوصف أو الملاحظة") }, minLines = 3, maxLines = 6, colors = monoFieldColors(), shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth())

                Text("التصنيف:", color = MonoColors.WhiteSecondary, fontSize = 12.sp)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("fact" to "حقيقة", "image" to "صورة", "file" to "ملف", "project" to "مشروع", "preference" to "تفضيل", "note" to "ملاحظة").forEach { (k, lbl) ->
                        val active = category == k
                        Surface(
                            color = if (active) MonoColors.PureWhite else MonoColors.GlassFrostSubtle,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, MonoColors.BorderSoft),
                            modifier = Modifier.clickable { category = k }
                        ) {
                            Text(lbl, color = if (active) MonoColors.PureBlack else MonoColors.PureWhite, fontSize = 11.sp, fontWeight = if (active) FontWeight.Bold else FontWeight.Normal, modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp))
                        }
                    }
                }

                OutlinedTextField(value = tags, onValueChange = { tags = it }, label = { Text("الوسوم (مثال: عمل، مشروع، هوية)") }, singleLine = true, colors = monoFieldColors(), shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth())

                Text("الأهمية: ${importance.roundToInt()}/10 (8+ يُحقن تلقائياً في ذهن المساعد دائماً)", color = MonoColors.WhiteSecondary, fontSize = 11.sp)
                Slider(
                    value = importance,
                    onValueChange = { importance = it },
                    valueRange = 1f..10f,
                    steps = 8,
                    colors = SliderDefaults.colors(thumbColor = MonoColors.PureWhite, activeTrackColor = MonoColors.PureWhite)
                )

                HorizontalDivider(color = MonoColors.BorderHairline)
                Text("إرفاق صورة أو أي ملف بالذاكرة الدائمة:", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    GlassSecondaryButton(onClick = { imagePicker.launch("image/*") }, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Default.Image, null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("صورة", fontSize = 11.sp)
                    }
                    GlassSecondaryButton(onClick = {
                        val (file, uri) = FileUtils.createCameraTempFileAndUri(context)
                        pendingCamFile = file
                        cameraLauncher.launch(uri)
                    }, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Default.CameraAlt, null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("كاميرا", fontSize = 11.sp)
                    }
                    GlassSecondaryButton(onClick = { filePicker.launch(arrayOf("*/*")) }, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Default.AttachFile, null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("أي ملف", fontSize = 11.sp)
                    }
                }

                if (isPicking) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = MonoColors.PureWhite)
                        Spacer(Modifier.width(8.dp))
                        Text("جاري حفظ المرفق في خزنة الذاكرة...", color = MonoColors.WhiteSecondary, fontSize = 11.sp)
                    }
                }

                val previewPath = newAttachment?.localPath ?: if (!removeExistingAttachment) existing?.attachmentPath else null
                val previewName = newAttachment?.displayName ?: if (!removeExistingAttachment) existing?.attachmentName else null
                val previewIsImg = newAttachment?.isImage ?: if (!removeExistingAttachment) existing?.attachmentIsImage ?: false else false
                val previewSize = newAttachment?.sizeBytes ?: if (!removeExistingAttachment) existing?.attachmentSize ?: 0L else 0L

                if (!previewPath.isNullOrBlank()) {
                    GlassContainer(brightVariant = true, padding = 10.dp, modifier = Modifier.fillMaxWidth()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (previewIsImg && File(previewPath).exists()) {
                                Image(
                                    painter = rememberAsyncImagePainter(File(previewPath)),
                                    contentDescription = null,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.size(44.dp).clip(RoundedCornerShape(8.dp))
                                )
                            } else {
                                Icon(Icons.Default.InsertDriveFile, null, tint = MonoColors.PureWhite, modifier = Modifier.size(28.dp))
                            }
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(previewName ?: File(previewPath).name, color = MonoColors.PureWhite, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(FileUtils.formatFileSize(previewSize), color = MonoColors.WhiteMuted, fontSize = 10.sp)
                            }
                            IconButton(onClick = {
                                newAttachment = null
                                removeExistingAttachment = true
                            }) { Icon(Icons.Default.Close, "إزالة المرفق", tint = MonoColors.WhiteSecondary) }
                        }
                    }
                }

                Spacer(Modifier.height(6.dp))
                GlassPrimaryButton(
                    onClick = {
                        viewModel.saveMemoryEntry(
                            existingId = existing?.id,
                            title = title,
                            content = content,
                            category = category,
                            tags = tags,
                            importance = importance.roundToInt(),
                            attachment = newAttachment,
                            removeExistingAttachment = removeExistingAttachment
                        )
                        onDismiss()
                    },
                    enabled = !isPicking && (title.isNotBlank() || content.isNotBlank() || !previewPath.isNullOrBlank()),
                    modifier = Modifier.fillMaxWidth()
                ) { Text("حفظ في الذاكرة الدائمة ✓", fontWeight = FontWeight.Bold) }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScheduledTaskEditorDialog(
    existing: ScheduledTaskEntity?,
    bots: List<BotEntity>,
    defaultBotId: String,
    onSave: (
        title: String,
        prompt: String,
        botId: String,
        intervalMinutes: Int,
        isOneShot: Boolean,
        sendNotification: Boolean,
        speakOutLoud: Boolean
    ) -> Unit,
    onDismiss: () -> Unit
) {
    var title by remember { mutableStateOf(existing?.title.orEmpty()) }
    var prompt by remember { mutableStateOf(existing?.prompt.orEmpty()) }
    var selectedBotId by remember { mutableStateOf(existing?.botId ?: defaultBotId) }
    var intervalMinutesText by remember { mutableStateOf((existing?.intervalMinutes ?: 180).toString()) }
    var isOneShot by remember { mutableStateOf(existing?.isOneShot ?: false) }
    var sendNotif by remember { mutableStateOf(existing?.sendNotification ?: true) }
    var speakOut by remember { mutableStateOf(existing?.speakOutLoud ?: false) }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        GlassContainer(shape = RoundedCornerShape(22.dp), padding = 16.dp, modifier = Modifier.fillMaxWidth(0.94f).fillMaxHeight(0.88f)) {
            Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (existing == null) "مهمة / رسالة تلقائية جديدة" else "تعديل المهمة المجدولة", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 16.sp, modifier = Modifier.weight(1f))
                    IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, null, tint = MonoColors.PureWhite) }
                }

                Text("قوالب سريعة جاهزة:", color = MonoColors.WhiteSecondary, fontSize = 11.sp)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        Triple("ملخص الإشعارات", "اقرأ آخر الإشعارات الواردة على الهاتف بأداة get_notifications ولخّص أهمها لي باختصار.", 180),
                        Triple("أخبار التقنية", "ابحث في الويب عن أهم 5 أخبار تقنية وذكاء اصطناعي اليوم وأرسل لي ملخصاً مع الروابط.", 360),
                        Triple("تقرير البطارية", "افحص حالة الهاتف بأداة device_status وأخبرني إذا كانت البطارية منخفضة أو الحرارة مرتفعة أو الرام مزدحمة.", 120),
                        Triple("تذكير ذكي", "أرسل لي رسالة تحفيزية قصيرة وتذكير لطيف بأخذ استراحة وشرب الماء.", 60)
                    ).forEach { (tplTitle, tplPrompt, tplMin) ->
                        GlassSecondaryButton(onClick = {
                            title = tplTitle
                            prompt = tplPrompt
                            intervalMinutesText = tplMin.toString()
                        }) { Text(tplTitle, fontSize = 10.sp) }
                    }
                }

                OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("عنوان المهمة") }, singleLine = true, colors = monoFieldColors(), shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = prompt, onValueChange = { prompt = it }, label = { Text("ماذا سيفعل/يرسل المساعد تلقائياً؟") }, minLines = 3, maxLines = 5, colors = monoFieldColors(), shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth())

                if (bots.size > 1) {
                    Text("البوت المنفّذ:", color = MonoColors.WhiteSecondary, fontSize = 11.sp)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        bots.forEach { b ->
                            val act = b.id == selectedBotId
                            Surface(
                                color = if (act) MonoColors.PureWhite else MonoColors.GlassFrostSubtle,
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, MonoColors.BorderSoft),
                                modifier = Modifier.clickable { selectedBotId = b.id }
                            ) {
                                Text(b.name.take(20), color = if (act) MonoColors.PureBlack else MonoColors.PureWhite, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                            }
                        }
                    }
                }

                SwitchRow("تشغيل لمرة واحدة فقط (بدلاً من التكرار المستمر)", isOneShot) { isOneShot = it }

                Text("المدة الزمنية:", color = MonoColors.WhiteSecondary, fontSize = 12.sp)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("30 د" to 30, "ساعة" to 60, "3 س" to 180, "6 س" to 360, "12 س" to 720, "يومياً" to 1440).forEach { (lbl, mins) ->
                        val active = intervalMinutesText.toIntOrNull() == mins
                        Surface(
                            color = if (active) MonoColors.PureWhite else MonoColors.GlassFrostSubtle,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, MonoColors.BorderSoft),
                            modifier = Modifier.clickable { intervalMinutesText = mins.toString() }
                        ) {
                            Text(lbl, color = if (active) MonoColors.PureBlack else MonoColors.PureWhite, fontSize = 11.sp, fontWeight = if (active) FontWeight.Bold else FontWeight.Normal, modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp))
                        }
                    }
                }

                OutlinedTextField(
                    value = intervalMinutesText,
                    onValueChange = { intervalMinutesText = it.filter { ch -> ch.isDigit() } },
                    label = { Text("المدة بالدقائق (أدنى حد 5 دقائق)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    colors = monoFieldColors(),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                SwitchRow("إرسال إشعار فوري عند وصول الرسالة", sendNotif) { sendNotif = it }
                SwitchRow("نطق الرد صوتياً تلقائياً", speakOut) { speakOut = it }

                Spacer(Modifier.height(4.dp))
                GlassPrimaryButton(
                    onClick = {
                        val mins = (intervalMinutesText.toIntOrNull() ?: 180).coerceIn(5, 43_200)
                        onSave(title, prompt, selectedBotId, mins, isOneShot, sendNotif, speakOut)
                    },
                    enabled = prompt.isNotBlank(),
                    modifier = Modifier.fillMaxWidth()
                ) { Text("حفظ وتفعيل الجدولة ✓", fontWeight = FontWeight.Bold) }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BotsManagerSheet(
    bots: List<BotEntity>,
    activeBotId: String?,
    models: List<GeminiModelEntity> = emptyList(),
    onSelectBot: (String) -> Unit,
    onCreateNew: () -> Unit,
    onEditBot: (BotEntity) -> Unit,
    onDeleteBot: (String) -> Unit,
    onClearHistory: () -> Unit,
    onDismiss: () -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Color(0xF50A0A0A),
        contentColor = MonoColors.PureWhite
    ) {
        Column(modifier = Modifier.fillMaxWidth().fillMaxHeight(0.80f).padding(horizontal = 16.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text("إدارة البوتات", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                GlassSecondaryButton(onClick = onClearHistory) { Text("مسح سجل البوت الحالي", fontSize = 11.sp) }
            }
            Spacer(Modifier.height(10.dp))

            GlassPrimaryButton(onClick = onCreateNew, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Default.Add, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("إنشاء بوت جديد", fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.height(12.dp))

            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(bots, key = { it.id }) { bot ->
                    val isSelected = bot.id == activeBotId
                    GlassContainer(brightVariant = isSelected, padding = 12.dp, onClick = { onSelectBot(bot.id) }, modifier = Modifier.fillMaxWidth()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(bot.name, color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                    if (isSelected) {
                                        Spacer(Modifier.width(6.dp))
                                        Icon(Icons.Default.Check, null, tint = MonoColors.PureWhite, modifier = Modifier.size(16.dp))
                                    }
                                }
                                if (bot.description.isNotBlank()) {
                                    Text(bot.description, color = MonoColors.WhiteSecondary, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                                Text(
                                    "النموذج: ${bot.modelId} • السياق: ${NumberFormat.getNumberInstance(Locale.US).format(bot.contextTokenLimit)}",
                                    color = MonoColors.WhiteMuted,
                                    fontSize = 11.sp
                                )
                            }
                            IconButton(onClick = { onEditBot(bot) }) { Icon(Icons.Default.Edit, "تعديل", tint = MonoColors.PureWhite, modifier = Modifier.size(18.dp)) }
                            IconButton(onClick = { onDeleteBot(bot.id) }) { Icon(Icons.Default.Delete, "حذف", tint = MonoColors.WhiteSecondary, modifier = Modifier.size(18.dp)) }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BotEditorDialog(
    existingBot: BotEntity?,
    availableModels: List<GeminiModelEntity>,
    onSave: (
        name: String,
        description: String,
        systemPrompt: String,
        modelId: String,
        thinkingLevel: ThinkingLevelOption,
        thinkingBudget: Int,
        includeThoughts: Boolean,
        temperature: Float?,
        contextTokenLimit: Int,
        webSearchEnabled: Boolean,
        phoneControlEnabled: Boolean,
        codingToolsEnabled: Boolean,
        liveVisionEnabled: Boolean,
        voiceRepliesEnabled: Boolean
    ) -> Unit,
    onDismiss: () -> Unit
) {
    var name by remember { mutableStateOf(existingBot?.name ?: "") }
    var description by remember { mutableStateOf(existingBot?.description ?: "") }
    var systemPrompt by remember { mutableStateOf(existingBot?.systemPrompt ?: "") }
    var selectedModelId by remember { mutableStateOf(existingBot?.modelId ?: (availableModels.firstOrNull()?.modelId ?: "gemini-3.8-flash")) }
    var modelFilter by remember { mutableStateOf("") }
    var thinkingLevel by remember { mutableStateOf(ThinkingLevelOption.fromApi(existingBot?.thinkingLevel)) }
    var thinkingBudget by remember { mutableIntStateOf(existingBot?.thinkingBudget ?: -1) }
    var includeThoughts by remember { mutableStateOf(existingBot?.includeThoughts ?: true) }
    var tempEnabled by remember { mutableStateOf(existingBot?.temperature != null) }
    var tempValue by remember { mutableFloatStateOf(existingBot?.temperature ?: 1.0f) }
    var contextTokens by remember { mutableIntStateOf(existingBot?.contextTokenLimit ?: 1_000_000) }
    var webSearch by remember { mutableStateOf(existingBot?.webSearchEnabled ?: true) }
    var phoneControl by remember { mutableStateOf(existingBot?.phoneControlEnabled ?: true) }
    var codingTools by remember { mutableStateOf(existingBot?.codingToolsEnabled ?: true) }
    var liveVision by remember { mutableStateOf(existingBot?.liveVisionEnabled ?: false) }
    var voiceReplies by remember { mutableStateOf(existingBot?.voiceRepliesEnabled ?: true) }

    val selectedModelMeta = availableModels.firstOrNull { it.modelId.equals(selectedModelId, ignoreCase = true) }
    val thinkingSpec = ModelCapabilityResolver.resolveThinkingSpec(selectedModelId, selectedModelMeta?.supportsThinking)
    val supportsSampling = ModelCapabilityResolver.supportsSamplingParams(selectedModelId)
    val maxContextAllowed = (selectedModelMeta?.inputTokenLimit ?: 1_000_000).coerceIn(16_384, 2_000_000)

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        GlassContainer(shape = RoundedCornerShape(24.dp), padding = 16.dp, modifier = Modifier.fillMaxWidth(0.94f).fillMaxHeight(0.90f)) {
            Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (existingBot == null) "إنشاء بوت جديد" else "تعديل البوت وذكاء النموذج", color = MonoColors.PureWhite, fontSize = 17.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, null, tint = MonoColors.PureWhite) }
                }

                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("اسم البوت") }, singleLine = true, colors = monoFieldColors(), shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = description, onValueChange = { description = it }, label = { Text("وصف البوت") }, maxLines = 2, colors = monoFieldColors(), shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = systemPrompt, onValueChange = { systemPrompt = it }, label = { Text("التعليمات والشخصية (System Prompt)") }, minLines = 3, maxLines = 5, colors = monoFieldColors(), shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = selectedModelId, onValueChange = { selectedModelId = it }, label = { Text("معرّف النموذج المختار من Gemini") }, singleLine = true, colors = monoFieldColors(), shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth())

                if (availableModels.isNotEmpty()) {
                    OutlinedTextField(
                        value = modelFilter,
                        onValueChange = { modelFilter = it },
                        label = { Text("تصفية النماذج المستجلبة (${availableModels.size})") },
                        leadingIcon = { Icon(Icons.Default.Search, null, tint = MonoColors.WhiteSecondary) },
                        singleLine = true,
                        colors = monoFieldColors(),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    )

                    val filtered = remember(availableModels, modelFilter) {
                        if (modelFilter.isBlank()) availableModels
                        else availableModels.filter { it.modelId.contains(modelFilter, true) || it.displayName.contains(modelFilter, true) }
                    }

                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        filtered.forEach { m ->
                            val active = m.modelId == selectedModelId
                            Surface(
                                color = if (active) MonoColors.PureWhite else MonoColors.GlassFrostSubtle,
                                shape = RoundedCornerShape(12.dp),
                                border = BorderStroke(1.dp, if (active) MonoColors.PureWhite else MonoColors.BorderSoft),
                                modifier = Modifier.clickable { selectedModelId = m.modelId }
                            ) {
                                Text(m.modelId, color = if (active) MonoColors.PureBlack else MonoColors.PureWhite, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp))
                            }
                        }
                    }
                }

                if (thinkingSpec.type == ThinkingSupportType.LEVEL && thinkingSpec.supportedLevels.isNotEmpty()) {
                    HorizontalDivider(color = MonoColors.BorderHairline)
                    Text("مستوى ذكاء النموذج (Thinking Level)", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        thinkingSpec.supportedLevels.forEach { lvl ->
                            val isSelected = thinkingLevel == lvl || (thinkingLevel !in thinkingSpec.supportedLevels && lvl == thinkingSpec.defaultLevel)
                            Surface(
                                color = if (isSelected) MonoColors.PureWhite else MonoColors.GlassFrostSubtle,
                                shape = RoundedCornerShape(12.dp),
                                border = BorderStroke(1.dp, MonoColors.BorderBright),
                                modifier = Modifier.clickable { thinkingLevel = lvl }
                            ) {
                                Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                                    Text(lvl.labelAr, color = if (isSelected) MonoColors.PureBlack else MonoColors.PureWhite, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                    SwitchRow("إظهار ملخص التفكير الداخلي", includeThoughts) { includeThoughts = it }
                } else if (thinkingSpec.type == ThinkingSupportType.BUDGET) {
                    HorizontalDivider(color = MonoColors.BorderHairline)
                    Text("ميزانية التفكير الحقيقية (Thinking Budget)", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GlassSecondaryButton(onClick = { thinkingBudget = -1 }, modifier = Modifier.weight(1f)) {
                            Text(if (thinkingBudget == -1) "✓ تلقائي (-1)" else "تلقائي (-1)", fontSize = 11.sp)
                        }
                        if (thinkingSpec.supportsOffBudget) {
                            GlassSecondaryButton(onClick = { thinkingBudget = 0 }, modifier = Modifier.weight(1f)) {
                                Text(if (thinkingBudget == 0) "✓ إيقاف (0)" else "إيقاف (0)", fontSize = 11.sp)
                            }
                        }
                    }
                    val sliderVal = if (thinkingBudget <= 0) thinkingSpec.minBudget.toFloat() else thinkingBudget.toFloat()
                    Text(
                        when (thinkingBudget) {
                            -1 -> "الوضع الحالي: تفكير ديناميكي تلقائي"
                            0 -> "الوضع الحالي: التفكير متوقف"
                            else -> "الوضع الحالي: $thinkingBudget توكن تفكير"
                        },
                        color = MonoColors.WhiteSecondary,
                        fontSize = 12.sp
                    )
                    Slider(
                        value = sliderVal.coerceIn(thinkingSpec.minBudget.toFloat(), thinkingSpec.maxBudget.toFloat()),
                        onValueChange = { thinkingBudget = it.roundToInt() },
                        valueRange = thinkingSpec.minBudget.toFloat()..thinkingSpec.maxBudget.toFloat(),
                        colors = SliderDefaults.colors(thumbColor = MonoColors.PureWhite, activeTrackColor = MonoColors.PureWhite, inactiveTrackColor = MonoColors.BorderSoft)
                    )
                    SwitchRow("إظهار ملخص التفكير الداخلي", includeThoughts) { includeThoughts = it }
                }

                HorizontalDivider(color = MonoColors.BorderHairline)
                Text("سياق الذاكرة المرسلة (Context Window): ${NumberFormat.getNumberInstance(Locale.US).format(contextTokens)} توكن", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val presets = listOf("32K" to 32_768, "128K" to 131_072, "512K" to 524_288, "1M (أقصى سياق)" to minOf(1_000_000, maxContextAllowed))
                    presets.forEach { (label, value) ->
                        val active = contextTokens == value
                        Surface(
                            color = if (active) MonoColors.PureWhite else MonoColors.GlassFrostSubtle,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, MonoColors.BorderSoft),
                            modifier = Modifier.clickable { contextTokens = value }
                        ) {
                            Text(label, color = if (active) MonoColors.PureBlack else MonoColors.PureWhite, fontSize = 11.sp, fontWeight = if (active) FontWeight.Bold else FontWeight.Normal, modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp))
                        }
                    }
                }
                Slider(
                    value = contextTokens.coerceIn(8192, maxContextAllowed).toFloat(),
                    onValueChange = { contextTokens = (it / 8192f).roundToInt().coerceAtLeast(1) * 8192 },
                    valueRange = 8192f..maxContextAllowed.toFloat(),
                    colors = SliderDefaults.colors(thumbColor = MonoColors.PureWhite, activeTrackColor = MonoColors.PureWhite, inactiveTrackColor = MonoColors.BorderSoft)
                )

                if (supportsSampling) {
                    SwitchRow("تخصيص درجة الإبداع (Temperature)", tempEnabled) { tempEnabled = it }
                    if (tempEnabled) {
                        Text("Temperature: ${String.format(Locale.US, "%.2f", tempValue)}", color = MonoColors.WhiteSecondary, fontSize = 12.sp)
                        Slider(
                            value = tempValue,
                            onValueChange = { tempValue = it },
                            valueRange = 0f..(selectedModelMeta?.maxTemperature ?: 2f),
                            colors = SliderDefaults.colors(thumbColor = MonoColors.PureWhite, activeTrackColor = MonoColors.PureWhite)
                        )
                    }
                }

                HorizontalDivider(color = MonoColors.BorderHairline)
                SwitchRow("الاتصال بالإنترنت والبحث", webSearch) { webSearch = it }
                SwitchRow("التحكم الكامل بالهاتف والنقر", phoneControl) { phoneControl = it }
                SwitchRow("ترسانة البرمجة + جسر Termux + المتصفح", codingTools) { codingTools = it }
                SwitchRow("الرؤية اللحظية للشاشة", liveVision) { liveVision = it }
                SwitchRow("الرد الصوتي التلقائي", voiceReplies) { voiceReplies = it }

                Spacer(Modifier.height(6.dp))
                GlassPrimaryButton(
                    onClick = {
                        onSave(
                            name, description, systemPrompt, selectedModelId, thinkingLevel, thinkingBudget, includeThoughts,
                            if (supportsSampling && tempEnabled) tempValue else null,
                            contextTokens, webSearch, phoneControl, codingTools, liveVision, voiceReplies
                        )
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("حفظ الإعدادات", fontWeight = FontWeight.Bold) }
            }
        }
    }
}

@Composable
private fun SwitchRow(title: String, checked: Boolean, onChanged: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(title, color = MonoColors.PureWhite, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Switch(
            checked = checked,
            onCheckedChange = onChanged,
            colors = SwitchDefaults.colors(
                checkedThumbColor = MonoColors.PureBlack,
                checkedTrackColor = MonoColors.PureWhite,
                uncheckedThumbColor = MonoColors.WhiteSecondary,
                uncheckedTrackColor = Color(0xFF222222)
            )
        )
    }
}

@SuppressLint("BatteryLife")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PermissionsSetupSheet(
    accessibilityEnabled: Boolean,
    overlayEnabled: Boolean,
    batteryIgnored: Boolean,
    exactAlarmGranted: Boolean = true,
    isHudRunning: Boolean,
    termuxInstalled: Boolean,
    termuxPermissionGranted: Boolean,
    onRequestTermuxPermission: () -> Unit,
    onOpenTermuxApp: () -> Unit,
    onCopyTermuxEnableCmd: () -> Unit,
    onToggleHud: () -> Unit,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Color(0xF50A0A0A),
        contentColor = MonoColors.PureWhite
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("صلاحيات التحكم والخلفية والجدولة وTermux", fontWeight = FontWeight.Bold, fontSize = 16.sp, modifier = Modifier.weight(1f))
                IconButton(onClick = onRefresh) { Icon(Icons.Default.Refresh, "تحديث", tint = MonoColors.PureWhite) }
            }

            GlassContainer(padding = 12.dp, modifier = Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("1. خدمة إمكانية الوصول (التحكم ورؤية الشاشة والإشعارات)", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        Text(
                            if (accessibilityEnabled) "مفعّلة وجاهزة للنقر والسحب والرؤية والإشعارات" else "مطلوبة ليتمكن المساعد من رؤية الشاشة والنقر وقراءة الإشعارات",
                            color = MonoColors.WhiteSecondary,
                            fontSize = 11.sp
                        )
                    }
                    GlassPrimaryButton(onClick = { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }) {
                        Text(if (accessibilityEnabled) "مفعّلة" else "تفعيل", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }

            GlassContainer(padding = 12.dp, modifier = Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("2. الظهور فوق التطبيقات (النافذة الزجاجية العائمة)", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        Text(if (overlayEnabled) "مفعّلة" else "مطلوبة لإظهار كبسولة التحدث والرؤية فوق أي تطبيق", color = MonoColors.WhiteSecondary, fontSize = 11.sp)
                    }
                    GlassPrimaryButton(
                        onClick = {
                            if (overlayEnabled) onToggleHud()
                            else context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                    ) {
                        Text(when { !overlayEnabled -> "سماح"; isHudRunning -> "إيقاف HUD"; else -> "تشغيل HUD" }, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }

            GlassContainer(padding = 12.dp, modifier = Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("3. العمل في الخلفية لساعات (استثناء البطارية)", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        Text(
                            if (batteryIgnored) "مفعّل • لن يُغلق النظام التطبيق أثناء المهام الطويلة" else "فعّله لضمان بقاء التطبيق والمجدول يعملان حتى عند قفل الشاشة",
                            color = MonoColors.WhiteSecondary,
                            fontSize = 11.sp
                        )
                    }
                    GlassPrimaryButton(
                        onClick = {
                            runCatching {
                                context.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }
                        }
                    ) { Text(if (batteryIgnored) "مفعّل" else "سماح", fontSize = 11.sp, fontWeight = FontWeight.Bold) }
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                GlassContainer(padding = 12.dp, modifier = Modifier.fillMaxWidth()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("4. المنبهات الدقيقة (المجدول التلقائي)", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                            Text(
                                if (exactAlarmGranted) "مفعّلة ✓ تصل الرسائل المجدولة في وقتها تماماً" else "فعّلها ليُرسل المساعد رسائله الدورية بدقة حتى في وضع السكون",
                                color = MonoColors.WhiteSecondary,
                                fontSize = 11.sp
                            )
                        }
                        GlassPrimaryButton(
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                }
                            }
                        ) { Text(if (exactAlarmGranted) "مفعّلة" else "سماح", fontSize = 11.sp, fontWeight = FontWeight.Bold) }
                    }
                }
            }

            GlassContainer(brightVariant = termuxInstalled && termuxPermissionGranted, padding = 12.dp, modifier = Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("5. جسر Termux الكامل (RUN_COMMAND)", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                            Text(
                                when {
                                    !termuxInstalled -> "تطبيق Termux غير مثبت."
                                    termuxPermissionGranted -> "الصلاحية ممنوحة ✓ — تأكد من تنفيذ أمر allow-external-apps مرة واحدة داخل Termux."
                                    else -> "يمنح المساعد وصولاً كاملاً لكل ملفات وأدوات Linux/ARM64 داخل Termux."
                                },
                                color = MonoColors.WhiteSecondary,
                                fontSize = 11.sp
                            )
                        }
                        if (termuxInstalled && !termuxPermissionGranted) {
                            GlassPrimaryButton(onClick = onRequestTermuxPermission) {
                                Text("منح", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }

                    if (termuxInstalled) {
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(0xF0050505))
                                    .border(1.dp, MonoColors.BorderHairline, RoundedCornerShape(10.dp))
                                    .padding(8.dp)
                            ) {
                                Text(TermuxBridgeManager.ALLOW_EXTERNAL_APPS_CMD, color = MonoColors.WhiteSecondary, fontFamily = FontFamily.Monospace, fontSize = 9.sp)
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                            GlassSecondaryButton(onClick = onCopyTermuxEnableCmd, modifier = Modifier.weight(1f)) {
                                Icon(Icons.Default.ContentCopy, null, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("نسخ أمر التفعيل", fontSize = 11.sp)
                            }
                            GlassSecondaryButton(onClick = onOpenTermuxApp) { Text("فتح Termux", fontSize = 11.sp) }
                            GlassSecondaryButton(
                                onClick = {
                                    context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                }
                            ) { Text("إعدادات الأذونات", fontSize = 10.sp) }
                        }
                    }
                }
            }

            Text(
                "ملاحظة لهاتف Realme GT Master Edition: فعّل «التشغيل التلقائي» لـ Monolith BOT واسمح بالإعدادات المقيدة لإمكانية الوصول لضمان عمل المجدول والتحكم الكامل دون توقف.",
                color = MonoColors.WhiteMuted,
                fontSize = 11.sp
            )
            Spacer(Modifier.height(10.dp))
        }
    }
}

/**
 * عارض الصور الكامل مع تكبير وتصغير طبيعي بأصبعين (Pinch-to-Zoom 1x..6x)
 * وتحريك سلس + نقر مزدوج للتكبير/الإرجاع + زر إعادة ضبط الحجم!
 */
@Composable
fun ImageLightboxDialog(
    attachment: AttachmentItem,
    onSave: () -> Unit,
    onShare: () -> Unit,
    onDismiss: () -> Unit
) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }

    fun clampOffset(candidate: Offset, targetScale: Float): Offset {
        if (targetScale <= 1f || containerSize.width == 0 || containerSize.height == 0) return Offset.Zero
        val maxX = (containerSize.width * (targetScale - 1f)) / 2f
        val maxY = (containerSize.height * (targetScale - 1f)) / 2f
        return Offset(
            x = candidate.x.coerceIn(-maxX, maxX),
            y = candidate.y.coerceIn(-maxY, maxY)
        )
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xF5000000))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .onSizeChanged { containerSize = it }
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onDoubleTap = { tapOffset ->
                                if (scale > 1.25f) {
                                    scale = 1f
                                    offset = Offset.Zero
                                } else {
                                    val targetScale = 2.6f
                                    val center = Offset(containerSize.width / 2f, containerSize.height / 2f)
                                    val next = (center - tapOffset) * (targetScale - 1f)
                                    scale = targetScale
                                    offset = clampOffset(next, targetScale)
                                }
                            }
                        )
                    }
                    .pointerInput(Unit) {
                        detectTransformGestures { centroid, pan, zoom, _ ->
                            val oldScale = scale
                            val newScale = (oldScale * zoom).coerceIn(1f, 6f)
                            val scaleChange = newScale / oldScale
                            val center = Offset(containerSize.width / 2f, containerSize.height / 2f)
                            val c = centroid - center
                            val next = if (newScale > 1f) {
                                (offset - c) * scaleChange + c + pan
                            } else {
                                Offset.Zero
                            }
                            scale = newScale
                            offset = clampOffset(next, newScale)
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Image(
                    painter = rememberAsyncImagePainter(File(attachment.localPath)),
                    contentDescription = attachment.displayName,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = offset.x
                            translationY = offset.y
                        }
                )
            }

            // شريط علوي ثابت فوق الصورة لا يتأثر بالتكبير
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .background(Color(0xA6000000))
                    .padding(horizontal = 14.dp, vertical = 14.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = attachment.displayName,
                        color = MonoColors.PureWhite,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "تكبير بأصبعين أو نقر مزدوج • ${(scale * 100).roundToInt()}%",
                        color = MonoColors.WhiteSecondary,
                        fontSize = 10.sp
                    )
                }
                if (scale > 1.05f) {
                    GlassSecondaryButton(onClick = { scale = 1f; offset = Offset.Zero }) {
                        Icon(Icons.Default.Refresh, "إعادة الحجم", modifier = Modifier.size(16.dp))
                    }
                }
                GlassSecondaryButton(onClick = onSave) { Text("حفظ", fontSize = 11.sp) }
                GlassSecondaryButton(onClick = onShare) { Text("مشاركة", fontSize = 11.sp) }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(MonoColors.PureWhite)
                ) {
                    Icon(Icons.Default.Close, "إغلاق", tint = MonoColors.PureBlack, modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}
