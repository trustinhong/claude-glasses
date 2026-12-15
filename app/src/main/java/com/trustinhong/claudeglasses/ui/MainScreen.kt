package com.trustinhong.claudeglasses.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.meta.wearable.dat.core.types.RegistrationState
import com.trustinhong.claudeglasses.Assistant
import com.trustinhong.claudeglasses.ChatItem
import com.trustinhong.claudeglasses.voice.VoiceSettings
import com.trustinhong.claudeglasses.update.UpdateState
import com.trustinhong.claudeglasses.update.Updater
import kotlin.math.roundToInt
import com.trustinhong.claudeglasses.claude.ClaudeModel
import com.trustinhong.claudeglasses.Phase
import com.trustinhong.claudeglasses.FixAction
import com.trustinhong.claudeglasses.LinkHint
import com.trustinhong.claudeglasses.PhotoAction
import kotlinx.coroutines.delay

private val Clay = Color(0xFFD97757)
private val Ink = Color(0xFF1F1E1D)
private val Paper = Color(0xFFFAF9F5)

@Composable
fun MainScreen(
    viewModel: Assistant,
    updater: Updater,
    onConnectGlasses: () -> Unit,
    onDisconnectGlasses: () -> Unit,
    onFix: (FixAction) -> Unit,
    onCameraToggle: (Boolean) -> Unit,
    onCameraTest: () -> Unit,
    onGlassesModeToggle: (Boolean) -> Unit,
) {
  val ui by viewModel.ui.collectAsStateWithLifecycle()
  val voiceSettings by viewModel.voiceSettings.collectAsStateWithLifecycle()
  val update by updater.state.collectAsStateWithLifecycle()
  var showSettings by rememberSaveable { mutableStateOf(false) }

  MaterialTheme(colorScheme = lightColorScheme(primary = Clay, background = Paper, surface = Color.White)) {
    Box(Modifier.fillMaxSize().background(Paper).safeDrawingPadding()) {
      Column(Modifier.fillMaxSize().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Text("Claude 안경", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Ink)
          Spacer(Modifier.width(8.dp))
          Text(ui.model.label, fontSize = 12.sp, color = Color.Gray)
          Spacer(Modifier.weight(1f))
          if (!showSettings && ui.messages.isNotEmpty()) {
            TextButton(onClick = viewModel::newConversation) { Text("새 대화", color = Color.Gray) }
          }
          TextButton(onClick = { showSettings = !showSettings }) {
            Text(if (showSettings) "닫기" else "설정")
          }
        }

        if ((update.available || update.downloading) && !update.installing) {
          UpdateBanner(update, onUpdate = updater::downloadAndInstall)
          update.message?.let { Text(it, fontSize = 13.sp, color = Ink) }
          Spacer(Modifier.height(8.dp))
        }

        if (showSettings) {
          // 설정 화면 (스크롤)
          Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
            ModelCard(selected = ui.model, onSelect = viewModel::setModel)
            Spacer(Modifier.height(8.dp))
            VoiceCard(
                settings = voiceSettings,
                onEngine = viewModel::setTtsEngine,
                onVoice = viewModel::setTtsVoice,
                onRate = viewModel::setTtsRate,
                onPreview = viewModel::previewVoice,
            )
            Spacer(Modifier.height(8.dp))
            Card(colors = CardDefaults.cardColors(containerColor = Color.White)) {
              Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                  Text("안경 마이크로 듣기", fontWeight = FontWeight.Bold)
                  Text(
                      "말을 잘 못 알아들으면 꺼 보세요. 끄면 휴대폰 마이크로 들어요 (휴대폰이 가까이 있어야 해요)",
                      fontSize = 12.sp,
                      color = Color.Gray,
                  )
                }
                Switch(checked = ui.useGlassesMic, onCheckedChange = viewModel::setUseGlassesMic)
              }
            }
            Spacer(Modifier.height(8.dp))
            GlassesCard(
                registration = ui.registration,
                buttonLink = ui.buttonLink,
                sdkReady = ui.sdkReady,
                cameraOn = ui.cameraOn,
                cameraBusy = ui.cameraBusy,
                continuous = ui.continuous,
                glassesMode = ui.glassesMode,
                onConnect = onConnectGlasses,
                onDisconnect = onDisconnectGlasses,
                linkHint = ui.linkHint,
                reconnecting = ui.reconnecting,
                onFix = onFix,
                onCameraToggle = onCameraToggle,
                onContinuousToggle = viewModel::setContinuous,
                onGlassesModeToggle = onGlassesModeToggle,
                showDisconnect = true,
            )
            Spacer(Modifier.height(8.dp))
            UpdateCard(update, onCheck = { updater.check(manual = true) }, onUpdate = updater::downloadAndInstall)
            Spacer(Modifier.height(8.dp))
            CameraTestCard(
                "사진 버튼 연결: ${ui.buttonLink}" + (ui.cameraTest?.let { "\n$it" } ?: ""),
                ui.cameraTesting,
                onCameraTest,
            )
            Spacer(Modifier.height(8.dp))
            // API 키는 거의 바꿀 일이 없어서 맨 아래에 접어 둡니다.
            var showKey by remember { mutableStateOf(false) }
            if (showKey || !ui.hasApiKey) {
              ApiKeyCard(
                  hasKey = ui.hasApiKey,
                  onSave = {
                    viewModel.saveApiKey(it)
                    showKey = false
                  },
              )
            } else {
              TextButton(onClick = { showKey = true }) { Text("Claude API 키 바꾸기", color = Color.Gray) }
            }
            Spacer(Modifier.height(16.dp))
          }
        } else {
          if (!ui.hasApiKey) {
            ApiKeyCard(hasKey = false, onSave = viewModel::saveApiKey)
            Spacer(Modifier.height(8.dp))
          }
          StatusLine(
              registration = ui.registration,
              buttonLink = ui.buttonLink,
              sdkReady = ui.sdkReady,
              glassesMode = ui.glassesMode,
              onConnect = onConnectGlasses,
              linkHint = ui.linkHint,
              reconnecting = ui.reconnecting,
              onFix = onFix,
          )
          Spacer(Modifier.height(8.dp))
          Conversation(ui.messages, ui.partial, Modifier.weight(1f).fillMaxWidth())

          // 아래 한 줄: 카메라 · 글 입력 · 마이크(또는 보내기)
          if (ui.phase != Phase.IDLE) {
            Text(
                when (ui.phase) {
                  Phase.LISTENING -> if (ui.usingGlassesMic) "듣는 중… (안경 마이크)" else "듣는 중…"
                  Phase.THINKING -> "생각 중…"
                  else -> "말하는 중… (버튼을 누르면 멈춰요)"
                },
                fontSize = 13.sp,
                color = Clay,
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
          }
          if (ui.photoPending) {
            Text(
                "이 사진으로 뭘 할까요? (말이나 글로 물어봐도 돼요)",
                fontSize = 13.sp,
                color = Color.Gray,
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            )
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              PhotoAction.entries.forEach { action ->
                OutlinedButton(
                    onClick = { viewModel.onPhotoAction(action) },
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                ) {
                  Text(action.label, color = Clay, fontSize = 15.sp)
                }
              }
            }
          }
          Spacer(Modifier.height(6.dp))
          var typed by rememberSaveable { mutableStateOf("") }
          Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = viewModel::onPhotoShortcut, enabled = ui.phase == Phase.IDLE) {
              Icon(
                  Icons.Filled.PhotoCamera,
                  contentDescription = "안경으로 찍어 물어보기",
                  tint = if (ui.phase == Phase.IDLE) Clay else Color.LightGray,
              )
            }
            OutlinedTextField(
                value = typed,
                onValueChange = { typed = it },
                placeholder = { Text("글로 물어보기", color = Color.Gray) },
                maxLines = 3,
                shape = RoundedCornerShape(24.dp),
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            if (typed.isNotBlank()) {
              Button(
                  onClick = {
                    viewModel.sendText(typed)
                    typed = ""
                  }
              ) {
                Text("보내기")
              }
            } else {
              TalkButton(ui.phase, onClick = viewModel::onTalkButton)
            }
          }
        }
      }

      ui.notice?.let { msg ->
        LaunchedEffect(msg) {
          delay(4_000)
          viewModel.clearNotice()
        }
        Snackbar(
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 96.dp, start = 16.dp, end = 16.dp),
            action = { TextButton(onClick = viewModel::clearNotice) { Text("확인") } },
        ) {
          Text(msg)
        }
      }
    }
  }
}

