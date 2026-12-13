package com.yahea.bot.ui.screens

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Speed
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.rememberAsyncImagePainter
import com.yahea.bot.data.AttachmentItem
import com.yahea.bot.data.BotEntity
import com.yahea.bot.data.GeminiModelEntity
import com.yahea.bot.data.KeyStatus
import com.yahea.bot.data.ModelCapabilityResolver
import com.yahea.bot.data.ThinkingLevelOption
import com.yahea.bot.data.ThinkingSupportType
import com.yahea.bot.ui.MainViewModel
import com.yahea.bot.ui.theme.GlassContainer
import com.yahea.bot.ui.theme.GlassPrimaryButton
import com.yahea.bot.ui.theme.GlassSecondaryButton
import com.yahea.bot.ui.theme.MonoColors
import java.io.File
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt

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
    onDismiss: () -> Unit
) {
    val apiKeys by viewModel.apiKeys.collectAsState()
    val models by viewModel.models.collectAsState()
    val isFetching by viewModel.isFetchingModels.collectAsState()
    val isTesting by viewModel.isTestingKeys.collectAsState()
    val currentRelay by viewModel.customRelayUrl.collectAsState()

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
                Text("مفاتيح Gemini والنماذج والاتصال", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = MonoColors.PureWhite)
                Spacer(Modifier.weight(1f))
                IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, null, tint = MonoColors.PureWhite) }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                GlassContainer(
                    brightVariant = selectedTab == 0,
                    padding = 10.dp,
                    onClick = { selectedTab = 0 },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        "المفاتيح (${apiKeys.size})",
                        color = MonoColors.PureWhite,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp,
                        modifier = Modifier.align(Alignment.Center)
                    )
                }
                GlassContainer(
                    brightVariant = selectedTab == 1,
                    padding = 10.dp,
                    onClick = { selectedTab = 1 },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        "النماذج (${models.size})",
                        color = MonoColors.PureWhite,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp,
                        modifier = Modifier.align(Alignment.Center)
                    )
                }
                GlassContainer(
                    brightVariant = selectedTab == 2,
                    padding = 10.dp,
                    onClick = { selectedTab = 2 },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        "السرعة/الوسيط",
                        color = MonoColors.PureWhite,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp,
                        modifier = Modifier.align(Alignment.Center)
                    )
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
                        Text(
                            "نشط: $activeCount  •  استراحة: $cdCount  •  نفد يومياً: $exhCount  •  تالف: $invCount",
                            color = MonoColors.WhiteSecondary,
                            fontSize = 12.sp
                        )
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
                        ) {
                            Text("حفظ المفاتيح", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        }
                        GlassSecondaryButton(
                            onClick = { keyFilePicker.launch(arrayOf("text/plain", "*/*")) }
                        ) {
                            Icon(Icons.Default.UploadFile, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("ملف .txt", fontSize = 12.sp)
                        }
                    }

                    Spacer(Modifier.height(8.dp))

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                        GlassSecondaryButton(
                            onClick = { viewModel.testAllKeys() },
                            enabled = !isTesting && apiKeys.isNotEmpty(),
                            modifier = Modifier.weight(1f)
                        ) {
                            if (isTesting) {
                                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = MonoColors.PureWhite)
                            } else {
                                Text("فحص الكل", fontSize = 11.sp)
                            }
                        }
                        GlassSecondaryButton(
                            onClick = { viewModel.resetKeyCooldowns() },
                            enabled = apiKeys.isNotEmpty(),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("تصفير الاستراحة", fontSize = 11.sp)
                        }
                        GlassSecondaryButton(
                            onClick = { viewModel.deleteInvalidKeys() },
                            enabled = invCount > 0,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("حذف التالف", fontSize = 11.sp)
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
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
                                        Text(
                                            "$statusAr • نجاح: ${key.successCount} • فشل: ${key.failCount}",
                                            color = MonoColors.WhiteSecondary,
                                            fontSize = 11.sp
                                        )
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
                    GlassPrimaryButton(
                        onClick = { viewModel.fetchAvailableModels() },
                        enabled = !isFetching,
                        modifier = Modifier.fillMaxWidth()
                    ) {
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
                            it.modelId.contains(modelSearch, ignoreCase = true) ||
                                it.displayName.contains(modelSearch, ignoreCase = true)
                        }
                    }

                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        items(filteredModels, key = { it.modelId }) { m ->
                            val spec = ModelCapabilityResolver.resolveThinkingSpec(m)
                            GlassContainer(padding = 12.dp, modifier = Modifier.fillMaxWidth()) {
                                Column {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(m.displayName, color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.weight(1f))
                                        if (spec.type != ThinkingSupportType.NONE) {
                                            Surface(
                                                color = MonoColors.PureWhite,
                                                shape = RoundedCornerShape(8.dp)
                                            ) {
                                                Text(
                                                    text = if (spec.type == ThinkingSupportType.LEVEL) "مستويات تفكير" else "ميزانية تفكير",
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
                                    Text(
                                        "السياق: ${m.inputTokenLimit} • الإخراج: ${m.outputTokenLimit}",
                                        color = MonoColors.WhiteMuted,
                                        fontSize = 11.sp
                                    )
                                }
                            }
                        }
                    }
                }

                else -> {
                    Column(
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        GlassContainer(brightVariant = true, padding = 14.dp, modifier = Modifier.fillMaxWidth()) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Default.Speed, null, tint = MonoColors.PureWhite, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text("مسرّع الشبكات الضعيفة المدمج (نشط تلقائياً)", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                }
                                Text(
                                    "• ضغط لقطات الشاشة بتقنية WebP فائقة الخفة (~20KB) بدلاً من 300KB.\n" +
                                        "• حذف اللقطات القديمة تلقائياً في الخطوات المتكررة.\n" +
                                        "• تفضيل اتصال HTTP/2 + IPv4 FastDNS لمنع تأخر استجابة الشبكة.\n" +
                                        "• بث حي SSE للردود والتفكير بدون انتظار اكتمال الإجابة.",
                                    color = MonoColors.WhiteSecondary,
                                    fontSize = 12.sp,
                                    lineHeight = 18.sp
                                )
                            }
                        }

                        GlassContainer(padding = 14.dp, modifier = Modifier.fillMaxWidth()) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("وسيط تسريع اختياري (Cloudflare Worker / Edge Relay)", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                Text(
                                    "إذا أنشأت وسيط Cloudflare Worker خاصاً بك لنقل البيانات بين هاتفك وجوجل بأقصى سرعة، ضع رابطه هنا (اتركه فارغاً للاتصال المباشر المسرّع):",
                                    color = MonoColors.WhiteSecondary,
                                    fontSize = 11.sp
                                )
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
                                    GlassPrimaryButton(
                                        onClick = { viewModel.saveCustomRelayUrl(relayInput) },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text("حفظ الوسيط", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    }
                                    GlassSecondaryButton(
                                        onClick = {
                                            relayInput = ""
                                            viewModel.saveCustomRelayUrl("")
                                        }
                                    ) {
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
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.80f)
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text("إدارة البوتات", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                GlassSecondaryButton(onClick = onClearHistory) {
                    Text("مسح سجل البوت الحالي", fontSize = 11.sp)
                }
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
                    GlassContainer(
                        brightVariant = isSelected,
                        padding = 12.dp,
                        onClick = { onSelectBot(bot.id) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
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
                            IconButton(onClick = { onEditBot(bot) }) {
                                Icon(Icons.Default.Edit, "تعديل", tint = MonoColors.PureWhite, modifier = Modifier.size(18.dp))
                            }
                            IconButton(onClick = { onDeleteBot(bot.id) }) {
                                Icon(Icons.Default.Delete, "حذف", tint = MonoColors.WhiteSecondary, modifier = Modifier.size(18.dp))
                            }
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
    var liveVision by remember { mutableStateOf(existingBot?.liveVisionEnabled ?: false) }
    var voiceReplies by remember { mutableStateOf(existingBot?.voiceRepliesEnabled ?: true) }

    val selectedModelMeta = availableModels.firstOrNull { it.modelId.equals(selectedModelId, ignoreCase = true) }
    val thinkingSpec = ModelCapabilityResolver.resolveThinkingSpec(selectedModelId, selectedModelMeta?.supportsThinking)
    val supportsSampling = ModelCapabilityResolver.supportsSamplingParams(selectedModelId)
    val maxContextAllowed = (selectedModelMeta?.inputTokenLimit ?: 1_000_000).coerceIn(16_384, 2_000_000)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        GlassContainer(
            shape = RoundedCornerShape(24.dp),
            padding = 16.dp,
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .fillMaxHeight(0.90f)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = if (existingBot == null) "إنشاء بوت جديد" else "تعديل البوت وذكاء النموذج",
                        color = MonoColors.PureWhite,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, null, tint = MonoColors.PureWhite) }
                }

                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("اسم البوت") },
                    singleLine = true,
                    colors = monoFieldColors(),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("وصف البوت") },
                    maxLines = 2,
                    colors = monoFieldColors(),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = systemPrompt,
                    onValueChange = { systemPrompt = it },
                    label = { Text("التعليمات والشخصية (System Prompt)") },
                    minLines = 3,
                    maxLines = 5,
                    colors = monoFieldColors(),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = selectedModelId,
                    onValueChange = { selectedModelId = it },
                    label = { Text("معرّف النموذج المختار من Gemini") },
                    singleLine = true,
                    colors = monoFieldColors(),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )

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
                        else availableModels.filter {
                            it.modelId.contains(modelFilter, ignoreCase = true) ||
                                it.displayName.contains(modelFilter, ignoreCase = true)
                        }
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        filtered.forEach { m ->
                            val active = m.modelId == selectedModelId
                            Surface(
                                color = if (active) MonoColors.PureWhite else MonoColors.GlassFrostSubtle,
                                shape = RoundedCornerShape(12.dp),
                                border = BorderStroke(1.dp, if (active) MonoColors.PureWhite else MonoColors.BorderSoft),
                                modifier = Modifier.clickable { selectedModelId = m.modelId }
                            ) {
                                Text(
                                    text = m.modelId,
                                    color = if (active) MonoColors.PureBlack else MonoColors.PureWhite,
                                    fontSize = 11.sp,
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp)
                                )
                            }
                        }
                    }
                }

                // قسم ذكاء النموذج الأصلي (يظهر فقط إذا دعم النموذج التفكير حقيقةً)
                if (thinkingSpec.type == ThinkingSupportType.LEVEL && thinkingSpec.supportedLevels.isNotEmpty()) {
                    HorizontalDivider(color = MonoColors.BorderHairline)
                    Text("مستوى ذكاء النموذج (Thinking Level)", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        thinkingSpec.supportedLevels.forEach { lvl ->
                            val isSelected = thinkingLevel == lvl ||
                                (thinkingLevel !in thinkingSpec.supportedLevels && lvl == thinkingSpec.defaultLevel)
                            Surface(
                                color = if (isSelected) MonoColors.PureWhite else MonoColors.GlassFrostSubtle,
                                shape = RoundedCornerShape(12.dp),
                                border = BorderStroke(1.dp, MonoColors.BorderBright),
                                modifier = Modifier.clickable { thinkingLevel = lvl }
                            ) {
                                Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                                    Text(
                                        lvl.labelAr,
                                        color = if (isSelected) MonoColors.PureBlack else MonoColors.PureWhite,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                        }
                    }
                    SwitchRow("إظهار ملخص التفكير الداخلي", includeThoughts) { includeThoughts = it }
                } else if (thinkingSpec.type == ThinkingSupportType.BUDGET) {
                    HorizontalDivider(color = MonoColors.BorderHairline)
                    Text("ميزانية التفكير الحقيقية (Thinking Budget)", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GlassSecondaryButton(
                            onClick = { thinkingBudget = -1 },
                            modifier = Modifier.weight(1f)
                        ) { Text(if (thinkingBudget == -1) "✓ تلقائي (-1)" else "تلقائي (-1)", fontSize = 11.sp) }

                        if (thinkingSpec.supportsOffBudget) {
                            GlassSecondaryButton(
                                onClick = { thinkingBudget = 0 },
                                modifier = Modifier.weight(1f)
                            ) { Text(if (thinkingBudget == 0) "✓ إيقاف (0)" else "إيقاف (0)", fontSize = 11.sp) }
                        }
                    }
                    val sliderVal = if (thinkingBudget <= 0) thinkingSpec.minBudget.toFloat() else thinkingBudget.toFloat()
                    Text(
                        text = when (thinkingBudget) {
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
                        colors = SliderDefaults.colors(
                            thumbColor = MonoColors.PureWhite,
                            activeTrackColor = MonoColors.PureWhite,
                            inactiveTrackColor = MonoColors.BorderSoft
                        )
                    )
                    SwitchRow("إظهار ملخص التفكير الداخلي", includeThoughts) { includeThoughts = it }
                }

                // تحديد سياق النموذج حتى مليون توكن
                HorizontalDivider(color = MonoColors.BorderHairline)
                Text(
                    "سياق الذاكرة المرسلة (Context Window): ${NumberFormat.getNumberInstance(Locale.US).format(contextTokens)} توكن",
                    color = MonoColors.PureWhite,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val presets = listOf(
                        "32K" to 32_768,
                        "128K" to 131_072,
                        "512K" to 524_288,
                        "1M (أقصى سياق)" to minOf(1_000_000, maxContextAllowed)
                    )
                    presets.forEach { (label, value) ->
                        val active = contextTokens == value
                        Surface(
                            color = if (active) MonoColors.PureWhite else MonoColors.GlassFrostSubtle,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, MonoColors.BorderSoft),
                            modifier = Modifier.clickable { contextTokens = value }
                        ) {
                            Text(
                                label,
                                color = if (active) MonoColors.PureBlack else MonoColors.PureWhite,
                                fontSize = 11.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp)
                            )
                        }
                    }
                }
                Slider(
                    value = contextTokens.coerceIn(8192, maxContextAllowed).toFloat(),
                    onValueChange = { contextTokens = (it / 8192f).roundToInt().coerceAtLeast(1) * 8192 },
                    valueRange = 8192f..maxContextAllowed.toFloat(),
                    colors = SliderDefaults.colors(
                        thumbColor = MonoColors.PureWhite,
                        activeTrackColor = MonoColors.PureWhite,
                        inactiveTrackColor = MonoColors.BorderSoft
                    )
                )

                if (supportsSampling) {
                    SwitchRow("تخصيص درجة الإبداع (Temperature)", tempEnabled) { tempEnabled = it }
                    if (tempEnabled) {
                        Text("Temperature: ${String.format(Locale.US, "%.2f", tempValue)}", color = MonoColors.WhiteSecondary, fontSize = 12.sp)
                        Slider(
                            value = tempValue,
                            onValueChange = { tempValue = it },
                            valueRange = 0f..(selectedModelMeta?.maxTemperature ?: 2f),
                            colors = SliderDefaults.colors(
                                thumbColor = MonoColors.PureWhite,
                                activeTrackColor = MonoColors.PureWhite
                            )
                        )
                    }
                }

                HorizontalDivider(color = MonoColors.BorderHairline)
                SwitchRow("الاتصال بالإنترنت والبحث", webSearch) { webSearch = it }
                SwitchRow("التحكم الكامل بالهاتف والنقر", phoneControl) { phoneControl = it }
                SwitchRow("الرؤية اللحظية للشاشة", liveVision) { liveVision = it }
                SwitchRow("الرد الصوتي التلقائي", voiceReplies) { voiceReplies = it }

                Spacer(Modifier.height(6.dp))
                GlassPrimaryButton(
                    onClick = {
                        onSave(
                            name,
                            description,
                            systemPrompt,
                            selectedModelId,
                            thinkingLevel,
                            thinkingBudget,
                            includeThoughts,
                            if (supportsSampling && tempEnabled) tempValue else null,
                            contextTokens,
                            webSearch,
                            phoneControl,
                            liveVision,
                            voiceReplies
                        )
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("حفظ الإعدادات", fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun SwitchRow(title: String, checked: Boolean, onChanged: (Boolean) -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
    ) {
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
    onToggleHud: () -> Unit,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = Color(0xF50A0A0A),
        contentColor = MonoColors.PureWhite
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("صلاحيات التحكم والخلفية (Android 13)", fontWeight = FontWeight.Bold, fontSize = 16.sp, modifier = Modifier.weight(1f))
                IconButton(onClick = onRefresh) { Icon(Icons.Default.Refresh, "تحديث", tint = MonoColors.PureWhite) }
            }

            GlassContainer(padding = 12.dp, modifier = Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("1. خدمة إمكانية الوصول (التحكم ورؤية الشاشة)", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        Text(
                            if (accessibilityEnabled) "مفعّلة وجاهزة للنقر والسحب والرؤية" else "مطلوبة ليتمكن المساعد من رؤية الشاشة والنقر كالإنسان",
                            color = MonoColors.WhiteSecondary,
                            fontSize = 11.sp
                        )
                    }
                    GlassPrimaryButton(
                        onClick = {
                            context.startActivity(
                                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                    ) {
                        Text(if (accessibilityEnabled) "مفعّلة" else "تفعيل", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }

            GlassContainer(padding = 12.dp, modifier = Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("2. الظهور فوق التطبيقات (النافذة الزجاجية العائمة)", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        Text(
                            if (overlayEnabled) "مفعّلة" else "مطلوبة لإظهار كبسولة التحدث والرؤية فوق أي تطبيق",
                            color = MonoColors.WhiteSecondary,
                            fontSize = 11.sp
                        )
                    }
                    GlassPrimaryButton(
                        onClick = {
                            if (overlayEnabled) {
                                onToggleHud()
                            } else {
                                context.startActivity(
                                    Intent(
                                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        Uri.parse("package:${context.packageName}")
                                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        }
                    ) {
                        Text(
                            when {
                                !overlayEnabled -> "سماح"
                                isHudRunning -> "إيقاف HUD"
                                else -> "تشغيل HUD"
                            },
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            GlassContainer(padding = 12.dp, modifier = Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("3. العمل في الخلفية لساعات (استثناء البطارية)", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        Text(
                            if (batteryIgnored) "مفعّل • لن يُغلق النظام التطبيق أثناء المهام الطويلة"
                            else "فعّله لضمان بقاء التطبيق يعمل لساعات حتى بعد إغلاق الواجهة",
                            color = MonoColors.WhiteSecondary,
                            fontSize = 11.sp
                        )
                    }
                    GlassPrimaryButton(
                        onClick = {
                            runCatching {
                                context.startActivity(
                                    Intent(
                                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                        Uri.parse("package:${context.packageName}")
                                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        }
                    ) {
                        Text(if (batteryIgnored) "مفعّل" else "سماح", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }

            Text(
                "ملاحظة لهاتف Realme GT Master Edition: لتفعيل التحكم بالهاتف، افتح معلومات التطبيق > الثلاث نقاط بالأعلى > السماح بالإعدادات المقيدة، وفعّل التشغيل التلقائي (Auto Launch) في الخلفية.",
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
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xF0000000))
                .padding(16.dp)
        ) {
            Image(
                painter = rememberAsyncImagePainter(File(attachment.localPath)),
                contentDescription = attachment.displayName,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .align(Alignment.Center)
            )
            Row(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                GlassSecondaryButton(onClick = onSave) { Text("حفظ", fontSize = 12.sp) }
                GlassSecondaryButton(onClick = onShare) { Text("مشاركة", fontSize = 12.sp) }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(MonoColors.PureWhite)
                ) {
                    Icon(Icons.Default.Close, null, tint = MonoColors.PureBlack)
                }
            }
        }
    }
}
