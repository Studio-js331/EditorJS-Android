package com.studiojs.editorjs

import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.widget.*
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.effect.Presentation
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.ui.PlayerView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

enum class ClipType { VIDEO, PHOTO, MUSIC }

data class Clip(
    var uri: String, var name: String, var type: ClipType,
    var durationMs: Long, var trimStartMs: Long = 0, var trimEndMs: Long = -1,
    var volumePercent: Int = 100
) {
    fun effectiveMs(): Long = if (type == ClipType.PHOTO) durationMs
        else ((if (trimEndMs > 0) trimEndMs else durationMs) - trimStartMs).coerceAtLeast(100)
    fun toJson() = JSONObject().apply {
        put("uri", uri); put("name", name); put("type", type.name)
        put("durationMs", durationMs); put("trimStartMs", trimStartMs)
        put("trimEndMs", trimEndMs); put("volumePercent", volumePercent)
    }
    companion object {
        fun fromJson(o: JSONObject) = Clip(
            o.getString("uri"), o.getString("name"),
            ClipType.valueOf(o.getString("type")), o.getLong("durationMs"),
            o.optLong("trimStartMs", 0), o.optLong("trimEndMs", -1),
            o.optInt("volumePercent", 100)
        )
    }
}

class VolumeProcessor(private val gain: Float) : BaseAudioProcessor() {
    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        return if (inputAudioFormat.encoding == android.media.AudioFormat.ENCODING_PCM_16BIT)
            inputAudioFormat else AudioProcessor.AudioFormat.NOT_SET
    }
    override fun queueInput(inputBuffer: ByteBuffer) {
        // Contrato do Media3: queueInput precisa CONSUMIR o buffer de
        // entrada (avancar a posicao ate o limite). Ler uma copia sem
        // consumir fazia a exportacao travar/fechar o programa.
        val remaining = inputBuffer.remaining()
        val out = replaceOutputBuffer(remaining)
        out.order(ByteOrder.nativeOrder())
        inputBuffer.order(ByteOrder.nativeOrder())
        while (inputBuffer.remaining() >= 2) {
            val s = (inputBuffer.short * gain).toInt().coerceIn(-32768, 32767)
            out.putShort(s.toShort())
        }
        if (inputBuffer.hasRemaining()) out.put(inputBuffer.get())
        out.flip()
    }
}

class MainActivity : Activity() {
    private val clips = mutableListOf<Clip>()
    private var selected = -1
    private var selStartMs: Long = -1
    private var selEndMs: Long = -1
    private val proportions = listOf(
        "16:9 YouTube" to 16f / 9f, "9:16 Shorts e Reels" to 9f / 16f,
        "1:1 Quadrado" to 1f, "4:5 Retrato" to 4f / 5f, "Original" to 0f
    )
    private var proportionIndex = 0
    private val undoStack = ArrayDeque<String>()