@Composable
private fun ApiKeyCard(hasKey: Boolean, onSave: (String) -> Unit) {
  var key by remember { mutableStateOf("") }
  Card(colors = CardDefaults.cardColors(containerColor = Color.White)) {
    Column(Modifier.padding(16.dp)) {
      Text("Claude API 키", fontWeight = FontWeight.Bold)
      Text(
          if (hasKey) "저장된 키가 있어요. 바꾸려면 새 키를 넣으세요."
          else "console.anthropic.com 에서 만든 키(sk-ant-로 시작)를 붙여넣으세요. 이 폰에만 저장돼요.",
          fontSize = 13.sp,
      )
      Spacer(Modifier.height(8.dp))
      OutlinedTextField(
          value = key,
          onValueChange = { key = it },
          singleLine = true,
          placeholder = { Text("sk-ant-...") },
          visualTransformation = PasswordVisualTransformation(),
          modifier = Modifier.fillMaxWidth(),
      )
      Spacer(Modifier.height(8.dp))
      Button(onClick = { onSave(key) }, enabled = key.isNotBlank()) { Text("저장") }
    }
  }
}

@Composable
private fun ModelCard(selected: ClaudeModel, onSelect: (ClaudeModel) -> Unit) {
  Card(colors = CardDefaults.cardColors(containerColor = Color.White)) {
    Column(Modifier.padding(16.dp)) {
      Text("모델 선택", fontWeight = FontWeight.Bold)
      ClaudeModel.entries.forEach { model ->
        Row(
            Modifier.fillMaxWidth().clickable { onSelect(model) }.padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
          RadioButton(selected = model == selected, onClick = { onSelect(model) })
          Column {
            Text(model.label)
            Text(model.description, fontSize = 12.sp, color = Color.Gray)
          }
        }
      }
    }
  }
}

