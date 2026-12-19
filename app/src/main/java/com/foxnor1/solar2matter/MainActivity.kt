package com.foxnor1.solar2matter

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.webkit.DownloadListener
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.URL
import kotlin.concurrent.thread

data class DiscoveredDevice(
    val ip: String,
    val role: String,
    val id: String,
    val version: String,
    val board: String
) {
    val isMaster: Boolean get() = role.equals("master", ignoreCase = true)
    val displayLabel: String
        get() = if (isMaster) "⚡ Master · $ip" else "🛰️ $id · $ip"
}

class MainActivity : ComponentActivity() {
    private var filePathCallback: ValueCallback<Array<Uri>>? = null

    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        filePathCallback?.onReceiveValue(if (uri != null) arrayOf(uri) else null)
        filePathCallback = null
    }

    fun launchFileChooser(callback: ValueCallback<Array<Uri>>?) {
        filePathCallback?.onReceiveValue(null)
        filePathCallback = callback
        try {
            filePickerLauncher.launch("*/*")
        } catch (_: Exception) {
            filePathCallback = null
        }
    }

    inner class SolarCoreJsBridge {
        @JavascriptInterface
        fun copyText(text: String) {
            runOnUiThread {
                try {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("SolarCore", text))
                    Toast.makeText(this@MainActivity, "✅ تم نسخ النص إلى الحافظة", Toast.LENGTH_SHORT).show()
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun saveTextFile(filename: String, content: String, mimeType: String) {
            val safeName = filename.replace(Regex("[^A-Za-z0-9._-]"), "_")
            thread(start = true) {
                var ok = false
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val vals = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                            put(MediaStore.Downloads.MIME_TYPE, mimeType)
                            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/SolarCore")
                        }
                        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, vals)
                        if (uri != null) {
                            contentResolver.openOutputStream(uri)?.use { it.write(content.toByteArray(Charsets.UTF_8)) }
                            ok = true
                        }
                    } else {
                        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "SolarCore")
                        if (!dir.exists()) dir.mkdirs()
                        File(dir, safeName).writeText(content, Charsets.UTF_8)
                        ok = true
                    }
                } catch (_: Exception) {}
                runOnUiThread {
                    Toast.makeText(
                        this@MainActivity,
                        if (ok) "✅ تم حفظ $safeName في Downloads/SolarCore" else "❌ تعذر حفظ الملف",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.parseColor("#070D1A")),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.parseColor("#070D1A"))
        )
        setContent {
            val darkPalette = darkColorScheme(
                primary = Color(0xFF38BDF8),
                onPrimary = Color(0xFF070D1A),
                background = Color(0xFF070D1A),
                surface = Color(0xFF0F172A),
                onBackground = Color(0xFFF1F5F9),
                onSurface = Color(0xFFF1F5F9)
            )
            MaterialTheme(colorScheme = darkPalette) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    SolarCoreManagementApp(activity = this)
                }
            }
        }
    }
}