    private lateinit var player: ExoPlayer
    private lateinit var playerView: PlayerView
    private lateinit var photoView: ImageView
    private var photoBitmap: Bitmap? = null
    private lateinit var slider: SeekBar
    private lateinit var positionText: TextView
    private lateinit var selectionText: TextView
    private lateinit var statusText: TextView
    private lateinit var clipList: ListView
    private lateinit var adapter: ArrayAdapter<String>
    private lateinit var timeField: EditText
    private lateinit var playButton: Button
    private lateinit var proportionButton: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var exportButton: Button
    private val handler = Handler(Looper.getMainLooper())
    private var userSeeking = false
    private var transformer: Transformer? = null
    private var exporting = false
    private var lastSpokenPercent = -1

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun fmt(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60)
    }
    private fun fmtSpoken(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        val m = s / 60; val r = s % 60
        return when {
            m == 0L -> "$r segundos"
            r == 0L -> if (m == 1L) "1 minuto" else "$m minutos"
            else -> "${if (m == 1L) "1 minuto" else "$m minutos"} e $r segundos"
        }
    }
    private fun parseTime(text: String): Long? {
        val t = text.trim().replace(',', '.')
        if (t.isEmpty()) return null
        return try {
            if (t.contains(':')) {
                val parts = t.split(':')
                var total = 0.0
                for (p in parts) total = total * 60 + p.toDouble()
                (total * 1000).toLong()
            } else (t.toDouble() * 1000).toLong()
        } catch (e: Exception) { null }
    }

    private fun announce(msg: String) {
        statusText.text = msg
        statusText.announceForAccessibility(msg)
    }
    // Uma voz só: o leitor de tela. Sem mecanismo de voz interno
    // (o TTS próprio falava junto com o TalkBack, voz dobrada e
    // ininterrupta). Avisos só nas ações do usuário.
    private fun say(msg: String) { announce(msg) }

    // TalkBack ligado (exploração por toque). Com ele, durante a
    // reprodução NADA na tela muda sozinho: deslizante, texto de
    // posição e rótulos ficam congelados, porque o TalkBack anuncia
    // cada mudança de valor/texto do item focado (tagarelice).
    // A tela só sincroniza nas ações do usuário e ao pausar/terminar.
    private fun talkBackOn(): Boolean {
        val am = getSystemService(ACCESSIBILITY_SERVICE) as? AccessibilityManager
        return am != null && am.isEnabled && am.isTouchExplorationEnabled
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installCrashGuard()
        super.onCreate(savedInstanceState)
        // Buffers pequenos na prévia: o padrão do ExoPlayer guarda
        // dezenas de MB e estourava a memória (256 MB) do aparelho.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(5_000, 15_000, 1_000, 2_000)
            .setTargetBufferBytes(12 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        player = ExoPlayer.Builder(this).setLoadControl(loadControl).build()
        // Ao pausar ou terminar, sincroniza a tela uma única vez,
        // sem anunciar nada (quem fala é só a ação do usuário).
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!isPlaying) updatePositionUi(force = true)
            }
        })
        buildUi()
        restoreProject()
        refreshList()
        handler.post(ticker)
        val lastError = try {
            val f = File(filesDir, "ultimo-erro.txt")
            if (f.exists()) { val t = f.readText(); f.delete(); t } else null
        } catch (e: Exception) { null }
        if (lastError != null) {
            AlertDialog.Builder(this)
                .setTitle("Da última vez houve um erro")
                .setMessage(lastError)
                .setPositiveButton("Copiar erro") { _, _ ->
                    val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("erro", lastError))
                    say("Erro copiado. Cole na conversa para enviar.")
                }
                .setNegativeButton("Fechar", null).show()
        } else if (clips.isEmpty()) announce("Bem-vindo ao Editor de Vídeo Studio JS. Toque em Importar para começar.")
    }

    private val ticker = object : Runnable {
        override fun run() {
            updatePositionUi()
            handler.postDelayed(this, 250)
        }
    }

    private fun bigButton(label: String, desc: String, action: () -> Unit): Button {
        return Button(this).apply {
            text = label; contentDescription = desc
            minHeight = dp(56); textSize = 16f
            setOnClickListener { action() }
        }
    }
    private fun row(vararg views: View): LinearLayout {
        val l = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (v in views) l.addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return l
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(12), dp(12), dp(12)) }
        val scroll = ScrollView(this).apply { addView(root) }

        root.addView(TextView(this).apply {
            text = "Editor de Vídeo Studio JS"; textSize = 22f
            contentDescription = "Editor de Vídeo Studio JS"
        })

        val frame = FrameLayout(this).apply { setBackgroundColor(0xFF000000.toInt()) }
        playerView = PlayerView(this).apply { useController = false; player = this@MainActivity.player }
        photoView = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; visibility = View.GONE }
        frame.addView(playerView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(220)))
        frame.addView(photoView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(220)))
        root.addView(frame)

        positionText = TextView(this).apply {
            text = "Posição: 0:00 de 0:00"; textSize = 18f
        }
        root.addView(positionText)

        slider = SeekBar(this).apply {
            contentDescription = "Posição no vídeo. Deslize ou use as setas do TalkBack para navegar."
            max = 1000
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                    // Com TalkBack, nada muda durante o ajuste: o texto
                    // de posição só sincroniza ao soltar (onStopTrackingTouch).
                    if (fromUser && !talkBackOn()) {
                        val clip = currentClip() ?: return
                        val pos = clip.effectiveMs() * progress / 1000
                        positionText.text = "Posição: ${fmt(pos)} de ${fmt(clip.effectiveMs())}"
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar) { userSeeking = true }
                override fun onStopTrackingTouch(sb: SeekBar) {
                    userSeeking = false
                    val clip = currentClip() ?: return
                    seekToMs(clip.effectiveMs() * sb.progress / 1000)
                    say("Posição ${fmtSpoken(currentPosMs())}")
                }
            })
        }
        root.addView(slider)

        // Rótulo fixo: trocar o texto Tocar/Pausar faz o TalkBack
        // anunciar a mudança. O estado é falado só no toque dele.
        playButton = bigButton("Tocar ou pausar", "Tocar ou pausar") { togglePlay() }
        // Botões grandes de 30 segundos em destaque (fluxo do Juliano:
        // jogar o deslizante perto do fim, voltar 30s, marcar o início).
        val back30 = bigButton("Voltar 30s", "Voltar 30 segundos") { seekBy(-30000) }
            .apply { textSize = 20f; minHeight = dp(72) }
        val fwd30 = bigButton("Avançar 30s", "Avançar 30 segundos") { seekBy(30000) }
            .apply { textSize = 20f; minHeight = dp(72) }
        playButton.textSize = 20f; playButton.minHeight = dp(72)
        root.addView(row(back30, playButton, fwd30))
        root.addView(row(
            bigButton("Início", "Ir para o começo") { seekToMs(0); say("Começo") },
            bigButton("-5s", "Retroceder 5 segundos") { seekBy(-5000) },
            bigButton("+5s", "Avançar 5 segundos") { seekBy(5000) },
            bigButton("Fim", "Ir para o final") {
                currentClip()?.let { seekToMs(it.effectiveMs()); say("Final, ${fmtSpoken(it.effectiveMs())}") }
            }
        ))

        val timeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        timeField = EditText(this).apply {
            hint = "01:00"; contentDescription = "Tempo exato, minutos dois pontos segundos. Exemplo: 01:00 para um minuto."
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            textSize = 18f
        }
        timeRow.addView(timeField, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        timeRow.addView(bigButton("Ir para este tempo", "Ir para o tempo digitado") { goToTypedTime() })
        root.addView(timeRow)

        selectionText = TextView(this).apply {
            text = "Nenhuma seleção marcada"; textSize = 16f
        }
        root.addView(selectionText)

        root.addView(row(
            bigButton("Marcar início", "Marcar início da seleção") { markStart() },
            bigButton("Marcar fim", "Marcar fim da seleção") { markEnd() },
            bigButton("Selecionar tudo", "Selecionar o arquivo todo") { selectAll() }
        ))
        root.addView(row(
            bigButton("Dividir aqui", "Dividir o trecho na posição atual") { divide() },
            bigButton("Cortar", "Cortar ficando só com a seleção") { cut() },
            bigButton("Desfazer", "Desfazer a última edição") { undo() }
        ))

        proportionButton = bigButton("Proporção: ${proportions[0].first}", "Mudar a proporção do vídeo final") { cycleProportion() }
        root.addView(proportionButton)

        root.addView(TextView(this).apply { text = "Trechos do projeto"; textSize = 18f })
        adapter = ArrayAdapter(this, android.R.layout.simple_list_item_activated_1, mutableListOf())
        clipList = ListView(this).apply {
            adapter = this@MainActivity.adapter
            choiceMode = ListView.CHOICE_MODE_SINGLE
            contentDescription = "Lista de trechos do projeto"
            setOnItemClickListener { _, _, pos, _ -> selectClip(pos, announceIt = true) }
            setOnItemLongClickListener { _, _, pos, _ -> confirmRemoveClip(pos); true }
        }
        root.addView(clipList, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(240)))

        root.addView(row(
            bigButton("Duplicar", "Duplicar o trecho selecionado") { duplicate() },
            bigButton("Subir", "Mover o trecho para cima") { move(-1) },
            bigButton("Descer", "Mover o trecho para baixo") { move(1) }
        ))
        root.addView(row(
            bigButton("Duração da foto", "Editar a duração da foto selecionada") { editPhotoDuration() },
            bigButton("Volume", "Ajustar o volume do trecho selecionado, vídeo ou música") { volumeDialog() }
        ))

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; visibility = View.GONE
            contentDescription = "Andamento da exportação"
        }
        root.addView(progressBar)

        exportButton = bigButton("Exportar vídeo", "Exportar o vídeo final") { exportDialog() }
        root.addView(row(
            bigButton("Importar", "Importar vídeo, foto ou música") { importFiles() },
            exportButton,
            bigButton("Ajuda", "Ajuda e atalhos") { showHelp() }
        ))

        statusText = TextView(this).apply {
            text = ""; textSize = 16f
        }
        root.addView(statusText)
        setContentView(scroll)
    }

    private fun currentClip(): Clip? = clips.getOrNull(selected)
    private fun currentPosMs(): Long {
        val clip = currentClip() ?: return 0
        if (clip.type == ClipType.PHOTO) return slider.progress * clip.effectiveMs() / 1000
        return (player.currentPosition - clip.trimStartMs).coerceIn(0, clip.effectiveMs())
    }
    // force=true: sincroniza mesmo tocando (ações do usuário, pausa,
    // fim da reprodução, troca de trecho). Sem force (ticker), com
    // TalkBack ligado e vídeo tocando, congela tudo: nenhum valor
    // nem texto muda, então o leitor de tela não tem o que anunciar.
    private fun updatePositionUi(force: Boolean = false) {
        val clip = currentClip() ?: return
        if (!force && player.isPlaying && talkBackOn()) return
        if (!userSeeking) {
            val pos = currentPosMs()
            val p = if (clip.effectiveMs() > 0) (pos * 1000 / clip.effectiveMs()).toInt() else 0
            if (slider.progress != p) slider.progress = p
            val txt = "Posição: ${fmt(pos)} de ${fmt(clip.effectiveMs())}"
            if (positionText.text != txt) positionText.text = txt
        }
    }

    private fun selectClip(pos: Int, announceIt: Boolean) {
        if (pos !in clips.indices) return
        selected = pos
        clipList.setItemChecked(pos, true)
        selStartMs = -1; selEndMs = -1; updateSelectionText()
        val clip = clips[pos]
        player.stop(); player.clearMediaItems()
        if (clip.type == ClipType.PHOTO) {
            playerView.visibility = View.GONE; photoView.visibility = View.VISIBLE
            loadPhoto(clip)
            slider.progress = 0
        } else {
            photoView.visibility = View.GONE; playerView.visibility = View.VISIBLE
            clearPhotoBitmap()
            val item = MediaItem.Builder().setUri(Uri.parse(clip.uri))
                .setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(clip.trimStartMs)
                        .apply { if (clip.trimEndMs > 0) setEndPositionMs(clip.trimEndMs) }
                        .build()
                ).build()
            player.setMediaItem(item); player.prepare()
        }
        player.volume = (clip.volumePercent / 100f).coerceIn(0f, 1f)
        updatePositionUi(force = true)
        if (announceIt) say(describeClip(pos))
    }
    private fun clearPhotoBitmap() {
        photoView.setImageBitmap(null)
        photoBitmap?.recycle()
        photoBitmap = null
    }
    private fun loadPhoto(clip: Clip) {
        // Foto de câmera em tamanho cheio pode passar de 100 MB na
        // memória. Decodifica reduzida para o tamanho da prévia.
        Thread {
            try {
                val uri = Uri.parse(clip.uri)
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= 1280 || bounds.outHeight / (sample * 2) >= 1280) sample *= 2
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                val bmp = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
                runOnUiThread {
                    clearPhotoBitmap()
                    photoBitmap = bmp
                    photoView.setImageBitmap(bmp)
                }
            } catch (e: Exception) { } catch (e: OutOfMemoryError) { }
        }.start()
    }
    private fun describeClip(i: Int): String {
        val c = clips[i]
        val tipo = when (c.type) { ClipType.VIDEO -> "vídeo"; ClipType.PHOTO -> "foto"; ClipType.MUSIC -> "música" }
        var s = "Trecho ${i + 1} de ${clips.size}: ${c.name}, $tipo, ${fmtSpoken(c.effectiveMs())}"
        if (c.type != ClipType.PHOTO) s += ", volume ${c.volumePercent} por cento"
        return s
    }
    private fun refreshList() {
        adapter.clear()
        clips.forEachIndexed { i, _ -> adapter.add(describeClip(i)) }
        adapter.notifyDataSetChanged()
        if (selected in clips.indices) clipList.setItemChecked(selected, true)
    }

    private fun togglePlay() {
        val clip = currentClip() ?: run { say("Importe um arquivo primeiro"); return }
        if (clip.type == ClipType.PHOTO) { say("Foto de ${fmtSpoken(clip.effectiveMs())}"); return }
        if (player.isPlaying) { player.pause(); say("Pausado em ${fmtSpoken(currentPosMs())}") }
        else { player.play(); say("Tocando") }
    }
    private fun seekToMs(pos: Long) {
        val clip = currentClip() ?: return
        val p = pos.coerceIn(0, clip.effectiveMs())
        if (clip.type == ClipType.PHOTO)
            slider.progress = if (clip.effectiveMs() > 0) (p * 1000 / clip.effectiveMs()).toInt() else 0
        else player.seekTo(clip.trimStartMs + p)
        updatePositionUi(force = true)
    }
    private fun seekBy(delta: Long) {
        seekToMs(currentPosMs() + delta)
        say(fmtSpoken(currentPosMs()))
    }
    private fun goToTypedTime() {
        val ms = parseTime(timeField.text.toString())
        if (ms == null) { say("Tempo inválido. Digite como 01:00"); return }
        seekToMs(ms); say("Posição ${fmtSpoken(currentPosMs())}")
    }
    private fun updateSelectionText() {
        selectionText.text = when {
            selStartMs >= 0 && selEndMs >= 0 -> "Seleção de ${fmt(selStartMs)} a ${fmt(selEndMs)}"
            selStartMs >= 0 -> "Início marcado em ${fmt(selStartMs)}. Marque o fim."
            selEndMs >= 0 -> "Fim marcado em ${fmt(selEndMs)}. Marque o início."
            else -> "Nenhuma seleção marcada"
        }
    }
    private fun markStart() { selStartMs = currentPosMs(); updateSelectionText(); say("Início marcado em ${fmtSpoken(selStartMs)}") }
    private fun markEnd() { selEndMs = currentPosMs(); updateSelectionText(); say("Fim marcado em ${fmtSpoken(selEndMs)}") }
    private fun selectAll() {
        val clip = currentClip() ?: return
        selStartMs = 0; selEndMs = clip.effectiveMs(); updateSelectionText()
        say("Arquivo todo selecionado, ${fmtSpoken(clip.effectiveMs())}")
    }
    private fun pushUndo() {
        undoStack.addLast(serializeProject())
        while (undoStack.size > 30) undoStack.removeFirst()
    }
    private fun divide() {
        val clip = currentClip() ?: return
        if (clip.type == ClipType.PHOTO) { say("Foto não divide. Ajuste a duração dela."); return }
        val pos = currentPosMs()
        if (pos <= 100 || pos >= clip.effectiveMs() - 100) { say("Posicione no meio do trecho para dividir"); return }
        pushUndo()
        val absPos = clip.trimStartMs + pos
        val second = clip.copy(name = clip.name + " (parte 2)", trimStartMs = absPos)
        clip.trimEndMs = absPos
        clip.name = clip.name.removeSuffix(" (parte 2)") + " (parte 1)"
        clips.add(selected + 1, second)
        afterEdit("Dividido em ${fmtSpoken(pos)}. Agora são ${clips.size} trechos.")
    }
    private fun cut() {
        val clip = currentClip() ?: return
        if (clip.type == ClipType.PHOTO) { say("Foto não corta. Ajuste a duração dela."); return }
        var start = if (selStartMs >= 0) selStartMs else 0
        var end = if (selEndMs >= 0) selEndMs else currentPosMs()
        if (end <= start) { val t = start; start = end; end = t }
        if (end - start < 100) { say("Marque o início e o fim da seleção primeiro"); return }
        pushUndo()
        clip.trimEndMs = clip.trimStartMs + end
        clip.trimStartMs += start
        selStartMs = -1; selEndMs = -1; updateSelectionText()
        afterEdit("Cortado. Ficou o trecho de ${fmtSpoken(end - start)}.")
        selectClip(selected, announceIt = false)
    }
    private fun undo() {
        val prev = undoStack.removeLastOrNull() ?: run { say("Nada para desfazer"); return }
        deserializeProject(prev)
        selected = if (clips.isEmpty()) -1 else selected.coerceIn(0, clips.size - 1)
        refreshList(); saveProject()
        if (selected >= 0) selectClip(selected, announceIt = false)
        say("Desfeito")
    }
    private fun duplicate() {
        val clip = currentClip() ?: return
        pushUndo(); clips.add(selected + 1, clip.copy(name = clip.name + " (cópia)"))
        afterEdit("Trecho duplicado")
    }
    private fun move(dir: Int) {
        val target = selected + dir
        if (selected < 0 || target !in clips.indices) { say("Não dá para mover mais"); return }
        pushUndo()
        val c = clips.removeAt(selected); clips.add(target, c); selected = target
        afterEdit("Trecho agora é o ${target + 1} de ${clips.size}")
    }
    // Remover arquivo do projeto só por toque longo na lista, com
    // confirmação. Não há botão Apagar: para ficar só com um pedaço,
    // o caminho é marcar início e fim e tocar em Cortar.
    private fun confirmRemoveClip(pos: Int) {
        if (pos !in clips.indices) return
        val name = clips[pos].name
        AlertDialog.Builder(this).setTitle("Remover arquivo do projeto")
            .setMessage("Remover $name do projeto? O arquivo original não é apagado do celular.")
            .setPositiveButton("Remover") { _, _ ->
                pushUndo(); clips.removeAt(pos)
                selected = if (clips.isEmpty()) -1 else pos.coerceAtMost(clips.size - 1)
                afterEdit("Removido do projeto: $name")
                if (selected >= 0) selectClip(selected, announceIt = false)
            }
            .setNegativeButton("Cancelar", null).show()
    }
    private fun editPhotoDuration() {
        val clip = currentClip() ?: return
        if (clip.type != ClipType.PHOTO) { say("Selecione uma foto para editar a duração"); return }
        val field = EditText(this).apply {
            setText(fmt(clip.durationMs)); contentDescription = "Duração da foto, minutos dois pontos segundos"
        }
        AlertDialog.Builder(this).setTitle("Duração da foto").setView(field)
            .setPositiveButton("Salvar") { _, _ ->
                val ms = parseTime(field.text.toString())
                if (ms != null && ms >= 500) {
                    pushUndo(); clip.durationMs = ms
                    afterEdit("Foto com ${fmtSpoken(ms)}")
                } else say("Duração inválida")
            }
            .setNegativeButton("Cancelar", null).show()
    }
    private fun applyClipVolume(clip: Clip, percent: Int, announce: Boolean) {
        clip.volumePercent = percent.coerceIn(0, 150)
        player.volume = (clip.volumePercent / 100f).coerceIn(0f, 1f)
        refreshList(); saveProject()
        if (announce) say("Volume: ${clip.volumePercent} por cento")
    }
    private fun adjustVolume(delta: Int) {
        val clip = currentClip() ?: run { say("Selecione um trecho primeiro"); return }
        if (clip.type == ClipType.PHOTO) { say("Foto não tem volume. Selecione um vídeo ou música."); return }
        applyClipVolume(clip, clip.volumePercent + delta, announce = true)
    }
    private fun volumeDialog() {
        val clip = currentClip() ?: run { say("Selecione um trecho primeiro"); return }
        if (clip.type == ClipType.PHOTO) { say("Foto não tem volume. Selecione um vídeo ou música."); return }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(16), dp(24), dp(8))
        }
        val valueText = TextView(this).apply {
            text = "Volume: ${clip.volumePercent} por cento"; textSize = 20f
        }
        val seek = SeekBar(this).apply {
            max = 150; progress = clip.volumePercent
            contentDescription = "Volume do trecho selecionado, de 0 a 150 por cento"
        }
        fun sync(announce: Boolean) {
            valueText.text = "Volume: ${seek.progress} por cento"
            applyClipVolume(clip, seek.progress, announce)
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) { valueText.text = "Volume: $progress por cento"
                    player.volume = (progress / 100f).coerceIn(0f, 1f) }
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) { sync(announce = true) }
        })
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(bigButton("Menos", "Diminuir volume") {
            seek.progress = (seek.progress - 10).coerceAtLeast(0); sync(announce = true)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        buttons.addView(bigButton("Mais", "Aumentar volume") {
            seek.progress = (seek.progress + 10).coerceAtMost(150); sync(announce = true)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        layout.addView(valueText); layout.addView(seek); layout.addView(buttons)
        AlertDialog.Builder(this).setTitle("Volume do trecho").setView(layout)
            .setPositiveButton("Pronto") { _, _ -> sync(announce = true) }
            .show()
    }
    private fun cycleProportion() {
        proportionIndex = (proportionIndex + 1) % proportions.size
        proportionButton.text = "Proporção: ${proportions[proportionIndex].first}"
        say("Proporção ${proportions[proportionIndex].first}")
        saveProject()
    }
    private fun afterEdit(msg: String) {
        refreshList(); saveProject(); say(msg)
    }

    private fun importFiles() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("video/*", "image/*", "audio/*"))
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(intent, 42)
    }
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 42 || resultCode != RESULT_OK || data == null) return
        val uris = mutableListOf<Uri>()
        data.clipData?.let { cd -> for (i in 0 until cd.itemCount) uris.add(cd.getItemAt(i).uri) }
        data.data?.let { if (uris.isEmpty()) uris.add(it) }
        if (uris.isEmpty()) return
        pushUndo()
        var added = 0
        for (uri in uris) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: Exception) { }
            val mime = contentResolver.getType(uri) ?: ""
            val name = queryName(uri)
            val type = when {
                mime.startsWith("video") -> ClipType.VIDEO
                mime.startsWith("image") -> ClipType.PHOTO
                mime.startsWith("audio") -> ClipType.MUSIC
                else -> continue
            }
            val dur = if (type == ClipType.PHOTO) 5000L else probeDuration(uri)
            if (type != ClipType.PHOTO && dur <= 0) continue
            clips.add(Clip(uri.toString(), name, type, dur))
            added++
        }
        refreshList(); saveProject()
        if (added > 0) {
            selectClip(clips.size - added, announceIt = false)
            say("$added arquivo(s) importado(s). ${describeClip(selected)}")
        } else say("Nenhum arquivo válido importado")
    }
    private fun queryName(uri: Uri): String {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) return c.getString(0) ?: "arquivo"
        }
        return uri.lastPathSegment ?: "arquivo"
    }
    private fun probeDuration(uri: Uri): Long {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(this, uri)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
        } catch (e: Exception) { 0 } finally { try { r.release() } catch (e: Exception) { } }
    }

    private fun serializeProject(): String {
        val arr = JSONArray(); clips.forEach { arr.put(it.toJson()) }
        return JSONObject().put("clips", arr).put("proportion", proportionIndex).toString()
    }
    private fun deserializeProject(json: String) {
        val o = JSONObject(json)
        clips.clear()
        val arr = o.optJSONArray("clips") ?: JSONArray()
        for (i in 0 until arr.length()) clips.add(Clip.fromJson(arr.getJSONObject(i)))
        proportionIndex = o.optInt("proportion", 0).coerceIn(0, proportions.size - 1)
        proportionButton.text = "Proporção: ${proportions[proportionIndex].first}"
    }
    private fun saveProject() {
        try { File(filesDir, "projeto.json").writeText(serializeProject()) } catch (e: Exception) { }
    }
    private fun restoreProject() {
        try {
            val f = File(filesDir, "projeto.json")
            if (f.exists()) {
                deserializeProject(f.readText())
                if (clips.isNotEmpty()) { selected = 0; refreshList(); selectClip(0, announceIt = false) }
            }
        } catch (e: Exception) { }
    }


    private fun sanitizeFileName(raw: String): String {
        var name = raw.trim()
        // remove extensao se ele digitar junto
        val lower = name.lowercase(Locale.US)
        for (ext in listOf(".mp4", ".mkv", ".mov", ".avi", ".webm", ".mp3", ".m4a", ".wav"))
            if (lower.endsWith(ext)) { name = name.dropLast(ext.length); break }
        // caracteres invalidos para nome de arquivo viram espaco
        name = name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), " ")
        name = name.replace(Regex("\\s+"), " ").trim().trim('.', ' ')
        if (name.length > 80) name = name.take(80).trim()
        return name.ifEmpty { "meu-video" }
    }

    private fun defaultExportName(): String {
        val first = clips.firstOrNull { it.type != ClipType.MUSIC } ?: clips.firstOrNull()
        return sanitizeFileName(first?.name ?: "meu-video")
    }

    private fun exportDialog() {
        if (exporting) { transformer?.cancel(); say("Cancelando exportação"); return }
        if (clips.none { it.type != ClipType.MUSIC }) { say("Adicione um vídeo ou foto antes de exportar"); return }
        val nameField = EditText(this).apply {
            setText(defaultExportName()); contentDescription = "Nome do vídeo final. Já vem com o título original, pode mudar."
        }
        AlertDialog.Builder(this)
            .setTitle("Exportar vídeo")
            .setMessage("Proporção: ${proportions[proportionIndex].first}. O vídeo vai para a pasta Filmes, EditorJS.")
            .setView(nameField)
            .setPositiveButton("Exportar") { _, _ ->
                val name = sanitizeFileName(nameField.text.toString())
                startExport(name)
            }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun startExport(name: String) {
        try {
            startExportInner(name)
        } catch (e: OutOfMemoryError) {
            exporting = false
            progressBar.visibility = View.GONE
            exportButton.text = "Exportar vídeo"
            restorePreviewAfterExport()
            showExportError("Faltou memória para começar a exportação. Feche outros aplicativos e tente de novo.", e)
        } catch (e: Exception) {
            exporting = false
            progressBar.visibility = View.GONE
            exportButton.text = "Exportar vídeo"
            restorePreviewAfterExport()
            showExportError("Não consegui começar a exportação.", e)
        }
    }

    private fun releasePreviewForExport() {
        // Prévia e exportação disputando memória derrubavam o app.
        // Solta o player e a foto antes de exportar; restaura depois.
        try { player.pause(); player.stop(); player.clearMediaItems() } catch (e: Exception) { }
        clearPhotoBitmap()
        System.gc()
    }
    private fun restorePreviewAfterExport() {
        if (selected in clips.indices) selectClip(selected, announceIt = false)
    }
    private fun startExportInner(name: String) {
        val visual = clips.filter { it.type != ClipType.MUSIC }
        val musics = clips.filter { it.type == ClipType.MUSIC }
        val aspect = proportions[proportionIndex].second
        val videoItems = visual.map { clip ->
            val itemBuilder = MediaItem.Builder().setUri(Uri.parse(clip.uri))
            if (clip.type != ClipType.PHOTO) {
                itemBuilder.setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(clip.trimStartMs)
                        .apply { if (clip.trimEndMs > 0) setEndPositionMs(clip.trimEndMs) }
                        .build()
                )
            }
            val builder = EditedMediaItem.Builder(itemBuilder.build())
            if (clip.type == ClipType.PHOTO) {
                builder.setDurationUs(clip.durationMs * 1000)
                builder.setFrameRate(30)
            }
            val videoEffects = if (aspect > 0f) listOf(
                Presentation.createForAspectRatio(aspect, Presentation.LAYOUT_SCALE_TO_FIT)
            ) else emptyList()
            val audioEffects = if (clip.type == ClipType.VIDEO && clip.volumePercent != 100)
                listOf(VolumeProcessor(clip.volumePercent / 100f)) else emptyList()
            if (audioEffects.isNotEmpty() || videoEffects.isNotEmpty())
                builder.setEffects(Effects(audioEffects, videoEffects))
            builder.build()
        }
        val sequences = mutableListOf(EditedMediaItemSequence(videoItems))
        if (musics.isNotEmpty()) {
            val audioItems = musics.map { clip ->
                val item = MediaItem.Builder().setUri(Uri.parse(clip.uri))
                    .setClippingConfiguration(
                        MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionMs(clip.trimStartMs)
                            .apply { if (clip.trimEndMs > 0) setEndPositionMs(clip.trimEndMs) }
                            .build()
                    ).build()
                EditedMediaItem.Builder(item)
                    .apply { if (clip.volumePercent != 100) setEffects(Effects(listOf(VolumeProcessor(clip.volumePercent / 100f)), emptyList())) }
                    .build()
            }
            sequences.add(EditedMediaItemSequence(audioItems))
        }
        val composition = Composition.Builder(sequences).build()
        val outFile = File(cacheDir, "exportando.mp4")
        if (outFile.exists()) outFile.delete()
        exporting = true; lastSpokenPercent = -1
        progressBar.visibility = View.VISIBLE; progressBar.progress = 0
        exportButton.text = "Cancelar exportação"
        releasePreviewForExport()
        say("Começando a exportação")
        val t = Transformer.Builder(this)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, result: ExportResult) {
                    exporting = false
                    progressBar.visibility = View.GONE
                    exportButton.text = "Exportar vídeo"
                    restorePreviewAfterExport()
                    val saved = saveToMediaStore(outFile, name)
                    if (saved != null) say("Vídeo pronto, salvo como $name, na pasta Filmes, EditorJS")
                    else showExportError("O vídeo foi exportado, mas não consegui salvar na galeria.", null)
                }
                override fun onError(composition: Composition, result: ExportResult, exception: ExportException) {
                    exporting = false
                    progressBar.visibility = View.GONE
                    exportButton.text = "Exportar vídeo"
                    restorePreviewAfterExport()
                    showExportError("Erro na exportação.", exception)
                }
            }).build()
        transformer = t
        t.start(composition, outFile.absolutePath)
        pollProgress()
    }
    private fun pollProgress() {
        if (!exporting) return
        val holder = ProgressHolder()
        val state = try { transformer?.getProgress(holder) } catch (e: Exception) { null }
            ?: Transformer.PROGRESS_STATE_NOT_STARTED
        if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
            // Com TalkBack, a barra só muda nos marcos de 10%, para o
            // leitor não anunciar cada por cento se ela estiver focada.
            if (!talkBackOn()) progressBar.progress = holder.progress
            val milestone = holder.progress / 10 * 10
            if (milestone > lastSpokenPercent && milestone in 10..90) {
                progressBar.progress = holder.progress
                lastSpokenPercent = milestone
                announce("Exportando: $milestone por cento")
            }
        }
        handler.postDelayed({ pollProgress() }, 500)
    }
    private fun saveToMediaStore(file: File, name: String): Uri? {
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, "$name.mp4")
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/EditorJS")
            }
            val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            contentResolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
            uri
        } catch (e: Exception) { null }
    }


    private fun showExportError(friendly: String, e: Throwable?) {
        val detail = buildString {
            append(friendly)
            if (e != null) {
                append("\n\nDetalhe técnico:\n")
                append(e.javaClass.name).append(": ").append(e.message ?: "")
                var cause = e.cause
                while (cause != null) {
                    append("\nCausa: ").append(cause.javaClass.name)
                        .append(": ").append(cause.message ?: "")
                    cause = cause.cause
                }
            }
            append("\n\nEditor de Vídeo Studio JS, versão 1.4.")
        }
        try { File(filesDir, "ultimo-erro.txt").writeText(detail) } catch (ex: Exception) { }
        say(friendly)
        AlertDialog.Builder(this)
            .setTitle("Problema na exportação")
            .setMessage(detail)
            .setPositiveButton("Copiar erro") { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("erro", detail))
                say("Erro copiado. Cole na conversa para enviar.")
            }
            .setNegativeButton("Fechar", null).show()
    }

    private fun installCrashGuard() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            try {
                File(filesDir, "ultimo-erro.txt").writeText(
                    "O programa fechou com erro:\n" + e.javaClass.name + ": " +
                        (e.message ?: "") + "\n" +
                        e.stackTraceToString().take(3000) +
                        "\nEditor de Vídeo Studio JS, versão 1.4.")
            } catch (ex: Exception) { }
            previous?.uncaughtException(thread, e)
        }
    }

    private fun showHelp() {
        val text = """
            Bem-vindo ao Editor de Vídeo Studio JS. Versão 1.5.

            Na tela: importe vídeo, foto ou música. Toque num trecho da lista para selecionar.
            O controle deslizante navega pelo vídeo e fala o tempo. Digite um tempo exato como 01:00 e toque em Ir para este tempo.
            Marque início e fim, depois Dividir aqui ou Cortar. Cortar fica só com a seleção e manda o resto embora.
            O botão Volume abre um controle deslizante para ajustar o volume do trecho selecionado, vídeo ou música, de 0 a 150 por cento.
            Para tirar um arquivo do projeto, toque e segure nele na lista. Proporção muda o formato do vídeo final: 16:9 YouTube, 9:16 Shorts e Reels, 1:1, 4:5 ou Original.
            Exportar gera o MP4 pronto para postar, na pasta Filmes, EditorJS.

            Com teclado físico: Alt+A avança 5 segundos, Alt+R retrocede, Alt+J e Alt+H de 30 em 30.
            D divide, C corta, Enter toca e para, Espaço seleciona tudo.
            Alt+I marca início, Alt+F marca fim, Alt+P proporção, Alt+V volume.
            Ctrl+O importa, Ctrl+E exporta, Ctrl+Z desfaz, Ctrl+Home começo, Ctrl+End final. Alt+Shift+V diminui o volume.
        """.trimIndent()
        AlertDialog.Builder(this).setTitle("Ajuda e atalhos").setMessage(text)
            .setPositiveButton("Fechar", null).show()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        val editingText = currentFocus is EditText
        val alt = event.isAltPressed
        val ctrl = event.isCtrlPressed
        when {
            ctrl && event.keyCode == KeyEvent.KEYCODE_O -> { importFiles(); return true }
            ctrl && event.keyCode == KeyEvent.KEYCODE_E -> { exportDialog(); return true }
            ctrl && event.keyCode == KeyEvent.KEYCODE_Z -> { undo(); return true }
            ctrl && event.keyCode == KeyEvent.KEYCODE_HOME -> { seekToMs(0); say("Começo"); return true }
            ctrl && event.keyCode == KeyEvent.KEYCODE_MOVE_END -> {
                currentClip()?.let { seekToMs(it.effectiveMs()); say("Final") }; return true
            }
            alt && event.keyCode == KeyEvent.KEYCODE_A -> { seekBy(5000); return true }
            alt && event.keyCode == KeyEvent.KEYCODE_R -> { seekBy(-5000); return true }
            alt && event.keyCode == KeyEvent.KEYCODE_J -> { seekBy(30000); return true }
            alt && event.keyCode == KeyEvent.KEYCODE_H -> { seekBy(-30000); return true }
            alt && event.keyCode == KeyEvent.KEYCODE_I -> { markStart(); return true }
            alt && event.keyCode == KeyEvent.KEYCODE_F -> { markEnd(); return true }
            alt && event.keyCode == KeyEvent.KEYCODE_P -> { cycleProportion(); return true }
            alt && event.keyCode == KeyEvent.KEYCODE_V -> {
                adjustVolume(if (event.isShiftPressed) -10 else 10); return true
            }
            !editingText && (event.keyCode == KeyEvent.KEYCODE_DEL ||
                event.keyCode == KeyEvent.KEYCODE_FORWARD_DEL) -> {
                say("Para ficar só com um pedaço, marque início e fim e use Cortar. Para tirar um arquivo do projeto, toque e segure nele na lista.")
                return true
            }
            !editingText && event.keyCode == KeyEvent.KEYCODE_D -> { divide(); return true }
            !editingText && event.keyCode == KeyEvent.KEYCODE_C -> { cut(); return true }
            !editingText && event.keyCode == KeyEvent.KEYCODE_ENTER -> { togglePlay(); return true }
            !editingText && event.keyCode == KeyEvent.KEYCODE_SPACE &&
                currentFocus !is Button -> { selectAll(); return true }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        player.release()
        super.onDestroy()
    }
}
