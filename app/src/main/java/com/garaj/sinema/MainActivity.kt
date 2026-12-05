package com.garaj.sinema

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.provider.OpenableColumns

/** Telefondaki kumanda ekranı. */
class MainActivity : Activity() {

    private lateinit var search: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Araba ekranındaki "Telefondaki videolar" listesi için.
        if (!Library.canReadVideos(this)) requestPermissions(arrayOf(Library.videoPermission), 2)
        val pad = (16 * resources.displayMetrics.density).toInt()

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
            setBackgroundColor(Color.parseColor("#1E2A38"))
        }

        col.addView(text("Garaj Sinema", 26f, bold = true))
        col.addView(text("Seçtiğiniz kanal veya video araba ekranında açılır.", 15f))

        col.addView(text("IP TV", 18f, bold = true, top = pad))
        col.addView(button("IP TV kanalları") { startActivity(Intent(this, IptvActivity::class.java)) })

        col.addView(text("Telefondaki video", 18f, bold = true, top = pad))
        col.addView(button("Video dosyası seç") { pickVideo() })

        col.addView(text("Stremio eklentileri", 18f, bold = true, top = pad))
        val addonUrl = EditText(this).apply {
            hint = "Eklenti adresi (…/manifest.json)"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.LTGRAY)
            isSingleLine = true
        }
        col.addView(addonUrl)
        val addonList = text(Stremio.urls(this).joinToString("\n"), 13f)
        col.addView(button("Eklentiyi ekle") {
            val u = addonUrl.text.toString()
            if (u.isBlank()) return@button
            Thread {
                val msg = try { "Eklendi: " + Stremio.add(this, u).name } catch (e: Exception) { "Eklenemedi: ${e.message}" }
                runOnUiThread {
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    addonList.text = Stremio.urls(this).joinToString("\n")
                    addonUrl.setText("")
                }
            }.start()
        })
        col.addView(addonList)

        col.addView(text("Ekran yansıtma", 18f, bold = true, top = pad))
        col.addView(button("Telefon ekranını arabaya yansıt") { Mirror.request(this) })
        col.addView(button("Yansıtmayı durdur") { Mirror.stop() })

        col.addView(text("YouTube", 18f, bold = true, top = pad))
        search = EditText(this).apply {
            hint = "Ara veya link yapıştır"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.LTGRAY)
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { _, _, _ -> openYoutube(); true }
        }
        col.addView(search)
        col.addView(button("Arabada aç") { openYoutube() })

        col.addView(text("Kumanda", 18f, bold = true, top = pad))
        val row1 = LinearLayout(this)
        row1.addView(button("-10 sn") { send(Cmd.Seek(-10)) }, weight())
        row1.addView(button("Oynat / Dur") { send(Cmd.Toggle) }, weight())
        row1.addView(button("+10 sn") { send(Cmd.Seek(10)) }, weight())
        col.addView(row1)
        val row2 = LinearLayout(this)
        row2.addView(button("◀ Kanal") { send(Cmd.ChannelStep(-1)) }, weight())
        row2.addView(button("Kanal ▶") { send(Cmd.ChannelStep(1)) }, weight())
        col.addView(row2)
        col.addView(button("Geri (önceki sayfa / tam ekrandan çık)") { send(Cmd.Back) })

        col.addView(text(
            "Araba ekranında görünmüyorsa: Android Auto ayarlarında sürüm numarasına " +
            "10 kez dokunup geliştirici modunu açın, sağ üstteki menüden " +
            "Geliştirici ayarları → 'Bilinmeyen kaynaklar'ı işaretleyin.",
            13f, top = pad * 2
        ))

        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#1E2A38"))
            addView(col)
        })
    }

    private fun pickVideo() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "video/*"
        }
        @Suppress("DEPRECATION")
        startActivityForResult(i, PICK)
    }

    @Deprecated("Activity API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode != PICK || resultCode != RESULT_OK || uri == null) return
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) { }
        val name = try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0)?.substringBeforeLast('.') else null
            }
        } catch (_: Exception) { null }
        send(Cmd.file(uri, name ?: "Video"))
    }

    private fun openYoutube() {
        val q = search.text.toString().trim()
        when {
            q.isEmpty() -> Toast.makeText(this, "Arama yazın ya da bir YouTube linki yapıştırın.", Toast.LENGTH_SHORT).show()
            // YouTube arabadaki tarayıcıda (mobil site) açılır.
            YouTube.isYoutubeLink(q) -> send(Cmd.Url(q.replace("://www.", "://m.").replace("://youtube.", "://m.youtube.")))
            q.startsWith("http") -> send(Cmd.Url(q))
            else -> send(Cmd.Url("https://m.youtube.com/results?search_query=" + java.net.URLEncoder.encode(q, "UTF-8")))
        }
    }

    private fun send(cmd: Cmd) {
        PlayerBus.send(this, cmd)
        if (PlayerBus.listener == null && (cmd is Cmd.Play || cmd is Cmd.Url)) {
            Toast.makeText(this, "Kaydedildi; araba ekranında Garaj Sinema açılınca oynar.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun text(s: String, size: Float, bold: Boolean = false, top: Int = 0) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(Color.WHITE)
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        setPadding(0, top, 0, top / 3)
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        gravity = Gravity.CENTER
        setOnClickListener { onClick() }
    }

    private fun weight() = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)

    companion object { private const val PICK = 1 }
}