/** 첫 화면 맨 위의 한 줄짜리 연결 상태. 자세한 내용과 스위치는 설정 화면에 있습니다. */
@Composable
private fun StatusLine(
    registration: RegistrationState,
    buttonLink: String,
    sdkReady: Boolean,
    glassesMode: Boolean,
    onConnect: () -> Unit,
    linkHint: LinkHint?,
    reconnecting: Boolean,
    onFix: (FixAction) -> Unit,
) {
  val registered = registration == RegistrationState.REGISTERED
  val live = registered && buttonLink.startsWith("켜짐")
  val trying = registered && buttonLink.contains("중")
  Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
    Box(
        Modifier.size(10.dp)
            .background(
                if (live) Color(0xFF3B8A3E) else if (trying) Color(0xFFE0A030) else Color(0xFFB0AEA5),
                CircleShape,
            )
    )
    Spacer(Modifier.width(8.dp))
    Text(
        when {
          !registered -> if (sdkReady) "안경이 연결되지 않았어요" else "권한 확인 중…"
          live -> "클로드 연결됨"
          trying -> "안경에 연결하는 중…"
          !glassesMode -> "클로드 꺼 둠 · 메타만 사용 중"
          else -> "안경과 연결 안 됨"
        },
        fontSize = 14.sp,
        color = Ink,
        modifier = Modifier.weight(1f),
    )
    if (!registered && !reconnecting) {
      Button(onClick = onConnect, enabled = sdkReady && registration != RegistrationState.REGISTERING) {
        Text("안경 연결")
      }
    }
  }
  if (linkHint != null && !live) LinkHintBox(linkHint, reconnecting, onFix)
}

