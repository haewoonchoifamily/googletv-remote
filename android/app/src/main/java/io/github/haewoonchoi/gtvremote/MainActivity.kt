package io.github.haewoonchoi.gtvremote

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import io.github.haewoonchoi.gtvremote.tv.CertStore
import io.github.haewoonchoi.gtvremote.tv.FoundTv
import io.github.haewoonchoi.gtvremote.tv.LocalNet
import io.github.haewoonchoi.gtvremote.tv.PairingSession
import io.github.haewoonchoi.gtvremote.tv.Prefs
import io.github.haewoonchoi.gtvremote.tv.SubnetScanner
import io.github.haewoonchoi.gtvremote.tv.TvController
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {
    private lateinit var web: WebView
    private lateinit var tv: TvController
    private lateinit var certs: CertStore
    private val io = Executors.newCachedThreadPool()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.setBackgroundColor(Color.parseColor("#111318"))

        val sp = getSharedPreferences("tv", Context.MODE_PRIVATE)
        val prefs = object : Prefs {
            override var host: String?
                get() = sp.getString("host", null)
                set(v) { sp.edit().putString("host", v).apply() }
            override var name: String?
                get() = sp.getString("name", null)
                set(v) { sp.edit().putString("name", v).apply() }
            override var tvId: String?
                get() = sp.getString("tvId", null)
                set(v) { sp.edit().putString("tvId", v).commit() }
            // 페어링 기록은 앱을 지우기 전까지 유지 (commit으로 즉시 디스크에 저장)
            override var pairedIds: Set<String>
                get() = sp.getStringSet("pairedIds", emptySet())!!.toSet()
                set(v) { sp.edit().putStringSet("pairedIds", v.toSet()).commit() }
        }
        certs = CertStore(filesDir)
        // 가족 공용 인증서가 앱에 들어 있으면 사용 → 다른 휴대폰도 페어링 없이 연결
        runCatching { assets.open("household.p12").use { it.readBytes() } }.getOrNull()?.let { shared ->
            val changed = runCatching { certs.adoptShared(shared) }.getOrDefault(false)
            // 인증서가 바뀌면 이 휴대폰의 예전 페어링 기록은 무효 → TV가 거부하면 한 번만 다시 페어링
            if (changed) sp.edit().remove("pairedIds").commit()
        }
        tv = TvController(certs, prefs, "${Build.MANUFACTURER} ${Build.MODEL} 리모컨",
            onChange = ::pushState, rediscover = ::findTvs)

        SleepTimer.onChanged = ::pushState
        if (Build.VERSION.SDK_INT >= 36 &&
            checkSelfPermission(LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(LOCAL_NETWORK), 1)
        }

        web = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#111318"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            overScrollMode = View.OVER_SCROLL_NEVER
            webViewClient = WebViewClient()
            addJavascriptInterface(Bridge(), "AndroidBridge")
            loadUrl("file:///android_asset/index.html")
        }
        setContentView(web)
        // Android 15+ edge-to-edge: 상태바/내비게이션바 영역만큼 여백
        ViewCompat.setOnApplyWindowInsetsListener(web) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            WindowInsetsCompat.CONSUMED
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("window.__onBack && window.__onBack()") { r ->
                    if (r != "true") { isEnabled = false; onBackPressedDispatcher.onBackPressed(); isEnabled = true }
                }
            }
        })
    }

    /** 휴대폰 볼륨 버튼 → TV 볼륨 (TV에 연결된 동안만). */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val tvKey = when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> "VOLUME_UP"
            KeyEvent.KEYCODE_VOLUME_DOWN -> "VOLUME_DOWN"
            else -> null
        }
        if (tvKey != null && tv.connected) {
            io.execute { runCatching { tv.key(tvKey) } }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if ((keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) && tv.connected) return true
        return super.onKeyUp(keyCode, event)
    }

    override fun onResume() {
        super.onResume()
        io.execute { tv.resume() }
    }

    override fun onDestroy() {
        SleepTimer.onChanged = null
        tv.disconnect(notify = false)
        io.shutdownNow()
        super.onDestroy()
    }

    private fun js(script: String) = runOnUiThread { if (!isDestroyed) web.evaluateJavascript(script, null) }

    private fun stateJson(): JSONObject =
        JSONObject(tv.state().mapValues { (_, v) -> if (v is Map<*, *>) JSONObject(v) else v ?: JSONObject.NULL })
            .put("sleep_at", SleepTimer.endAt(this))

    private fun pushState() {
        js("window.__nativeEvent && window.__nativeEvent(${stateJson()})")
    }

    /** Android 네트워크 정보에서 Wi-Fi(또는 유선) IPv4 주소와 접두사 길이를 얻습니다. */
    private fun wifiNets(): List<LocalNet> {
        val cm = getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val nets = cm.allNetworks.mapNotNull { n ->
            val caps = cm.getNetworkCapabilities(n) ?: return@mapNotNull null
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return@mapNotNull null
            cm.getLinkProperties(n)?.linkAddresses
                ?.firstOrNull { it.address is Inet4Address }
                ?.let { LocalNet(it.address.hostAddress!!, it.prefixLength) }
        }.distinctBy { it.ip }
        return nets.ifEmpty {
            SubnetScanner.localNets().filter { !it.ip.startsWith("10.") || it.prefix >= 16 }
        }
    }

    @Volatile private var lastDiag = ""

    /** mDNS와 포트 스캔을 동시에 돌려 같은 Wi-Fi의 TV를 찾습니다 (각 TV의 ID 포함). */
    private fun findTvs(): List<FoundTv> {
        val nets = wifiNets()
        val nsd = io.submit(Callable { NsdDiscovery(this).discover() })
        val scan = io.submit(Callable { SubnetScanner.scanReport(certs, nets) })
        val all = LinkedHashMap<String, FoundTv>()
        val report = runCatching { scan.get() }.getOrNull()
        report?.tvs?.forEach { all[it.host] = it }
        val candidates = runCatching { nsd.get() }.getOrDefault(emptyList())
        candidates.forEach { c ->
            val prev = all[c.host]
            // 캐스트로만 발견된 기기는 리모컨 포트가 열려 있어야 Google TV
            if (prev == null && !c.remote && !SubnetScanner.portOpen(c.host, PairingSession.PAIR_PORT, 1500)) return@forEach
            val id = prev?.id ?: SubnetScanner.readInfo(certs, c.host)?.id
            all[c.host] = FoundTv(c.host, c.name, id) // mDNS 이름이 더 정확
        }
        lastDiag = if (nets.isEmpty()) "Wi-Fi에 연결되어 있지 않습니다."
        else "휴대폰 ${nets.joinToString()} · mDNS 기기 ${candidates.size}개 · 포트 스캔 ${report?.scanned ?: 0}곳 중 ${report?.responded ?: 0}곳 응답"
        return all.values.toList()
    }

    private fun discover(): JSONObject {
        val saved = tv.savedHost
        val list = findTvs().map {
            JSONObject().put("name", it.name).put("host", it.host)
                .put("connected", tv.connected && tv.host == it.host)
                .put("saved", it.host == saved)
                .put("paired", tv.isPaired(it.id))
        }.sortedWith(compareBy({ !it.getBoolean("connected") }, { !it.getBoolean("saved") }, { it.getString("name") }))
        return JSONObject().put("tvs", JSONArray(list)).put("info", lastDiag)
    }

    inner class Bridge {
        /** JS → 네이티브 호출. 결과는 window.__nativeResult(id, ok, data)로 돌려줍니다. */
        @JavascriptInterface
        fun call(method: String, argsJson: String, id: Int) {
            io.execute {
                val args = runCatching { JSONObject(argsJson) }.getOrDefault(JSONObject())
                try {
                    val result: Any = when (method) {
                        "state" -> stateJson()
                            .put("saved", tv.savedHost?.let { JSONObject().put("host", it) } ?: JSONObject.NULL)
                        "discover" -> discover()
                        "connect" -> JSONObject().put("status", tv.connect(args.getString("host"), args.optBoolean("force_pair", false))).put("name", tv.name ?: JSONObject.NULL)
                        "pair" -> { tv.finishPairing(args.getString("code")); JSONObject().put("status", "connected").put("name", tv.name ?: JSONObject.NULL) }
                        "disconnect" -> { tv.disconnect(); JSONObject().put("ok", true) }
                        "key" -> { tv.key(args.getString("key"), args.optString("direction", "SHORT")); JSONObject().put("ok", true) }
                        "text" -> { tv.text(args.getString("text")); JSONObject().put("ok", true) }
                        "launch" -> { tv.launch(args.getString("link")); JSONObject().put("ok", true) }
                        "sleep" -> {
                            val min = args.optInt("minutes", 0)
                            if (min > 0) SleepTimer.start(this@MainActivity, min) else SleepTimer.cancel(this@MainActivity)
                            JSONObject().put("sleep_at", SleepTimer.endAt(this@MainActivity))
                        }
                        else -> throw IllegalArgumentException("unknown method $method")
                    }
                    js("window.__nativeResult($id, true, $result)")
                } catch (e: Exception) {
                    val err = JSONObject().put("error", e.message ?: e.javaClass.simpleName)
                    js("window.__nativeResult($id, false, $err)")
                }
            }
        }
    }

    companion object {
        private const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
    }
}
