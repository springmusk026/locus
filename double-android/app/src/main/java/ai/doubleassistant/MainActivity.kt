package ai.doubleassistant

import android.app.DownloadManager
import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.doubleassistant.ai.LocalLlmRuntime
import ai.doubleassistant.ai.LocalModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val Night = Color(0xFF0B1020)
private val Panel = Color(0xFF151D31)
private val Mint = Color(0xFF75E0C1)
private val Muted = Color(0xFF9AA8BE)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { DoubleApp() }
    }
}

@Composable
private fun DoubleApp() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var task by remember { mutableStateOf("") }
    var installed by remember { mutableStateOf(LocalModel.isInstalled(context)) }
    var downloadId by remember { mutableStateOf<Long?>(null) }
    var busy by remember { mutableStateOf(false) }
    var runtimeReady by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf(if (installed) "โมเดลอยู่ในเครื่องแล้ว" else "ยังไม่ได้ติดตั้งโมเดล") }
    val messages = remember { mutableStateListOf<Pair<Boolean, String>>() }
    val runtime = remember { LocalLlmRuntime(LocalModel.file(context)) }

    DisposableEffect(runtime) { onDispose { runtime.close() } }

    LaunchedEffect(downloadId) {
        val id = downloadId ?: return@LaunchedEffect
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        while (true) {
            val cursor = manager.query(DownloadManager.Query().setFilterById(id))
            val complete = cursor?.use {
                if (!it.moveToFirst()) false else {
                    when (it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))) {
                        DownloadManager.STATUS_SUCCESSFUL -> {
                            installed = LocalModel.isInstalled(context)
                            status = if (installed) "ดาวน์โหลดโมเดลสำเร็จ" else "ไฟล์โมเดลไม่สมบูรณ์"
                            true
                        }
                        DownloadManager.STATUS_FAILED -> {
                            status = "ดาวน์โหลดไม่สำเร็จ กรุณาลองใหม่"
                            true
                        }
                        else -> {
                            val done = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                            val total = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                            status = if (total > 0) "กำลังดาวน์โหลด ${(done * 100 / total).coerceIn(0, 100)}%" else "กำลังดาวน์โหลดโมเดล…"
                            false
                        }
                    }
                }
            } ?: false
            if (complete) break
            delay(1_000)
        }
        downloadId = null
    }

    MaterialTheme(colorScheme = darkColorScheme(
        background = Night, surface = Panel, primary = Mint,
        onBackground = Color.White, onSurface = Color.White
    )) {
        Surface(Modifier.fillMaxSize(), color = Night) {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                item {
                    Spacer(Modifier.height(28.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("DOUBLE", color = Mint, fontSize = 13.sp, fontWeight = FontWeight.Bold, letterSpacing = 3.sp)
                            Text("ผู้ช่วย AI ส่วนตัว", fontSize = 27.sp, fontWeight = FontWeight.Bold)
                        }
                        Text("LOCAL FIRST", color = Mint, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("แอป Android ใหม่ • ไม่ใช้โค้ดหน้าจอจาก Locus", color = Muted, fontSize = 13.sp)
                }
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(22.dp)) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Spacer(Modifier.size(9.dp).background(if (installed) Mint else Color(0xFFFFC46B), CircleShape))
                                Text("  ${if (installed) "โมเดล AI พร้อมใช้งาน" else "ตั้งค่า AI ในเครื่อง"}", color = if (installed) Mint else Color(0xFFFFC46B), fontWeight = FontWeight.SemiBold)
                            }
                            Text("Double ใช้ Gemma 4 E2B ผ่าน Google LiteRT-LM ประมวลผลบนโทรศัพท์ ไม่มี API key ไม่มีค่าสมาชิกรายเดือน และไม่ส่งข้อความไปยัง Cloud AI", fontSize = 14.sp, lineHeight = 21.sp)
                            Text("อินเทอร์เน็ตใช้ดาวน์โหลดโมเดลครั้งแรกและค้นคว้าบนเว็บเท่านั้น", color = Muted, fontSize = 12.sp)
                        }
                    }
                }
                item {
                    Text("โมเดล AI ในเครื่อง", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(18.dp)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(LocalModel.DISPLAY_NAME, fontWeight = FontWeight.SemiBold)
                            Text("LiteRT-LM • ${LocalModel.APPROX_SIZE} • รันบน CPU ในเครื่อง", color = Muted, fontSize = 12.sp)
                            Text(status, color = if (installed) Mint else Muted, fontSize = 13.sp)
                            if (!installed) {
                                Button(
                                    onClick = {
                                        downloadId = LocalModel.enqueue(context)
                                        status = "เริ่มดาวน์โหลดผ่าน Wi-Fi แล้ว"
                                    },
                                    enabled = downloadId == null,
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text(if (downloadId == null) "ดาวน์โหลดโมเดลผ่าน Wi-Fi" else "กำลังดาวน์โหลด…") }
                            } else {
                                Text("ติดตั้งแล้ว • ไฟล์โมเดลอยู่ในพื้นที่ส่วนตัวของแอป", color = Mint, fontSize = 12.sp)
                            }
                        }
                    }
                }
                item {
                    Text("สนทนากับ Double", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    if (messages.isEmpty()) {
                        Text("เมื่อดาวน์โหลดโมเดลเสร็จ คุณสามารถเริ่มคุยกับ AI ที่ทำงานในเครื่องได้", color = Muted, fontSize = 13.sp)
                    }
                }
                items(messages) { (user, text) ->
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = if (user) Color(0xFF1B3140) else Panel),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Text(text, modifier = Modifier.padding(14.dp), fontSize = 14.sp, lineHeight = 21.sp)
                    }
                }
                item {
                    OutlinedTextField(
                        value = task, onValueChange = { task = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("พิมพ์สิ่งที่ต้องการคุยกับ Double") },
                        minLines = 2, shape = RoundedCornerShape(16.dp)
                    )
                    Spacer(Modifier.height(8.dp))
                    Button(
                        onClick = {
                            val prompt = task.trim()
                            if (prompt.isNotEmpty() && !busy) {
                                task = ""
                                messages.add(true to prompt)
                                messages.add(false to "")
                                busy = true
                                scope.launch {
                                    try {
                                        if (!installed) error("กรุณาดาวน์โหลดโมเดลก่อน")
                                        if (!runtimeReady) {
                                            runtime.initialize("คุณคือ Double ผู้ช่วย AI ส่วนตัว ตอบเป็นภาษาเดียวกับผู้ใช้ เน้นความถูกต้องและบอกเมื่อไม่แน่ใจ")
                                            runtimeReady = true
                                        }
                                        runtime.reply(prompt).collect { token ->
                                            val last = messages.lastIndex
                                            if (last >= 0) messages[last] = false to (messages[last].second + token)
                                        }
                                    } catch (e: Throwable) {
                                        val last = messages.lastIndex
                                        if (last >= 0) messages[last] = false to "เกิดข้อผิดพลาด: ${e.message ?: "ไม่สามารถประมวลผลได้"}"
                                    } finally {
                                        busy = false
                                    }
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = task.isNotBlank() && !busy
                    ) { Text(if (busy) "กำลังคิด…" else "ส่งข้อความ") }
                    Spacer(Modifier.height(20.dp))
                    Text("หมายเหตุ: ตอนนี้เชื่อมต่อ local inference สำหรับแชตแล้ว ส่วนระบบ Agent วางแผน/เรียกเครื่องมือ/ความจำถาวร/เสียง จะพัฒนาต่อและยังไม่แสดงว่าเสร็จ", color = Muted, fontSize = 12.sp, lineHeight = 18.sp)
                    Spacer(Modifier.height(28.dp))
                }
            }
        }
    }
}
