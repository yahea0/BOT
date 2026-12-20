package com.yahea.bot.ui.screens

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.rememberAsyncImagePainter
import com.yahea.bot.automation.TermuxBridgeManager
import com.yahea.bot.data.AttachmentItem
import com.yahea.bot.data.BotEntity
import com.yahea.bot.data.GeminiModelEntity
import com.yahea.bot.data.KeyStatus
import com.yahea.bot.data.ModelCapabilityResolver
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
                                        "• ضغط لقطات الشاشة بتقنية WebP (~20KB).\n" +
                                        "• تفضيل IPv4 FastDNS + HTTP/2 لتسريع التبادل.",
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
    onDismiss: () -> Unit
) {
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
    val activePlan by viewModel.activeTaskPlan.collectAsState()

    var cmdInput by remember { mutableStateOf("") }
    var termuxCmdInput by remember { mutableStateOf("") }
    var selectedTab by remember { mutableIntStateOf(0) }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        GlassContainer(shape = RoundedCornerShape(22.dp), padding = 14.dp, modifier = Modifier.fillMaxWidth(0.95f).fillMaxSize(0.91f)) {
            Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Terminal, null, tint = MonoColors.PureWhite, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("الترسانة: الطرفية، Termux والذاكرة", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    IconButton(onClick = {
                        viewModel.refreshWorkspaceFiles()
                        viewModel.inspectToolchain()
                        if (selectedTab == 1) viewModel.refreshTermuxStatus(runLiveProbe = true)
                    }) { Icon(Icons.Default.Refresh, "تحديث", tint = MonoColors.PureWhite) }
                    IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, "إغلاق", tint = MonoColors.PureWhite) }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.fillMaxWidth()) {
                    GlassContainer(brightVariant = selectedTab == 0, padding = 7.dp, onClick = { selectedTab = 0 }, modifier = Modifier.weight(1f)) {
                        Text("طرفية (${files.size})", color = MonoColors.PureWhite, fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1, modifier = Modifier.align(Alignment.Center))
                    }
                    GlassContainer(
                        brightVariant = selectedTab == 1,
                        padding = 7.dp,
                        onClick = {
                            selectedTab = 1
                            if (termuxInstalled && termuxPermGranted) viewModel.refreshTermuxStatus(runLiveProbe = true)
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            if (termuxInstalled && termuxPermGranted) "Termux ✓" else "Termux",
                            color = MonoColors.PureWhite,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            modifier = Modifier.align(Alignment.Center)
                        )
                    }
                    GlassContainer(brightVariant = selectedTab == 2, padding = 7.dp, onClick = { selectedTab = 2; viewModel.inspectToolchain() }, modifier = Modifier.weight(1f)) {
                        Text("الأدوات", color = MonoColors.PureWhite, fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1, modifier = Modifier.align(Alignment.Center))
                    }
                    GlassContainer(brightVariant = selectedTab == 3, padding = 7.dp, onClick = { selectedTab = 3 }, modifier = Modifier.weight(1f)) {
                        Text("الذاكرة (${memories.size})", color = MonoColors.PureWhite, fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1, modifier = Modifier.align(Alignment.Center))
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
                                GlassContainer(padding = 10.dp, modifier = Modifier.fillMaxWidth()) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(f.name, color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(FileUtils.formatFileSize(f.length()), color = MonoColors.WhiteMuted, fontSize = 10.sp)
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
                                    "android_build" to "بناء APK (aapt2/d8/apksigner/android.jar)",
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
                                Text("تثبيت/إصلاح كل الأدوات المدمجة (Pyodide + TS + esbuild + android.jar)", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                            GlassSecondaryButton(onClick = { viewModel.installToolchainAsset("install_pyodide") }, enabled = !isInstalling, modifier = Modifier.fillMaxWidth()) {
                                Text("تنزيل نواة Python 3 (Pyodide 0.27.5 WASM)", fontSize = 12.sp)
                            }
                            GlassSecondaryButton(onClick = { viewModel.installToolchainAsset("install_typescript") }, enabled = !isInstalling, modifier = Modifier.fillMaxWidth()) {
                                Text("تنزيل TypeScript 5.6 + كامل مكتبات ES2022 وDOM", fontSize = 12.sp)
                            }
                            GlassSecondaryButton(onClick = { viewModel.installToolchainAsset("install_esbuild") }, enabled = !isInstalling, modifier = Modifier.fillMaxWidth()) {
                                Text("تنزيل محزّم esbuild-wasm (0.28.2)", fontSize = 12.sp)
                            }
                            GlassSecondaryButton(onClick = { viewModel.installToolchainAsset("install_android_jar") }, enabled = !isInstalling, modifier = Modifier.fillMaxWidth()) {
                                Text("تنزيل android.jar (API 33)", fontSize = 12.sp)
                            }
                            Text(
                                "ملاحظة تقنية: مترجم Java (ecj) وd8/dx من Maven يحتويان بايتكود JVM .class وليس DEX؛ لذلك يُفضّل بناء تطبيقات Java وAPK عبر تبويب Termux (حزمة android_build) حيث تعمل بأداء ARM64 أصلي بدون قيود SELinux.",
                                color = MonoColors.WhiteMuted,
                                fontSize = 11.sp,
                                lineHeight = 16.sp
                            )
                        }
                    }

                    else -> {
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

                            if (memories.isEmpty()) {
                                item(key = "empty-mem") {
                                    GlassContainer(padding = 14.dp, modifier = Modifier.fillMaxWidth()) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Icon(Icons.Default.Psychology, null, tint = MonoColors.WhiteSecondary)
                                            Spacer(Modifier.width(8.dp))
                                            Text("الذاكرة الدائمة فارغة حالياً. يحفظ المساعد فيها مشاريعك وتفضيلاتك تلقائياً أو عند طلبك.", color = MonoColors.WhiteSecondary, fontSize = 12.sp)
                                        }
                                    }
                                }
                            } else {
                                items(memories, key = { it.id }) { mem ->
                                    GlassContainer(padding = 10.dp, modifier = Modifier.fillMaxWidth()) {
                                        Row(verticalAlignment = Alignment.Top) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text("[#${mem.id} • ${mem.category} • ${mem.importance}/10] ${mem.title}", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                                                Spacer(Modifier.height(3.dp))
                                                Text(mem.content, color = MonoColors.WhiteSecondary, fontSize = 11.sp)
                                                if (mem.tags.isNotBlank()) Text("#${mem.tags}", color = MonoColors.WhiteMuted, fontSize = 10.sp)
                                            }
                                            IconButton(onClick = { viewModel.deleteMemory(mem.id) }) {
                                                Icon(Icons.Default.Delete, "حذف", tint = MonoColors.WhiteSecondary, modifier = Modifier.size(18.dp))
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
                Text("صلاحيات التحكم والخلفية وTermux", fontWeight = FontWeight.Bold, fontSize = 16.sp, modifier = Modifier.weight(1f))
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
                            if (batteryIgnored) "مفعّل • لن يُغلق النظام التطبيق أثناء المهام الطويلة" else "فعّله لضمان بقاء التطبيق يعمل لساعات حتى بعد إغلاق الواجهة",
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

            GlassContainer(brightVariant = termuxInstalled && termuxPermissionGranted, padding = 12.dp, modifier = Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("4. جسر Termux الكامل (RUN_COMMAND)", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 13.sp)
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
                "ملاحظة لهاتف Realme GT Master Edition: لتفعيل التحكم بالهاتف، افتح معلومات التطبيق > الثلاث نقاط بالأعلى > السماح بالإعدادات المقيدة، وفعّل التشغيل التلقائي في الخلفية لـ Monolith BOT وTermux.",
                color = MonoColors.WhiteMuted,
                fontSize = 11.sp
            )
            Spacer(Modifier.height(10.dp))
        }
    }
}

@Composable
fun ImageLightboxDialog(
    attachment: AttachmentItem,
    onSave: () -> Unit,
    onShare: () -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(modifier = Modifier.fillMaxSize().background(Color(0xF0000000)).padding(16.dp)) {
            Image(
                painter = rememberAsyncImagePainter(File(attachment.localPath)),
                contentDescription = attachment.displayName,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize().align(Alignment.Center)
            )
            Row(modifier = Modifier.align(Alignment.TopEnd).padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GlassSecondaryButton(onClick = onSave) { Text("حفظ", fontSize = 12.sp) }
                GlassSecondaryButton(onClick = onShare) { Text("مشاركة", fontSize = 12.sp) }
                IconButton(onClick = onDismiss, modifier = Modifier.clip(CircleShape).background(MonoColors.PureWhite)) {
                    Icon(Icons.Default.Close, null, tint = MonoColors.PureBlack)
                }
            }
        }
    }
}