/** 연결이 안 될 때: 어디서 막혔는지 쉬운 말 + 고치는 버튼 */
@Composable
private fun LinkHintBox(hint: LinkHint, reconnecting: Boolean, onFix: (FixAction) -> Unit) {
  Column(
      Modifier.fillMaxWidth()
          .padding(top = 6.dp)
          .background(Color(0xFFFFF4E5), RoundedCornerShape(10.dp))
          .padding(12.dp)
  ) {
    Text(hint.text, fontSize = 13.sp, color = Ink)
    if (reconnecting) {
      Spacer(Modifier.height(6.dp))
      CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
    } else {
      hint.action?.let { action ->
        Spacer(Modifier.height(6.dp))
        Button(onClick = { onFix(action) }) { Text(action.label) }
      }
    }
  }
}

@Composable
private fun CameraTestCard(result: String?, testing: Boolean, onTest: () -> Unit) {
  Card(colors = CardDefaults.cardColors(containerColor = Color.White)) {
    Column(Modifier.padding(16.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
          Text("카메라 점검", fontWeight = FontWeight.Bold)
          Text("안경을 쓰고 누르세요. 결과 화면을 찍어 보내 주세요", fontSize = 12.sp, color = Color.Gray)
        }
        if (testing) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
        else OutlinedButton(onClick = onTest) { Text("점검") }
      }
      result?.let {
        Spacer(Modifier.height(8.dp))
        Text(it, fontSize = 13.sp, color = Ink)
      }
    }
  }
}

@Composable
private fun UpdateBanner(update: UpdateState, onUpdate: () -> Unit) {
  Card(colors = CardDefaults.cardColors(containerColor = Clay)) {
    Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
      Text(
          if (update.downloading) "새 버전 내려받는 중… ${update.progress}%"
          else "새 버전(빌드 ${update.latestBuild})이 있어요",
          color = Color.White,
          fontWeight = FontWeight.Bold,
          modifier = Modifier.weight(1f),
      )
      if (!update.downloading) {
        Button(
            onClick = onUpdate,
            colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Clay),
        ) {
          Text("업데이트")
        }
      }
    }
  }
}

@Composable
private fun UpdateCard(update: UpdateState, onCheck: () -> Unit, onUpdate: () -> Unit) {
  Card(colors = CardDefaults.cardColors(containerColor = Color.White)) {
    Column(Modifier.padding(16.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
          Text("앱 버전", fontWeight = FontWeight.Bold)
          Text("지금: 빌드 ${update.currentBuild}", fontSize = 13.sp, color = Color.Gray)
        }
        when {
          update.checking || update.downloading || update.installing ->
              CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
          update.available -> Button(onClick = onUpdate) { Text("업데이트") }
          else -> OutlinedButton(onClick = onCheck) { Text("새 버전 확인") }
        }
      }
      update.message?.let { Text(it, fontSize = 13.sp, color = Ink) }
    }
  }
}

