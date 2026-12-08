package fr.local.convertisseuraudio

import android.Manifest
import android.app.Activity
import android.content.*
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.os.*
import android.view.*
import android.view.inputmethod.InputMethodManager
import android.widget.*
import android.text.*
import java.io.File
import java.text.DecimalFormat
import java.util.Locale

class MainActivity : Activity() {
    companion object {
        @Volatile var isForeground = false
        const val ACTION_QUICK_RECORD = "fr.local.convertisseuraudio.QUICK_RECORD"
    }

    private lateinit var root: LinearLayout
    private lateinit var screenFrame: LinearLayout
    private var headerRow: LinearLayout? = null
    private var page = "converter"
    private val library by lazy { LibraryMeta(this) }
    private var noteField: EditText? = null
    private var noteKey: String? = null
    private var savedNote = ""
    private var noteToggle: (() -> Unit)? = null
    private fun flushNote() {
        val key=noteKey ?: return
        val value=noteField?.text?.toString() ?: return
        if(value==savedNote) return
        try { library.updateNote(key,value); savedNote=value }
        catch(_:Exception) { Toast.makeText(this,"Impossible de sauvegarder la note",Toast.LENGTH_LONG).show() }
    }
    private var transcriptRefresh: (() -> Unit)? = null
    private var transcriptHighlighter: ((Int) -> Unit)? = null
    private var inlineTranscriptCancel: (() -> Unit)? = null
    private fun reloadInlineNote(key: String) {
        if (noteKey != key) return
        val updated = library.get(key).note
        savedNote = updated
        noteField?.setText(updated)
    }
    private fun clearNoteEditor() { flushNote(); noteField=null; noteKey=null; noteToggle=null; transcriptRefresh=null; transcriptHighlighter=null; inlineTranscriptCancel?.invoke(); inlineTranscriptCancel=null }
    private fun inlineNotes(file:AudioStorage.Recording) {
        savedNote=library.get(file.key).note; noteKey=file.key
        val editor=EditText(this).apply {
            inputType=android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setText(savedNote); hint="Ajouter une note…"; textSize=15f; gravity=Gravity.TOP or Gravity.START
            setTextColor(colors[0]); setHintTextColor(colors[1]); minLines=3; maxLines=6; setPadding(dp(12),dp(10),dp(12),dp(10))
            background=android.graphics.drawable.GradientDrawable().apply { setColor(surface); cornerRadius=dp(12).toFloat() }
            isVerticalScrollBarEnabled=true
            setOnTouchListener { v,event -> v.parent?.requestDisallowInterceptTouchEvent(event.actionMasked!=MotionEvent.ACTION_UP && event.actionMasked!=MotionEvent.ACTION_CANCEL && (v.canScrollVertically(1)||v.canScrollVertically(-1))); false }
        }
        noteField=editor
        val header=LinearLayout(this).apply { gravity=Gravity.CENTER_VERTICAL; minimumHeight=dp(44); isClickable=true; isFocusable=true }
        val label=text("Notes",15f,true).apply { setTextColor(accent) }
        val chevron=text("",20f).apply { setTextColor(accent); gravity=Gravity.CENTER }
        header.addView(label,LinearLayout.LayoutParams(0,-2,1f)); header.addView(chevron,LinearLayout.LayoutParams(dp(40),-2))
        root.addView(header); root.addView(editor,LinearLayout.LayoutParams(-1,-2))
        var expanded=prefs.getBoolean("notes_expanded",true)
        fun render() { editor.visibility=if(expanded) View.VISIBLE else View.GONE; chevron.text=if(expanded) "⌃" else "⌄"; header.contentDescription=if(expanded) "Replier les notes" else "Ouvrir les notes" }
        fun toggle() { if(expanded) { flushNote(); (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(editor.windowToken,0); editor.clearFocus() }; expanded=!expanded; prefs.edit().putBoolean("notes_expanded",expanded).apply(); render() }
        header.setOnClickListener { toggle() }; noteToggle={ if(!expanded) toggle(); editor.requestFocus(); (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(editor,InputMethodManager.SHOW_IMPLICIT) }; render()
    }
    private var libraryTab = "all"
    private var currentFolderPath = ""
    private fun sanitizeFolderPath(raw: String): String =
        raw.trim().split('/').map { it.trim() }.filter { it.isNotEmpty() && it != "." && it != ".." }.joinToString("/")
    private fun knownFolders(): List<String> {
        val saved = prefs.getStringSet("known_folders", emptySet()) ?: emptySet()
        return (library.folders() + saved)
            .map { sanitizeFolderPath(it) }
            .filter { it.isNotEmpty() }
            .flatMap { path -> val parts = path.split('/'); parts.indices.map { parts.take(it + 1).joinToString("/") } }
            .distinct()
            .sorted()
    }
    private fun rememberFolder(path: String) {
        val clean = sanitizeFolderPath(path)
        if (clean.isEmpty()) return
        val next = (prefs.getStringSet("known_folders", emptySet()) ?: emptySet()).toMutableSet()
        next.add(clean)
        prefs.edit().putStringSet("known_folders", next).apply()
    }
    private fun createFolderDialog(parentPath: String = currentFolderPath, onCreated: (String) -> Unit) {
        val input = field("", if (parentPath.isEmpty()) "Ex. Réunions ou Projets/Client" else "Nom du sous-dossier")
        val title = if (parentPath.isEmpty()) "Nouveau dossier" else "Sous-dossier dans $parentPath"
        android.app.AlertDialog.Builder(this)
            .setTitle(title)
            .setView(input)
            .setNegativeButton("Annuler", null)
            .setPositiveButton("Créer") { _, _ ->
                val raw = sanitizeFolderPath(input.text.toString())
                if (raw.isEmpty()) return@setPositiveButton
                val full = if (parentPath.isEmpty() || raw.contains('/')) raw else "$parentPath/$raw"
                rememberFolder(full)
                onCreated(full)
            }
            .show()
    }
    private fun editNote(file:AudioStorage.Recording) {
        val entry=library.get(file.key)
        val input=field(entry.note,"Note").apply { setSingleLine(false); minLines=5; gravity=Gravity.TOP }
        android.app.AlertDialog.Builder(this).setTitle("Notes · ${file.title}").setView(input).setNegativeButton("Annuler",null).setPositiveButton("Enregistrer") { _,_ -> library.put(file.key,library.get(file.key).copy(note=input.text.toString())) }.show()
    }
    private fun toggleFavorite(file:AudioStorage.Recording) { val entry=library.get(file.key); library.put(file.key,entry.copy(favorite=!entry.favorite)); if(page=="files") showFiles() else Toast.makeText(this,if(entry.favorite) "Favori retiré" else "Favori ajouté",Toast.LENGTH_SHORT).show() }
    private fun assignFolder(file:AudioStorage.Recording) {
        val entry = library.get(file.key)
        val existing = knownFolders()
        val items = mutableListOf<Pair<String, () -> Unit>>()
        items.add((if (entry.folder.isEmpty()) "✓ " else "") + "Racine (aucun dossier)" to {
            library.put(file.key, library.get(file.key).copy(folder = ""))
            if (page == "files") showFiles() else Toast.makeText(this, "Déplacé à la racine", Toast.LENGTH_SHORT).show()
        })
        existing.forEach { folderPath ->
            val mark = if (entry.folder == folderPath) "✓ " else "📁 "
            items.add("$mark$folderPath" to {
                library.put(file.key, library.get(file.key).copy(folder = folderPath))
                if (page == "files") showFiles() else Toast.makeText(this, "Classé dans $folderPath", Toast.LENGTH_SHORT).show()
            })
        }
        items.add("+ Nouveau dossier…" to {
            createFolderDialog("") { created ->
                library.put(file.key, library.get(file.key).copy(folder = created))
                if (page == "files") showFiles() else Toast.makeText(this, "Classé dans $created", Toast.LENGTH_SHORT).show()
            }
        })
        showActionSheet("Classer dans un dossier", items)
    }
    private fun chooseSort() {
        val labels = listOf("Date décroissante", "Date croissante", "Nom A–Z", "Nom Z–A", "Durée décroissante", "Durée croissante", "Taille décroissante", "Taille croissante")
        val current = prefs.getInt("library_sort", 0).coerceIn(0, 7)
        val items = labels.mapIndexed { i, label ->
            (if (i == current) "✓ $label" else label) to {
                prefs.edit().putInt("library_sort", i).apply()
                showFiles()
            }
        }
        showActionSheet("Trier les enregistrements", items)
    }
    private var player: MediaPlayer? = null
    private var activeFile: String? = null
    private fun releasePlayer() {
        player?.let { m -> activeFile?.let { k -> runCatching { prefs.edit().putInt("position:$k", m.currentPosition).apply() } } }
        player?.release(); player = null; activeFile = null
    }
    private fun mediaFor(file: AudioStorage.Recording): MediaPlayer? {
        if (activeFile == file.key && player != null) return player
        releasePlayer()
        val m = MediaPlayer()
        return try {
            if (file.uri != null) m.setDataSource(this, file.uri) else m.setDataSource(file.file!!.absolutePath)
            m.prepare(); m.seekTo(prefs.getInt("position:${file.key}",0).coerceIn(0,m.duration.coerceAtLeast(0)))
            player=m; activeFile=file.key; m.setOnCompletionListener { if(player===m && page=="files") showFiles() }; m
        } catch (_: Exception) { m.release(); null }
    }
    private val durationCache = mutableMapOf<String, Pair<Long, Long>>()
    private fun durationOf(file: AudioStorage.Recording): Long {
        durationCache[file.key]?.takeIf { it.first == file.modified }?.let { return it.second }
        val r = android.media.MediaMetadataRetriever()
        val ms = try { if(file.uri!=null) r.setDataSource(this,file.uri) else r.setDataSource(file.file!!.path); r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: -1L }
        catch (_: Exception) { -1L } finally { runCatching { r.release() } }
        if(ms >= 0) durationCache[file.key] = file.modified to ms
        return ms
    }
    private fun shortTime(ms: Long) = if(ms < 0) "—" else if(ms in 1L..999L) String.format(Locale.FRANCE,"%.2f s",ms/1000.0) else String.format(Locale.FRANCE,"%02d:%02d",ms/60000,ms/1000%60)
    private inner class GlyphButton(context: Context): Button(context) {
        private var glyph = 0
        private var art: android.graphics.drawable.Drawable? = null
        fun updateGlyph(value: Int) {
            if(glyph==value) return
            glyph=value; art=if(value!=0) context.getDrawable(value)?.mutate() else null; invalidate()
        }
        override fun onDraw(canvas:android.graphics.Canvas) {
            if(glyph==0) { super.onDraw(canvas); return }
            val icon=art ?: return
            val size=dp(if(width>=dp(64) && height>=dp(64)) 30 else 24)
            val left=(width-size)/2; val top=(height-size)/2
            icon.setBounds(left,top,left+size,top+size); icon.setTint(currentTextColor); icon.draw(canvas)
        }
    }
    private fun iconFor(label:String):Int=when(label) {
        "‹" -> R.drawable.ui_back; "⚙" -> R.drawable.ui_settings; "♲", "⌫", "Supprimer" -> R.drawable.ui_trash
        "☑" -> R.drawable.ui_select; "☐" -> R.drawable.ui_select_empty; "☷" -> R.drawable.ui_folder; "✓" -> R.drawable.ui_check; "⋮" -> R.drawable.ui_more
        "▶" -> R.drawable.ui_play; "Ⅱ" -> R.drawable.ui_pause; "■" -> R.drawable.ui_stop; "●" -> R.drawable.ui_record
        "↶", "↶ Restaurer" -> R.drawable.ui_restore; "↶ 10" -> R.drawable.ui_rewind; "10 ↷" -> R.drawable.ui_forward
        "Partager" -> R.drawable.ui_share; "Repères", "+ Repère", "Marqueur" -> R.drawable.ui_bookmark; "Améliorer" -> R.drawable.ui_wave; "Raccourcir", "Conserver" -> R.drawable.ui_scissors
        "Rechercher" -> R.drawable.ui_search; "×" -> R.drawable.ui_close; "⇅" -> R.drawable.ui_swap; "▢" -> R.drawable.ui_copy; "☆" -> R.drawable.ui_star
        else -> 0
    }
    private fun showGlyph(b:Button?,label:String) { if(b is GlyphButton) { b.updateGlyph(iconFor(label)); val displayed=if(iconFor(label)==0) label else ""; if(b.text.toString()!=displayed) b.text=displayed } else b?.text=label }
    private fun iconButton(label:String, description:String, action:()->Unit): Button = GlyphButton(this).apply {
        isAllCaps=false; minWidth=0; minimumWidth=0; minHeight=0; minimumHeight=0; textSize=15f; gravity=Gravity.CENTER; contentDescription=description; setTextColor(colors[0]); setPadding(0,0,0,0)
        val mask=android.graphics.drawable.GradientDrawable().apply { shape=android.graphics.drawable.GradientDrawable.OVAL; setColor(-1) }
        background=android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(0x22596B8D),null,mask)
        showGlyph(this,label); setOnClickListener { action() }
    }
    private fun bottomSpace() { root.addView(Space(this),LinearLayout.LayoutParams(1,0,1f)) }
    private fun labeledControl(label:String, description:String, action:()->Unit):LinearLayout=LinearLayout(this).apply {
        orientation=LinearLayout.VERTICAL; gravity=Gravity.CENTER; addView(iconButton(label,description,action),LinearLayout.LayoutParams(dp(48),dp(48)))
        addView(text(description,11f).apply { gravity=Gravity.CENTER; setPadding(0,0,0,0) }); setOnClickListener { action() }
    }
    private fun labeledPrimary(label:String, description:String, action:()->Unit):LinearLayout=LinearLayout(this).apply {
        orientation=LinearLayout.VERTICAL; gravity=Gravity.CENTER; addView(primary(label,action),LinearLayout.LayoutParams(dp(72),dp(72)))
        addView(text(description,11f).apply { gravity=Gravity.CENTER; setPadding(0,0,0,0) })
    }


    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    // Conversion factors expressed relative to the SI/reference unit of each family.
    private val categories = linkedMapOf(
        "Longueur" to linkedMapOf("mm" to .001, "cm" to .01, "m" to 1.0, "km" to 1000.0, "in" to .0254, "ft" to .3048, "yd" to .9144, "mile" to 1609.344),
        "Surface" to linkedMapOf("mm²" to .000001, "cm²" to .0001, "m²" to 1.0, "km²" to 1e6, "ha" to 10000.0, "ft²" to .09290304),
        "Volume" to linkedMapOf("mL" to .001, "cL" to .01, "L" to 1.0, "m³" to 1000.0, "ft³" to 28.316846592, "gal US" to 3.785411784),
        "Masse" to linkedMapOf("mg" to 1e-6, "g" to .001, "kg" to 1.0, "t" to 1000.0, "lb" to .45359237, "oz" to .028349523125),
        "Température" to linkedMapOf("°C" to 1.0, "°F" to 1.0, "K" to 1.0),
        "Écart de température" to linkedMapOf("K" to 1.0, "°C" to 1.0, "°F" to 5.0/9.0),
        "Vitesse" to linkedMapOf("m/s" to 1.0, "km/h" to 1.0/3.6, "mph" to .44704, "nœud" to .514444444),
        "Débit volumique • CVC" to linkedMapOf("m³/h" to 1.0, "m³/s" to 3600.0, "L/s" to 3.6, "L/min" to .06, "CFM" to 1.69901079552, "ft³/h" to .028316846592),
        "Débit massique • CVC" to linkedMapOf("kg/s" to 1.0, "kg/h" to 1.0/3600.0, "t/h" to 1000.0/3600.0, "lb/h" to .45359237/3600.0),
        "Pression • CVC" to linkedMapOf("Pa" to 1.0, "hPa" to 100.0, "kPa" to 1000.0, "bar" to 1e5, "mbar" to 100.0, "mmCE" to 9.80665, "mCE" to 9806.65, "inH₂O" to 249.08891, "psi" to 6894.757293),
        "Puissance • CVC" to linkedMapOf("W" to 1.0, "kW" to 1000.0, "MW" to 1e6, "BTU/h" to .29307107017, "kBTU/h" to 293.07107017, "TR" to 3516.8528421, "kcal/h" to 1.163),
        "Énergie • CVC" to linkedMapOf("J" to 1.0, "kJ" to 1000.0, "MJ" to 1e6, "Wh" to 3600.0, "kWh" to 3.6e6, "BTU" to 1055.05585262, "kcal" to 4184.0),
        "Coefficient U" to linkedMapOf("W/(m²·K)" to 1.0, "BTU/(h·ft²·°F)" to 5.678263337),
        "Résistance thermique R" to linkedMapOf("m²·K/W" to 1.0, "h·ft²·°F/BTU" to .1761101838),
        "Conductivité thermique" to linkedMapOf("W/(m·K)" to 1.0, "mW/(m·K)" to .001, "BTU/(h·ft·°F)" to 1.730734666),
        "Chaleur massique" to linkedMapOf("J/(kg·K)" to 1.0, "kJ/(kg·K)" to 1000.0, "BTU/(lb·°F)" to 4186.8),
        "Masse volumique" to linkedMapOf("kg/m³" to 1.0, "g/cm³" to 1000.0, "lb/ft³" to 16.01846337),
        "Viscosité dynamique" to linkedMapOf("Pa·s" to 1.0, "mPa·s" to .001, "cP" to .001),
        "Viscosité cinématique" to linkedMapOf("m²/s" to 1.0, "mm²/s" to 1e-6, "cSt" to 1e-6),
        "Fréquence" to linkedMapOf("Hz" to 1.0, "kHz" to 1000.0, "MHz" to 1e6, "tr/min" to 1.0/60.0),
        "Temps" to linkedMapOf("s" to 1.0, "min" to 60.0, "h" to 3600.0, "jour" to 86400.0),
        "Angle" to linkedMapOf("°" to 1.0, "rad" to 180.0/Math.PI, "tour" to 360.0)
    )
    private val startTracker = VolumeShortcuts.SequenceTracker()
    private val stopTracker = VolumeShortcuts.SequenceTracker()
    private var privacyPending = false
    private var unlockExitPending = false
    private var isStarted = false
    private var pendingQuickBackground = false
    private var pendingTranscriptExport: Triple<String, String, String>? = null
    private var activePreviewTemp: File? = null
    private var activePreviewPlayer: MediaPlayer? = null
    private var activePreviewKeep = false
    private var savePanel: android.app.Dialog? = null
    private var privacyPanel: android.app.Dialog? = null
    private fun cleanupPreview() {
        runCatching { activePreviewPlayer?.release() }
        activePreviewPlayer = null
        if (!activePreviewKeep) {
            activePreviewTemp?.let { runCatching { it.delete() } }
        }
        activePreviewTemp = null
        activePreviewKeep = false
    }
    private val privacyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val lockChoice = prefs.getString("lock_action", "stay")
            if (action == Intent.ACTION_SCREEN_OFF) {
                if (lockChoice == "privacy" && page in setOf("audio", "files", "player", "audio_settings", "voice_settings")) {
                    privacyPending = true
                }
                if (lockChoice == "unlock_home" && isStarted && RecorderService.state in setOf("recording", "paused", "connecting")) {
                    unlockExitPending = true
                }
            } else if (action == Intent.ACTION_USER_PRESENT) {
                maybeExitToHomeOnUnlock()
            }
        }
    }
    private fun maybeExitToHomeOnUnlock(): Boolean {
        if (!unlockExitPending) return false
        if (prefs.getString("lock_action", "stay") != "unlock_home") {
            unlockExitPending = false
            return false
        }
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val km = getSystemService(android.app.KeyguardManager::class.java)
        if (!pm.isInteractive || km?.isKeyguardLocked == true) return false
        unlockExitPending = false
        if (RecorderService.state !in setOf("recording", "paused", "connecting")) return false
        savePanel?.dismiss()
        privacyPanel?.dismiss()
        startActivity(
            Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        finishAndRemoveTask()
        return true
    }
    private val receiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (RecorderService.state == "idle") {
                startTracker.reset()
                stopTracker.reset()
                when (intent?.getStringExtra("navigation")) {
                    "stop_exit" -> { savePanel?.dismiss(); privacyPanel?.dismiss(); finishAndRemoveTask(); return }
                    "stop_home" -> { savePanel?.dismiss(); privacyPanel?.dismiss(); privacyPending = false; renderConverter(); return }
                }
            }
            if (page == "audio") updateRecorderControls()
            intent?.getStringExtra("message")?.let { Toast.makeText(this@MainActivity,it,Toast.LENGTH_SHORT).show(); if(page=="audio") showAudio() }
        }
    }
    private fun registerLocal(filter: String, r: android.content.BroadcastReceiver) {
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(r, IntentFilter(filter), RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION") registerReceiver(r, IntentFilter(filter))
    }
    private var profileText: TextView? = null
    private var status: TextView? = null
    private var timerText: TextView? = null
    private var routeText: TextView? = null
    private var pauseButton: Button? = null
    private var liveMarkerButton: Button? = null
    private var waveform: WaveformView? = null
    private val uiHandler = Handler(Looper.getMainLooper())
    private val meterTick = object : Runnable { override fun run() { if (page == "audio") { updateRecorderControls(); waveform?.live(RecorderService.peaks, RecorderService.recordedMs); waveform?.markers(if(RecorderService.state=="idle") emptyList() else RecorderService.liveMarkers); uiHandler.postDelayed(this, 40) } } }
    private var startButton: Button? = null
    private val dark get() = resources.configuration.uiMode and 0x30 == 0x20
    private val colors get() = if (dark) intArrayOf(0xffE4E8EF.toInt(), 0xffADB8C8.toInt()) else intArrayOf(0xff263244.toInt(), 0xff596579.toInt())
    private val accent get() = if (dark) 0xffA9BADA.toInt() else 0xff596B8D.toInt()
    private val surface get() = if (dark) 0xff292929.toInt() else 0xffFFFFFF.toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(if (dark) R.style.AppThemeDark else R.style.AppTheme)
        super.onCreate(savedInstanceState)
        // Protects screen content in recent-app previews and screenshots.
        applyPrivacy()
        registerLocal(RecorderService.ACTION_STATE, receiver)
        val lockFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(privacyReceiver, lockFilter, RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION") registerReceiver(privacyReceiver, lockFilter)
        Thread({ DurableMetadata.restoreIfNeeded(applicationContext) }, "meta-restore").start()
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 22)
        renderConverter()
        handleQuickRecordIntent(intent)
    }
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleQuickRecordIntent(intent)
    }
    private fun handleQuickRecordIntent(intent: Intent?) {
        if (intent?.action != ACTION_QUICK_RECORD) return
        intent.action = null
        if (RecorderService.state != "idle") return
        pendingQuickBackground = intent.getBooleanExtra("discreet_background", true)
        startRecording()
    }
    override fun onStart() {
        super.onStart()
        isStarted = true
        if (page == "audio") { uiHandler.removeCallbacks(meterTick); uiHandler.post(meterTick) }
    }
    override fun onPause() {
        isForeground = false
        flushNote()
        super.onPause()
    }
    override fun onStop() {
        isStarted = false
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (prefs.getString("lock_action", "stay") == "unlock_home" &&
            !pm.isInteractive &&
            RecorderService.state in setOf("recording", "paused", "connecting")
        ) {
            unlockExitPending = true
        }
        player?.let { m -> activeFile?.let { key -> runCatching { prefs.edit().putInt("position:$key",m.currentPosition).apply() } } }
        activePreviewPlayer?.let { runCatching { if (it.isPlaying) it.pause() } }
        startTracker.reset()
        stopTracker.reset()
        uiHandler.removeCallbacks(meterTick)
        super.onStop()
    }
    override fun onResume() {
        super.onResume()
        isForeground = true
        if (maybeExitToHomeOnUnlock()) return
        if (privacyPending) {
            privacyPending = false
            val active = RecorderService.state in setOf("recording", "paused", "connecting", "saving")
            val dialog = android.app.Dialog(this, android.R.style.Theme_Material_NoActionBar)
            val panel = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                setBackgroundColor(if (dark) 0xff191919.toInt() else 0xffF6F6F6.toInt())
                setPadding(dp(24), dp(24), dp(24), dp(24))
                addView(this@MainActivity.text(if (active) "Enregistrement audio actif" else "Contenu audio protégé", 20f, true))
                addView(this@MainActivity.button("Afficher l’écran audio") { dialog.dismiss() })
            }
            privacyPanel = dialog
            dialog.setOnDismissListener { privacyPanel = null }
            dialog.setContentView(panel); dialog.setCancelable(false)
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            dialog.show(); dialog.window?.setLayout(-1, -1)
        }
    }
    override fun onDestroy() {
        isForeground = false
        clearNoteEditor(); savePanel?.dismiss(); privacyPanel?.dismiss(); cleanupPreview()
        runCatching { unregisterReceiver(receiver) }; runCatching { unregisterReceiver(privacyReceiver) }
        releasePlayer(); uiHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val state = RecorderService.state
        if (state == "idle") {
            stopTracker.reset()
            val pattern = VolumeShortcuts.startPattern(prefs)
            if (startTracker.onKeyEvent(event, pattern) { startRecording() }) {
                return true
            }
            return super.dispatchKeyEvent(event)
        }
        if (state in setOf("recording", "paused")) {
            startTracker.reset()
            val pattern = VolumeShortcuts.stopPattern(prefs)
            val choice = prefs.getString("volume_action", "off") ?: "off"
            if (stopTracker.onKeyEvent(event, pattern) {
                val stopAction = when (choice) {
                    "stop_exit" -> RecorderService.ACTION_STOP_EXIT
                    "stop_home" -> RecorderService.ACTION_STOP_HOME
                    else -> RecorderService.ACTION_STOP
                }
                sendAction(stopAction)
            }) {
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }
    override fun onBackPressed() {
        when (page) {
            "converter" -> super.onBackPressed()
            "settings" -> renderConverter()
            "audio" -> leaveRecorder()
            "audio_settings" -> showAudio()
            "voice_settings" -> showAudioSettings()
            "files" -> {
                if (selectionMode) { selectionMode = false; selected.clear(); showFiles(); return }
                selected.clear()
                if (trashMode) { trashMode = false; showFiles() }
                else if (libraryTab == "folders" && currentFolderPath.isNotEmpty()) {
                    currentFolderPath = currentFolderPath.substringBeforeLast('/', "")
                    showFiles()
                } else showAudio()
            }
            "player" -> showFiles()
            "trim", "treatment" -> { editingFile?.let { showPlayer(it) } ?: showFiles() }
            "preview" -> { cleanupPreview(); editingFile?.let { showPlayer(it) } ?: showFiles() }
            else -> renderConverter()
        }
    }
    private fun applyPrivacy() {
        if (prefs.getBoolean("secure_screen", false)) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun text(s: String, size: Float = 16f, bold: Boolean = false): TextView = TextView(this).apply {
        setText(s); textSize = size; setTextColor(if (bold) colors[0] else colors[1]); if (bold) setTypeface(null, 1); setPadding(0, dp(6), 0, dp(6))
    }
    private fun button(label: String, f: () -> Unit): Button = pillButton(label, active = false, f = f)
    private fun pillButton(label: String, active: Boolean = false, primaryFill: Boolean = false, f: () -> Unit): Button = Button(this).apply {
        text = label; isAllCaps = false; textSize = 14f; minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = dp(42)
        val fill = when {
            primaryFill -> accent
            active -> if (dark) 0xff2E3C54.toInt() else 0xffD8E2F3.toInt()
            else -> if (dark) 0xff24262B.toInt() else 0xffEDF1F7.toInt()
        }
        val fg = when {
            primaryFill -> if (dark) 0xff182235.toInt() else -1
            active -> if (dark) 0xffC2D0EA.toInt() else 0xff213352.toInt()
            else -> if (dark) 0xffD6DCE6.toInt() else colors[0]
        }
        val strokeColor = when {
            primaryFill -> accent
            active -> if (dark) 0xff4E6285.toInt() else 0xff9EB2D4.toInt()
            else -> if (dark) 0xff383C45.toInt() else 0xffD0D7E2.toInt()
        }
        setTextColor(fg)
        if (active || primaryFill) setTypeface(null, 1)
        val shape = android.graphics.drawable.GradientDrawable().apply {
            setColor(fill)
            setStroke(dp(1), strokeColor)
            cornerRadius = dp(24).toFloat()
        }
        background = android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(if (dark) 0x33FFFFFF else 0x22596B8D),
            shape,
            null
        )
        backgroundTintList = null
        stateListAnimator = null
        setPadding(dp(12), dp(8), dp(12), dp(8))
        setOnClickListener { f() }
    }
    private fun flatButton(label: String, f: () -> Unit): Button = Button(this).apply {
        text = label; isAllCaps = false; textSize = 14f; minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = dp(36)
        setTextColor(accent); setTypeface(null, 1)
        val mask = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(18).toFloat(); setColor(-1) }
        background = android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(0x22596B8D), null, mask
        )
        backgroundTintList = null
        stateListAnimator = null
        setPadding(dp(10), dp(6), dp(10), dp(6))
        setOnClickListener { f() }
    }
    private fun showActionSheet(title: String, items: List<Pair<String, () -> Unit>>) {
        val dialog = android.app.Dialog(this)
        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(22))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(surface)
                cornerRadii = floatArrayOf(dp(24).toFloat(), dp(24).toFloat(), dp(24).toFloat(), dp(24).toFloat(), 0f, 0f, 0f, 0f)
            }
        }
        sheet.addView(text(title, 18f, true).apply { setPadding(0, dp(2), 0, dp(10)) })
        items.forEach { (label, action) ->
            val row = TextView(this).apply {
                text = label
                textSize = 16f
                setTextColor(colors[0])
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(48)
                setPadding(dp(4), dp(10), dp(4), dp(10))
                val mask = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(-1) }
                background = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(0x22596B8D), null, mask
                )
                setOnClickListener {
                    dialog.dismiss()
                    action()
                }
            }
            sheet.addView(row, LinearLayout.LayoutParams(-1, -2))
        }
        dialog.setContentView(sheet)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setGravity(Gravity.BOTTOM)
            setLayout(-1, -2)
        }
        dialog.show()
        dialog.window?.setLayout(-1, -2)
    }
    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(18),dp(16),dp(18),dp(16))
        background = android.graphics.drawable.GradientDrawable().apply { setColor(surface); cornerRadius = dp(22).toFloat() }
        elevation = 0f
    }
    private fun cardAdd(view: View) { root.addView(view, LinearLayout.LayoutParams(-1,-2).apply { bottomMargin = dp(14) }) }

    private fun field(value: String, hint: String = ""): EditText = EditText(this).apply {
        setText(value); setSingleLine(true); setSelectAllOnFocus(true); this.hint = hint
    }
    private fun screen(title: String, subtitle: String? = null) {
        if (page != "preview") cleanupPreview()
        clearNoteEditor()
        val scroll = ScrollView(this).apply { isFillViewport = true }
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(20)); if(page in listOf("audio","files","player","audio_settings","voice_settings","trim","treatment","preview")) setBackgroundColor(if(dark) 0xff191919.toInt() else 0xffF8F9FB.toInt()) }
        scroll.addView(root)
        headerRow=null
        screenFrame=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; isFocusableInTouchMode=true; if(page in listOf("audio","files","player","audio_settings","voice_settings","trim","treatment","preview")) setBackgroundColor(if(dark) 0xff191919.toInt() else 0xffF8F9FB.toInt()); addView(scroll,LinearLayout.LayoutParams(-1,0,1f)) }
        setContentView(screenFrame)
        screenFrame.requestFocus()
        root.addView(text(title, 28f, true))
        if (subtitle != null) root.addView(text(subtitle, 13f))
        space(14)
    }
    private fun space(h: Int) { root.addView(Space(this).apply { minimumHeight = dp(h) }) }
    private fun spinner(items: List<String>, initial: Int = 0): Spinner = Spinner(this).apply {
        adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, items)
        setSelection(initial.coerceIn(0, items.lastIndex))
    }
    private fun heading(s: String) { space(12); root.addView(text(s, 18f, true)) }
    private fun rule(label: String, key: String, default: String) {
        root.addView(text(label, 15f))
        val choices = listOf("Ne rien faire", "Pause", "Arrêt et sauvegarde")
        val codes = listOf("none", "pause", "stop")
        val sp = spinner(choices, codes.indexOf(prefs.getString(key, default)).coerceAtLeast(0))
        root.addView(sp)
        sp.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) { prefs.edit().putString(key, codes[position]).apply() }
        }
    }
    private fun renderConverter() {
        uiHandler.removeCallbacks(meterTick); waveform = null
        page = "converter"; screen("Convertisseur"); releasePlayer()
        root.removeAllViews()
        root.setBackgroundColor(if(dark) 0xff1C1C1C.toInt() else 0xffF6F6F6.toInt())
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(text("Convertisseur",28f,true),LinearLayout.LayoutParams(0,-2,1f))
        top.addView(iconButton("⚙","Paramètres") { showSettings() },LinearLayout.LayoutParams(dp(48),dp(48))); root.addView(top)
        val search=field("","Rechercher une grandeur").apply { background=android.graphics.drawable.GradientDrawable().apply { setColor(if(dark) 0xff272727.toInt() else 0xffEAEAEA.toInt()); cornerRadius=dp(18).toFloat() }; setPadding(dp(16),dp(12),dp(16),dp(12)) }
        root.addView(search); space(12); root.addView(text("Catégorie",14f))
        val categoryNames=categories.keys.toList()
        val cat=spinner(categoryNames,prefs.getInt("category",0)); root.addView(cat); space(12)
        val source=field("1","Valeur").apply { textSize=32f; background=null; setPadding(0,0,0,0); inputType=android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL or android.text.InputType.TYPE_NUMBER_FLAG_SIGNED }
        val from=spinner(listOf("m")); val to=spinner(listOf("km")); val answer=text("",32f,true)
        fun conversionBlock(label:String,value:View,unit:View,outlined:Boolean) {
            val block=card().apply { background=android.graphics.drawable.GradientDrawable().apply { cornerRadius=dp(22).toFloat(); setColor(if(dark) (if(outlined) 0xff1C1C1C.toInt() else 0xff272727.toInt()) else (if(outlined) 0xffF6F6F6.toInt() else 0xffEAEAEA.toInt())); if(outlined) setStroke(dp(1),if(dark) 0xff414141.toInt() else 0xffC7C7C7.toInt()) } }
            block.addView(text(label,14f)); val row=LinearLayout(this).apply { gravity=Gravity.CENTER_VERTICAL }; row.addView(value,LinearLayout.LayoutParams(0,-2,1f)); row.addView(unit,LinearLayout.LayoutParams(dp(110),-2)); block.addView(row); root.addView(block)
        }
        conversionBlock("De",source,from,true); space(8)
        val swapRow=LinearLayout(this).apply { gravity=Gravity.CENTER }; swapRow.addView(iconButton("⇅","Inverser les unités") { val a=from.selectedItemPosition; from.setSelection(to.selectedItemPosition); to.setSelection(a) },LinearLayout.LayoutParams(dp(54),dp(54))); root.addView(swapRow); space(8)
        conversionBlock("Vers",answer,to,false)
        val actions=LinearLayout(this).apply { gravity=Gravity.END }; actions.addView(iconButton("☆","Mémoriser les unités") { prefs.edit().putString("favorite_from",from.selectedItem.toString()).putString("favorite_to",to.selectedItem.toString()).putInt("favorite_category",cat.selectedItemPosition).apply(); Toast.makeText(this,"Conversion mémorisée",Toast.LENGTH_SHORT).show() }); actions.addView(iconButton("▢","Copier le résultat") { (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(ClipData.newPlainText("Conversion", "${answer.text} ${to.selectedItem}")) }); root.addView(actions)
        root.addView(text("Autres équivalences",14f)); val equivalents=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }; root.addView(equivalents)
        search.addTextChangedListener(object:TextWatcher { override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int){}; override fun afterTextChanged(s:Editable?){}; override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int){ val q=s.toString().trim(); if(q.isNotEmpty()) categoryNames.indexOfFirst { it.contains(q,true) }.takeIf { it>=0 }?.let { cat.setSelection(it) } } })
        val format = DecimalFormat("#,##0.##########")
        var refreshing = false
        fun calculate() {
            val n = source.text.toString().replace(" ","").replace("\u202f","").replace(',', '.').toDoubleOrNull()
            if (n == null) { answer.text = "—"; equivalents.removeAllViews(); return }
            val category = categoryNames.getOrNull(cat.selectedItemPosition) ?: return
            val units = categories.getValue(category)
            val left = from.selectedItem.toString(); val right = to.selectedItem.toString()
            if(left !in units || right !in units) return
            fun convert(right: String): Double = if (category == "Température") {
                val kelvin = when (left) { "°C" -> n + 273.15; "°F" -> (n - 32) * 5.0 / 9 + 273.15; else -> n }
                when (right) { "°C" -> kelvin - 273.15; "°F" -> (kelvin - 273.15) * 9.0 / 5 + 32; else -> kelvin }
            } else n * units.getValue(left) / units.getValue(right)
            val result=convert(right)
            answer.text = if (result.isFinite()) format.format(result) else "—"
            equivalents.removeAllViews()
            units.keys.filter { it!=left && it!=right }.forEach { u -> val row=LinearLayout(this).apply { gravity=Gravity.CENTER_VERTICAL }; row.addView(text(u,16f),LinearLayout.LayoutParams(0,-2,1f)); row.addView(text(format.format(convert(u)),16f,true)); equivalents.addView(row) }
        }
        fun refreshUnits() {
            refreshing = true
            val names = categories.getValue(categoryNames.getOrNull(cat.selectedItemPosition) ?: return).keys.toList()
            from.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, names)
            to.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, names)
            if(prefs.getInt("favorite_category",-1)==cat.selectedItemPosition) {
                from.setSelection(names.indexOf(prefs.getString("favorite_from",null)).coerceAtLeast(0))
                to.setSelection(names.indexOf(prefs.getString("favorite_to",null)).coerceAtLeast(0))
            } else to.setSelection(if (names.size > 2) 2 else 1)
            refreshing = false
            calculate()
        }
        val selections = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) { if (!refreshing && from.selectedItem != null && to.selectedItem != null) calculate() }
        }
        from.onItemSelectedListener = selections; to.onItemSelectedListener = selections
        cat.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) { prefs.edit().putInt("category", position).apply(); refreshUnits() }
        }
        source.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = calculate()
            override fun afterTextChanged(s: Editable?) {}
        })
        refreshUnits()
    }
    private fun showSettings() {
        uiHandler.removeCallbacks(meterTick); waveform = null
        page = "settings"; screen("Paramètres", "Convertisseur et modules")
        root.addView(button("← Convertisseur") { renderConverter() })
        root.addView(CheckBox(this).apply { text="Bloquer les captures d’écran"; isChecked=prefs.getBoolean("secure_screen",false); setOnCheckedChangeListener { _,checked -> prefs.edit().putBoolean("secure_screen",checked).apply(); applyPrivacy() } })
        heading("Modules")
        root.addView(button("Enregistreur audio  ›") { showAudio() })
        heading("Application")
        root.addView(text("Stockage local par défaut. Transcription cloud facultative uniquement avec ta clé API."))
        root.addView(text("Version ${BuildConfig.VERSION_NAME}", 13f))
    }
    private fun toolbar(back: () -> Unit, action: String, next: () -> Unit) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(button("‹ Retour", back)); row.addView(Space(this), LinearLayout.LayoutParams(0,1,1f)); row.addView(button(action,next)); root.addView(row)
    }
    private fun audioHeader(title: String, back: () -> Unit, action: String, description: String, next: () -> Unit) {
        root.removeAllViews()
        val bar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16),dp(6),dp(16),dp(4)) }
        bar.addView(iconButton(if(page=="files" && selectionMode) "×" else "‹", "Retour", back), LinearLayout.LayoutParams(dp(44),dp(48)))
        bar.addView(text(title,20f,true).apply { maxLines=1; ellipsize=android.text.TextUtils.TruncateAt.END },LinearLayout.LayoutParams(0,-2,1f))
        if(action.isNotEmpty()) bar.addView(iconButton(action,description,next),LinearLayout.LayoutParams(dp(48),dp(48))) else bar.addView(Space(this),LinearLayout.LayoutParams(dp(48),dp(48)))
        headerRow=bar; screenFrame.addView(bar,0,LinearLayout.LayoutParams(-1,dp(58))); space(10)
    }
    private fun leaveRecorder() {
        val st=RecorderService.state
        if(st=="idle") { showSettings(); return }
        if(st=="saving") { showSettings(); return }
        if(st=="connecting") { sendAction(RecorderService.ACTION_STOP); showSettings(); return }
        if(st=="recording") sendAction(RecorderService.ACTION_PAUSE)
        val dialog=android.app.Dialog(this)
        val panel=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(dp(20),dp(16),dp(20),dp(24)); background=android.graphics.drawable.GradientDrawable().apply { setColor(surface); cornerRadius=dp(24).toFloat() } }
        val bar=LinearLayout(this).apply { gravity=Gravity.CENTER_VERTICAL }
        val name=field(RecorderService.currentRecordingName ?: RecordingNames.fresh(this))
        bar.addView(iconButton("⌫","Mettre à la corbeille") { startService(Intent(this,RecorderService::class.java).setAction(RecorderService.ACTION_DISCARD).putExtra("name",name.text.toString().trim())); dialog.dismiss(); showSettings(); Toast.makeText(this,"Mise à la corbeille en cours",Toast.LENGTH_SHORT).show() },LinearLayout.LayoutParams(dp(48),dp(48)))
        bar.addView(text("Sauvegarder",18f,true),LinearLayout.LayoutParams(0,-2,1f))
        bar.addView(iconButton("✓","Sauvegarder") { val n=name.text.toString().trim(); if(!RecordingNames.valid(n)) { name.error="Nom invalide"; return@iconButton }; val i=Intent(this,RecorderService::class.java).setAction(RecorderService.ACTION_STOP).putExtra("name",n); startService(i); dialog.dismiss(); showSettings() },LinearLayout.LayoutParams(dp(48),dp(48)))
        panel.addView(bar); panel.addView(text("Nom du fichier",12f)); panel.addView(name); panel.addView(iconButton("Reprendre l’enregistrement","Reprendre") { dialog.dismiss(); sendAction(RecorderService.ACTION_RESUME) })
        savePanel = dialog; dialog.setOnDismissListener { savePanel = null }
        dialog.setContentView(panel); dialog.window?.apply { setBackgroundDrawableResource(android.R.color.transparent); setLayout(-1,-2); setGravity(Gravity.BOTTOM) }; dialog.show(); dialog.window?.setLayout(-1,-2)
    }
    private fun controlRow(vararg views: View): LinearLayout = LinearLayout(this).apply {
        orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER
        views.forEach { addView(it,LinearLayout.LayoutParams(0,dp(70),1f).apply { marginStart=dp(3); marginEnd=dp(3) }) }
    }
    private fun controls(vararg views: View) { root.addView(controlRow(*views)) }
    private fun primary(label: String, action: () -> Unit): Button = iconButton(label,label,action).apply {
        val circle=android.graphics.drawable.GradientDrawable().apply { shape=android.graphics.drawable.GradientDrawable.OVAL; setColor(accent) }; background=android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(0x33FFFFFF),circle,null)
        backgroundTintList=null; setTextColor(if(dark) 0xff182235.toInt() else -1); textSize=26f
    }
    private fun showAudio() {
        releasePlayer(); page = "audio"; screen("Enregistreur audio")
        audioHeader("Enregistreur", {leaveRecorder()}, "⚙", "Réglages", {showAudioSettings()})
        space(24)
        profileText=text("",13f).apply { gravity=Gravity.CENTER }.also { root.addView(it) }
        timerText = text("00:00,00", 44f, false).apply { gravity=Gravity.CENTER; typeface=android.graphics.Typeface.create("sans-serif-light",0); setTextColor(colors[0]) }.also { root.addView(it) }
        status = text("", 15f).apply { gravity=Gravity.CENTER }.also { root.addView(it) }
        routeText = text("", 13f).apply { gravity=Gravity.CENTER }.also { root.addView(it) }
        waveform = WaveformView(this).also { root.addView(it, LinearLayout.LayoutParams(-1,-2)) }
        bottomSpace(); space(24)
        val row = LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER }
        row.addView(iconButton("☷","Fichiers") { showFiles() },LinearLayout.LayoutParams(0,dp(52),1f))
        liveMarkerButton=iconButton("Marqueur","Ajouter un marqueur") { sendAction(RecorderService.ACTION_MARK) }.also { row.addView(it,LinearLayout.LayoutParams(0,dp(52),1f)) }
        startButton=primary("●") { if(RecorderService.state=="idle") startRecording() else sendAction(RecorderService.ACTION_STOP) }.also { row.addView(it,LinearLayout.LayoutParams(dp(76),dp(76)).apply { marginStart=dp(12); marginEnd=dp(12) }) }
        pauseButton=iconButton("Ⅱ","Pause ou reprise") { sendAction(if(RecorderService.state=="paused") RecorderService.ACTION_RESUME else RecorderService.ACTION_PAUSE) }.also { row.addView(it,LinearLayout.LayoutParams(0,dp(52),1f)) }
        row.addView(Space(this),LinearLayout.LayoutParams(0,dp(52),1f))
        screenFrame.addView(row,LinearLayout.LayoutParams(-1,dp(90))); updateRecorderControls()
        uiHandler.removeCallbacks(meterTick); uiHandler.post(meterTick)
    }
    private fun showAudioSettings() {
        uiHandler.removeCallbacks(meterTick); waveform = null
        page = "audio_settings"; screen("Réglages audio", "Paramètres appliqués à la prochaine session")
        audioHeader("Réglages audio", {showAudio()}, "", "", {})
        heading("Enregistrement")
        root.addView(text("Source audio", 15f))
        val sources = listOf("auto", "internal", "wired", "bluetooth")
        val mic = spinner(listOf("Automatique", "Microphone du téléphone", "Casque filaire", "Microphone Bluetooth"), sources.indexOf(prefs.getString("mic_source", "auto")).coerceAtLeast(0))
        root.addView(mic)
        mic.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) {}
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) { prefs.edit().putString("mic_source",sources[position]).apply() }
        }
        root.addView(text("Durée maximale", 15f))
        val choices = listOf("Sans limite", "1 minute", "2 minutes", "3 minutes", "5 minutes", "10 minutes", "15 minutes", "30 minutes", "Personnalisée (minutes)")
        val limits = listOf(0L, 60L, 120L, 180L, 300L, 600L, 900L, 1800L)
        val saved = prefs.getLong("limit_seconds", 180L)
        val choiceIdx = limits.indexOf(saved).takeIf { it >= 0 } ?: limits.size
        val duration = spinner(choices, choiceIdx)
        root.addView(duration)
        val custom = field(if (choiceIdx == limits.size) (saved / 60L).toString() else "4", "Minutes")
        custom.inputType = android.text.InputType.TYPE_CLASS_NUMBER
        root.addView(custom)
        root.addView(button("Enregistrer la durée") {
            val selected = duration.selectedItemPosition
            val secs = if (selected == limits.size) custom.text.toString().toLongOrNull()?.takeIf { it in 1L..1440L }?.times(60L) else limits[selected]
            if (secs == null) Toast.makeText(this, "Durée invalide", Toast.LENGTH_SHORT).show()
            else { prefs.edit().putLong("limit_seconds", secs).apply(); Toast.makeText(this, "Durée mémorisée pour la prochaine session", Toast.LENGTH_SHORT).show() }
        })
        root.addView(text("Comportement du minuteur",15f))
        val modes = listOf("Temps effectivement enregistré", "Temps écoulé, pauses comprises")
        val timer = spinner(modes, if (prefs.getString("timer_mode", "record") == "elapsed") 1 else 0)
        root.addView(timer)
        timer.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) { prefs.edit().putString("timer_mode", if (position == 0) "record" else "elapsed").apply() }
        }
        heading("Commandes rapides et navigation")

        fun showCustomShortcutDialog(title: String, prefKey: String, onSaved: () -> Unit) {
            val captured = VolumeShortcuts.parseCustom(prefs.getString(prefKey, "")).toMutableList()
            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(12), dp(20), dp(8))
            }
            container.addView(text("Appuie sur les boutons physiques Volume + ou − dans l’ordre voulu (2 à 4 appuis).", 14f))
            val display = TextView(this).apply {
                textSize = 16f
                setTypeface(null, 1)
                setTextColor(accent)
                gravity = Gravity.CENTER
                setPadding(dp(14), dp(14), dp(14), dp(14))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(if (dark) 0xff232323.toInt() else 0xffECEFF4.toInt())
                    cornerRadius = dp(14).toFloat()
                }
            }
            fun syncDisplay() {
                display.text = if (captured.isEmpty()) "En attente d’appuis…" else VolumeShortcuts.formatSequence(captured)
            }
            syncDisplay()
            container.addView(display, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            val dlg = android.app.AlertDialog.Builder(this)
                .setTitle(title)
                .setView(container)
                .setNeutralButton("Effacer", null)
                .setNegativeButton("Annuler", null)
                .setPositiveButton("Enregistrer", null)
                .create()
            dlg.setOnKeyListener { _, keyCode, ev ->
                if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
                    if (ev.action == KeyEvent.ACTION_DOWN && ev.repeatCount == 0) {
                        if (captured.size < 4) {
                            captured.add(keyCode)
                            syncDisplay()
                        } else {
                            Toast.makeText(this, "Maximum 4 appuis", Toast.LENGTH_SHORT).show()
                        }
                    }
                    true
                } else {
                    false
                }
            }
            dlg.show()
            dlg.getButton(android.content.DialogInterface.BUTTON_NEUTRAL).setOnClickListener {
                captured.clear()
                syncDisplay()
            }
            dlg.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                if (captured.size < 2) {
                    Toast.makeText(this, "Appuie au moins 2 fois sur Volume + ou −", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                prefs.edit().putString(prefKey, VolumeShortcuts.encodeCustom(captured)).apply()
                startTracker.reset(); stopTracker.reset()
                dlg.dismiss()
                onSaved()
            }
        }

        // Card 1: Lock / Unlock behavior
        val lockCard = card()
        lockCard.addView(text("Écran verrouillé pendant un enregistrement", 15f, true))
        val lockLabels = listOf(
            "Ne rien faire (rester sur l’écran)",
            "Masquer l’écran audio au retour",
            "Continuer en arrière-plan et revenir à l’accueil au déverrouillage",
            "Arrêter, sauvegarder et revenir au convertisseur",
            "Arrêter, sauvegarder et fermer l’app"
        )
        val lockCodes = listOf("stay", "privacy", "unlock_home", "stop_home", "stop_exit")
        val lockHints = mapOf(
            "stay" to "Au déverrouillage, l’application réapparaît là où tu l’as laissée.",
            "privacy" to "Au retour, un écran neutre masque les commandes audio jusqu’à confirmation.",
            "unlock_home" to "L’enregistrement continue en arrière-plan et le téléphone revient sur l’écran d’accueil dès le déverrouillage.",
            "stop_home" to "Verrouiller l’écran arrête et sauvegarde l’audio puis replace l’app sur le convertisseur.",
            "stop_exit" to "Verrouiller l’écran arrête, sauvegarde l’audio et ferme l’application."
        )
        val currentLock = prefs.getString("lock_action", "stay") ?: "stay"
        val lockHintTv = text(lockHints[currentLock] ?: "", 13f)
        val lockSp = spinner(lockLabels, lockCodes.indexOf(currentLock).coerceAtLeast(0))
        lockSp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(p: AdapterView<*>?) {}
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                val code = lockCodes[pos]
                prefs.edit().putString("lock_action", code).apply()
                lockHintTv.text = lockHints[code] ?: ""
            }
        }
        lockCard.addView(lockSp)
        lockCard.addView(lockHintTv)
        cardAdd(lockCard)

        // Card 2: Start recording shortcut
        val startCard = card()
        startCard.addView(text("Raccourci pour démarrer", 15f, true))
        startCard.addView(text("Actif uniquement lorsqu’aucun enregistrement n’est en cours.", 13f))
        val startLabels = listOf(
            "Désactivé",
            "Double appui Volume +",
            "Triple appui Volume +",
            "Appui simple Volume +",
            "Combinaison personnalisée…"
        )
        val startCodes = listOf("off", "up_double", "up_triple", "single", "custom")
        val rawStart = prefs.getString("volume_up_action", "off").let { if (it == "double") "up_double" else it } ?: "off"
        val startSp = spinner(startLabels, startCodes.indexOf(rawStart).coerceAtLeast(0))
        val startCustomRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (rawStart == "custom") View.VISIBLE else View.GONE
        }
        val startCustomText = text(
            "Séquence : ${VolumeShortcuts.formatSequence(VolumeShortcuts.parseCustom(prefs.getString("volume_up_custom", "")))}",
            13f
        ).apply { setTextColor(accent) }
        val startCustomBtn = button("Définir la combinaison de démarrage") {
            showCustomShortcutDialog("Combinaison de démarrage", "volume_up_custom") {
                startCustomText.text = "Séquence : ${VolumeShortcuts.formatSequence(VolumeShortcuts.parseCustom(prefs.getString("volume_up_custom", "")))}"
            }
        }
        startCustomRow.addView(startCustomText)
        startCustomRow.addView(startCustomBtn)
        var startInit = true
        startSp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(p: AdapterView<*>?) {}
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                val code = startCodes[pos]
                prefs.edit().putString("volume_up_action", code).apply()
                startTracker.reset()
                startCustomRow.visibility = if (code == "custom") View.VISIBLE else View.GONE
                if (!startInit && code == "custom" && VolumeShortcuts.parseCustom(prefs.getString("volume_up_custom", "")).size < 2) {
                    showCustomShortcutDialog("Combinaison de démarrage", "volume_up_custom") {
                        startCustomText.text = "Séquence : ${VolumeShortcuts.formatSequence(VolumeShortcuts.parseCustom(prefs.getString("volume_up_custom", "")))}"
                    }
                }
                startInit = false
            }
        }
        startCard.addView(startSp)
        startCard.addView(startCustomRow)
        startCard.addView(CheckBox(this).apply {
            text = "Démarrer discrètement en arrière-plan (sans ouvrir l’écran audio)"
            isChecked = prefs.getBoolean("quick_start_background", true)
            setOnCheckedChangeListener { _, v -> prefs.edit().putBoolean("quick_start_background", v).apply() }
        })
        cardAdd(startCard)

        // Card 3: Stop recording shortcut
        val stopCard = card()
        stopCard.addView(text("Raccourci pour arrêter", 15f, true))
        stopCard.addView(text("Actif uniquement pendant un enregistrement en cours ou en pause.", 13f))
        val stopActionLabels = listOf(
            "Désactivé",
            "Arrêter et sauvegarder",
            "Arrêter, sauvegarder et revenir au convertisseur",
            "Arrêter, sauvegarder et fermer l’app"
        )
        val stopActionCodes = listOf("off", "stop", "stop_home", "stop_exit")
        val curStopAction = prefs.getString("volume_action", "off") ?: "off"
        val stopActionSp = spinner(stopActionLabels, stopActionCodes.indexOf(curStopAction).coerceAtLeast(0))
        val stopTriggerBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (curStopAction == "off") View.GONE else View.VISIBLE
        }
        stopTriggerBox.addView(text("Combinaison d’arrêt", 14f))
        val stopModeLabels = listOf("Double appui Volume −", "Triple appui Volume −", "Combinaison personnalisée…")
        val stopModeCodes = listOf("down_double", "down_triple", "custom")
        val curStopMode = prefs.getString("volume_stop_mode", "down_double") ?: "down_double"
        val stopModeSp = spinner(stopModeLabels, stopModeCodes.indexOf(curStopMode).coerceAtLeast(0))
        val stopCustomRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (curStopMode == "custom") View.VISIBLE else View.GONE
        }
        val stopCustomText = text(
            "Séquence : ${VolumeShortcuts.formatSequence(VolumeShortcuts.parseCustom(prefs.getString("volume_stop_custom", "")))}",
            13f
        ).apply { setTextColor(accent) }
        val stopCustomBtn = button("Définir la combinaison d’arrêt") {
            showCustomShortcutDialog("Combinaison d’arrêt", "volume_stop_custom") {
                stopCustomText.text = "Séquence : ${VolumeShortcuts.formatSequence(VolumeShortcuts.parseCustom(prefs.getString("volume_stop_custom", "")))}"
            }
        }
        stopCustomRow.addView(stopCustomText)
        stopCustomRow.addView(stopCustomBtn)
        var stopModeInit = true
        stopModeSp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(p: AdapterView<*>?) {}
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                val code = stopModeCodes[pos]
                prefs.edit().putString("volume_stop_mode", code).apply()
                stopTracker.reset()
                stopCustomRow.visibility = if (code == "custom") View.VISIBLE else View.GONE
                if (!stopModeInit && code == "custom" && VolumeShortcuts.parseCustom(prefs.getString("volume_stop_custom", "")).size < 2) {
                    showCustomShortcutDialog("Combinaison d’arrêt", "volume_stop_custom") {
                        stopCustomText.text = "Séquence : ${VolumeShortcuts.formatSequence(VolumeShortcuts.parseCustom(prefs.getString("volume_stop_custom", "")))}"
                    }
                }
                stopModeInit = false
            }
        }
        stopActionSp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(p: AdapterView<*>?) {}
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                val code = stopActionCodes[pos]
                prefs.edit().putString("volume_action", code).apply()
                stopTracker.reset()
                stopTriggerBox.visibility = if (code == "off") View.GONE else View.VISIBLE
            }
        }
        stopTriggerBox.addView(stopModeSp)
        stopTriggerBox.addView(stopCustomRow)
        stopCard.addView(stopActionSp)
        stopCard.addView(stopTriggerBox)
        cardAdd(stopCard)

        // Card 4: Out-of-app Accessibility service
        val accCard = card()
        accCard.addView(text("Touches Volume hors de l’application", 15f, true))
        val accOn = QuickVolumeAccessibilityService.connected
        accCard.addView(text(
            if (accOn) "● Service actif : les raccourcis fonctionnent depuis l’écran d’accueil ou n’importe quelle app."
            else "○ Service inactif : les raccourcis fonctionnent uniquement quand l’app est ouverte.",
            13f
        ).apply {
            setTextColor(if (accOn) (if (dark) 0xff81C784.toInt() else 0xff2E7D32.toInt()) else colors[1])
        })
        accCard.addView(text("Pour l’activer : Paramètres Android > Accessibilité > Convertisseur · Boutons Volume.", 13f))
        accCard.addView(button("Ouvrir les réglages d’accessibilité") {
            startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        cardAdd(accCard)

        // Card 5: Haptic feedback
        val hapticCard = card()
        hapticCard.addView(text("Retour haptique", 15f, true))
        hapticCard.addView(CheckBox(this).apply {
            text = "Vibration discrète au démarrage et à l’arrêt"
            isChecked = prefs.getBoolean("haptic_feedback", true)
            setOnCheckedChangeListener { _, v -> prefs.edit().putBoolean("haptic_feedback", v).apply() }
        })
        hapticCard.addView(text("1 impulsion courte au lancement, 2 impulsions à l’arrêt (utile pour les raccourcis poche).", 13f))
        cardAdd(hapticCard)

        heading("Transcription")
        val defaultEng = TranscriptionEngines.engineDisplayName(
            prefs.getString("transcription_engine", TranscriptionEngines.ENGINE_WHISPER_BASE)
                ?: TranscriptionEngines.ENGINE_WHISPER_BASE
        )
        root.addView(button("Moteurs et clés API · $defaultEng  ›") {
            TranscriptionUi.showEngineSettingsDialog(this)
        })
        heading("Stockage")
        controls(button("Sauvegarder les métadonnées") { startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type="application/json"; putExtra(Intent.EXTRA_TITLE,"convertisseur-metadonnees.json") },103) },button("Restaurer les métadonnées") { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type="application/json" },104) })
        val durableConfigured = !prefs.getString("durable_backup_tree", null).isNullOrEmpty()
        root.addView(button(
            if (durableConfigured) "Sauvegarde durable automatique : dossier configuré (modifier)"
            else "Configurer la sauvegarde durable (dossier)"
        ) {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            }, 106)
        })
        root.addView(text(if (Build.VERSION.SDK_INT >= 29) "Nouveaux enregistrements : Music/Convertisseur/Recordings. Un seul original, accessible dans le gestionnaire de fichiers." else "Stockage interne sur Android 8 et 9 ; export manuel disponible.", 14f))
        heading("Règles de connexion")
        rule("Jack : débranchement", "jack_off", "pause")
        rule("Jack : branchement", "jack_on", "none")
        rule("Bluetooth : déconnexion", "bt_off", "pause")
        rule("Bluetooth : connexion", "bt_on", "none")
        heading("Qualité")
        val chosen=VoiceProfile.labels.getOrElse(prefs.getInt("voice_profile",0)) { "Original" }
        val voiceRow=LinearLayout(this).apply { gravity=Gravity.CENTER_VERTICAL; minimumHeight=dp(54); setOnClickListener { showVoiceSettings() }; addView(text("Traitement vocal",16f,true),LinearLayout.LayoutParams(0,-2,1f)); addView(text("$chosen  ›",14f)) }; root.addView(voiceRow)
        root.addView(CheckBox(this).apply { text="Prétraitement vocal Android (selon appareil)"; isChecked=prefs.getBoolean("voice_capture",false); setOnCheckedChangeListener { _,v -> prefs.edit().putBoolean("voice_capture",v).apply() } })
        root.addView(text("Traitement fourni par le téléphone, efficacité variable selon le microphone.",13f))
        val quality = spinner(listOf("AAC mono • 64 kbit/s", "AAC mono • 128 kbit/s"), if (prefs.getInt("bitrate", 64000) == 128000) 1 else 0)
        root.addView(quality)
        quality.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) { prefs.edit().putInt("bitrate", if (position == 0) 64000 else 128000).apply() }
        }
        root.addView(text("Les nouveaux paramètres prennent effet à la prochaine session.", 13f))
    }
    private fun showVoiceSettings() {
        page="voice_settings"; screen("Traitement vocal")
        audioHeader("Traitement vocal",{showAudioSettings()},"","",{})
        root.addView(text("Profil d’enregistrement",14f,true))
        var chosen=prefs.getInt("voice_profile",0).coerceIn(0,4)
        val choices=RadioGroup(this).apply { orientation=LinearLayout.VERTICAL }
        val summaries=listOf("Sans filtre numérique", "Voix naturelle · bruit léger", "Bruit ambiant · intelligibilité", "Atténuation plus forte · risque d’altération", "Réglages indépendants")
        VoiceProfile.labels.forEachIndexed { i,label -> choices.addView(RadioButton(this).apply { id=View.generateViewId(); text="$label\n${summaries[i]}"; textSize=15f; setPadding(0,dp(7),0,dp(7)); setTextColor(colors[0]); isChecked=i==chosen }) }
        root.addView(choices)
        val noiseLabel=text("",14f); root.addView(noiseLabel)
        val noise=SeekBar(this).apply { max=100 }; root.addView(noise)
        val clarityLabel=text("",14f); root.addView(clarityLabel)
        val clarity=SeekBar(this).apply { max=100 }; root.addView(clarity)
        val gain=CheckBox(this).apply { text="Gain automatique doux" }; root.addView(gain)
        val rumble=CheckBox(this).apply { text="Atténuer les grondements" }; root.addView(rumble)
        var updating=false
        fun refresh() {
            updating=true
            val profile=VoiceProfile.forIndex(prefs,chosen)
            noise.progress=profile.noise; clarity.progress=profile.clarity; gain.isChecked=profile.gain; rumble.isChecked=profile.rumble
            noiseLabel.text="Réduction du bruit : ${profile.noise} %"; clarityLabel.text="Clarté vocale : ${profile.clarity} %"
            noise.isEnabled=chosen==4; clarity.isEnabled=chosen==4; gain.isEnabled=chosen==4; rumble.isEnabled=chosen==4
            updating=false
        }
        fun saveCustom() {
            if(updating || chosen!=4) return
            prefs.edit().putInt("voice_noise",noise.progress).putInt("voice_clarity",clarity.progress).putBoolean("voice_gain",gain.isChecked).putBoolean("voice_rumble",rumble.isChecked).apply()
            noiseLabel.text="Réduction du bruit : ${noise.progress} %"; clarityLabel.text="Clarté vocale : ${clarity.progress} %"
        }
        choices.setOnCheckedChangeListener { group,id -> val i=(0 until group.childCount).indexOfFirst { group.getChildAt(it).id==id }; if(i>=0) { chosen=i; prefs.edit().putInt("voice_profile",i).apply(); refresh() } }
        val listener=object:SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar:SeekBar?,value:Int,user:Boolean) { if(user) saveCustom() }
            override fun onStartTrackingTouch(bar:SeekBar?) {}
            override fun onStopTrackingTouch(bar:SeekBar?) {}
        }
        noise.setOnSeekBarChangeListener(listener); clarity.setOnSeekBarChangeListener(listener)
        gain.setOnCheckedChangeListener { _,_ -> saveCustom() }; rumble.setOnCheckedChangeListener { _,_ -> saveCustom() }
        refresh()
        root.addView(text("Les filtres sont appliqués avant l’encodage AAC. Les pourcentages sont des intensités, pas une mesure de réduction du bruit. Le prétraitement Android reste indépendant.",13f))
        root.addView(text("Pour comparer les profils, réalise deux enregistrements d’essai dans les mêmes conditions.",13f))
        root.addView(button("Faire un essai dans l’enregistreur") { showAudio() })
    }
    private fun improveFile(file:AudioStorage.Recording) {
        val labels=(VoiceProfile.labels.drop(1)+listOf("RNNoise · léger", "RNNoise · équilibré", "RNNoise · renforcé", "Traitement combiné")).toTypedArray()
        android.app.AlertDialog.Builder(this).setTitle("Améliorer l’audio").setItems(labels) { _,index ->
            if(index==7) { combinedTreatment(file); return@setItems }
            val profile=VoiceProfile.forIndex(prefs,index+1)
            val neural=listOf(35,65,100).getOrNull(index-4)
            processFile(file,profile,neural)
        }.setNegativeButton("Annuler",null).show()
    }
    private fun combinedTreatment(file:AudioStorage.Recording) {
        editingFile=file; page="treatment"; screen("Améliorer l’audio")
        audioHeader("Améliorer",{showPlayer(file)},"✓","Préécouter") { }
        val noise=CheckBox(this).apply { text="RNNoise"; isChecked=prefs.getBoolean("post_rn",true) }; root.addView(noise)
        val strength=SeekBar(this).apply { max=100; progress=prefs.getInt("post_strength",65) }; root.addView(strength)
        val eq=CheckBox(this).apply { text="Clarté vocale"; isChecked=prefs.getBoolean("post_eq",true) }; root.addView(eq)
        val clarity=SeekBar(this).apply { max=100; progress=prefs.getInt("post_clarity",35) }; root.addView(clarity)
        val gain=CheckBox(this).apply { text="Gain automatique doux"; isChecked=prefs.getBoolean("post_gain",false) }; root.addView(gain)
        val rumble=CheckBox(this).apply { text="Atténuer les grondements"; isChecked=prefs.getBoolean("post_rumble",false) }; root.addView(rumble)
        val apply={ prefs.edit().putBoolean("post_rn",noise.isChecked).putInt("post_strength",strength.progress).putBoolean("post_eq",eq.isChecked).putInt("post_clarity",clarity.progress).putBoolean("post_gain",gain.isChecked).putBoolean("post_rumble",rumble.isChecked).apply(); processFile(file,VoiceProfile(0,if(eq.isChecked) clarity.progress else 0,gain.isChecked,rumble.isChecked),if(noise.isChecked) strength.progress else null) }
        headerRow?.getChildAt((headerRow?.childCount ?: 1)-1)?.setOnClickListener { apply() }
        root.addView(button("Préécouter") { apply() })
    }
    private var editingFile:AudioStorage.Recording?=null
    private fun trimFile(file: AudioStorage.Recording) {
        val m = mediaFor(file) ?: return
        editingFile = file; page = "trim"; screen("Raccourcir")
        val duration = m.duration.coerceAtLeast(1)
        var from: Int? = null; var to: Int? = null
        fun applyTrim(removeSelection: Boolean) {
            val a = from; val b = to
            if (a == null || b == null || b <= a) {
                Toast.makeText(this, "Définis d’abord « Début ici » puis « Fin ici »", Toast.LENGTH_SHORT).show()
                return
            }
            if (removeSelection && a == 0 && b >= duration) {
                Toast.makeText(this, "Impossible de supprimer tout l’enregistrement", Toast.LENGTH_SHORT).show()
                return
            }
            processFile(file, VoiceProfile(0, 0, false, false), null, a.toLong()..b.toLong(), removeSelection)
        }
        audioHeader("Raccourcir", { showPlayer(file) }, "", "", {})
        val time = text("", 42f).apply { gravity = Gravity.CENTER; setTextColor(colors[0]); typeface = android.graphics.Typeface.create("sans-serif-light", 0) }
        root.addView(time)
        root.addView(text(formatTime(duration.toLong()), 14f).apply { gravity = Gravity.CENTER })
        val wave = WaveformView(this)
        root.addView(wave)
        wave.playback(emptyList(), duration, m.currentPosition) { m.seekTo(it) }
        wave.markers(Markers.read(this, file.key))
        Thread {
            val peaks = AudioStorage.decodePeaks(this, file)
            runOnUiThread { if (player === m && wave.isAttachedToWindow) wave.playback(peaks, duration, m.currentPosition) { m.seekTo(it) } }
        }.start()
        val label = text("Sélectionne le début", 14f)
        root.addView(label)
        fun refresh() {
            val a = from; val b = to
            wave.selection(a ?: -1, b ?: a ?: -1)
            label.text = when {
                a == null -> "Sélectionne le début"
                b == null -> "Début : ${formatTime(a.toLong())}"
                else -> "${formatTime(a.toLong())} — ${formatTime(b.toLong())}"
            }
        }
        val boundRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        boundRow.addView(pillButton("Début ici") {
            from = m.currentPosition
            if (to != null && to!! <= from!!) to = null
            refresh()
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(4) })
        boundRow.addView(pillButton("Fin ici") {
            val a = from
            if (a == null) {
                Toast.makeText(this, "Définis d’abord « Début ici »", Toast.LENGTH_SHORT).show()
            } else if (m.currentPosition > a) {
                to = m.currentPosition
                refresh()
            } else {
                Toast.makeText(this, "La fin doit être après le début", Toast.LENGTH_SHORT).show()
            }
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(4) })
        root.addView(boundRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        Markers.read(this, file.key).forEachIndexed { i, ms ->
            root.addView(button("${shortTime(ms.toLong())} · ${Markers.name(this, file.key, ms, "Marqueur ${i + 1}")}") { m.seekTo(ms) }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        }
        bottomSpace()
        val play = primary("▶") { if (m.isPlaying) m.pause() else m.start() }
        screenFrame.addView(
            controlRow(
                labeledControl("Supprimer", "Supprimer") { applyTrim(true) },
                play,
                labeledControl("Conserver", "Conserver") { applyTrim(false) }
            ),
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) }
        )
        uiHandler.post(object : Runnable {
            override fun run() {
                if (page != "trim" || player !== m || !wave.isAttachedToWindow) return
                val pos = m.currentPosition
                time.text = formatTime(pos.toLong())
                wave.position(pos)
                showGlyph(play, if (m.isPlaying) "Ⅱ" else "▶")
                uiHandler.postDelayed(this, 40)
            }
        })
    }
    private fun processFile(file:AudioStorage.Recording,profile:VoiceProfile,neural:Int?,range:LongRange?=null,remove:Boolean=false) {
        flushNote()
        player?.runCatching { if(isPlaying) pause() }
        val progress=android.app.ProgressDialog(this).apply { setProgressStyle(android.app.ProgressDialog.STYLE_HORIZONTAL); max=100; setMessage("Traitement audio…"); setCancelable(false) }
        val app=applicationContext; val bitrate=prefs.getInt("bitrate",64000)
        var last=-1
        val worker=Thread({
            val result=runCatching { VoiceFileProcessor.process(app,file,profile,bitrate,neural,range,remove) { value -> if(value!=last) { last=value; runOnUiThread { if(progress.isShowing) progress.progress=value } } } }
            runOnUiThread {
                if(isFinishing || isDestroyed || !progress.isShowing) { result.getOrNull()?.delete(); return@runOnUiThread }
                progress.dismiss(); result.onSuccess { previewProcessed(file,it,if(range==null) "traité" else "montage",range,remove) }.onFailure { android.app.AlertDialog.Builder(this).setTitle("Traitement impossible").setMessage(it.localizedMessage ?: "Erreur audio").setPositiveButton("OK",null).show() }
            }
        },"voice-file")
        progress.setButton(android.content.DialogInterface.BUTTON_NEGATIVE,"Annuler") { _,_ -> worker.interrupt() }; progress.show(); worker.start()
    }
    private fun previewProcessed(file: AudioStorage.Recording, temp: File, suffix: String = "traité", range: LongRange? = null, remove: Boolean = false) {
        cleanupPreview()
        editingFile = file
        activePreviewTemp = temp
        activePreviewKeep = false
        page = "preview"
        val isTrim = range != null
        val screenTitle = if (isTrim) "Raccourcir" else "Améliorer"
        val processedTabLabel = if (isTrim) "Montage" else "Traité"
        screen(screenTitle)

        var showingProcessed = true
        var origDuration = durationOf(file).toInt().coerceAtLeast(1)
        var procDuration = 1
        var origPeaks: List<Int> = emptyList()
        var procPeaks: List<Int> = emptyList()
        val origMarkers = Markers.read(this, file.key)
        val procMarkers = origMarkers.mapNotNull { ms ->
            val t = ms.toLong()
            val target = when {
                range == null -> t
                !remove && t >= range.first && t < range.last -> t - range.first
                remove && t < range.first -> t
                remove && t >= range.last -> t - (range.last - range.first)
                else -> null
            }
            target?.toInt()
        }

        fun openSaveSheet() {
            activePreviewPlayer?.let { if (it.isPlaying) it.pause() }
            val suggestion = runCatching { RecordingNames.copySuggestion(this, file.title, suffix) }.getOrElse {
                Toast.makeText(this, "Bibliothèque inaccessible", Toast.LENGTH_SHORT).show()
                return
            }
            val naming = android.app.Dialog(this)
            val sheet = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(16), dp(20), dp(24))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(surface)
                    cornerRadius = dp(24).toFloat()
                }
            }
            val bar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            val input = field(suggestion, "Nom du fichier")
            bar.addView(iconButton("×", "Annuler") { naming.dismiss() }, LinearLayout.LayoutParams(dp(48), dp(48)))
            bar.addView(text("Enregistrer une copie", 18f, true), LinearLayout.LayoutParams(0, -2, 1f))
            val confirm = iconButton("✓", "Sauvegarder") {
                val name = input.text.toString().trim().removeSuffix(".m4a").trim()
                if (!RecordingNames.valid(name)) { input.error = "Nom invalide"; return@iconButton }
                val used = runCatching { RecordingNames.occupied(this) }.getOrElse { input.error = "Bibliothèque inaccessible"; return@iconButton }
                if ("$name.m4a".lowercase(Locale.ROOT) in used) { input.error = "Ce nom est déjà utilisé"; return@iconButton }
                activePreviewKeep = true
                runCatching { activePreviewPlayer?.release() }
                activePreviewPlayer = null
                naming.dismiss()
                val app = applicationContext
                Thread({
                    val result = runCatching { VoiceFileProcessor.saveCopy(app, temp, name) }
                    val metaOk = result.getOrNull()?.let { key ->
                        runCatching {
                            Markers.copyEdited(app, file.key, key, range, remove)
                            LibraryMeta(app).use { db -> db.put(key, db.get(file.key)) }
                        }.isSuccess
                    } ?: false
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            if (result.isSuccess) {
                                temp.delete()
                                activePreviewTemp = null
                                activePreviewKeep = false
                                Toast.makeText(this, if (metaOk) "Copie enregistrée" else "Copie enregistrée, métadonnées incomplètes", Toast.LENGTH_SHORT).show()
                                showFiles()
                            } else {
                                Toast.makeText(this, "Échec de la sauvegarde : ${result.exceptionOrNull()?.localizedMessage}", Toast.LENGTH_LONG).show()
                                previewProcessed(file, temp, suffix, range, remove)
                            }
                        } else {
                            temp.delete()
                        }
                    }
                }, "voice-copy").start()
            }
            bar.addView(confirm, LinearLayout.LayoutParams(dp(48), dp(48)))
            sheet.addView(bar)
            val nameRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            nameRow.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
            nameRow.addView(iconButton("×", "Effacer le nom") { input.text.clear(); input.requestFocus() }, LinearLayout.LayoutParams(dp(40), dp(48)))
            sheet.addView(nameRow)
            sheet.addView(text("L’original sera conservé.", 13f))
            naming.setContentView(sheet)
            naming.window?.apply {
                setBackgroundDrawableResource(android.R.color.transparent)
                setGravity(Gravity.BOTTOM)
                setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
            }
            naming.show()
            naming.window?.setLayout(-1, -2)
            input.requestFocus()
            input.selectAll()
        }

        audioHeader(screenTitle, { onBackPressed() }, "✓", "Enregistrer") { openSaveSheet() }
        root.addView(text("Modification appliquée · non enregistrée", 14f).apply { setTextColor(accent) })
        val curTimeTv = text("00:00,00", 42f).apply {
            gravity = Gravity.CENTER
            setTextColor(colors[0])
            typeface = android.graphics.Typeface.create("sans-serif-light", 0)
        }
        val totTimeTv = text("/ 00:00,00", 14f).apply { gravity = Gravity.CENTER }
        root.addView(curTimeTv)
        root.addView(totTimeTv)

        val segTrack = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(if (dark) 0xff232323.toInt() else 0xffE6EAF0.toInt())
                cornerRadius = dp(24).toFloat()
            }
        }
        lateinit var origTabBtn: Button
        lateinit var procTabBtn: Button
        val wave = WaveformView(this)
        val play = primary("▶") {
            val mp = activePreviewPlayer ?: return@primary
            if (mp.isPlaying) mp.pause() else mp.start()
        }

        fun loadSource(useProcessed: Boolean, autoPlay: Boolean = false) {
            val keepPos = if (!isTrim && activePreviewPlayer != null) runCatching { activePreviewPlayer!!.currentPosition }.getOrDefault(0) else 0
            showingProcessed = useProcessed
            runCatching { activePreviewPlayer?.release() }
            val mp = MediaPlayer()
            try {
                if (useProcessed) mp.setDataSource(temp.path)
                else if (file.uri != null) mp.setDataSource(this, file.uri)
                else mp.setDataSource(file.file!!.path)
                mp.prepare()
                val d = mp.duration.coerceAtLeast(1)
                if (useProcessed) procDuration = d else origDuration = d
                mp.seekTo(keepPos.coerceIn(0, d))
                if (autoPlay) mp.start()
                activePreviewPlayer = mp
            } catch (_: Exception) {
                mp.release()
                activePreviewPlayer = null
                Toast.makeText(this, "Préécoute impossible", Toast.LENGTH_SHORT).show()
            }
            val dur = if (useProcessed) procDuration else origDuration
            val peaks = if (useProcessed) procPeaks else origPeaks
            val marks = if (useProcessed) procMarkers else origMarkers
            wave.playback(peaks, dur, activePreviewPlayer?.currentPosition ?: 0) { activePreviewPlayer?.seekTo(it) }
            wave.markers(marks)
            totTimeTv.text = "/ ${formatTime(dur.toLong())}"

            fun styleSeg(btn: Button, selectedTab: Boolean) {
                btn.setTextColor(if (selectedTab) (if (dark) 0xffA9BADA.toInt() else 0xff273957.toInt()) else colors[1])
                btn.setTypeface(null, if (selectedTab) 1 else 0)
                btn.background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(if (selectedTab) (if (dark) 0xff2B3648.toInt() else 0xffFFFFFF.toInt()) else android.graphics.Color.TRANSPARENT)
                    cornerRadius = dp(20).toFloat()
                }
            }
            styleSeg(origTabBtn, !useProcessed)
            styleSeg(procTabBtn, useProcessed)
        }

        fun mkSegTab(title: String, targetProcessed: Boolean): Button = Button(this).apply {
            text = title; isAllCaps = false; textSize = 14f; minHeight = 0; minimumHeight = dp(38)
            backgroundTintList = null; stateListAnimator = null
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setOnClickListener {
                if (showingProcessed != targetProcessed) loadSource(targetProcessed, autoPlay = false)
            }
        }
        origTabBtn = mkSegTab("Original", false)
        procTabBtn = mkSegTab(processedTabLabel, true)
        segTrack.addView(origTabBtn, LinearLayout.LayoutParams(0, -2, 1f))
        segTrack.addView(procTabBtn, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(segTrack, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8); bottomMargin = dp(8) })
        root.addView(wave)

        val playbackRow = LinearLayout(this).apply { gravity = Gravity.CENTER }
        playbackRow.addView(labeledControl("↶ 10", "−10 s") {
            activePreviewPlayer?.let { mp -> mp.seekTo((mp.currentPosition - 10000).coerceAtLeast(0)) }
        }, LinearLayout.LayoutParams(0, dp(64), 1f))
        playbackRow.addView(play, LinearLayout.LayoutParams(dp(72), dp(72)))
        playbackRow.addView(labeledControl("10 ↷", "+10 s") {
            activePreviewPlayer?.let { mp -> mp.seekTo((mp.currentPosition + 10000).coerceAtMost(mp.duration.coerceAtLeast(1))) }
        }, LinearLayout.LayoutParams(0, dp(64), 1f))
        root.addView(playbackRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        root.addView(text(
            if (isTrim) "La durée et les marqueurs du montage sont actualisés."
            else "Compare les deux versions. Le fichier original reste intact.",
            13f
        ).apply { gravity = Gravity.CENTER })

        val retryBtn = flatButton(if (isTrim) "Reprendre la sélection" else "Choisir un autre traitement") {
            cleanupPreview()
            if (isTrim) trimFile(file) else improveFile(file)
        }
        root.addView(retryBtn, LinearLayout.LayoutParams(-2, -2).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(4)
        })

        bottomSpace()
        val bottomActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), dp(8), dp(16), dp(14))
        }
        bottomActions.addView(pillButton("Abandonner") { onBackPressed() }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(6) })
        bottomActions.addView(pillButton("Enregistrer", primaryFill = true) { openSaveSheet() }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
        screenFrame.addView(bottomActions, LinearLayout.LayoutParams(-1, -2))

        loadSource(useProcessed = true, autoPlay = false)
        Thread({
            val pTemp = AudioStorage.decodePeaks(applicationContext, AudioStorage.Recording(temp.name, temp.length(), temp.lastModified(), file = temp))
            val pOrig = AudioStorage.decodePeaks(applicationContext, file)
            runOnUiThread {
                if (page == "preview") {
                    procPeaks = pTemp
                    origPeaks = pOrig
                    val dur = if (showingProcessed) procDuration else origDuration
                    val peaks = if (showingProcessed) procPeaks else origPeaks
                    wave.playback(peaks, dur, activePreviewPlayer?.currentPosition ?: 0) { activePreviewPlayer?.seekTo(it) }
                }
            }
        }, "preview-peaks").start()

        uiHandler.post(object : Runnable {
            override fun run() {
                if (page != "preview" || !wave.isAttachedToWindow) return
                val mp = activePreviewPlayer
                if (mp != null) {
                    val pos = runCatching { mp.currentPosition }.getOrDefault(0)
                    val playing = runCatching { mp.isPlaying }.getOrDefault(false)
                    curTimeTv.text = formatTime(pos.toLong())
                    wave.position(pos)
                    showGlyph(play, if (playing) "Ⅱ" else "▶")
                }
                uiHandler.postDelayed(this, 40)
            }
        })
    }

    private fun updateRecorderControls() {
        val state = RecorderService.state
        profileText?.text = if(state=="idle") VoiceProfile.labels.getOrElse(prefs.getInt("voice_profile",0)) { "Original" } else RecorderService.activeProfileLabel
        startButton?.isEnabled=state!="saving"
        status?.text = when (state) {
            "recording" -> "Enregistrement en cours" + if(RecorderService.liveMarkers.isEmpty()) "" else " · ${RecorderService.liveMarkers.size} marqueur(s)"
            "paused" -> "En pause" + if(RecorderService.liveMarkers.isEmpty()) "" else " · ${RecorderService.liveMarkers.size} marqueur(s)"
            "connecting" -> "Connexion Bluetooth…"
            "saving" -> "Sauvegarde…"
            else -> "Prêt à enregistrer"
        }
        timerText?.text = formatTime(if(state=="idle") 0L else RecorderService.recordedMs)
        routeText?.text = if(state=="idle") "" else RecorderService.routeLabel
        showGlyph(startButton,if(state=="idle") "●" else "■")
        startButton?.contentDescription = if(state=="idle") "Démarrer l’enregistrement" else "Arrêter et sauvegarder"
        liveMarkerButton?.isEnabled=state=="recording" || state=="paused"
        liveMarkerButton?.contentDescription="Ajouter un marqueur (${if(state=="idle") 0 else RecorderService.liveMarkers.size})"
        liveMarkerButton?.alpha=if(liveMarkerButton?.isEnabled==true) 1f else .35f
        pauseButton?.isEnabled = state == "recording" || state == "paused"
        pauseButton?.alpha=if(pauseButton?.isEnabled==true) 1f else .35f
        showGlyph(pauseButton,if (state == "paused") "▶" else "Ⅱ")
    }
    private fun startRecording() {
        if (Build.VERSION.SDK_INT >= 31 && prefs.getString("mic_source","auto")=="bluetooth" && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)!=PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT),18); return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 17)
        } else {
            sendAction(RecorderService.ACTION_START)
            val bg = pendingQuickBackground
            pendingQuickBackground = false
            if (bg) {
                uiHandler.postDelayed({
                    if (!isFinishing && !isDestroyed) moveTaskToBack(true)
                }, 250L)
            }
            uiHandler.postDelayed({ updateRecorderControls() }, 600)
        }
    }
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode in listOf(17,18)) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startRecording()
            else pendingQuickBackground = false
        }
    }
    private fun sendAction(action: String) {
        val intent = Intent(this, RecorderService::class.java).setAction(action)
        if (action == RecorderService.ACTION_START) startForegroundService(intent) else startService(intent)
    }
    private val selected = linkedSetOf<String>()
    private var selectionMode = false
    private var trashMode = false
    private var fileQuery = ""
    private fun shareFiles(files: List<AudioStorage.Recording>) {
        if(files.isEmpty()) return
        val uris = ArrayList(files.mapNotNull { it.uri })
        if(uris.size != files.size) {
            if(files.size != 1) { Toast.makeText(this,"Export groupé indisponible pour ces fichiers internes",Toast.LENGTH_SHORT).show(); return }
            pendingExport=files.first(); startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type="audio/mp4"; putExtra(Intent.EXTRA_TITLE,files.first().name) },101); return
        }
        val intent=Intent(if(uris.size==1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
            type="audio/mp4"; addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if(uris.size==1) putExtra(Intent.EXTRA_STREAM,uris.first()) else putParcelableArrayListExtra(Intent.EXTRA_STREAM,uris)
            clipData=ClipData.newRawUri("Audio",uris.first()).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
        }; startActivity(Intent.createChooser(intent,"Partager"))
    }
    private fun fileAction(files: List<AudioStorage.Recording>, restore: Boolean = false) {
        flushNote()
        if(files.isEmpty()) return
        if(files.any { it.key==activeFile }) releasePlayer()
        val permanent = trashMode && !restore
        fun applyAction() {
            val succeeded=files.filter { f -> runCatching { if(permanent) f.delete(this) else f.trash(this,!restore) }.getOrDefault(false) }
            val failures=files.size-succeeded.size
            if(permanent) succeeded.forEach { library.remove(it.key) }
            Toast.makeText(this,if(failures>0) "$failures opération(s) impossible(s)" else if(restore) "Fichiers restaurés" else if(permanent) "Fichiers supprimés" else "Déplacé dans la corbeille",Toast.LENGTH_SHORT).show()
            selectionMode=false; selected.clear(); showFiles()
            if(!permanent && !restore && succeeded.any { it.uri!=null }) {
                val keys=succeeded.map { it.key }.toSet()
                
                val undo=button("Déplacé dans la corbeille · Annuler") {
                    val trashed=AudioStorage.list(this,true).filter { it.key in keys }
                    trashed.forEach { runCatching { it.trash(this,false) } }; showFiles()
                }; screenFrame.addView(undo); uiHandler.postDelayed({ (undo.parent as? android.view.ViewGroup)?.removeView(undo) },7000)
            }
        }
        if(permanent) android.app.AlertDialog.Builder(this).setTitle("Supprimer définitivement ?").setMessage("${files.size} fichier(s)").setNegativeButton("Annuler",null).setPositiveButton("Supprimer") { _,_ -> applyAction() }.show() else applyAction()
    }
    private fun showFiles() {
        uiHandler.removeCallbacks(meterTick); waveform=null
        page = "files"; screen(if(trashMode) "Corbeille" else "Enregistrements")
        val allFiles = runCatching { AudioStorage.list(this,trashMode) }.getOrElse { root.addView(text("Bibliothèque inaccessible")); return }
        val metaByKey = if (trashMode) emptyMap() else allFiles.associate { it.key to library.get(it.key) }
        val filtered = if (trashMode) allFiles else allFiles.filter { f ->
            val meta = metaByKey[f.key] ?: LibraryMeta.Entry()
            val matchesQuery = fileQuery.isBlank() || f.title.contains(fileQuery, true)
            val matchesTab = when {
                fileQuery.isNotBlank() -> true
                libraryTab == "favorites" -> meta.favorite
                libraryTab == "folders" -> meta.folder == currentFolderPath
                else -> true
            }
            matchesQuery && matchesTab
        }
        val files = when(prefs.getInt("library_sort",0)) { 1->filtered.sortedBy { it.modified }; 2->filtered.sortedBy { it.title.lowercase(Locale.ROOT) }; 3->filtered.sortedByDescending { it.title.lowercase(Locale.ROOT) }; 4->filtered.sortedByDescending { durationOf(it) }; 5->filtered.sortedBy { durationOf(it) }; 6->filtered.sortedByDescending { it.size }; 7->filtered.sortedBy { it.size }; else->filtered.sortedByDescending { it.modified } }
        audioHeader(if(selectionMode) "${selected.size} sélectionné(s)" else if(trashMode) "Corbeille" else "Enregistrements", {onBackPressed()}, if(selectionMode) (if(selected.size==files.size && files.isNotEmpty()) "☑" else "☐") else if(trashMode) "⋮" else "♲", if(selectionMode) "Tout sélectionner ou désélectionner" else if(trashMode) "Sélectionner" else "Corbeille") {
            if(selectionMode) { if(selected.size==files.size) selected.clear() else selected.addAll(files.map { it.key }); showFiles() }
            else if(trashMode) { selectionMode=true; showFiles() } else { selected.clear(); trashMode=true; showFiles() }
        }
        if(!selectionMode && !trashMode) {
            val header=requireNotNull(headerRow)
            header.addView(iconButton("Rechercher","Rechercher") { val query=field(fileQuery,"Nom du fichier"); android.app.AlertDialog.Builder(this).setTitle("Rechercher").setView(query).setNeutralButton("Effacer") { _,_ -> fileQuery=""; showFiles() }.setNegativeButton("Annuler",null).setPositiveButton("Rechercher") { _,_ -> fileQuery=query.text.toString().trim(); showFiles() }.show() },header.childCount-1,LinearLayout.LayoutParams(dp(48),dp(48)))
            if(fileQuery.isNotBlank()) root.addView(text("Recherche : $fileQuery",13f))
            val tabs = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            tabs.addView(
                pillButton("Tous", active = libraryTab == "all") { libraryTab = "all"; showFiles() },
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(4) }
            )
            tabs.addView(
                pillButton("Favoris", active = libraryTab == "favorites") { libraryTab = "favorites"; showFiles() },
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(4); marginEnd = dp(4) }
            )
            tabs.addView(
                pillButton("Dossiers", active = libraryTab == "folders") {
                    if (libraryTab == "folders" && currentFolderPath.isNotEmpty()) currentFolderPath = ""
                    else libraryTab = "folders"
                    showFiles()
                },
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(4) }
            )
            root.addView(tabs, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            val subBar = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            subBar.addView(text("${files.size} fichier(s)", 13f), LinearLayout.LayoutParams(0, -2, 1f))
            subBar.addView(flatButton("⇅ Trier") { chooseSort() })
            subBar.addView(flatButton("+ Importer") {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { type = "audio/*"; addCategory(Intent.CATEGORY_OPENABLE) }, 102)
            })
            root.addView(subBar, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })

            if (libraryTab == "folders" && fileQuery.isBlank()) {
                val navBar = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(8), dp(8), dp(8))
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(surface)
                        setStroke(dp(1), if (dark) 0xff323640.toInt() else 0xffDCE2EC.toInt())
                        cornerRadius = dp(14).toFloat()
                    }
                }
                if (currentFolderPath.isNotEmpty()) {
                    navBar.addView(flatButton("‹ Retour") {
                        currentFolderPath = currentFolderPath.substringBeforeLast('/', "")
                        showFiles()
                    })
                }
                val pathLabel = if (currentFolderPath.isEmpty()) "Racine" else "📁 $currentFolderPath"
                navBar.addView(
                    text(pathLabel, 14f, true).apply {
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.START
                        setPadding(dp(6), 0, dp(6), 0)
                    },
                    LinearLayout.LayoutParams(0, -2, 1f)
                )
                navBar.addView(flatButton("+ Dossier") {
                    createFolderDialog(currentFolderPath) { created ->
                        currentFolderPath = created
                        showFiles()
                    }
                })
                root.addView(navBar, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

                val allPaths = knownFolders()
                val prefix = if (currentFolderPath.isEmpty()) "" else "$currentFolderPath/"
                val childNames = allPaths
                    .filter { it.startsWith(prefix) && it.length > prefix.length }
                    .map { it.substring(prefix.length).substringBefore('/') }
                    .distinct()
                    .sorted()

                if (childNames.isNotEmpty()) {
                    childNames.forEach { childName ->
                        val childPath = if (currentFolderPath.isEmpty()) childName else "$currentFolderPath/$childName"
                        val count = allFiles.count { f ->
                            val fol = metaByKey[f.key]?.folder.orEmpty()
                            fol == childPath || fol.startsWith("$childPath/")
                        }
                        val folderCard = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(14), dp(12), dp(14), dp(12))
                            background = android.graphics.drawable.GradientDrawable().apply {
                                setColor(surface)
                                setStroke(dp(1), if (dark) 0xff323640.toInt() else 0xffE1E6EE.toInt())
                                cornerRadius = dp(14).toFloat()
                            }
                            setOnClickListener {
                                currentFolderPath = childPath
                                showFiles()
                            }
                            setOnLongClickListener {
                                val actions = mutableListOf<Pair<String, () -> Unit>>()
                                actions.add("Renommer le dossier" to {
                                    val input = field(childName, "Nom du dossier")
                                    android.app.AlertDialog.Builder(this@MainActivity)
                                        .setTitle("Renommer « $childName »")
                                        .setView(input)
                                        .setNegativeButton("Annuler", null)
                                        .setPositiveButton("Renommer") { _, _ ->
                                            val newLeaf = sanitizeFolderPath(input.text.toString()).replace("/", "_")
                                            if (newLeaf.isEmpty() || newLeaf == childName) return@setPositiveButton
                                            val newPath = if (currentFolderPath.isEmpty()) newLeaf else "$currentFolderPath/$newLeaf"
                                            allFiles.forEach { f ->
                                                val entry = library.get(f.key)
                                                if (entry.folder == childPath) library.put(f.key, entry.copy(folder = newPath))
                                                else if (entry.folder.startsWith("$childPath/")) {
                                                    library.put(f.key, entry.copy(folder = newPath + entry.folder.removePrefix(childPath)))
                                                }
                                            }
                                            val updatedSet = (prefs.getStringSet("known_folders", emptySet()) ?: emptySet()).map { p ->
                                                when {
                                                    p == childPath -> newPath
                                                    p.startsWith("$childPath/") -> newPath + p.removePrefix(childPath)
                                                    else -> p
                                                }
                                            }.toSet()
                                            prefs.edit().putStringSet("known_folders", updatedSet).apply()
                                            showFiles()
                                        }
                                        .show()
                                })
                                if (count == 0) {
                                    actions.add("Retirer le dossier vide" to {
                                        val updatedSet = (prefs.getStringSet("known_folders", emptySet()) ?: emptySet())
                                            .filterNot { it == childPath || it.startsWith("$childPath/") }
                                            .toSet()
                                        prefs.edit().putStringSet("known_folders", updatedSet).apply()
                                        showFiles()
                                    })
                                }
                                showActionSheet("Dossier · $childName", actions)
                                true
                            }
                        }
                        val fInfo = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                        fInfo.addView(text("📁 $childName", 15f, true))
                        fInfo.addView(text("$count fichier(s)", 12f))
                        folderCard.addView(fInfo, LinearLayout.LayoutParams(0, -2, 1f))
                        folderCard.addView(text("›", 22f).apply { setTextColor(accent) })
                        root.addView(folderCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
                    }
                    root.addView(
                        text(if (currentFolderPath.isEmpty()) "À la racine (${files.size})" else "Dans ce dossier (${files.size})", 13f, true)
                            .apply { setPadding(0, dp(6), 0, dp(4)) }
                    )
                }
            }
        }
        if(files.isEmpty()) root.addView(text(if (libraryTab == "folders" && fileQuery.isBlank() && currentFolderPath.isNotEmpty()) "Aucun enregistrement dans ce dossier." else "Aucun fichier."))
        val dates=java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,java.text.DateFormat.SHORT)
        files.forEach { file ->
            val meta = metaByKey[file.key] ?: library.get(file.key)
            val row=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER_VERTICAL; setPadding(0,dp(7),0,dp(7)) }
            val toggle={ selectionMode=true; if(!selected.add(file.key)) selected.remove(file.key); showFiles() }
            val folderTag = if (!trashMode && libraryTab != "folders" && meta.folder.isNotEmpty()) " · 📁 ${meta.folder}" else ""
            val details=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; addView(text((if(meta.favorite) "★ " else "")+file.title.replace('_',' '),16f,false).apply { setTextColor(if(activeFile==file.key) accent else colors[0]); maxLines=1; ellipsize=android.text.TextUtils.TruncateAt.END }); addView(text("${shortTime(durationOf(file))} · ${dates.format(java.util.Date(file.modified))}$folderTag",12f)); setOnClickListener { if(selectionMode || trashMode) toggle() else showPlayer(file) }; setOnLongClickListener { toggle(); true } }
            row.addView(details,LinearLayout.LayoutParams(0,-2,1f))
            if(!trashMode && !selectionMode) row.addView(iconButton(if(activeFile==file.key && player?.isPlaying==true) "Ⅱ" else "▶","Lecture rapide") { val m=mediaFor(file); if(m!=null) { if(m.isPlaying) m.pause() else m.start(); showFiles() } },LinearLayout.LayoutParams(dp(48),dp(48)))
            if(selectionMode) row.addView(CheckBox(this).apply { isChecked=file.key in selected; setOnClickListener { toggle() } })
            else if(trashMode) row.addView(iconButton("↶","Restaurer") { fileAction(listOf(file),true) })
            else row.addView(iconButton("⋮","Actions") {
                val fav = library.get(file.key).favorite
                showActionSheet(file.title, listOf(
                    "Transcription" to { openTranscription(file) },
                    "Partager" to { shareFiles(listOf(file)) },
                    "Mettre à la corbeille" to { fileAction(listOf(file)) },
                    (if (fav) "Retirer des favoris" else "Favori") to { toggleFavorite(file) },
                    "Dossier" to { assignFolder(file) },
                    "Notes" to { editNote(file) }
                ))
            }, LinearLayout.LayoutParams(dp(44), dp(44)))
            root.addView(row)
            if(!trashMode && activeFile==file.key && !selectionMode) {
                val m=player!!; val bar=SeekBar(this).apply { max=m.duration.coerceAtLeast(1); progress=m.currentPosition; setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener { override fun onProgressChanged(b:SeekBar?,v:Int,user:Boolean){ if(user && player===m) m.seekTo(v) }; override fun onStartTrackingTouch(b:SeekBar?){}; override fun onStopTrackingTouch(b:SeekBar?){} }) }; root.addView(bar)
                val t=text("",12f); root.addView(t)
                uiHandler.post(object:Runnable { override fun run(){ if(page!="files" || player!==m || !bar.isAttachedToWindow) return; bar.progress=m.currentPosition; t.text="${shortTime(m.currentPosition.toLong())} / ${shortTime(m.duration.toLong())}"; uiHandler.postDelayed(this,150) } })
            }
            root.addView(View(this).apply { setBackgroundColor(if(dark) 0xff303030.toInt() else 0xffE5E8ED.toInt()) },LinearLayout.LayoutParams(-1,dp(1)))
        }
        if(selectionMode) {
            val chosen=allFiles.filter { it.key in selected }
            val footer=controlRow(labeledControl(if(trashMode) "↶ Restaurer" else "Partager",if(trashMode) "Restaurer" else "Partager") { if(trashMode) fileAction(chosen,true) else shareFiles(chosen) },labeledControl("Supprimer","Supprimer") { fileAction(chosen) }).apply { setPadding(dp(12),dp(4),dp(12),dp(8)) }
            screenFrame.addView(footer,LinearLayout.LayoutParams(-1,-2))
        }
    }
    private fun openTranscription(file: AudioStorage.Recording) {
        flushNote()
        TranscriptionUi.showTranscriptionDialog(
            activity = this,
            file = file,
            mediaProvider = { mediaFor(file) },
            onExport = { fileName, mime, content ->
                pendingTranscriptExport = Triple(fileName, mime, content)
                startActivityForResult(
                    Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = mime
                        putExtra(Intent.EXTRA_TITLE, fileName)
                    },
                    105
                )
            },
            onOpenEngineSettings = { TranscriptionUi.showEngineSettingsDialog(this) },
            onNotesUpdated = { reloadInlineNote(file.key) },
            onTranscriptUpdated = { transcriptRefresh?.invoke() }
        )
    }
    private fun formatTime(ms: Long): String = String.format(Locale.FRANCE, "%02d:%02d,%02d", ms / 60000, ms / 1000 % 60, ms / 10 % 100)
    private fun showPlayer(file: AudioStorage.Recording) {
        page = "player"; screen(file.title)
        audioHeader(file.title,{showFiles()},"⋮","Actions") {
            val fav = library.get(file.key).favorite
            showActionSheet(file.title, listOf(
                "Transcription" to { openTranscription(file) },
                "Renommer" to {
                    flushNote()
                    val input = field(file.title)
                    android.app.AlertDialog.Builder(this).setTitle("Renommer").setView(input).setNegativeButton("Annuler", null).setPositiveButton("OK") { _, _ ->
                        releasePlayer()
                        if (file.rename(this, input.text.toString().trim())) showFiles()
                    }.show()
                },
                "Partager" to { shareFiles(listOf(file)) },
                "Supprimer" to { fileAction(listOf(file)) },
                "Améliorer l’audio" to { improveFile(file) },
                "Raccourcir" to { trimFile(file) },
                (if (fav) "Retirer des favoris" else "Favori") to { toggleFavorite(file) },
                "Dossier" to { assignFolder(file) },
                "Notes" to { noteToggle?.invoke() }
            ))
        }
        val media=mediaFor(file) ?: run { root.addView(text("Lecture impossible")); return }
        val duration = media.duration.coerceAtLeast(1)
        val time = text("", 42f, false).apply { gravity=Gravity.CENTER; setTextColor(colors[0]); typeface=android.graphics.Typeface.create("sans-serif-light",0) }.also { root.addView(it) }
        val totalTime=text(formatTime(duration.toLong()),14f).apply { gravity=Gravity.CENTER }.also { root.addView(it) }
        val wave = WaveformView(this).also { root.addView(it) }
        wave.playback(emptyList(), duration, 0) { media.seekTo(it) }
        Thread {
            val peaks = AudioStorage.decodePeaks(this, file)
            runOnUiThread { if (player === media) wave.playback(peaks, duration, media.currentPosition) { media.seekTo(it) } }
        }.start()
        val seek = SeekBar(this).apply { max = duration; setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, user: Boolean) { if (user) media.seekTo(value) }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        }) }; root.addView(seek)
        inlineNotes(file)
        inlineTranscription(file, media, duration)
        val markerList=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }; root.addView(markerList)
        fun refreshMarkers() {
            val marks=Markers.read(this,file.key); wave.markers(marks); markerList.removeAllViews()
            if(marks.isNotEmpty()) markerList.addView(text("Marqueurs (${marks.size})",14f,true))
            marks.forEachIndexed { index,ms ->
                val row=LinearLayout(this).apply { gravity=Gravity.CENTER_VERTICAL }
                row.addView(text(shortTime(ms.toLong()),13f).apply { setTextColor(accent); setOnClickListener { media.seekTo(ms.coerceIn(0,duration)) } },LinearLayout.LayoutParams(dp(62),-2))
                row.addView(text(Markers.name(this,file.key,ms,"Marqueur ${index+1}"),15f).apply { setOnClickListener { media.seekTo(ms.coerceIn(0,duration)) }; setOnLongClickListener { val input=field(Markers.name(this@MainActivity,file.key,ms,"Marqueur ${index+1}")); android.app.AlertDialog.Builder(this@MainActivity).setTitle("Renommer le marqueur").setView(input).setNegativeButton("Annuler",null).setPositiveButton("OK") { _,_ -> Markers.rename(this@MainActivity,file.key,ms,input.text.toString().trim()); refreshMarkers() }.show(); true } },LinearLayout.LayoutParams(0,-2,1f))
                row.addView(iconButton("×","Supprimer le marqueur") { Markers.remove(this,file.key,ms); refreshMarkers() },LinearLayout.LayoutParams(dp(44),dp(44)))
                markerList.addView(row)
            }
        }
        refreshMarkers()
        bottomSpace(); space(18)
        val play = primary("▶") { if (media.isPlaying) media.pause() else media.start() }
        val playbackRow=LinearLayout(this).apply { gravity=Gravity.CENTER }
        playbackRow.addView(labeledControl("↶ 10","−10 s") { media.seekTo((media.currentPosition-10000).coerceAtLeast(0)) },LinearLayout.LayoutParams(0,dp(64),1f))
        playbackRow.addView(play,LinearLayout.LayoutParams(dp(72),dp(72)))
        playbackRow.addView(labeledControl("10 ↷","+10 s") { media.seekTo((media.currentPosition+10000).coerceAtMost(duration)) },LinearLayout.LayoutParams(0,dp(64),1f)); screenFrame.addView(playbackRow,LinearLayout.LayoutParams(-1,dp(80)))
        val speeds = listOf(.5f, .75f, 1f, 1.25f, 1.5f, 2f)
        var speedIndex=speeds.indexOf(runCatching { media.playbackParams.speed }.getOrDefault(1f)).takeIf { it>=0 } ?: 2
        var speedGlyph:Button?=null
        val speedButton=labeledControl("×1", "Vitesse") {
            android.app.AlertDialog.Builder(this).setTitle("Vitesse de lecture").setSingleChoiceItems(speeds.map { "×$it" }.toTypedArray(),speedIndex) { dlg, i ->
                runCatching { val wasPlaying=media.isPlaying; media.playbackParams=media.playbackParams.setSpeed(speeds[i]); if(!wasPlaying) media.pause(); speedIndex=i; showGlyph(speedGlyph,"×${speeds[i]}") }; dlg.dismiss()
            }.setNegativeButton("Annuler",null).show()
        }
        speedGlyph=speedButton.getChildAt(0) as? Button
        showGlyph(speedGlyph,"×${speeds[speedIndex]}")
        space(16)
        screenFrame.addView(controlRow(labeledControl("Marqueur","Marqueur") { Markers.write(this,file.key,Markers.read(this,file.key)+media.currentPosition); refreshMarkers() },speedButton,labeledControl("Raccourcir","Raccourcir") { trimFile(file) },labeledControl("Améliorer","Améliorer") { improveFile(file) },labeledControl("Partager","Partager") { shareFiles(listOf(file)) }),LinearLayout.LayoutParams(-1,-2))
        uiHandler.post(object : Runnable { override fun run() {
            if (player !== media || page != "player" || !wave.isAttachedToWindow) return
            showGlyph(play,if(media.isPlaying) "Ⅱ" else "▶"); play.contentDescription=if(media.isPlaying) "Pause" else "Lecture"; val current = media.currentPosition; time.text = formatTime(current.toLong()); seek.progress = current; wave.position(current); transcriptHighlighter?.invoke(current); uiHandler.postDelayed(this, 40)
        } })
    }
    private fun inlineTranscription(file: AudioStorage.Recording, media: MediaPlayer, duration: Int) {
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(44)
        }
        val toggleBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
        }
        val label = text("Transcription", 15f, true).apply { setTextColor(accent) }
        val badge = text("", 12f).apply { setPadding(dp(8), 0, 0, 0) }
        toggleBox.addView(label)
        toggleBox.addView(badge)
        val fullBtn = flatButton("Plein écran") { openTranscription(file) }
        val chevron = text("⌄", 20f).apply {
            setTextColor(accent)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
        }
        header.addView(toggleBox, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(fullBtn)
        header.addView(chevron, LinearLayout.LayoutParams(dp(40), -2))
        root.addView(header)

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(surface)
                cornerRadius = dp(12).toFloat()
            }
            visibility = View.GONE
        }
        root.addView(panel, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        var expanded = false // Collapsed by default under Notes
        var running = false
        var workerThread: Thread? = null
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        var statusTvRef: TextView? = null
        var progressBarRef: ProgressBar? = null
        val segRows = mutableListOf<Pair<TranscriptSegment, LinearLayout>>()
        val highlightBg = if (dark) 0x33A9BADA else 0x22596B8D

        fun syncExpand() {
            panel.visibility = if (expanded) View.VISIBLE else View.GONE
            chevron.text = if (expanded) "⌃" else "⌄"
            toggleBox.contentDescription = if (expanded) "Replier la transcription" else "Déplier la transcription"
            chevron.contentDescription = toggleBox.contentDescription
        }

        lateinit var populate: () -> Unit

        fun cancelInlineJob() {
            cancelled.set(true)
            workerThread?.interrupt()
            workerThread = null
            running = false
        }
        inlineTranscriptCancel = { cancelInlineJob() }

        fun runInlineEngine(engineId: String, language: String) {
            cancelled.set(false)
            running = true
            expanded = true
            syncExpand()
            populate()

            val app = applicationContext
            val t = Thread({
                val res = runCatching {
                    TranscriptionEngines.transcribe(
                        app,
                        file,
                        engineId,
                        language,
                        { cancelled.get() || Thread.currentThread().isInterrupted },
                        { pct, statusText ->
                            uiHandler.post {
                                if (!isFinishing && !isDestroyed && running && page == "player") {
                                    progressBarRef?.progress = pct.coerceIn(0, 100)
                                    statusTvRef?.text = statusText
                                }
                            }
                        }
                    )
                }
                uiHandler.post {
                    workerThread = null
                    running = false
                    if (isFinishing || isDestroyed || page != "player") return@post
                    res.onSuccess { segs ->
                        if (segs.isEmpty()) {
                            android.app.AlertDialog.Builder(this)
                                .setTitle("Aucune parole détectée")
                                .setMessage("Aucun passage n’a été reconnu. La transcription précédente (si présente) reste intacte.")
                                .setPositiveButton("OK", null)
                                .show()
                        } else {
                            library.addTranscript(file.key, engineId, language, segs)
                        }
                        populate()
                    }.onFailure { err ->
                        if (!cancelled.get()) {
                            android.app.AlertDialog.Builder(this)
                                .setTitle("Transcription impossible")
                                .setMessage(err.localizedMessage ?: "Erreur inconnue")
                                .setPositiveButton("OK", null)
                                .show()
                        }
                        populate()
                    }
                }
            }, "inline-transcribe")
            workerThread = t
            t.start()
        }

        fun startInlineTranscription() {
            val engineId = prefs.getString("transcription_engine", TranscriptionEngines.ENGINE_WHISPER_BASE)
                ?: TranscriptionEngines.ENGINE_WHISPER_BASE
            val language = prefs.getString("transcription_lang", "fr") ?: "fr"

            if (!TranscriptionEngines.isCloud(engineId) && !WhisperModels.isInstalled(this, engineId)) {
                android.app.AlertDialog.Builder(this)
                    .setTitle("Modèle requis")
                    .setMessage("Le modèle ${TranscriptionEngines.engineDisplayName(engineId)} n’est pas encore téléchargé.")
                    .setNegativeButton("Annuler", null)
                    .setPositiveButton("Moteurs") { _, _ ->
                        TranscriptionUi.showEngineSettingsDialog(this) { if (page == "player") populate() }
                    }
                    .show()
                return
            }
            if (engineId == TranscriptionEngines.ENGINE_GEMINI && !CloudKeys.hasKey(this, CloudKeys.PROVIDER_GEMINI)) {
                android.app.AlertDialog.Builder(this)
                    .setTitle("Clé API Gemini requise")
                    .setMessage("Saisis ta clé API Gemini dans Moteurs, ou choisis un modèle Whisper local.")
                    .setNegativeButton("Annuler", null)
                    .setPositiveButton("Configurer") { _, _ ->
                        TranscriptionUi.showEngineSettingsDialog(this) { if (page == "player") populate() }
                    }
                    .show()
                return
            }
            if ((engineId == TranscriptionEngines.ENGINE_GROQ_TURBO || engineId == TranscriptionEngines.ENGINE_GROQ_V3) &&
                !CloudKeys.hasKey(this, CloudKeys.PROVIDER_GROQ)
            ) {
                android.app.AlertDialog.Builder(this)
                    .setTitle("Clé API Groq requise")
                    .setMessage("Saisis ta clé API Groq dans Moteurs, ou choisis un modèle Whisper local.")
                    .setNegativeButton("Annuler", null)
                    .setPositiveButton("Configurer") { _, _ ->
                        TranscriptionUi.showEngineSettingsDialog(this) { if (page == "player") populate() }
                    }
                    .show()
                return
            }
            if (TranscriptionEngines.isCloud(engineId)) {
                android.app.AlertDialog.Builder(this)
                    .setTitle("Confirmation d’envoi")
                    .setMessage("Cet audio va être découpé en blocs 16 kHz et envoyé à ${TranscriptionEngines.engineDisplayName(engineId)} avec ta clé API personnelle.")
                    .setNegativeButton("Annuler", null)
                    .setPositiveButton("Transcrire") { _, _ -> runInlineEngine(engineId, language) }
                    .show()
            } else {
                runInlineEngine(engineId, language)
            }
        }

        populate = {
            panel.removeAllViews()
            segRows.clear()
            statusTvRef = null
            progressBarRef = null
            val active = if (running) null else library.activeTranscript(file.key)
            if (running) {
                badge.text = "· en cours…"
                val st = text("Préparation…", 14f, true)
                val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 100
                    progress = 0
                }
                statusTvRef = st
                progressBarRef = bar
                panel.addView(st)
                panel.addView(bar, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8); bottomMargin = dp(10) })
                panel.addView(pillButton("Annuler") {
                    cancelInlineJob()
                    populate()
                })
            } else if (active == null) {
                badge.text = "· aucune"
                val savedEngine = prefs.getString("transcription_engine", TranscriptionEngines.ENGINE_WHISPER_BASE)
                    ?: TranscriptionEngines.ENGINE_WHISPER_BASE
                val savedLang = prefs.getString("transcription_lang", "fr") ?: "fr"
                panel.addView(text("Moteur : ${TranscriptionEngines.engineDisplayName(savedEngine)} ($savedLang)", 13f))
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(6), 0, 0)
                }
                row.addView(pillButton("Transcrire", primaryFill = true) { startInlineTranscription() }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(6) })
                row.addView(pillButton("Moteurs") {
                    TranscriptionUi.showEngineSettingsDialog(this) { if (page == "player") populate() }
                }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
                panel.addView(row)
            } else {
                badge.text = "· ${active.segments.size} passage(s)"
                panel.addView(text("${TranscriptionEngines.engineDisplayName(active.engine)} (${active.language})", 12f))
                val actionRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(4), 0, dp(6))
                }
                actionRow.addView(flatButton("Copier") {
                    val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("Transcription", active.fullText))
                    Toast.makeText(this, "Transcription copiée", Toast.LENGTH_SHORT).show()
                })
                actionRow.addView(flatButton("Résumer") {
                    flushNote()
                    TranscriptionUi.showSummaryDialog(this, file, active.fullText) { reloadInlineNote(file.key) }
                })
                actionRow.addView(Space(this), LinearLayout.LayoutParams(0, 1, 1f))
                actionRow.addView(flatButton("Retranscrire") { startInlineTranscription() })
                panel.addView(actionRow)

                active.segments.forEach { seg ->
                    val segRow = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(8), dp(6), dp(8), dp(6))
                        background = android.graphics.drawable.GradientDrawable().apply {
                            setColor(android.graphics.Color.TRANSPARENT)
                            cornerRadius = dp(8).toFloat()
                        }
                        setOnClickListener {
                            media.seekTo(seg.startMs.toInt().coerceIn(0, duration))
                            if (!media.isPlaying) media.start()
                        }
                        setOnLongClickListener {
                            openTranscription(file)
                            true
                        }
                    }
                    val ts = TranscriptionFormats.formatClock(seg.startMs) + if (seg.uncertain) " ⚠" else ""
                    segRow.addView(text(ts, 11f, true).apply {
                        setPadding(0, 0, 0, dp(2))
                        setTextColor(if (seg.uncertain) 0xffD9822B.toInt() else accent)
                    })
                    segRow.addView(text(seg.text, 14f).apply {
                        setPadding(0, 0, 0, 0)
                        setTextColor(colors[0])
                    })
                    panel.addView(segRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
                    segRows.add(seg to segRow)
                }
            }
        }

        val toggle = {
            expanded = !expanded
            syncExpand()
        }
        toggleBox.setOnClickListener { toggle() }
        chevron.setOnClickListener { toggle() }

        transcriptRefresh = { populate() }
        transcriptHighlighter = { posMs ->
            if (expanded && segRows.isNotEmpty()) {
                val pos = posMs.toLong()
                segRows.forEach { (seg, row) ->
                    val activeNow = pos in seg.startMs..seg.endMs
                    (row.background as? android.graphics.drawable.GradientDrawable)?.setColor(
                        if (activeNow) highlightBg else android.graphics.Color.TRANSPARENT
                    )
                }
            }
        }
        populate()
        syncExpand()
    }
    private var pendingExport: AudioStorage.Recording? = null
    @Deprecated("Document export result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 106 && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            val flags = (data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
                .let { if (it == 0) Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION else it }
            runCatching { contentResolver.takePersistableUriPermission(uri, flags) }
            prefs.edit().putString("durable_backup_tree", uri.toString()).apply()
            Thread {
                val restored = DurableMetadata.restoreFromTree(this, uri)
                if (!restored) DurableMetadata.writeSnapshotNow(this)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(
                            this,
                            if (restored) "Sauvegarde durable restaurée et synchronisée" else "Sauvegarde durable activée",
                            Toast.LENGTH_SHORT
                        ).show()
                        if (page == "audio_settings") showAudioSettings()
                    }
                }
            }.start()
            return
        }
        if (requestCode == 105) {
            val payload = pendingTranscriptExport
            pendingTranscriptExport = null
            if (resultCode == RESULT_OK && payload != null) {
                val uri = data?.data ?: return
                Thread {
                    val ok = runCatching {
                        requireNotNull(contentResolver.openOutputStream(uri)).bufferedWriter().use { it.write(payload.third) }
                    }.isSuccess
                    runOnUiThread {
                        Toast.makeText(this, if (ok) "Transcription exportée" else "Échec de l’export", Toast.LENGTH_SHORT).show()
                    }
                }.start()
            }
            return
        }
        if(requestCode in 103..104 && resultCode==RESULT_OK) {
            val uri=data?.data ?: return
            Thread {
                val result=runCatching {
                    if(requestCode==103) requireNotNull(contentResolver.openOutputStream(uri)).bufferedWriter().use { it.write(MetadataBackup.export(this)) }
                    else requireNotNull(contentResolver.openInputStream(uri)).bufferedReader().use { MetadataBackup.restore(this,it.readText()) }
                }
                runOnUiThread { Toast.makeText(this,if(result.isSuccess) "Métadonnées ${if(requestCode==103) "sauvegardées" else "restaurées"}" else "Erreur : ${result.exceptionOrNull()?.localizedMessage}",Toast.LENGTH_LONG).show() }
            }.start(); return
        }
        if(requestCode==102 && resultCode==RESULT_OK) {
            val uri=data?.data ?: return
            Thread { val result=runCatching { AudioStorage.importAudio(applicationContext,uri) }; runOnUiThread { if(!isFinishing && !isDestroyed) { Toast.makeText(this,if(result.isSuccess) "Audio importé" else "Import impossible : ${result.exceptionOrNull()?.localizedMessage}",Toast.LENGTH_LONG).show(); showFiles() } } }.start()
            return
        }
        if (requestCode == 101 && resultCode == RESULT_OK) {
            val src = pendingExport; val uri = data?.data
            if (src != null && uri != null) {
                try { contentResolver.openOutputStream(uri)?.use { out -> src.open(this).use { it.copyTo(out) } }; Toast.makeText(this, "Fichier exporté", Toast.LENGTH_SHORT).show() }
                catch (_: Exception) { Toast.makeText(this, "Échec de l'export", Toast.LENGTH_SHORT).show() }
            }
            pendingExport = null
        }
    }
}