private suspend fun discoverSolarCoreDevices(fallbackIp: String): List<DiscoveredDevice> =
    withContext(Dispatchers.IO) {
        val found = LinkedHashMap<String, DiscoveredDevice>()
        try {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                socket.soTimeout = 350

                val probe = "S2M_DISCOVER".toByteArray(Charsets.UTF_8)
                val targets = LinkedHashSet<String>()
                targets.add("255.255.255.255")

                try {
                    val ifaces = NetworkInterface.getNetworkInterfaces()
                    while (ifaces.hasMoreElements()) {
                        val ni = ifaces.nextElement()
                        if (!ni.isUp || ni.isLoopback) continue
                        for (ia in ni.interfaceAddresses) {
                            ia.broadcast?.hostAddress?.let { targets.add(it) }
                        }
                    }
                } catch (_: Exception) {}

                if (fallbackIp.isNotBlank()) targets.add(fallbackIp.trim())

                for (target in targets) {
                    try {
                        socket.send(DatagramPacket(probe, probe.size, InetAddress.getByName(target), 4210))
                    } catch (_: Exception) {}
                }

                val deadline = System.currentTimeMillis() + 1800L
                val buf = ByteArray(1024)
                while (System.currentTimeMillis() < deadline) {
                    try {
                        val respPkt = DatagramPacket(buf, buf.size)
                        socket.receive(respPkt)
                        val txt = String(respPkt.data, 0, respPkt.length, Charsets.UTF_8).trim()
                        val obj = JSONObject(txt)
                        val appName = obj.optString("app", "")
                        val compat = obj.optString("compat", "")
                        if (appName.equals("SolarCore", ignoreCase = true) ||
                            appName.equals("Solar2Matter", ignoreCase = true) ||
                            compat.equals("Solar2Matter", ignoreCase = true)) {
                            val ip = obj.optString("ip", respPkt.address.hostAddress ?: "").trim()
                            if (ip.isNotEmpty()) {
                                val role = obj.optString("role", "master")
                                val id = obj.optString("id", if (role == "master") "Master" else "Node")
                                val ver = obj.optString("ver", "11.0")
                                val board = obj.optString("board", "")
                                found[ip] = DiscoveredDevice(ip, role, id, ver, board)
                            }
                        }
                    } catch (_: SocketTimeoutException) {
                    } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {}
        found.values.sortedWith(compareByDescending<DiscoveredDevice> { it.isMaster }.thenBy { it.ip })
    }

private suspend fun fetchMasterAlarmCount(ip: String): Int = withContext(Dispatchers.IO) {
    try {
        val conn = (URL("http://$ip/api/live").openConnection() as HttpURLConnection).apply {
            connectTimeout = 1500
            readTimeout = 1500
        }
        if (conn.responseCode == 200) {
            val txt = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            return@withContext JSONObject(txt).optInt("alm_un", 0)
        }
        conn.disconnect()
    } catch (_: Exception) {}
    0
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun SolarCoreManagementApp(activity: MainActivity) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences("s2m_prefs", Context.MODE_PRIVATE) }

    var savedIp by remember { mutableStateOf(prefs.getString("last_ip", "192.168.10.155") ?: "192.168.10.155") }
    var currentUrl by remember { mutableStateOf("http://$savedIp/") }
    var devices by remember { mutableStateOf<List<DiscoveredDevice>>(emptyList()) }
    var scanning by remember { mutableStateOf(true) }
    var pageLoading by remember { mutableStateOf(true) }
    var canGoBack by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var menuExpanded by remember { mutableStateOf(false) }
    var showIpDialog by remember { mutableStateOf(false) }
    var manualIpInput by remember { mutableStateOf(savedIp) }
    var untreatedAlarms by remember { mutableStateOf(0) }
    var lastAlertCount by remember { mutableStateOf(0) }

    val webViewRef = remember { mutableStateOf<WebView?>(null) }

    fun navigateToIp(ip: String) {
        val clean = ip.trim().removePrefix("http://").removePrefix("https://").substringBefore("/")
        if (clean.isEmpty()) return
        savedIp = clean
        manualIpInput = clean
        prefs.edit().putString("last_ip", clean).apply()
        loadError = null
        pageLoading = true
        val url = "http://$clean/"
        currentUrl = url
        webViewRef.value?.loadUrl(url)
    }

    fun runDiscovery(autoNavigate: Boolean) {
        scope.launch {
            scanning = true
            val list = discoverSolarCoreDevices(savedIp)
            devices = list
            scanning = false
            if (autoNavigate && list.isNotEmpty()) {
                val target = list.firstOrNull { it.ip == savedIp } ?: list.first()
                if (target.ip != savedIp || loadError != null) {
                    navigateToIp(target.ip)
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        runDiscovery(autoNavigate = true)
    }

    // Background Alarms Watcher while Management App is open
    LaunchedEffect(savedIp) {
        while (true) {
            val masterIp = devices.firstOrNull { it.isMaster }?.ip ?: savedIp
            val cnt = fetchMasterAlarmCount(masterIp)
            if (cnt > lastAlertCount && cnt > 0) {
                Toast.makeText(context, "🚨 تنبيه جديد في SolarCore EMS ($cnt غير معالج)", Toast.LENGTH_LONG).show()
            }
            lastAlertCount = cnt
            untreatedAlarms = cnt
            delay(15000L)
        }
    }

    BackHandler(enabled = canGoBack) {
        webViewRef.value?.goBack()
    }

    val activeDevice = devices.firstOrNull { it.ip == savedIp }
    val activeLabel = activeDevice?.displayLabel ?: "⚡ $savedIp"

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF070D1A))
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        // Slim Native Top Bar: Fleet Switcher + Pair + Alarms + Scan + Reload
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF0B1426))
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Box(modifier = Modifier.weight(1f)) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF13203B))
                        .border(1.dp, Color(0xFF243656), RoundedCornerShape(10.dp))
                        .clickable { menuExpanded = true }
                        .padding(horizontal = 9.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val isScanningEmpty = scanning && devices.isEmpty()
                    CompositionLocalProvider(
                        LocalLayoutDirection provides if (isScanningEmpty) LayoutDirection.Rtl else LayoutDirection.Ltr
                    ) {
                        Text(
                            text = if (isScanningEmpty) "🔍 بحث SolarCore..." else activeLabel,
                            color = Color(0xFF38BDF8),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                    }
                    Spacer(Modifier.width(4.dp))
                    Text("▾", color = Color(0xFF94A3B8), fontSize = 12.sp)
                }

                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                    modifier = Modifier.background(Color(0xFF0F1A30))
                ) {
                    if (devices.isNotEmpty()) {
                        devices.forEach { dev ->
                            DropdownMenuItem(
                                text = {
                                    Column {
                                        Text(
                                            text = dev.displayLabel,
                                            color = if (dev.ip == savedIp) Color(0xFF38BDF8) else Color(0xFFF1F5F9),
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 13.sp
                                        )
                                        Text(
                                            text = "v${dev.version}" + if (dev.board.isNotEmpty()) " · ${dev.board}" else "",
                                            color = Color(0xFF94A3B8),
                                            fontSize = 11.sp
                                        )
                                    }
                                },
                                onClick = {
                                    menuExpanded = false
                                    navigateToIp(dev.ip)
                                }
                            )
                        }
                        HorizontalDivider(color = Color(0xFF243656))
                    }
                    DropdownMenuItem(
                        text = { Text("➕ إقران عقدة جديدة (Zero-Touch)", color = Color(0xFF38BDF8), fontSize = 13.sp) },
                        onClick = {
                            menuExpanded = false
                            webViewRef.value?.evaluateJavascript("if(typeof openPairModal==='function')openPairModal();", null)
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("🔍 إعادة البحث على الشبكة (UDP 4210)", color = Color(0xFF86EFAC), fontSize = 13.sp) },
                        onClick = {
                            menuExpanded = false
                            runDiscovery(autoNavigate = true)
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("✏️ إدخال عنوان IP يدوياً...", color = Color(0xFFFDE047), fontSize = 13.sp) },
                        onClick = {
                            menuExpanded = false
                            manualIpInput = savedIp
                            showIpDialog = true
                        }
                    )
                }
            }

            Spacer(Modifier.width(5.dp))

            // Alarms Quick Badge
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(9.dp))
                    .background(if (untreatedAlarms > 0) Color(0xFF450A0A) else Color(0xFF13203B))
                    .border(1.dp, if (untreatedAlarms > 0) Color(0xFFEF4444) else Color(0xFF243656), RoundedCornerShape(9.dp))
                    .clickable {
                        webViewRef.value?.evaluateJavascript("if(typeof openAlarmsModal==='function')openAlarmsModal();", null)
                    }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (untreatedAlarms > 0) "🔔 $untreatedAlarms" else "🔔",
                    color = if (untreatedAlarms > 0) Color(0xFFFCA5A5) else Color(0xFFCBD5E1),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            Spacer(Modifier.width(5.dp))

            // Quick Scan Button
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(9.dp))
                    .background(Color(0xFF13203B))
                    .border(1.dp, Color(0xFF243656), RoundedCornerShape(9.dp))
                    .clickable { runDiscovery(autoNavigate = true) }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                if (scanning) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = Color(0xFF38BDF8))
                } else {
                    Text("🔍", fontSize = 12.sp)
                }
            }

            Spacer(Modifier.width(5.dp))

            // Reload Button
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(9.dp))
                    .background(Color(0xFF13203B))
                    .border(1.dp, Color(0xFF243656), RoundedCornerShape(9.dp))
                    .clickable {
                        loadError = null
                        pageLoading = true
                        webViewRef.value?.reload()
                    }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                Text("🔄", fontSize = 12.sp)
            }
        }

        if (pageLoading) {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth().height(2.dp),
                color = Color(0xFF38BDF8),
                trackColor = Color(0xFF0F172A)
            )
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    WebView(ctx).apply {
                        setBackgroundColor(AndroidColor.parseColor("#070D1A"))
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.databaseEnabled = true
                        settings.useWideViewPort = true
                        settings.loadWithOverviewMode = true
                        settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                        settings.cacheMode = WebSettings.LOAD_DEFAULT

                        // V11 Native JS Bridge for Direct Downloads & Clipboard Copy
                        addJavascriptInterface(activity.SolarCoreJsBridge(), "SolarCoreApp")

                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                val uri = request?.url ?: return false
                                val host = uri.host ?: return false
                                val isLocal = host.startsWith("192.168.") || host.startsWith("10.") || host.startsWith("172.") || host.endsWith(".local")
                                return if (isLocal) {
                                    if (host != savedIp) {
                                        savedIp = host; manualIpInput = host
                                        prefs.edit().putString("last_ip", host).apply()
                                    }
                                    false
                                } else {
                                    try { ctx.startActivity(Intent(Intent.ACTION_VIEW, uri)) } catch (_: Exception) {}
                                    true
                                }
                            }
                            override fun onPageFinished(view: WebView?, url: String?) {
                                pageLoading = false
                                canGoBack = view?.canGoBack() == true
                            }
                            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                                super.doUpdateVisitedHistory(view, url, isReload)
                                canGoBack = view?.canGoBack() == true
                            }
                            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                                if (request?.isForMainFrame == true) {
                                    pageLoading = false
                                    loadError = error?.description?.toString() ?: "تعذر الاتصال باللوحة"
                                }
                            }
                        }

                        webChromeClient = object : WebChromeClient() {
                            override fun onShowFileChooser(
                                webView: WebView?,
                                filePathCallback: ValueCallback<Array<Uri>>?,
                                fileChooserParams: FileChooserParams?
                            ): Boolean {
                                activity.launchFileChooser(filePathCallback)
                                return true
                            }
                        }

                        setDownloadListener(DownloadListener { url, _, contentDisposition, mimeType, _ ->
                            if (url.startsWith("http://") || url.startsWith("https://")) {
                                try {
                                    val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                                    val req = DownloadManager.Request(Uri.parse(url))
                                    val fn = URLUtil.guessFileName(url, contentDisposition, mimeType)
                                    req.setTitle(fn)
                                    req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                                    req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fn)
                                    dm.enqueue(req)
                                    Toast.makeText(ctx, "جاري تنزيل $fn", Toast.LENGTH_SHORT).show()
                                } catch (_: Exception) {
                                    Toast.makeText(ctx, "تعذر التنزيل", Toast.LENGTH_SHORT).show()
                                }
                            }
                        })

                        webViewRef.value = this
                        loadUrl(currentUrl)
                    }
                }
            )

            if (loadError != null) {
                Box(
                    modifier = Modifier.fillMaxSize().background(Color(0xFF070D1A)).padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
                            .background(Color(0xFF111B30)).border(1.dp, Color(0xFF243554), RoundedCornerShape(18.dp)).padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text("📡 تعذّر الاتصال بـ SolarCore EMS", color = Color(0xFFFCA5A5), fontSize = 18.sp, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(8.dp))
                        Text("العنوان الحالي: $savedIp\nتأكد من اتصال الهاتف بنفس شبكة Wi-Fi أو نقطة الطوارئ SolarCore-EMG.", color = Color(0xFFCBD5E1), fontSize = 13.sp)
                        Spacer(Modifier.height(16.dp))
                        Button(onClick = { runDiscovery(autoNavigate = true) }, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0284C7), contentColor = Color.White), modifier = Modifier.fillMaxWidth()) {
                            Text("🔍 إعادة البحث التلقائي (UDP 4210)", fontWeight = FontWeight.Bold)
                        }
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(onClick = { manualIpInput = savedIp; showIpDialog = true }, modifier = Modifier.fillMaxWidth()) {
                            Text("✏️ تعديل عنوان IP يدوياً", color = Color(0xFF38BDF8))
                        }
                        Spacer(Modifier.height(8.dp))
                        TextButton(onClick = { navigateToIp(savedIp) }) {
                            Text("🔄 إعادة المحاولة الآن", color = Color(0xFF94A3B8))
                        }
                    }
                }
            }
        }
    }

    if (showIpDialog) {
        AlertDialog(
            onDismissRequest = { showIpDialog = false },
            containerColor = Color(0xFF111B30),
            title = { Text("عنوان IP اللوحة", color = Color(0xFF38BDF8), fontWeight = FontWeight.Bold) },
            text = {
                OutlinedTextField(
                    value = manualIpInput,
                    onValueChange = { manualIpInput = it },
                    singleLine = true,
                    label = { Text("مثال: 192.168.10.155") },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White, unfocusedTextColor = Color.White,
                        focusedBorderColor = Color(0xFF38BDF8), unfocusedBorderColor = Color(0xFF243656)
                    )
                )
            },
            confirmButton = {
                Button(onClick = { showIpDialog = false; navigateToIp(manualIpInput) }, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0284C7), contentColor = Color.White)) { Text("اتصال") }
            },
            dismissButton = { TextButton(onClick = { showIpDialog = false }) { Text("إلغاء", color = Color(0xFF94A3B8)) } }
        )
    }
}