@Composable
private fun VoiceCard(
    settings: VoiceSettings,
    onEngine: (String) -> Unit,
    onVoice: (String) -> Unit,
    onRate: (Float) -> Unit,
    onPreview: () -> Unit,
) {
  Card(colors = CardDefaults.cardColors(containerColor = Color.White)) {
    Column(Modifier.padding(16.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Text("목소리", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
        OutlinedButton(onClick = onPreview, enabled = settings.ready) { Text("미리 듣기") }
      }
      if (!settings.ready) {
        Text("음성 엔진을 준비하는 중이에요…", fontSize = 12.sp, color = Color.Gray)
      }
      Spacer(Modifier.height(4.dp))
      Text("음성 엔진", fontSize = 13.sp, color = Color.Gray)
      settings.engines.forEach { engine ->
        Row(
            Modifier.fillMaxWidth().clickable { onEngine(engine.pkg) },
            verticalAlignment = Alignment.CenterVertically,
        ) {
          RadioButton(selected = engine.pkg == settings.engine, onClick = { onEngine(engine.pkg) })
          Text(engine.label)
        }
      }
      if (settings.voices.isNotEmpty()) {
        Spacer(Modifier.height(4.dp))
        Text("한국어 목소리 (고르면 미리 듣기를 눌러 보세요)", fontSize = 13.sp, color = Color.Gray)
        settings.voices.forEach { v ->
          Row(
              Modifier.fillMaxWidth().clickable { onVoice(v.name) },
              verticalAlignment = Alignment.CenterVertically,
          ) {
            RadioButton(selected = v.name == settings.voice, onClick = { onVoice(v.name) })
            Text(v.label)
          }
        }
      }
      Spacer(Modifier.height(4.dp))
      Text("말 빠르기: ${"%.1f".format(settings.rate)}배", fontSize = 13.sp, color = Color.Gray)
      Slider(
          value = settings.rate,
          onValueChange = { onRate((it * 10).roundToInt() / 10f) },
          valueRange = 0.7f..1.5f,
          steps = 7,
      )
    }
  }
}

@Composable
private fun GlassesCard(
    registration: RegistrationState,
    buttonLink: String,
    sdkReady: Boolean,
    cameraOn: Boolean,
    cameraBusy: Boolean,
    continuous: Boolean,
    glassesMode: Boolean,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    linkHint: LinkHint?,
    reconnecting: Boolean,
    onFix: (FixAction) -> Unit,
    onCameraToggle: (Boolean) -> Unit,
    onContinuousToggle: (Boolean) -> Unit,
    onGlassesModeToggle: (Boolean) -> Unit,
    showDisconnect: Boolean,
) {
  val registered = registration == RegistrationState.REGISTERED
  Card(colors = CardDefaults.cardColors(containerColor = Color.White)) {
    Column(Modifier.padding(16.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(10.dp)
                .background(if (registered) Color(0xFF3B8A3E) else Color(0xFFB0AEA5), CircleShape)
        )
        Spacer(Modifier.width(8.dp))
        Text(
            when (registration) {
              RegistrationState.REGISTERED -> "① 메타에 등록됨"
              RegistrationState.REGISTERING -> "Meta AI 앱에서 연결 중…"
              RegistrationState.UNREGISTERING -> "연결 해제 중…"
              else -> if (sdkReady) "① 메타에 등록 안 됨" else "권한 확인 중…"
            },
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.weight(1f))
        if (!registered) {
          Button(onClick = onConnect, enabled = sdkReady && registration != RegistrationState.REGISTERING) {
            Text("안경 연결")
          }
        } else if (showDisconnect) {
          TextButton(onClick = onDisconnect) { Text("연결 해제") }
        }
      }
      if (registered) {
        // ② 지금 이 순간 Claude 앱이 안경과 실제로 이어져 있는지
        val live = buttonLink.startsWith("켜짐")
        val trying = buttonLink.contains("중")
        Row(verticalAlignment = Alignment.CenterVertically) {
          Box(
              Modifier.size(10.dp)
                  .background(
                      if (live) Color(0xFF3B8A3E) else if (trying) Color(0xFFE0A030) else Color(0xFFB0AEA5),
                      CircleShape,
                  )
          )
          Spacer(Modifier.width(8.dp))
          Text(
              when {
                live -> "② 클로드 ↔ 안경: 연결됨"
                trying -> "② 클로드 ↔ 안경: 연결하는 중…"
                !glassesMode -> "② 클로드 ↔ 안경: 꺼 둠 (메타만 사용 중)"
                else -> "② 클로드 ↔ 안경: 연결 안 됨"
              },
              fontWeight = FontWeight.Bold,
          )
        }
        Text(
            when {
              live -> "옆면 두 번 톡톡: 클로드에게 사진 · 옆면 쓸기: 클로드와 대화\n사진 버튼과 \"헤이 메타\"는 메타가 받아요."
              trying -> "안경을 쓰고 잠시 기다려 주세요."
              !glassesMode -> "아래 '안경 모드'를 켜면 Claude가 안경 버튼을 받아요."
              linkHint != null -> ""
              else -> "안경을 쓰고 있는지, 메타 AI 앱에 안경이 연결돼 있는지 확인해 주세요. ($buttonLink)"
            },
            fontSize = 12.sp,
            color = Color.Gray,
        )
        if (linkHint != null && !live && glassesMode) LinkHintBox(linkHint, reconnecting, onFix)
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
          Icon(Icons.Filled.PhotoCamera, contentDescription = null, tint = Ink)
          Spacer(Modifier.width(8.dp))
          Column(Modifier.weight(1f)) {
            Text("보이는 장면 같이 보내기")
            Text("켜면 모든 질문에 사진을 보내요. 꺼도 \"이거 뭐야?\"처럼 물으면 사진을 찍어요", fontSize = 12.sp, color = Color.Gray)
          }
          if (cameraBusy) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
          else Switch(checked = cameraOn, onCheckedChange = onCameraToggle)
        }
      }
      Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Filled.TouchApp, contentDescription = null, tint = Ink)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
          Text("안경 모드")
          Text("클로드가 안경 조작을 받아요. 화면이 꺼져도 동작해요", fontSize = 12.sp, color = Color.Gray)
        }
        Switch(checked = glassesMode, onCheckedChange = onGlassesModeToggle)
      }
      Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Filled.VolumeUp, contentDescription = null, tint = Ink)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
          Text("이어서 대화하기")
          Text("답한 뒤 바로 다시 들어요. 조용하거나 \"그만\"이라고 하면 끝나요", fontSize = 12.sp, color = Color.Gray)
        }
        Switch(checked = continuous, onCheckedChange = onContinuousToggle)
      }
    }
  }
}

