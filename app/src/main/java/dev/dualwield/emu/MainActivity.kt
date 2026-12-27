package dev.dualwield.emu

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import java.io.File
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private var games = listOf<Store.Game>()
    private var shown = listOf<Store.Game>()
    private var tab: Sys? = null
    private lateinit var list: ListView
    private lateinit var empty: TextView
    private lateinit var action: TextView
    private lateinit var tabs: LinearLayout
    private var scanning = false
    private var iisuPending = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val pad = dp(16)
        tabs = LinearLayout(this)
        list = ListView(this).apply {
            divider = null
            clipToPadding = false
            setPadding(0, dp(8), 0, dp(24))
            adapter = rows
            setOnItemClickListener { _, _, i, _ -> play(shown[i]) }
        }
        empty = TextView(this).apply { setTextColor(MUTED); textSize = 16f; gravity = Gravity.CENTER; setPadding(pad, pad * 2, pad, pad) }
        action = pill("") {}
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            setBackgroundColor(BG)
            setPadding(pad, pad, pad, 0)
            addView(tabs)
            addView(empty)
            addView(action, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL })
            addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        })
        fun tab(label: String, s: Sys?) = tabs.addView(pill(label) { select(s) }.apply { tag = s ?: "all" }, tabParams())
        tab("All", null)
        tab("DS", Sys.NDS); tab("GBA", Sys.GBA); tab("N64", Sys.N64); tab("PS2", Sys.PS2)
        tabs.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        tabs.addView(pill("Settings") { settings() }, tabParams())
        select(null)
    }

    private fun tabParams() = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) }

    override fun onResume() {
        super.onResume()
        refresh()
        if (iisuPending && Store.hasAccess(this)) { iisuPending = false; addToIisu() }
    }

    private fun select(s: Sys?) {
        tab = s
        for (i in 0 until tabs.childCount) tabs.getChildAt(i).let { it.isSelected = it.tag == (s ?: "all") }
        show()
    }

    /** L1/R1 switch tabs. */
    override fun onKeyDown(code: Int, e: KeyEvent): Boolean {
        val step = when (code) { KeyEvent.KEYCODE_BUTTON_R1 -> 1; KeyEvent.KEYCODE_BUTTON_L1 -> -1; else -> return super.onKeyDown(code, e) }
        val order = listOf(null) + Sys.entries
        select(order[(order.indexOf(tab) + step + order.size) % order.size])
        return true
    }

    private fun refresh() {
        if (!Store.hasAccess(this)) { show(); return }
        if (scanning) return
        scanning = true
        show()
        thread {
            Store.prepareFolders()
            val found = runCatching { Store.scan(this) }.getOrDefault(emptyList())
            runOnUiThread { games = found; scanning = false; show() }
        }
    }

    private fun show() {
        shown = games.filter { tab == null || it.system == tab }
        rows.notifyDataSetChanged()
        val access = Store.hasAccess(this)
        val blank = !access || shown.isEmpty()
        empty.visibility = if (blank) View.VISIBLE else View.GONE
        action.visibility = if (blank && !scanning) View.VISIBLE else View.GONE
        list.visibility = if (blank) View.GONE else View.VISIBLE
        if (!access) {
            empty.text = "DualWield needs access to your files to find games and keep saves in the DualWield folder."
            action.text = "Allow file access"
            action.setOnClickListener { requestAccess() }
        } else {
            empty.text = if (scanning) "Looking for games…"
                else "No ${tab?.label ?: ""} games found. DualWield looks in ROMs folders on internal storage and the SD card.".replace("  ", " ")
            action.text = "Add a game folder"
            action.setOnClickListener { pickFolder() }
        }
    }

    private val rows = object : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(i: Int) = shown[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun getView(i: Int, old: View?, parent: ViewGroup): View {
            val row = old as? LinearLayout ?: LinearLayout(this@MainActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(14))
                addView(TextView(context).apply { setTextColor(Color.WHITE); textSize = 17f; maxLines = 1 }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(TextView(context).apply { setTextColor(ACCENT); textSize = 13f })
            }
            (row.getChildAt(0) as TextView).text = shown[i].title
            (row.getChildAt(1) as TextView).text = shown[i].system.id.uppercase()
            return row
        }
    }

    private fun play(g: Store.Game) {
        thread { runCatching { LaunchActivity.start(this, g.file, g.system) }.onFailure { e -> runOnUiThread { message("Cannot start this game", e.message ?: "") } } }
    }

    // ------------------------------------------------------------ settings

    private fun settings() {
        val p = Store.prefs(this)
        val driver = Driver.selected(this)
        val driverName = Driver.name(this, driver) ?: "Mesa Turnip (bundled)"
        val labels = p.getBoolean("labels", false)
        val biosCount = Store.bios.listFiles()?.count { it.isFile } ?: 0
        val items = listOf<Pair<String, () -> Unit>>(
            "Graphics driver: $driverName" to ::chooseDriver,
            "Add DualWield to iiSU" to ::addToIisu,
            "Add a game folder" to ::pickFolder,
            "Add a PS2 BIOS (${if (biosCount == 0) "none yet" else "$biosCount files"})" to { pickFile(REQ_BIOS) },
            "Face buttons: ${if (labels) "match the letters" else "match the position"}" to {
                p.edit().putBoolean("labels", !labels).commit(); settings()
            },
            "Licenses" to {
                message("Licenses", "DualWield is free software under the GNU GPL v3.\n\nCores: melonDS DS (GPLv3), mGBA (MPL 2.0), " +
                    "Mupen64Plus-Next with ParaLLEl-RDP (GPLv2 and others), ARMSX2 / PCSX2 (GPLv3).\n" +
                    "Graphics: Mesa Turnip (MIT), libadrenotools (BSD 2-Clause).")
            },
        )
        AlertDialog.Builder(this).setTitle("Settings").setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }.show()
    }

    private fun addToIisu() {
        if (!Store.hasAccess(this)) {
            iisuPending = true
            AlertDialog.Builder(this).setTitle("iiSU").setMessage("DualWield needs file access to add itself to iiSU's emulator list. Turn it on in the next screen, then come back.")
                .setPositiveButton("Continue") { _, _ -> requestAccess() }.setNegativeButton("Cancel") { _, _ -> iisuPending = false }.show()
            return
        }
        thread { val m = Iisu.install(this); runOnUiThread { message("iiSU", m) } }
    }

    private fun chooseDriver() {
        val gpu = Native.gpuName().ifEmpty { "Unknown GPU" }
        val items = mutableListOf<Pair<String, () -> Unit>>(
            "Mesa Turnip for Adreno 6xx/7xx (bundled)" to { Driver.select(this, Driver.TURNIP) },
            "System driver" to { Driver.select(this, Driver.SYSTEM) },
        )
        Driver.name(this, Driver.CUSTOM)?.let { items += it to { Driver.select(this, Driver.CUSTOM) } }
        items += "Install a driver package (.zip)…" to { pickFile(REQ_DRIVER) }
        AlertDialog.Builder(this).setTitle("Graphics driver · $gpu")
            .setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }.show()
    }

    private fun message(title: String, text: String) {
        if (!isFinishing) AlertDialog.Builder(this).setTitle(title).setMessage(text).setPositiveButton("OK", null).show()
    }

    private fun requestAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            val app = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
            runCatching { startActivity(app) }.onFailure { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
        } else requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), 1)
    }

    private fun pickFolder() = startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_FOLDER)
    private fun pickFile(req: Int) =
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), req)

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, result: Int, data: Intent?) {
        val uri = data?.data ?: return
        if (result != RESULT_OK) return
        thread {
            val error = runCatching {
                when (req) {
                    REQ_FOLDER -> {
                        val (vol, rel) = (DocumentsContract.getTreeDocumentId(uri) + ":").split(":")
                        val dir = File(if (vol == "primary") android.os.Environment.getExternalStorageDirectory() else File("/storage/$vol"), rel)
                        check(dir.canRead()) { "DualWield cannot read that folder." }
                        Store.prefs(this).edit().putStringSet("folders", Store.extraFolders(this) + dir.path).commit()
                    }
                    REQ_BIOS -> {
                        val name = File(Store.displayName(this, uri) ?: "bios.bin").name
                        Store.bios.mkdirs()
                        contentResolver.openInputStream(uri)!!.use { i -> File(Store.bios, name).outputStream().use { i.copyTo(it) } }
                    }
                    REQ_DRIVER -> {
                        contentResolver.openInputStream(uri)!!.use { Driver.install(this, Driver.CUSTOM, it) }
                        Driver.select(this, Driver.CUSTOM)
                    }
                }
            }.exceptionOrNull()
            runOnUiThread { if (error != null) message("That did not work", error.message ?: "Unknown error") else refresh() }
        }
    }

    private companion object { const val REQ_FOLDER = 10; const val REQ_BIOS = 11; const val REQ_DRIVER = 12 }
}
