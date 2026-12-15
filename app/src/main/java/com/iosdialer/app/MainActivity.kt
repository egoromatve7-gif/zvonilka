
kotlin
package com.iosdialer.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.Notification
import android.app.PendingIntent
import android.app.role.RoleManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.ContactsContract
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.InCallService
import android.telecom.VideoProfile
import android.telephony.TelephonyManager
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.google.i18n.phonenumbers.PhoneNumberUtil
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.Locale

enum class CallSource(val appName: String, val label: String, val pkg: String?) {
    CELLULAR("Телефон", "Сотовый вызов", null),
    TELEGRAM("Telegram", "Аудиовызов Telegram...", "org.telegram.messenger"),
    WHATSAPP("WhatsApp", "Аудиовызов WhatsApp...", "com.whatsapp"),
    INSTAGRAM("Instagram", "Аудиовызов Instagram...", "com.instagram.android"),
    VK("VK", "Аудиовызов VK...", "com.vkontakte.android");

    companion object {
        fun fromPkg(pkg: String?): CallSource? = entries.firstOrNull { it.pkg != null && it.pkg == pkg }
    }
}

enum class CallPhase { INCOMING, DIALING, ACTIVE }

data class CallInfo(
    val source: CallSource,
    val title: String,
    val subtitle: String? = null,
    val photo: Bitmap? = null,
    val phase: CallPhase = CallPhase.INCOMING,
    val connectedAt: Long = 0L,
    val isMuted: Boolean = false,
    val isSpeaker: Boolean = false,
)

interface CallController {
    fun answer()
    fun decline()
    fun hangUp()
    fun toggleMute()
    fun toggleSpeaker()
    fun remind()
}

object CallState {
    private val _call = MutableStateFlow<CallInfo?>(null)
    val call: StateFlow<CallInfo?> = _call.asStateFlow()

    @Volatile
    var controller: CallController? = null

    fun start(info: CallInfo, ctrl: CallController, context: Context) {
        controller = ctrl
        _call.value = info
        val intent = Intent(context, CallActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NO_USER_ACTION)
        }
        context.startActivity(intent)
    }

    fun update(block: (CallInfo) -> CallInfo) {
        _call.update { it?.let(block) }
    }

    fun clear() {
        _call.value = null
        controller = null
    }
}

object ContactHelper {
    private val phoneUtil by lazy { PhoneNumberUtil.getInstance() }

    fun formatNumber(context: Context, raw: String): String {
        val region = (context.getSystemService(TelephonyManager::class.java)?.networkCountryIso
            ?: Locale.getDefault().country).uppercase(Locale.ROOT).ifBlank { "RU" }
        return try {
            val parsed = phoneUtil.parse(raw, region)
            if (phoneUtil.isPossibleNumber(parsed)) phoneUtil.format(parsed, PhoneNumberUtil.PhoneNumberFormat.INTERNATIONAL) else raw
        } catch (_: Exception) {
            raw
        }
    }

    fun lookupContact(context: Context, phoneNumber: String): Pair<String?, Bitmap?> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return null to null
        }
        val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(phoneNumber))
        var name: String? = null
        var photo: Bitmap? = null
        context.contentResolver.query(
            uri,
            arrayOf(ContactsContract.PhoneLookup._ID, ContactsContract.PhoneLookup.DISPLAY_NAME),
            null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val id = cursor.getLong(0)
                name = cursor.getString(1)
                val contactUri = ContentUris.withAppendedId(ContactsContract.Contacts.CONTENT_URI, id)
                ContactsContract.Contacts.openContactPhotoInputStream(context.contentResolver, contactUri, true)?.use {
                    photo = BitmapFactory.decodeStream(it)
                }
            }
        }
        return name to photo
    }
}

class IosCallService : InCallService() {
    companion object {
        @Volatile
        var instance: IosCallService? = null
    }

    private var activeCall: Call? = null