@Composable
private fun Conversation(messages: List<ChatItem>, partial: String, modifier: Modifier) {
  val listState = rememberLazyListState()
  val count = messages.size + if (partial.isNotEmpty()) 1 else 0
  LaunchedEffect(count, partial) { if (count > 0) listState.animateScrollToItem(count - 1) }
  if (count == 0) {
    Box(modifier, contentAlignment = Alignment.Center) {
      Text(
          "안경 옆면 쓸기 → 클로드와 대화\n옆면 두 번 톡톡 → 클로드에게 사진\n\n아래 마이크나 글로도 물어볼 수 있어요.",
          color = Color.Gray,
          fontSize = 15.sp,
      )
    }
    return
  }
  LazyColumn(modifier, state = listState, verticalArrangement = Arrangement.spacedBy(8.dp)) {
    items(messages) { Bubble(it) }
    if (partial.isNotEmpty()) item { Bubble(ChatItem(true, "$partial…")) }
  }
}

@Composable
private fun Bubble(item: ChatItem) {
  Row(Modifier.fillMaxWidth(), horizontalArrangement = if (item.fromUser) Arrangement.End else Arrangement.Start) {
    Box(
        Modifier.fillMaxWidth(0.85f)
            .background(
                if (item.fromUser) Color(0xFFF0EEE6) else Color.White,
                RoundedCornerShape(14.dp),
            )
            .padding(12.dp)
    ) {
      Column {
        item.image?.let { bytes ->
          val bitmap =
              remember(bytes) {
                android.graphics.BitmapFactory.decodeByteArray(
                    bytes,
                    0,
                    bytes.size,
                    android.graphics.BitmapFactory.Options().apply { inSampleSize = 2 },
                )
              }
          if (bitmap != null) {
            androidx.compose.foundation.Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = "보낸 사진",
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)),
                contentScale = androidx.compose.ui.layout.ContentScale.FillWidth,
            )
            Spacer(Modifier.height(6.dp))
          }
        }
        Text(
            (if (item.withPhoto && item.image == null) "📷 " else "") + item.text,
            color = Ink,
            fontSize = 16.sp,
        )
      }
    }
  }
}

@Composable
private fun TalkButton(phase: Phase, onClick: () -> Unit) {
  FloatingActionButton(
      onClick = onClick,
      shape = CircleShape,
      containerColor = if (phase == Phase.IDLE) Clay else Ink,
      contentColor = Color.White,
  ) {
    when (phase) {
      Phase.THINKING -> CircularProgressIndicator(color = Color.White, modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
      Phase.IDLE -> Icon(Icons.Filled.Mic, contentDescription = "말하기", modifier = Modifier.size(28.dp))
      else -> Icon(Icons.Filled.Stop, contentDescription = "멈추기", modifier = Modifier.size(28.dp))
    }
  }
}
