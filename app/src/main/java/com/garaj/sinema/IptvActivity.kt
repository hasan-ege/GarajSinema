package com.garaj.sinema

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** IPTV hesabı ve kanal listesi. Kanala dokununca araba ekranında açılır. */
class IptvActivity : Activity() {

    private lateinit var settingsBox: LinearLayout
    private lateinit var server: EditText
    private lateinit var user: EditText
    private lateinit var pass: EditText
    private lateinit var m3u: EditText
    private lateinit var progress: ProgressBar
    private lateinit var status: TextView
    private lateinit var groups: Spinner
    private lateinit var search: EditText
    private lateinit var list: ListView

    private var all: List<Channel> = emptyList()
    private var shown: List<Int> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (12 * resources.displayMetrics.density).toInt()
        val prefs = getSharedPreferences("iptv", Context.MODE_PRIVATE)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
            setBackgroundColor(Color.parseColor("#1E2A38"))
        }

        val top = LinearLayout(this)
        top.addView(label("IP TV", 24f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(Button(this).apply {
            text = "Hesap ayarları"
            isAllCaps = false
            setOnClickListener {
                settingsBox.visibility = if (settingsBox.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        })
        col.addView(top)

        settingsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        settingsBox.addView(label("Xtream Codes hesabı (sağlayıcınızın verdiği bilgiler)", 14f))
        server = field("Sunucu adresi (ör. http://sunucu.com:8080)", prefs.getString("server", ""))
        user = field("Kullanıcı adı", prefs.getString("user", ""))
        pass = field("Şifre", prefs.getString("pass", ""), password = true)
        settingsBox.addView(server)
        settingsBox.addView(user)
        settingsBox.addView(pass)
        settingsBox.addView(label("— ya da sadece M3U linki —", 14f))
        m3u = field("M3U linki (http://...)", prefs.getString("m3u", ""))
        settingsBox.addView(m3u)
        settingsBox.addView(Button(this).apply {
            text = "Kaydet ve kanalları yükle"
            isAllCaps = false
            setOnClickListener { load() }
        })
        col.addView(settingsBox)

        progress = ProgressBar(this).apply { visibility = View.GONE }
        col.addView(progress)
        status = label("", 13f)
        col.addView(status)

        groups = Spinner(this)
        col.addView(groups)
        search = field("Kanal ara", "")
        col.addView(search)

        list = ListView(this)
        col.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setContentView(col)

        groups.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) = filter()
            override fun onNothingSelected(p: AdapterView<*>?) = Unit
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) = filter()
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
        })
        list.setOnItemClickListener { _, _, pos, _ ->
            val index = shown.getOrNull(pos) ?: return@setOnItemClickListener
            PlayerBus.send(this, Cmd.Channel(index))
            val msg = if (PlayerBus.listener != null) "Arabada açılıyor: " else "Seçildi (araba ekranında açılır): "
            Toast.makeText(this, msg + all[index].name, Toast.LENGTH_SHORT).show()
        }

        all = Channels.get(this)
        if (all.isEmpty()) {
            status.text = "Hesap bilgilerinizi girip 'Kaydet ve kanalları yükle'ye basın."
        } else {
            settingsBox.visibility = View.GONE
            showChannels()
        }
    }

    private fun load() {
        val s = server.text.toString().trim()
        val u = user.text.toString().trim()
        val p = pass.text.toString()
        val link = m3u.text.toString().trim()
        getSharedPreferences("iptv", Context.MODE_PRIVATE).edit()
            .putString("server", s).putString("user", u).putString("pass", p).putString("m3u", link).apply()

        val url = when {
            link.isNotEmpty() -> link
            s.isNotEmpty() && u.isNotEmpty() -> {
                val base = (if (s.startsWith("http")) s else "http://$s").trimEnd('/')
                "$base/get.php?username=${enc(u)}&password=${enc(p)}&type=m3u_plus&output=m3u8"
            }
            else -> {
                status.text = "Sunucu, kullanıcı adı ve şifre ya da bir M3U linki girin."
                return
            }
        }

        progress.visibility = View.VISIBLE
        status.text = "Kanallar indiriliyor, liste büyükse bir dakika sürebilir…"
        Thread {
            val result = try {
                val c = URL(url).openConnection() as HttpURLConnection
                c.setRequestProperty("User-Agent", "VLC/3.0.20 LibVLC/3.0.20")
                c.connectTimeout = 15000
                c.readTimeout = 90000
                c.instanceFollowRedirects = true
                if (c.responseCode !in 200..299) error("Sunucu yanıtı: ${c.responseCode}")
                val parsed = c.inputStream.use { Channels.parse(it) }
                if (parsed.isEmpty()) error("Listede kanal bulunamadı. Bilgileri kontrol edin.")
                Channels.save(this, parsed)
                null
            } catch (e: Exception) {
                e.message ?: e.javaClass.simpleName
            }
            runOnUiThread {
                progress.visibility = View.GONE
                if (result != null) {
                    status.text = "Yüklenemedi: $result"
                } else {
                    all = Channels.get(this)
                    settingsBox.visibility = View.GONE
                    showChannels()
                }
            }
        }.start()
    }

    private fun showChannels() {
        val names = listOf("Tüm gruplar") + all.map { it.group }.distinct()
        groups.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, names)
        filter()
    }

    private fun filter() {
        val g = groups.selectedItemPosition.let { if (it <= 0) null else groups.selectedItem as String }
        val q = search.text.toString().trim()
        val idx = ArrayList<Int>()
        for (i in all.indices) {
            val ch = all[i]
            if (g != null && ch.group != g) continue
            if (q.isNotEmpty() && !ch.name.contains(q, ignoreCase = true)) continue
            idx.add(i)
            if (idx.size >= 2000) break
        }
        shown = idx
        list.adapter = object : ArrayAdapter<String>(
            this, android.R.layout.simple_list_item_1, idx.map { all[it].name }
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                (super.getView(position, convertView, parent) as TextView).apply { setTextColor(Color.WHITE) }
        }
        status.text = "${all.size} kanal yüklü · ${idx.size} gösteriliyor"
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun label(s: String, size: Float) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(Color.WHITE)
    }

    private fun field(hintText: String, value: String?, password: Boolean = false) = EditText(this).apply {
        hint = hintText
        setText(value.orEmpty())
        setTextColor(Color.WHITE)
        setHintTextColor(Color.LTGRAY)
        isSingleLine = true
        if (password) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
    }
}