    private val callback = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) {
            when (state) {
                Call.STATE_ACTIVE -> CallState.update {
                    it.copy(phase = CallPhase.ACTIVE, connectedAt = SystemClock.elapsedRealtime())
                }
                Call.STATE_DISCONNECTED, Call.STATE_DISCONNECTING -> {
                    activeCall = null
                    CallState.clear()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        activeCall = call
        call.registerCallback(callback)

        val number = call.details?.handle?.schemeSpecificPart.orEmpty()
        val (name, photo) = if (number.isNotBlank()) ContactHelper.lookupContact(this, number) else null to null
        val displayTitle = name ?: if (number.isNotBlank()) ContactHelper.formatNumber(this, number) else "Неизвестный"
        val subtitle = if (name != null && number.isNotBlank()) ContactHelper.formatNumber(this, number) else null
        val isIncoming = call.state == Call.STATE_RINGING

        val ctrl = object : CallController {
            override fun answer() {
                call.answer(VideoProfile.STATE_AUDIO_ONLY)
            }
            override fun decline() {
                call.reject(false, null)
                CallState.clear()
            }
            override fun hangUp() {
                call.disconnect()
                CallState.clear()
            }
            override fun toggleMute() {
                val next = !(CallState.call.value?.isMuted ?: false)
                setMuted(next)
                CallState.update { it.copy(isMuted = next) }
            }
            override fun toggleSpeaker() {
                val next = !(CallState.call.value?.isSpeaker ?: false)
                setAudioRoute(if (next) CallAudioState.ROUTE_SPEAKER else CallAudioState.ROUTE_EARPIECE)
                CallState.update { it.copy(isSpeaker = next) }
            }
            override fun remind() {
                call.reject(false, null)
                CallState.clear()
                Toast.makeText(this@IosCallService, "Напоминание установлено", Toast.LENGTH_SHORT).show()
            }
        }

        CallState.start(
            CallInfo(
                source = CallSource.CELLULAR,
                title = displayTitle,
                subtitle = subtitle,
                photo = photo,
                phase = if (isIncoming) CallPhase.INCOMING else CallPhase.DIALING,
            ),
            ctrl,
            this
        )
    }

    override fun onCallRemoved(call: Call) {
        super.onCallRemoved(call)
        call.unregisterCallback(callback)
        if (activeCall == call) {
            activeCall = null
            CallState.clear()
        }
    }
}

class MessengerListenerService : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val notification = sbn?.notification ?: return
        val source = CallSource.fromPkg(sbn.packageName) ?: return

        val isCall = notification.category == Notification.CATEGORY_CALL ||
Use code with caution.
(notification.flags and Notification.FLAG_ONGOING_EVENT != 0 && (notification.actions?.size ?: 0) >= 2)
if (!isCall) return
val extras = notification.extras
val caller = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().takeUnless { it.isNullOrBlank() }
?: "Входящий вызов"
val actions = notification.actions ?: emptyArray()
var answerIntent: PendingIntent? = null
var declineIntent: PendingIntent? = null
for (act in actions) {
val title = act.title?.toString()?.lowercase(Locale.ROOT).orEmpty()
when {
title.contains("ответить") || title.contains("принять") || title.contains("answer") || title.contains("accept") -> answerIntent = act.actionIntent
title.contains("отклонить") || title.contains("сброс") || title.contains("decline") || title.contains("reject") || title.contains("hang") -> declineIntent = act.actionIntent
}
}
if (answerIntent == null && declineIntent == null && actions.size >= 2) {
declineIntent = actions[0].actionIntent
answerIntent = actions[1].actionIntent
}
val ctrl = object : CallController {
override fun answer() {
try { answerIntent?.send() } catch (: Exception) {}
CallState.clear()
}
override fun decline() {
try { declineIntent?.send() } catch (: Exception) {}
CallState.clear()
}
override fun hangUp() = decline()
override fun toggleMute() {}
override fun toggleSpeaker() {}
override fun remind() {
decline()
Toast.makeText(this@MessengerListenerService, "Напоминание установлено", Toast.LENGTH_SHORT).show()
}
}
CallState.start(
CallInfo(source = source, title = caller, phase = CallPhase.INCOMING),
ctrl,
this
)
}
override fun onNotificationRemoved(sbn: StatusBarNotification?) {
val source = CallSource.fromPkg(sbn?.packageName) ?: return
if (CallState.call.value?.source == source) {
CallState.clear()
}
}
}
class CallActivity : ComponentActivity() {
override fun onCreate(savedInstanceState: Bundle?) {
super.onCreate(savedInstanceState)
if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
setShowWhenLocked(true)
setTurnScreenOn(true)
getSystemService(KeyguardManager::class.java)?.requestDismissKeyguard(this, null)
} else {
@Suppress("DEPRECATION")
window.addFlags(
WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
)
}
setContent {
val call by CallState.call.collectAsState()
LaunchedEffect(call) {
if (call == null) finish()
}
call?.let { info ->
IosCallScreenUi(info = info, controller = CallState.controller)
}
}
}
}
@Composable
fun IosCallScreenUi(info: CallInfo, controller: CallController?) {
var elapsedSeconds by remember { mutableLongStateOf(0L) }
LaunchedEffect(info.phase, info.connectedAt) {
if (info.phase == CallPhase.ACTIVE && info.connectedAt > 0L) {
while (true) {
elapsedSeconds = (SystemClock.elapsedRealtime() - info.connectedAt) / 1000L
delay(1000L)
}
}
}
Box(
modifier = Modifier
.fillMaxSize()
.background(
Brush.verticalGradient(
listOf(Color(0xFF2B2B2E), Color(0xFF1E1E20), Color(0xFF141416))
)
)
) {
info.photo?.let { bmp ->
Image(
bitmap = bmp.asImageBitmap(),
contentDescription = null,
contentScale = ContentScale.Crop,
alpha = 0.35f,
modifier = Modifier
.fillMaxSize()
.blur(40.dp)
)
}
Column(
modifier = Modifier
.fillMaxSize()
.statusBarsPadding()
.navigationBarsPadding()
.padding(horizontal = 32.dp, vertical = 28.dp),
horizontalAlignment = Alignment.CenterHorizontally,
verticalArrangement = Arrangement.SpaceBetween
) {
Column(
horizontalAlignment = Alignment.CenterHorizontally,
modifier = Modifier.padding(top = 24.dp)
) {
Row(
verticalAlignment = Alignment.CenterVertically,
horizontalArrangement = Arrangement.spacedBy(6.dp)
) {
val (badgeColor, badgeIcon) = when (info.source) {
CallSource.TELEGRAM -> Color(0xFF2AABEE) to Icons.Filled.Send
CallSource.WHATSAPP -> Color(0xFF25D366) to Icons.Filled.Call
CallSource.INSTAGRAM -> Color(0xFFE1306C) to Icons.Filled.CameraAlt
CallSource.VK -> Color(0xFF0077FF) to Icons.Filled.Chat
CallSource.CELLULAR -> Color(0xFF34C759) to Icons.Filled.Phone
}
Box(
modifier = Modifier
.size(18.dp)
.clip(CircleShape)
.background(badgeColor),
contentAlignment = Alignment.Center
) {
Icon(badgeIcon, contentDescription = null, tint = Color.White, modifier = Modifier.size(11.dp))
}
Text(
text = when (info.phase) {
CallPhase.INCOMING -> info.source.label
CallPhase.DIALING -> "Вызов..."
CallPhase.ACTIVE -> String.format(Locale.ROOT, "%02d:%02d", elapsedSeconds / 60, elapsedSeconds % 60)
},
color = Color(0xFFB0B0B5),
fontSize = 16.sp,
fontWeight = FontWeight.Medium
)
}
Spacer(Modifier.height(8.dp))
Text(
text = info.title,
color = Color.White,
fontSize = 36.sp,
fontWeight = FontWeight.Bold,
textAlign = TextAlign.Center,
maxLines = 2,
overflow = TextOverflow.Ellipsis
)
if (!info.subtitle.isNullOrBlank()) {
Spacer(Modifier.height(4.dp))
Text(
text = info.subtitle,
color = Color(0xFF9E9EA4),
fontSize = 15.sp
)
}
}
if (info.phase == CallPhase.INCOMING) {
Column(modifier = Modifier.fillMaxWidth()) {
Row(
modifier = Modifier
.fillMaxWidth()
.padding(end = 10.dp, bottom = 34.dp),
horizontalArrangement = Arrangement.End
) {
Column(
horizontalAlignment = Alignment.CenterHorizontally,
modifier = Modifier.clickable { controller?.remind() }
) {
Box(
modifier = Modifier
.size(44.dp)
.clip(CircleShape)
.background(Color.White.copy(alpha = 0.16f)),
contentAlignment = Alignment.Center
) {
Icon(Icons.Filled.Alarm, contentDescription = null, tint = Color.White, modifier = Modifier.size(22.dp))
}
Spacer(Modifier.height(6.dp))
Text("Напомнить", color = Color(0xFFD0D0D5), fontSize = 12.sp)
}
}
Row(
modifier = Modifier
.fillMaxWidth()
.padding(horizontal = 8.dp, vertical = 12.dp),
horizontalArrangement = Arrangement.SpaceBetween,
verticalAlignment = Alignment.CenterVertically
) {
IosCircleAction(
icon = Icons.Filled.Close,
label = "Отклонить",
bg = Color(0xFFFF3B30),
onClick = { controller?.decline() }
)
IosCircleAction(
icon = Icons.Filled.Check,
label = "Ответить",
bg = Color(0xFF0A84FF),
onClick = { controller?.answer() }
)
}
}
} else {
Column(
horizontalAlignment = Alignment.CenterHorizontally,
verticalArrangement = Arrangement.spacedBy(24.dp),
modifier = Modifier.padding(bottom = 16.dp)
) {
Row(
modifier = Modifier.fillMaxWidth(),
horizontalArrangement = Arrangement.SpaceEvenly
) {
IosInCallToggle(
icon = if (info.isMuted) Icons.Filled.MicOff else Icons.Filled.Mic,
label = "звук",
active = info.isMuted,
onClick = { controller?.toggleMute() }
)
IosInCallToggle(
icon = Icons.Filled.Dialpad,
label = "клавиши",
active = false,
onClick = {}
)
IosInCallToggle(
icon = Icons.AutoMirrored.Filled.VolumeUp,
label = "динамик",
active = info.isSpeaker,
onClick = { controller?.toggleSpeaker() }
)
}
Spacer(Modifier.height(16.dp))
IosCircleAction(
icon = Icons.Filled.CallEnd,
label = "",
bg = Color(0xFFFF3B30),
onClick = { controller?.hangUp() }
)
}
}
}
}
}
@Composable
private fun IosCircleAction(icon: ImageVector, label: String, bg: Color, onClick: () -> Unit) {
Column(horizontalAlignment = Alignment.CenterHorizontally) {
Box(
modifier = Modifier
.size(76.dp)
.clip(CircleShape)
.background(bg)
.clickable(onClick = onClick),
contentAlignment = Alignment.Center
) {
Icon(icon, contentDescription = label, tint = Color.White, modifier = Modifier.size(36.dp))
}
if (label.isNotEmpty()) {
Spacer(Modifier.height(10.dp))
Text(label, color = Color.White, fontSize = 14.sp)
}
}
}
@Composable
private fun IosInCallToggle(icon: ImageVector, label: String, active: Boolean, onClick: () -> Unit) {
Column(horizontalAlignment = Alignment.CenterHorizontally) {
Box(
modifier = Modifier
.size(72.dp)
.clip(CircleShape)
.background(if (active) Color.White else Color.White.copy(alpha = 0.16f))
.clickable(onClick = onClick),
contentAlignment = Alignment.Center
) {
Icon(icon, contentDescription = label, tint = if (active) Color.Black else Color.White, modifier = Modifier.size(30.dp))
}
Spacer(Modifier.height(8.dp))
Text(label, color = Color.White, fontSize = 13.sp)
}
}
class MainActivity : ComponentActivity() {
override fun onCreate(savedInstanceState: Bundle?) {
super.onCreate(savedInstanceState)
setContent {
MaterialTheme(colorScheme = darkColorScheme(background = Color.Black, surface = Color(0xFF1C1C1E))) {
MainScreen()
}
}
}
}
@SuppressLint("MissingPermission")
@Composable
fun MainScreen() {
val context = LocalContext.current
var tab by remember { mutableIntStateOf(0) }
var refreshTrigger by remember { mutableIntStateOf(0) }
val roleLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
refreshTrigger++
}
val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
refreshTrigger++
}
val isDialer = remember(refreshTrigger) {
val rm = context.getSystemService(RoleManager::class.java)
rm != null && rm.isRoleAvailable(RoleManager.ROLE_DIALER) && rm.isRoleHeld(RoleManager.ROLE_DIALER)
}
val isNotif = remember(refreshTrigger) {
NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
}
val isOverlay = remember(refreshTrigger) { Settings.canDrawOverlays(context) }
val isContacts = remember(refreshTrigger) {
ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
}
Scaffold(
containerColor = Color.Black,
bottomBar = {
NavigationBar(containerColor = Color(0xFF161618)) {
NavigationBarItem(
selected = tab == 0,
onClick = { tab = 0; refreshTrigger++ },
icon = { Icon(Icons.Filled.Settings, null) },
label = { Text("Настройка и тест") }
)
NavigationBarItem(
selected = tab == 1,
onClick = { tab = 1 },
icon = { Icon(Icons.Filled.Dialpad, null) },
label = { Text("Клавиши") }
)
}
}
) { padding ->
if (tab == 0) {
Column(
modifier = Modifier
.fillMaxSize()
.padding(padding)
.verticalScroll(rememberScrollState())
.padding(16.dp),
verticalArrangement = Arrangement.spacedBy(12.dp)
) {
Text("iOS Call Screen", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = Color.White)
PermCard("1. Звонилка по умолчанию", "Для сотовых вызовов", isDialer) {
val rm = context.getSystemService(RoleManager::class.java)
if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_DIALER)) {
roleLauncher.launch(rm.createRequestRoleIntent(RoleManager.ROLE_DIALER))
}
}
PermCard("2. Доступ к уведомлениям", "Для Telegram, WhatsApp, Instagram, VK", isNotif) {
context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
}
PermCard("3. Поверх всех окон", "Показывать поверх экрана блокировки", isOverlay) {
context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")))
}
PermCard("4. Контакты и звонки", "Определение имени и фото звонящего", isContacts) {
val perms = buildList {
add(Manifest.permission.READ_CONTACTS)
add(Manifest.permission.READ_PHONE_STATE)
add(Manifest.permission.CALL_PHONE)
add(Manifest.permission.ANSWER_PHONE_CALLS)
if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
}.toTypedArray()
permLauncher.launch(perms)
}
Spacer(Modifier.height(8.dp))
Text("Тестовый вызов (проверка интерфейса)", fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
listOf(
CallSource.INSTAGRAM to "exqydaro",
CallSource.TELEGRAM to "Анна Смирнова",
CallSource.CELLULAR to "+7 999 123-45-67"
).forEach { (src, name) ->
Button(
onClick = {
val testCtrl = object : CallController {
override fun answer() {
CallState.update { it.copy(phase = CallPhase.ACTIVE, connectedAt = SystemClock.elapsedRealtime()) }
}
override fun decline() = CallState.clear()
override fun hangUp() = CallState.clear()
override fun toggleMute() = CallState.update { it.copy(isMuted = !it.isMuted) }
override fun toggleSpeaker() = CallState.update { it.copy(isSpeaker = !it.isSpeaker) }
override fun remind() {
CallState.clear()
Toast.makeText(context, "Напомню позже", Toast.LENGTH_SHORT).show()
}
}
CallState.start(CallInfo(source = src, title = name), testCtrl, context)
},
modifier = Modifier.fillMaxWidth(),
colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0A84FF))
) {
Text("Тест: ${src.appName} ($name)", color = Color.White)
}
}
}
} else {
var dialNumber by remember { mutableStateOf("") }
Column(
modifier = Modifier
.fillMaxSize()
.padding(padding)
.padding(24.dp),
horizontalAlignment = Alignment.CenterHorizontally,
verticalArrangement = Arrangement.SpaceBetween
) {
Text(
text = dialNumber.ifEmpty { "Введите номер" },
fontSize = 32.sp,
color = if (dialNumber.isEmpty()) Color.Gray else Color.White,
modifier = Modifier.padding(top = 32.dp)
)
val rows = listOf(
listOf("1", "2", "3"),
listOf("4", "5", "6"),
listOf("7", "8", "9"),
listOf("*", "0", "#")
)
Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
rows.forEach { row ->
Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
row.forEach { digit ->
Box(
modifier = Modifier
.size(74.dp)
.clip(CircleShape)
.background(Color(0xFF333333))
.clickable { if (dialNumber.length < 20) dialNumber += digit },
contentAlignment = Alignment.Center
) {
Text(digit, fontSize = 28.sp, color = Color.White)
}
}
}
}
Row(
horizontalArrangement = Arrangement.spacedBy(20.dp),
verticalAlignment = Alignment.CenterVertically,
modifier = Modifier.padding(top = 8.dp)
) {
Spacer(Modifier.size(74.dp))
Box(
modifier = Modifier
.size(74.dp)
.clip(CircleShape)
.background(Color(0xFF34C759))
.clickable {
if (dialNumber.isNotBlank()) {
context.startActivity(Intent(Intent.ACTION_CALL, Uri.parse("tel:${Uri.encode(dialNumber)}")))
}
},
contentAlignment = Alignment.Center
) {
Icon(Icons.Filled.Call, null, tint = Color.White, modifier = Modifier.size(32.dp))
}
Box(
modifier = Modifier
.size(74.dp)
.clickable { if (dialNumber.isNotEmpty()) dialNumber = dialNumber.dropLast(1) },
contentAlignment = Alignment.Center
) {
if (dialNumber.isNotEmpty()) {
Icon(Icons.AutoMirrored.Filled.Backspace, null, tint = Color.White)
}
}
}
}
}
}
}
}
@Composable
private fun PermCard(title: String, desc: String, granted: Boolean, onClick: () -> Unit) {
Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF1C1C1E)), modifier = Modifier.fillMaxWidth()) {
Row(
modifier = Modifier.padding(16.dp),
verticalAlignment = Alignment.CenterVertically,
horizontalArrangement = Arrangement.SpaceBetween
) {
Column(modifier = Modifier.weight(1f)) {
Text(title, color = Color.White, fontWeight = FontWeight.SemiBold)
Text(desc, color = Color.Gray, fontSize = 12.sp)
}
if (granted) {
Icon(Icons.Filled.CheckCircle, null, tint = Color(0xFF34C759))
} else {
Button(onClick = onClick, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0A84FF))) {
Text("Выдать", color = Color.White)
}
}
}
}
}

