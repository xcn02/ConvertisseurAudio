package fr.local.convertisseuraudio

import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Space
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.atomic.AtomicBoolean

internal object TranscriptionUi {
    fun showTranscriptionDialog(
        activity: MainActivity,
        file: AudioStorage.Recording,
        mediaProvider: () -> MediaPlayer?,
        onExport: (fileName: String, mime: String, content: String) -> Unit,
        onOpenEngineSettings: () -> Unit,
        onNotesUpdated: (() -> Unit)? = null,
        onTranscriptUpdated: (() -> Unit)? = null
    ) {
        val prefs = activity.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val dark = activity.resources.configuration.uiMode and 0x30 == 0x20
        val bg = if (dark) 0xff191919.toInt() else 0xffF8F9FB.toInt()
        val surface = if (dark) 0xff292929.toInt() else 0xffFFFFFF.toInt()
        val textPrimary = if (dark) 0xffE4E8EF.toInt() else 0xff263244.toInt()
        val textSecondary = if (dark) 0xffADB8C8.toInt() else 0xff596579.toInt()
        val accent = if (dark) 0xffA9BADA.toInt() else 0xff596B8D.toInt()
        val highlightBg = if (dark) 0x33A9BADA else 0x22596B8D

        fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()
        fun mkText(s: String, size: Float = 15f, bold: Boolean = false): TextView = TextView(activity).apply {
            text = s
            textSize = size
            setTextColor(if (bold) textPrimary else textSecondary)
            if (bold) setTypeface(null, 1)
        }
        fun mkBtn(label: String, action: () -> Unit): Button = Button(activity).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            minHeight = 0
            minimumHeight = dp(42)
            setTextColor(textPrimary)
            val shape = GradientDrawable().apply {
                setColor(if (dark) 0xff262626.toInt() else 0xffEAEFF5.toInt())
                cornerRadius = dp(24).toFloat()
            }
            background = android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(if (dark) 0x33FFFFFF else 0x22596B8D),
                shape,
                null
            )
            backgroundTintList = null
            stateListAnimator = null
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener { action() }
        }
        fun mkPrimary(label: String, action: () -> Unit): Button = Button(activity).apply {
            text = label
            isAllCaps = false
            textSize = 15f
            minHeight = 0
            minimumHeight = dp(44)
            setTypeface(null, 1)
            setTextColor(if (dark) 0xff182235.toInt() else -1)
            val shape = GradientDrawable().apply {
                setColor(accent)
                cornerRadius = dp(24).toFloat()
            }
            background = android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(0x33FFFFFF),
                shape,
                null
            )
            backgroundTintList = null
            stateListAnimator = null
            setPadding(dp(18), dp(10), dp(18), dp(10))
            setOnClickListener { action() }
        }

        val dialog = Dialog(activity, if (dark) R.style.AppThemeDark else R.style.AppTheme)
        if (prefs.getBoolean("secure_screen", false)) {
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }

        val frame = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
        }
        val header = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(6))
        }
        val backBtn = mkBtn("‹") { dialog.dismiss() }
        val titleCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), 0, dp(8), 0) }
        val titleTv = mkText("Transcription", 20f, true)
        val subTv = mkText(file.title, 12f)
        titleCol.addView(titleTv)
        titleCol.addView(subTv)
        val searchToggleBtn = mkBtn("Rechercher") {}
        val moreBtn = mkBtn("⋮") {}

        header.addView(backBtn, LinearLayout.LayoutParams(dp(48), dp(48)))
        header.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(searchToggleBtn, LinearLayout.LayoutParams(-2, dp(48)))
        header.addView(moreBtn, LinearLayout.LayoutParams(dp(48), dp(48)))
        frame.addView(header)

        val bodyScroll = ScrollView(activity).apply { isFillViewport = true }
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(20))
        }
        bodyScroll.addView(body)
        frame.addView(bodyScroll, LinearLayout.LayoutParams(-1, 0, 1f))

        dialog.setContentView(frame)
        dialog.window?.setLayout(-1, -1)

        val db = LibraryMeta(activity)
        val uiHandler = Handler(Looper.getMainLooper())
        var searchVisible = false
        var searchQuery = ""
        var forceNewMode = false
        var runningWorker: Thread? = null
        val cancelled = AtomicBoolean(false)
        var followTicker: Runnable? = null

        fun stopTicker() {
            followTicker?.let { uiHandler.removeCallbacks(it) }
            followTicker = null
        }

        dialog.setOnDismissListener {
            stopTicker()
            cancelled.set(true)
            runningWorker?.interrupt()
            db.close()
            onTranscriptUpdated?.invoke()
        }

        fun copyText(text: String) {
            val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Transcription", text))
            Toast.makeText(activity, "Transcription copiée", Toast.LENGTH_SHORT).show()
        }

        fun exportMenu(tv: TranscriptVersion) {
            val base = file.title.replace(Regex("[^\\p{L}\\p{N}_-]"), "_")
            AlertDialog.Builder(activity)
                .setTitle("Exporter la transcription")
                .setItems(arrayOf("Texte (.txt)", "Sous-titres (.srt)", "WebVTT (.vtt)")) { _, idx ->
                    when (idx) {
                        0 -> onExport("$base.txt", "text/plain", TranscriptionFormats.toTxt(tv))
                        1 -> onExport("$base.srt", "application/x-subrip", TranscriptionFormats.toSrt(tv.segments))
                        2 -> onExport("$base.vtt", "text/vtt", TranscriptionFormats.toVtt(tv.segments))
                    }
                }
                .setNegativeButton("Annuler", null)
                .show()
        }

        lateinit var render: () -> Unit

        fun startTranscription(engineId: String, language: String) {
            if (TranscriptionEngines.isCloud(engineId)) {
                val msg = "Cet audio va être découpé en blocs 16 kHz et envoyé à ${TranscriptionEngines.engineDisplayName(engineId)} avec ta clé API personnelle."
                AlertDialog.Builder(activity)
                    .setTitle("Confirmation d’envoi")
                    .setMessage(msg)
                    .setNegativeButton("Annuler", null)
                    .setPositiveButton("Transcrire") { _, _ ->
                        prefs.edit()
                            .putString("transcription_engine", engineId)
                            .putString("transcription_lang", language)
                            .apply()
                        forceNewMode = false
                        stopTicker()
                        cancelled.set(false)
                        body.removeAllViews()
                        val card = LinearLayout(activity).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(dp(18), dp(18), dp(18), dp(18))
                            background = GradientDrawable().apply { setColor(surface); cornerRadius = dp(18).toFloat() }
                        }
                        val statusTv = mkText("Préparation…", 15f, true)
                        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
                            max = 100
                            progress = 0
                        }
                        val cancelBtn = mkBtn("Annuler") {
                            cancelled.set(true)
                            runningWorker?.interrupt()
                            render()
                        }
                        card.addView(statusTv)
                        card.addView(Space(activity).apply { minimumHeight = dp(10) })
                        card.addView(bar, LinearLayout.LayoutParams(-1, -2))
                        card.addView(Space(activity).apply { minimumHeight = dp(12) })
                        card.addView(cancelBtn)
                        body.addView(card)

                        val app = activity.applicationContext
                        runningWorker = Thread({
                            val res = runCatching {
                                TranscriptionEngines.transcribe(
                                    app,
                                    file,
                                    engineId,
                                    language,
                                    { cancelled.get() || Thread.currentThread().isInterrupted },
                                    { pct, label ->
                                        uiHandler.post {
                                            if (dialog.isShowing) {
                                                bar.progress = pct.coerceIn(0, 100)
                                                statusTv.text = label
                                            }
                                        }
                                    }
                                )
                            }
                            uiHandler.post {
                                runningWorker = null
                                if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed) return@post
                                res.onSuccess { segs ->
                                    if (segs.isEmpty()) {
                                        AlertDialog.Builder(activity)
                                            .setTitle("Aucune parole détectée")
                                            .setMessage("Aucun passage n'a été reconnu. La transcription précédente (si présente) reste intacte.")
                                            .setPositiveButton("OK") { _, _ -> render() }
                                            .show()
                                    } else {
                                        db.addTranscript(file.key, engineId, language, segs)
                                        render()
                                    }
                                }.onFailure { err ->
                                    if (!cancelled.get()) {
                                        AlertDialog.Builder(activity)
                                            .setTitle("Transcription impossible")
                                            .setMessage(err.localizedMessage ?: "Erreur inconnue")
                                            .setPositiveButton("OK") { _, _ -> render() }
                                            .show()
                                    } else {
                                        render()
                                    }
                                }
                            }
                        }, "transcribe-worker").apply { start() }
                    }
                    .show()
                return
            }

            prefs.edit()
                .putString("transcription_engine", engineId)
                .putString("transcription_lang", language)
                .apply()
            forceNewMode = false
            stopTicker()
            cancelled.set(false)
            body.removeAllViews()
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(18), dp(18), dp(18))
                background = GradientDrawable().apply { setColor(surface); cornerRadius = dp(18).toFloat() }
            }
            val statusTv = mkText("Préparation…", 15f, true)
            val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = 0
            }
            val cancelBtn = mkBtn("Annuler") {
                cancelled.set(true)
                runningWorker?.interrupt()
                render()
            }
            card.addView(statusTv)
            card.addView(Space(activity).apply { minimumHeight = dp(10) })
            card.addView(bar, LinearLayout.LayoutParams(-1, -2))
            card.addView(Space(activity).apply { minimumHeight = dp(12) })
            card.addView(cancelBtn)
            body.addView(card)

            val app = activity.applicationContext
            runningWorker = Thread({
                val res = runCatching {
                    TranscriptionEngines.transcribe(
                        app,
                        file,
                        engineId,
                        language,
                        { cancelled.get() || Thread.currentThread().isInterrupted },
                        { pct, label ->
                            uiHandler.post {
                                if (dialog.isShowing) {
                                    bar.progress = pct.coerceIn(0, 100)
                                    statusTv.text = label
                                }
                            }
                        }
                    )
                }
                uiHandler.post {
                    runningWorker = null
                    if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed) return@post
                    res.onSuccess { segs ->
                        if (segs.isEmpty()) {
                            AlertDialog.Builder(activity)
                                .setTitle("Aucune parole détectée")
                                .setMessage("Aucun passage n'a été reconnu. La transcription précédente (si présente) reste intacte.")
                                .setPositiveButton("OK") { _, _ -> render() }
                                .show()
                        } else {
                            db.addTranscript(file.key, engineId, language, segs)
                            render()
                        }
                    }.onFailure { err ->
                        if (!cancelled.get()) {
                            AlertDialog.Builder(activity)
                                .setTitle("Transcription impossible")
                                .setMessage(err.localizedMessage ?: "Erreur inconnue")
                                .setPositiveButton("OK") { _, _ -> render() }
                                .show()
                        } else {
                            render()
                        }
                    }
                }
            }, "transcribe-worker").apply { start() }
        }

        fun showVersionsDialog() {
            val versions = db.listTranscripts(file.key)
            if (versions.isEmpty()) {
                Toast.makeText(activity, "Aucune version enregistrée", Toast.LENGTH_SHORT).show()
                return
            }
            val df = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
            val labels = versions.map { v ->
                val activeMark = if (v.isActive) "✓ " else ""
                val extra = if (v.label.isNotEmpty()) " · ${v.label}" else ""
                "$activeMark${TranscriptionEngines.engineDisplayName(v.engine)} (${v.language})$extra\n${df.format(Date(v.createdAt))} · ${v.segments.size} passages"
            }.toTypedArray()
            AlertDialog.Builder(activity)
                .setTitle("Historique des versions")
                .setItems(labels) { _, idx ->
                    db.setActiveTranscript(file.key, versions[idx].id)
                    forceNewMode = false
                    render()
                }
                .setNegativeButton("Fermer", null)
                .show()
        }

        render = {
            stopTicker()
            body.removeAllViews()
            val active = db.activeTranscript(file.key)
            val versionsCount = db.listTranscripts(file.key).size

            if (active == null || forceNewMode) {
                searchToggleBtn.visibility = View.GONE
                moreBtn.visibility = if (active != null) View.VISIBLE else View.GONE
                subTv.text = if (active == null) "${file.title} · Aucune transcription" else "${file.title} · Nouvelle transcription"

                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(18), dp(16), dp(18), dp(18))
                    background = GradientDrawable().apply { setColor(surface); cornerRadius = dp(18).toFloat() }
                }
                val engines = TranscriptionEngines.availableEngines(activity)
                val savedEngine = prefs.getString("transcription_engine", TranscriptionEngines.ENGINE_WHISPER_BASE)
                val engineSpinner = Spinner(activity).apply {
                    adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, engines.map { it.label })
                    setSelection(engines.indexOfFirst { it.id == savedEngine }.coerceAtLeast(0))
                }
                val langs = TranscriptionEngines.languages
                val savedLang = prefs.getString("transcription_lang", "fr")
                val langSpinner = Spinner(activity).apply {
                    adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, langs.map { it.second })
                    setSelection(langs.indexOfFirst { it.first == savedLang }.coerceAtLeast(0))
                }

                card.addView(mkText("Moteur de transcription", 14f, true))
                card.addView(engineSpinner)
                card.addView(Space(activity).apply { minimumHeight = dp(10) })
                card.addView(mkText("Langue parlée", 14f, true))
                card.addView(langSpinner)
                card.addView(Space(activity).apply { minimumHeight = dp(10) })
                card.addView(mkText("Les modèles Whisper locaux fonctionnent sans Internet après téléchargement. Gemini et Groq utilisent ta clé API personnelle.", 13f))
                card.addView(Space(activity).apply { minimumHeight = dp(14) })
                card.addView(mkPrimary("Transcrire") {
                    val chosenEngine = engines[engineSpinner.selectedItemPosition].id
                    val chosenLang = langs[langSpinner.selectedItemPosition].first
                    startTranscription(chosenEngine, chosenLang)
                })
                card.addView(Space(activity).apply { minimumHeight = dp(8) })
                card.addView(mkBtn("Réglages des moteurs") {
                    dialog.dismiss()
                    onOpenEngineSettings()
                })
                if (active != null) {
                    card.addView(Space(activity).apply { minimumHeight = dp(8) })
                    card.addView(mkBtn("Revenir à la transcription active") {
                        forceNewMode = false
                        render()
                    })
                }
                body.addView(card)

                moreBtn.setOnClickListener {
                    AlertDialog.Builder(activity)
                        .setItems(arrayOf("Versions ($versionsCount)", "Réglages des moteurs")) { _, i ->
                            if (i == 0) showVersionsDialog()
                            else {
                                dialog.dismiss()
                                onOpenEngineSettings()
                            }
                        }
                        .show()
                }
            } else {
                searchToggleBtn.visibility = View.VISIBLE
                moreBtn.visibility = View.VISIBLE
                val labelNote = if (active.label.isNotEmpty()) " · ${active.label}" else ""
                subTv.text = "${TranscriptionEngines.engineDisplayName(active.engine)} (${active.language})$labelNote"

                searchToggleBtn.setOnClickListener {
                    searchVisible = !searchVisible
                    if (!searchVisible) searchQuery = ""
                    render()
                }
                moreBtn.setOnClickListener {
                    AlertDialog.Builder(activity)
                        .setItems(
                            arrayOf(
                                "Résumer (points clés)",
                                "Retranscrire",
                                "Versions ($versionsCount)",
                                "Copier tout",
                                "Exporter TXT",
                                "Exporter SRT",
                                "Exporter VTT",
                                "Réglages des moteurs",
                                "Supprimer cette version"
                            )
                        ) { _, idx ->
                            when (idx) {
                                0 -> showSummaryDialog(activity, file, active.fullText, onNotesUpdated)
                                1 -> { forceNewMode = true; render() }
                                2 -> showVersionsDialog()
                                3 -> copyText(active.fullText)
                                4 -> {
                                    val base = file.title.replace(Regex("[^\\p{L}\\p{N}_-]"), "_")
                                    onExport("$base.txt", "text/plain", TranscriptionFormats.toTxt(active))
                                }
                                5 -> {
                                    val base = file.title.replace(Regex("[^\\p{L}\\p{N}_-]"), "_")
                                    onExport("$base.srt", "application/x-subrip", TranscriptionFormats.toSrt(active.segments))
                                }
                                6 -> {
                                    val base = file.title.replace(Regex("[^\\p{L}\\p{N}_-]"), "_")
                                    onExport("$base.vtt", "text/vtt", TranscriptionFormats.toVtt(active.segments))
                                }
                                7 -> { dialog.dismiss(); onOpenEngineSettings() }
                                8 -> {
                                    AlertDialog.Builder(activity)
                                        .setTitle("Supprimer cette transcription ?")
                                        .setNegativeButton("Annuler", null)
                                        .setPositiveButton("Supprimer") { _, _ ->
                                            db.deleteTranscript(active.id)
                                            render()
                                        }
                                        .show()
                                }
                            }
                        }
                        .show()
                }

                // Quick actions row (Mini playback + Copy + Summarize + Export)
                val barRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, 0, 0, dp(8))
                }
                val playBtn = mkBtn("▶") {
                    val m = mediaProvider() ?: return@mkBtn
                    if (m.isPlaying) m.pause() else m.start()
                }
                val clockTv = mkText("00:00", 13f).apply { setPadding(dp(8), 0, dp(8), 0) }
                val copyBtn = mkBtn("Copier") { copyText(active.fullText) }
                val sumBtn = mkBtn("Résumer") { showSummaryDialog(activity, file, active.fullText, onNotesUpdated) }
                val exportBtn = mkBtn("Exporter") { exportMenu(active) }
                barRow.addView(playBtn)
                barRow.addView(clockTv, LinearLayout.LayoutParams(0, -2, 1f))
                barRow.addView(copyBtn)
                barRow.addView(Space(activity).apply { minimumWidth = dp(6) })
                barRow.addView(sumBtn)
                barRow.addView(Space(activity).apply { minimumWidth = dp(6) })
                barRow.addView(exportBtn)
                body.addView(barRow)

                if (searchVisible) {
                    val searchEt = EditText(activity).apply {
                        hint = "Rechercher dans la transcription…"
                        setText(searchQuery)
                        setSingleLine(true)
                        setTextColor(textPrimary)
                        setHintTextColor(textSecondary)
                        setPadding(dp(14), dp(10), dp(14), dp(10))
                        background = GradientDrawable().apply { setColor(surface); cornerRadius = dp(12).toFloat() }
                    }
                    body.addView(searchEt, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
                    searchEt.addTextChangedListener(object : TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                        override fun afterTextChanged(s: Editable?) = Unit
                        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                            searchQuery = s?.toString().orEmpty()
                            // Update visibility of segment cards directly without losing focus
                            for (i in 0 until body.childCount) {
                                val child = body.getChildAt(i)
                                val seg = child.tag as? TranscriptSegment ?: continue
                                child.visibility = if (searchQuery.isBlank() || seg.text.contains(searchQuery, true)) View.VISIBLE else View.GONE
                            }
                        }
                    })
                }

                val segCards = mutableListOf<Pair<TranscriptSegment, LinearLayout>>()
                active.segments.forEachIndexed { segIndex, seg ->
                    val segCard = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(14), dp(10), dp(14), dp(10))
                        background = GradientDrawable().apply {
                            setColor(surface)
                            cornerRadius = dp(14).toFloat()
                        }
                        tag = seg
                        if (searchQuery.isNotBlank() && !seg.text.contains(searchQuery, true)) {
                            visibility = View.GONE
                        }
                    }
                    val metaText = TranscriptionFormats.formatClock(seg.startMs) +
                        if (seg.uncertain) "  ⚠ incertain" else ""
                    val tsTv = mkText(metaText, 12f, true).apply {
                        setTextColor(if (seg.uncertain) 0xffD9822B.toInt() else accent)
                    }
                    val txtTv = mkText(seg.text, 15f).apply {
                        setTextColor(textPrimary)
                        setPadding(0, dp(3), 0, 0)
                    }
                    segCard.addView(tsTv)
                    segCard.addView(txtTv)

                    segCard.setOnClickListener {
                        val m = mediaProvider()
                        if (m != null) {
                            m.seekTo(seg.startMs.toInt().coerceIn(0, m.duration.coerceAtLeast(0)))
                            if (!m.isPlaying) m.start()
                        }
                    }
                    segCard.setOnLongClickListener {
                        val input = EditText(activity).apply {
                            setText(seg.text)
                            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                            minLines = 3
                            setSelection(text.length)
                        }
                        AlertDialog.Builder(activity)
                            .setTitle("Corriger le passage (${TranscriptionFormats.formatClock(seg.startMs)})")
                            .setView(input)
                            .setNegativeButton("Annuler", null)
                            .setPositiveButton("Enregistrer") { _, _ ->
                                val corrected = input.text.toString().trim()
                                if (corrected.isNotEmpty() && corrected != seg.text) {
                                    val updated = active.segments.toMutableList()
                                    updated[segIndex] = seg.copy(text = corrected, uncertain = false)
                                    db.addTranscript(
                                        key = file.key,
                                        engine = active.engine,
                                        language = active.language,
                                        segments = updated,
                                        label = "Corrigée"
                                    )
                                    render()
                                }
                            }
                            .show()
                        true
                    }
                    body.addView(segCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
                    segCards.add(seg to segCard)
                }

                val ticker = object : Runnable {
                    override fun run() {
                        if (!dialog.isShowing) return
                        val m = mediaProvider()
                        if (m != null) {
                            val pos = runCatching { m.currentPosition.toLong() }.getOrDefault(0L)
                            val playing = runCatching { m.isPlaying }.getOrDefault(false)
                            playBtn.text = if (playing) "Ⅱ" else "▶"
                            clockTv.text = TranscriptionFormats.formatClock(pos)
                            segCards.forEach { (seg, card) ->
                                val activeNow = pos in seg.startMs..seg.endMs
                                (card.background as? GradientDrawable)?.setColor(if (activeNow) highlightBg else surface)
                            }
                        }
                        uiHandler.postDelayed(this, 140L)
                    }
                }
                followTicker = ticker
                uiHandler.post(ticker)
            }
        }

        render()
        dialog.show()
    }

    fun showSummaryDialog(
        activity: MainActivity,
        file: AudioStorage.Recording,
        transcriptText: String,
        onNotesUpdated: (() -> Unit)? = null
    ) {
        if (!TranscriptionEngines.hasSummaryKey(activity)) {
            AlertDialog.Builder(activity)
                .setTitle("Clé API requise")
                .setMessage("Pour résumer une transcription, saisis d’abord ta clé API Gemini ou Groq dans Réglages audio > Moteurs et clés API.")
                .setNegativeButton("Fermer", null)
                .setPositiveButton("Configurer") { _, _ -> showEngineSettingsDialog(activity) }
                .show()
            return
        }
        val provider = TranscriptionEngines.summaryProviderLabel(activity)
        AlertDialog.Builder(activity)
            .setTitle("Résumer la transcription")
            .setMessage("Le texte transcrit va être envoyé à $provider avec ta clé API personnelle pour extraire les points clés.")
            .setNegativeButton("Annuler", null)
            .setPositiveButton("Résumer") { _, _ ->
                @Suppress("DEPRECATION")
                val progress = android.app.ProgressDialog(activity).apply {
                    setMessage("Génération du résumé ($provider)…")
                    setCancelable(false)
                    show()
                }
                val app = activity.applicationContext
                Thread({
                    val res = runCatching { TranscriptionEngines.summarizeTranscript(app, transcriptText) }
                    Handler(Looper.getMainLooper()).post {
                        if (activity.isFinishing || activity.isDestroyed) return@post
                        runCatching { progress.dismiss() }
                        res.onSuccess { summary ->
                            val tv = TextView(activity).apply {
                                text = summary
                                textSize = 15f
                                setPadding(
                                    (20 * activity.resources.displayMetrics.density).toInt(),
                                    (14 * activity.resources.displayMetrics.density).toInt(),
                                    (20 * activity.resources.displayMetrics.density).toInt(),
                                    (8 * activity.resources.displayMetrics.density).toInt()
                                )
                                setTextIsSelectable(true)
                            }
                            val scroll = ScrollView(activity).apply { addView(tv) }
                            AlertDialog.Builder(activity)
                                .setTitle("Résumé · ${file.title}")
                                .setView(scroll)
                                .setNeutralButton("Copier") { _, _ ->
                                    val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(ClipData.newPlainText("Résumé", summary))
                                    Toast.makeText(activity, "Résumé copié", Toast.LENGTH_SHORT).show()
                                }
                                .setNegativeButton("Fermer", null)
                                .setPositiveButton("Ajouter aux notes") { _, _ ->
                                    LibraryMeta(app).use { db ->
                                        val existing = db.get(file.key).note.trim()
                                        val merged = if (existing.isEmpty()) summary else "$existing\n\n--- Résumé ---\n$summary"
                                        db.updateNote(file.key, merged)
                                    }
                                    onNotesUpdated?.invoke()
                                    Toast.makeText(activity, "Résumé ajouté aux notes", Toast.LENGTH_SHORT).show()
                                }
                                .show()
                        }.onFailure { err ->
                            AlertDialog.Builder(activity)
                                .setTitle("Résumé impossible")
                                .setMessage(err.localizedMessage ?: "Erreur inconnue")
                                .setPositiveButton("OK", null)
                                .show()
                        }
                    }
                }, "summarize-worker").start()
            }
            .show()
    }

    fun showEngineSettingsDialog(activity: MainActivity, onDismiss: (() -> Unit)? = null) {
        val prefs = activity.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val dark = activity.resources.configuration.uiMode and 0x30 == 0x20
        val bg = if (dark) 0xff191919.toInt() else 0xffF8F9FB.toInt()
        val surface = if (dark) 0xff292929.toInt() else 0xffFFFFFF.toInt()
        val textPrimary = if (dark) 0xffE4E8EF.toInt() else 0xff263244.toInt()
        val textSecondary = if (dark) 0xffADB8C8.toInt() else 0xff596579.toInt()
        val accent = if (dark) 0xffA9BADA.toInt() else 0xff596B8D.toInt()

        fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()
        fun mkText(s: String, size: Float = 15f, bold: Boolean = false): TextView = TextView(activity).apply {
            text = s
            textSize = size
            setTextColor(if (bold) textPrimary else textSecondary)
            if (bold) setTypeface(null, 1)
        }
        fun mkBtn(label: String, action: () -> Unit): Button = Button(activity).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            minHeight = 0
            minimumHeight = dp(42)
            setTextColor(textPrimary)
            val shape = GradientDrawable().apply {
                setColor(if (dark) 0xff262626.toInt() else 0xffEAEFF5.toInt())
                cornerRadius = dp(24).toFloat()
            }
            background = android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(if (dark) 0x33FFFFFF else 0x22596B8D),
                shape,
                null
            )
            backgroundTintList = null
            stateListAnimator = null
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener { action() }
        }
        fun mkCard(): LinearLayout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply { setColor(surface); cornerRadius = dp(18).toFloat() }
        }

        val dialog = Dialog(activity, if (dark) R.style.AppThemeDark else R.style.AppTheme)
        if (prefs.getBoolean("secure_screen", false)) {
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }

        val frame = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
        }
        val header = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(6))
        }
        header.addView(mkBtn("‹") { dialog.dismiss() }, LinearLayout.LayoutParams(dp(48), dp(48)))
        header.addView(mkText("Moteurs de transcription", 20f, true), LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
        frame.addView(header)

        val scroll = ScrollView(activity).apply { isFillViewport = true }
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(24))
        }
        scroll.addView(body)
        frame.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        dialog.setContentView(frame)
        dialog.window?.setLayout(-1, -1)

        val uiHandler = Handler(Looper.getMainLooper())
        val activeDownloadCancel = AtomicBoolean(false)

        dialog.setOnDismissListener {
            activeDownloadCancel.set(true)
            onDismiss?.invoke()
        }

        lateinit var renderSettings: () -> Unit

        renderSettings = {
            body.removeAllViews()

            // Default engine & language
            val defCard = mkCard()
            defCard.addView(mkText("Moteur et langue par défaut", 16f, true))
            val engines = TranscriptionEngines.availableEngines(activity)
            val savedEngine = prefs.getString("transcription_engine", TranscriptionEngines.ENGINE_WHISPER_BASE)
            val engSpinner = Spinner(activity).apply {
                adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, engines.map { it.label })
                setSelection(engines.indexOfFirst { it.id == savedEngine }.coerceAtLeast(0))
                onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onNothingSelected(p: AdapterView<*>?) = Unit
                    override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                        prefs.edit().putString("transcription_engine", engines[pos].id).apply()
                    }
                }
            }
            val langs = TranscriptionEngines.languages
            val savedLang = prefs.getString("transcription_lang", "fr")
            val langSpinner = Spinner(activity).apply {
                adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, langs.map { it.second })
                setSelection(langs.indexOfFirst { it.first == savedLang }.coerceAtLeast(0))
                onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onNothingSelected(p: AdapterView<*>?) = Unit
                    override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                        prefs.edit().putString("transcription_lang", langs[pos].first).apply()
                    }
                }
            }
            defCard.addView(engSpinner)
            defCard.addView(langSpinner)
            body.addView(defCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

            // Local Whisper section
            val whisperCard = mkCard()
            whisperCard.addView(mkText("Whisper local (hors-ligne · ARM64)", 16f, true))
            whisperCard.addView(mkText("Modèles Q5_1 téléchargés depuis Hugging Face. Aucun audio envoyé sur Internet.", 13f))
            whisperCard.addView(Space(activity).apply { minimumHeight = dp(8) })

            WhisperModels.specs.forEach { spec ->
                val installed = WhisperModels.isInstalled(activity, spec.id)
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(0, dp(8), 0, dp(8))
                }
                val topRow = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
                val infoCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                infoCol.addView(mkText(spec.label, 15f, true))
                infoCol.addView(mkText("${spec.sizeText} · ${if (installed) "Installé" else "Non téléchargé"}", 12f))
                topRow.addView(infoCol, LinearLayout.LayoutParams(0, -2, 1f))

                if (installed) {
                    topRow.addView(mkBtn("Supprimer") {
                        WhisperModels.delete(activity, spec.id)
                        renderSettings()
                    })
                } else {
                    val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
                        max = 100
                        visibility = View.GONE
                    }
                    lateinit var dlBtn: Button
                    dlBtn = mkBtn("Télécharger") {
                        dlBtn.isEnabled = false
                        progressBar.visibility = View.VISIBLE
                        activeDownloadCancel.set(false)
                        val app = activity.applicationContext
                        Thread({
                            val res = runCatching {
                                WhisperModels.download(app, spec.id, { activeDownloadCancel.get() }) { pct ->
                                    uiHandler.post { if (dialog.isShowing) progressBar.progress = pct }
                                }
                            }
                            uiHandler.post {
                                if (!dialog.isShowing) return@post
                                res.onSuccess {
                                    prefs.edit().putString("transcription_engine", spec.id).apply()
                                    Toast.makeText(activity, "${spec.label} prêt", Toast.LENGTH_SHORT).show()
                                    renderSettings()
                                }.onFailure { err ->
                                    dlBtn.isEnabled = true
                                    progressBar.visibility = View.GONE
                                    Toast.makeText(activity, err.localizedMessage ?: "Échec du téléchargement", Toast.LENGTH_LONG).show()
                                }
                            }
                        }, "whisper-dl").start()
                    }
                    topRow.addView(dlBtn)
                    row.addView(topRow)
                    row.addView(progressBar)
                }
                if (installed) row.addView(topRow)
                whisperCard.addView(row)
            }
            body.addView(whisperCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

            // Gemini personal API key section
            val geminiCard = mkCard()
            geminiCard.addView(mkText("Gemini (clé API personnelle)", 16f, true))
            geminiCard.addView(mkText("Clé chiffrée localement via Android Keystore, exclue des sauvegardes JSON.", 13f))
            geminiCard.addView(mkText("Clé actuelle : ${CloudKeys.masked(activity, CloudKeys.PROVIDER_GEMINI)}", 13f).apply { setTextColor(accent) })

            val geminiModels = TranscriptionEngines.geminiModels
            val currentGemModel = prefs.getString("gemini_model", geminiModels.first()) ?: geminiModels.first()
            val gemModelSpinner = Spinner(activity).apply {
                adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, geminiModels)
                setSelection(geminiModels.indexOf(currentGemModel).coerceAtLeast(0))
                onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onNothingSelected(p: AdapterView<*>?) = Unit
                    override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                        prefs.edit().putString("gemini_model", geminiModels[pos]).apply()
                    }
                }
            }
            geminiCard.addView(gemModelSpinner)

            val gemKeyInput = EditText(activity).apply {
                hint = "Saisir une nouvelle clé API Gemini"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setSingleLine(true)
            }
            geminiCard.addView(gemKeyInput)
            val gemBtns = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            gemBtns.addView(mkBtn("Enregistrer") {
                val raw = gemKeyInput.text.toString().trim()
                if (raw.isEmpty()) {
                    Toast.makeText(activity, "Saisis une clé d'abord", Toast.LENGTH_SHORT).show()
                } else {
                    CloudKeys.save(activity, CloudKeys.PROVIDER_GEMINI, raw)
                    gemKeyInput.text.clear()
                    Toast.makeText(activity, "Clé Gemini chiffrée et mémorisée", Toast.LENGTH_SHORT).show()
                    renderSettings()
                }
            })
            gemBtns.addView(Space(activity).apply { minimumWidth = dp(8) })
            gemBtns.addView(mkBtn("Tester") {
                val candidate = gemKeyInput.text.toString().trim().ifEmpty { CloudKeys.get(activity, CloudKeys.PROVIDER_GEMINI) }
                val model = geminiModels[gemModelSpinner.selectedItemPosition]
                Thread({
                    val r = runCatching { TranscriptionEngines.testGeminiKey(candidate, model) }
                    uiHandler.post {
                        Toast.makeText(activity, r.getOrElse { it.localizedMessage ?: "Échec du test" }, Toast.LENGTH_LONG).show()
                    }
                }, "test-gemini").start()
            })
            gemBtns.addView(Space(activity).apply { minimumWidth = dp(8) })
            gemBtns.addView(mkBtn("Effacer") {
                CloudKeys.save(activity, CloudKeys.PROVIDER_GEMINI, "")
                renderSettings()
            })
            geminiCard.addView(gemBtns)
            body.addView(geminiCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

            // Groq personal API key section
            val groqCard = mkCard()
            groqCard.addView(mkText("Groq Whisper (clé API personnelle)", 16f, true))
            val (hSec, dSec) = TranscriptionEngines.groqUsageSummary(activity)
            groqCard.addView(mkText("Plafond local conservateur : ${hSec / 60} / 120 min (1 h) · ${dSec / 60} / 480 min (24 h).", 13f))
            groqCard.addView(mkText("Clé actuelle : ${CloudKeys.masked(activity, CloudKeys.PROVIDER_GROQ)}", 13f).apply { setTextColor(accent) })

            val groqKeyInput = EditText(activity).apply {
                hint = "Saisir une nouvelle clé API Groq"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setSingleLine(true)
            }
            groqCard.addView(groqKeyInput)
            val groqBtns = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            groqBtns.addView(mkBtn("Enregistrer") {
                val raw = groqKeyInput.text.toString().trim()
                if (raw.isEmpty()) {
                    Toast.makeText(activity, "Saisis une clé d'abord", Toast.LENGTH_SHORT).show()
                } else {
                    CloudKeys.save(activity, CloudKeys.PROVIDER_GROQ, raw)
                    groqKeyInput.text.clear()
                    Toast.makeText(activity, "Clé Groq chiffrée et mémorisée", Toast.LENGTH_SHORT).show()
                    renderSettings()
                }
            })
            groqBtns.addView(Space(activity).apply { minimumWidth = dp(8) })
            groqBtns.addView(mkBtn("Tester") {
                val candidate = groqKeyInput.text.toString().trim().ifEmpty { CloudKeys.get(activity, CloudKeys.PROVIDER_GROQ) }
                Thread({
                    val r = runCatching { TranscriptionEngines.testGroqKey(candidate) }
                    uiHandler.post {
                        Toast.makeText(activity, r.getOrElse { it.localizedMessage ?: "Échec du test" }, Toast.LENGTH_LONG).show()
                    }
                }, "test-groq").start()
            })
            groqBtns.addView(Space(activity).apply { minimumWidth = dp(8) })
            groqBtns.addView(mkBtn("Effacer") {
                CloudKeys.save(activity, CloudKeys.PROVIDER_GROQ, "")
                renderSettings()
            })
            groqCard.addView(groqBtns)
            body.addView(groqCard)
        }

        renderSettings()
        dialog.show()
    }
}
