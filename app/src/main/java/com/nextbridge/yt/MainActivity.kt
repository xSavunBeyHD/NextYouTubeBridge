package com.nextbridge.yt

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.yausername.ffmpeg.FFmpeg
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val uiHandler = Handler(Looper.getMainLooper())

    private lateinit var tvUrl: TextView
    private lateinit var tvNowPlaying: TextView
    private lateinit var btnToggleServer: Button
    private lateinit var resultsContainer: LinearLayout
    private lateinit var tvLogs: TextView

    private val logRefresher = object : Runnable {
        override fun run() {
            val txt = if (BridgeState.logs.isEmpty()) {
                "Log bekleniyor..."
            } else {
                BridgeState.logs.takeLast(12).joinToString("\n")
            }
            tvLogs.text = txt
            uiHandler.postDelayed(this, 1500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvUrl = findViewById(R.id.tvUrl)
        tvNowPlaying = findViewById(R.id.tvNowPlaying)
        btnToggleServer = findViewById(R.id.btnToggleServer)
        resultsContainer = findViewById(R.id.resultsContainer)

        // Uygulama içine canlı log kutusu ekle
        tvLogs = TextView(this).apply {
            setBackgroundColor(Color.parseColor("#0B1220"))
            setTextColor(Color.parseColor("#94A3B8"))
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setPadding(24, 24, 24, 24)
            text = "Hazır..."
        }
        (resultsContainer.parent as? LinearLayout)?.addView(tvLogs)

        val etSearch = findViewById<EditText>(R.id.etSearch)
        val btnSearch = findViewById<Button>(R.id.btnSearch)
        val btnCopyUrl = findViewById<Button>(R.id.btnCopyUrl)
        val etJump = findViewById<EditText>(R.id.etJump)
        val btnJump = findViewById<Button>(R.id.btnJump)

        btnToggleServer.setOnClickListener {
            if (BridgeService.server?.isRunning == true) {
                BridgeService.server?.stop()
                BridgeService.server = null
                try { stopService(Intent(this, BridgeService::class.java)) } catch (_: Exception) {}
                BridgeState.log("Sunucu durduruldu.")
                updateServerUi(false)
            } else {
                startBridgeAsync()
            }
        }

        btnCopyUrl.setOnClickListener {
            val url = "http://${BridgeServer.getLanIp()}:8080/live/now.ts"
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Uydu URL", url))
            Toast.makeText(this, "Kopyalandı: $url", Toast.LENGTH_SHORT).show()
        }

        btnSearch.setOnClickListener {
            val q = etSearch.text.toString().trim()
            if (q.isEmpty()) return@setOnClickListener
            Toast.makeText(this, "YouTube aranıyor...", Toast.LENGTH_SHORT).show()
            scope.launch {
                try {
                    val items = withContext(Dispatchers.IO) { YouTubeHelper.search(q) }
                    renderResults(items)
                } catch (e: Exception) {
                    BridgeState.log("Arama hatasi: ${e.message}")
                    Toast.makeText(this@MainActivity, "Hata: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }

        findViewById<Button>(R.id.btnBack60).setOnClickListener { seekDelta(-60) }
        findViewById<Button>(R.id.btnBack30).setOnClickListener { seekDelta(-30) }
        findViewById<Button>(R.id.btnFwd30).setOnClickListener { seekDelta(30) }
        findViewById<Button>(R.id.btnFwd60).setOnClickListener { seekDelta(60) }

        btnJump.setOnClickListener {
            val txt = etJump.text.toString().trim()
            val sec = parseTime(txt)
            if (sec == null) {
                Toast.makeText(this, "Örnek format: 12:30", Toast.LENGTH_SHORT).show()
            } else {
                applySeek(sec)
            }
        }

        updateServerUi(BridgeService.server?.isRunning == true)
        uiHandler.post(logRefresher)
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(logRefresher)
        super.onDestroy()
    }

    private fun startBridgeAsync() {
        tvUrl.text = "FFmpeg & Sunucu başlatılıyor..."
        btnToggleServer.isEnabled = false
        scope.launch {
            withContext(Dispatchers.IO) {
                try {
                    BridgeState.log("FFmpeg hazirlaniyor...")
                    FFmpeg.getInstance().init(applicationContext)
                    BridgeState.log("FFmpeg init OK")
                } catch (e: Exception) {
                    BridgeState.log("FFmpeg init HATA: ${e.message}")
                }
                try {
                    if (BridgeService.server == null) {
                        BridgeService.server = BridgeServer(applicationContext, 8080).also { it.start() }
                    }
                } catch (e: Exception) {
                    BridgeState.log("Port 8080 HATA: ${e.message}")
                }
            }
            // Arka plan kilidi için servisi ayrıca dene (hata verse bile sunucu çalışır)
            try {
                val intent = Intent(this@MainActivity, BridgeService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(intent)
                } else {
                    startService(intent)
                }
            } catch (e: Exception) {
                BridgeState.log("Servis uyarisi: ${e.message}")
            }
            btnToggleServer.isEnabled = true
            updateServerUi(BridgeService.server?.isRunning == true)
        }
    }

    private fun updateServerUi(running: Boolean) {
        val ip = BridgeServer.getLanIp()
        if (running) {
            tvUrl.text = "AÇIK — Uydu URL: http://$ip:8080/live/now.ts"
            btnToggleServer.text = "Sunucuyu Durdur"
        } else {
            tvUrl.text = "Sunucu kapalı (Başlat'a basın)"
            btnToggleServer.text = "Sunucuyu Başlat"
        }
    }

    private fun renderResults(items: List<VideoItem>) {
        resultsContainer.removeAllViews()
        items.forEach { item ->
            val btn = Button(this).apply {
                text = "▶ ${item.title} (${BridgeState.formatSec(item.durationSec)})"
                isAllCaps = false
                setOnClickListener {
                    BridgeState.currentVideo = item
                    BridgeState.startSec = 0L
                    BridgeService.server?.stopActiveStreams()
                    tvNowPlaying.text = "▶ ${item.title} [00:00]"
                    BridgeState.log("Secildi: ${item.title}")
                    Toast.makeText(
                        this@MainActivity,
                        "Seçildi! Uydu alıcısından YT kanalına OK basın.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            resultsContainer.addView(btn)
        }
    }

    private fun seekDelta(deltaSec: Long) {
        val target = (BridgeState.currentPositionSec() + deltaSec).coerceAtLeast(0L)
        applySeek(target)
    }

    private fun applySeek(targetSec: Long) {
        val v = BridgeState.currentVideo ?: return
        BridgeState.startSec = targetSec
        BridgeService.server?.stopActiveStreams()
        val fmt = BridgeState.formatSec(targetSec)
        tvNowPlaying.text = "▶ ${v.title} [$fmt]"
        BridgeState.log("Sarildi: $fmt")
        Toast.makeText(this, "$fmt konumuna sarıldı. TV'de OK basın.", Toast.LENGTH_SHORT).show()
    }

    private fun parseTime(text: String): Long? {
        val parts = text.split(":")
        val nums = parts.map { it.trim().toLongOrNull() ?: return null }
        return when (nums.size) {
            1 -> nums[0]
            2 -> nums[0] * 60 + nums[1]
            3 -> nums[0] * 3600 + nums[1] * 60 + nums[2]
            else -> null
        }
    }
}
