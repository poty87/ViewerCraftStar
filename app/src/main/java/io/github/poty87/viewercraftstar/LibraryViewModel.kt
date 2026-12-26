package io.github.poty87.viewercraftstar

import android.graphics.Bitmap
import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.coroutines.cancellation.CancellationException
import java.time.LocalDate

/** Stelle: tutte, esattamente 5, almeno N, nessuna. */
enum class StarFilter(val min: Int, val exact: Boolean = false) {
    ANY(-1), FIVE(5, true), FOUR(4), THREE(3), TWO(2), ONE(1), NONE(0, true)
}

/**
 * La sezione Libreria: la libreria LightCraft di casa, dall'indice che PresetCraftAppLicator pubblica sul NAS.
 * Per ora in sola consultazione: griglia con le pile, filtri, visualizzatore.
 */
class LibraryViewModel(app: Application) : AndroidViewModel(app) {
    val settings = Settings(app)

    var libraries by mutableStateOf(LibraryStore.cached(app)); private set
    var current by mutableStateOf(settings.library); private set
    var index by mutableStateOf<LibIndex?>(null); private set
    var loading by mutableStateOf(false); private set
    /** Aggiornamento chiesto a mano (trascinando la galleria verso il basso): lì gira il tondo in cima. */
    var pulling by mutableStateOf(false); private set
    var message by mutableStateOf(""); private set
    var messageLevel by mutableStateOf("info"); private set

    // filtri
    var stars by mutableStateOf(StarFilter.ANY)
    var flag by mutableStateOf("")            // "", pick, reject, none
    var labels by mutableStateOf(setOf<String>())
    /** Parole chiave, nomi, titolo, didascalia, nome del file: un filtro come gli altri (nel pannello Filtri). */
    var text by mutableStateOf("")
    /**
     * La ricerca per soggetto (IA), nel campo "Cerca" sempre visibile: cerca dentro le foto rimaste dopo i filtri.
     * Senza catalogo IA nella libreria lo stesso campo cerca nel testo (vedi [searchField]).
     */
    var aiText by mutableStateOf("")
    var camera by mutableStateOf("")
    var dateFrom by mutableStateOf<LocalDate?>(null)
    var dateTo by mutableStateOf<LocalDate?>(null)
    /** Tipo di file: "" tutti, "raw", "jpeg", "tiff". */
    var fileType by mutableStateOf("")
    /** "" tutte, "originals" senza le copie virtuali, "copies" solo le copie virtuali (come in LightCraft 0.23). */
    var copies by mutableStateOf("")

    // ---- ricerca per soggetti (IA): catalogo preparato dal PC di casa, modello "testo" sul telefono
    /** Il manifest del catalogo IA della libreria (null = la libreria non è stata analizzata dal PC). */
    var aiManifest by mutableStateOf<JSONObject?>(null); private set
    var aiModelReady by mutableStateOf(false); private set
    /** Download del modello in corso: (byte arrivati, totale). */
    var aiDownload by mutableStateOf<Pair<Long, Long>?>(null); private set
    var aiBusy by mutableStateOf(false); private set
    private var aiScores by mutableStateOf<Map<Int, Float>?>(null)
    private var aiScoresFor by mutableStateOf("")
    private var aiJob: Job? = null
    /** I punteggi solo per immagine (senza le descrizioni) dell'ultima ricerca: servono per la soglia. */
    private var aiVisual: Map<Int, Float> = emptyMap()
    @Volatile private var aiVisualNext: Map<Int, Float> = emptyMap()
    private val aiLock = Mutex() // un calcolo alla volta: il modello usa già più core

    /** Ricerca per soggetto in attesa: i risultati mostrati non sono ancora quelli della frase scritta. */
    val aiPending: Boolean get() = aiActive && aiScoresFor != aiText.trim()

    /** Frase troppo corta per cercare mentre si scrive (si cerca solo con "Cerca" sulla tastiera). */
    val aiTooShort: Boolean get() = aiText.trim().let { it.isNotEmpty() && it.codePointCount(0, it.length) < AI_MIN_CHARS }

    /** La libreria ha un catalogo IA sul telefono. */
    val aiAvailable: Boolean get() = aiManifest != null && index?.let { AiStore.visualFile(getApplication(), it.library).exists() } == true
    /** Si sta cercando per soggetto. */
    val aiActive: Boolean get() = aiAvailable && aiModelReady && aiText.isNotBlank()
    val aiModelSize: Long get() = AiStore.modelSize(aiManifest)

    private fun loadAiLocal(lib: String) {
        val m = AiStore.manifest(getApplication(), lib)
        aiManifest = m
        aiModelReady = AiStore.modelReady(getApplication(), m)
        aiScores = null
        aiScoresFor = ""
        warmUpAi()
    }

    /**
     * Carica in anticipo, in background, modello, impronte e descrizioni della libreria e fa una frase di prova:
     * così anche la prima ricerca è immediata (altrimenti la prima costa circa un secondo in più).
     */
    private fun warmUpAi() {
        val idx = index ?: return
        val m = aiManifest ?: return
        if (!aiModelReady || !aiAvailable) return
        val dir = AiStore.modelDir(getApplication(), m) ?: return
        val file = AiStore.visualFile(getApplication(), idx.library)
        val descFile = AiStore.descriptionsFile(getApplication(), idx.library)
        viewModelScope.launch {
            runCatching {
                aiLock.withLock { withContext(Dispatchers.Default) {
                    val t0 = System.currentTimeMillis()
                    AiEngine.warmUp(dir, file, descFile)
                    android.util.Log.i("VcsAi", "pronto in ${System.currentTimeMillis() - t0} ms")
                } }
            }.onFailure { android.util.Log.w("VcsAi", "preparazione non riuscita", it) }
        }
    }

    /** Aggiorna dal NAS il catalogo IA della libreria (solo se cambiato). */
    private suspend fun syncAi(name: String) {
        val m = runCatching { AiStore.syncLibrary(getApplication(), settings.nas, share, libRoot, name) }.getOrNull()
        if (current == name) {
            val next = m ?: AiStore.manifest(getApplication(), name)
            val changed = next?.optString("updated") != aiManifest?.optString("updated") ||
                next?.optString("model") != aiManifest?.optString("model")
            aiManifest = next
            aiModelReady = AiStore.modelReady(getApplication(), aiManifest)
            if (changed) { // catalogo nuovo: la ricerca in corso si rifà con quello
                aiScores = null
                aiScoresFor = ""
                memo = null
            }
            warmUpAi()
        }
    }

    /**
     * Calcola i risultati della ricerca per soggetto per la frase scritta: subito con "Cerca" sulla tastiera
     * (`now`), altrimenti dopo una breve pausa di scrittura (una ricerca costa circa un decimo di secondo). Mentre si
     * scrive, una o due lettere non bastano: si aspetta la terza (con "Cerca" si cerca comunque).
     */
    fun requestAi(now: Boolean = false) {
        val q = aiText.trim()
        if (!aiAvailable || !aiModelReady || q.isEmpty() || q == aiScoresFor) return
        if (!now && aiTooShort) { aiJob?.cancel(); aiBusy = false; return }
        val idx = index ?: return
        val m = aiManifest ?: return
        val dir = AiStore.modelDir(getApplication(), m) ?: return
        val file = AiStore.visualFile(getApplication(), idx.library)
        aiJob?.cancel()
        aiJob = viewModelScope.launch {
            if (!now) delay(AI_PAUSE_MS)
            aiBusy = true
            val r = runCatching {
                aiLock.withLock { withContext(Dispatchers.Default) {
                    val t0 = System.currentTimeMillis()
                    val enc = AiEngine.encoder(dir)
                    val t1 = System.currentTimeMillis()
                    val vi = AiEngine.index(file)
                    val t2 = System.currentTimeMillis()
                    // un nome di persona (dato in LightCraft) nella frase: solo le sue foto, ordinate per il resto
                    val (person, phrase) = splitPerson(idx, q)
                    val desc = AiEngine.descriptions(AiStore.descriptionsFile(getApplication(), idx.library))
                    // la lingua della ricerca: se qualche parola compare nelle descrizioni, è quella delle descrizioni
                    // (scelta in PresetCraftAppLicator 1.34, nel manifest; prima erano sempre in italiano); altrimenti
                    // la lingua dell'app
                    val descLang = aiManifest?.optJSONObject("descriptions")?.optString("lang").orEmpty().ifEmpty { "it" }
                    val italian = if (desc != null && Descriptions.stems(phrase).any { desc.knows(it) }) descLang == "it"
                        else L.locale.language != "en"
                    val sc = if (phrase.isEmpty()) FloatArray(vi.ids.size) { 1f } else vi.scores(enc.encode(aiPhrase(phrase, italian)))
                    val t3 = System.currentTimeMillis()
                    if (person != null) {
                        val mine = idx.photos.filter { p -> p.people.any { it.equals(person, ignoreCase = true) } }
                            .map { it.id }.toHashSet()
                        for (i in sc.indices) if (vi.ids[i] !in mine) sc[i] = -1f
                    }
                    // la soglia "vicino alle migliori" si calcola sui punteggi visivi: le descrizioni possono solo far
                    // salire o scendere le foto, non spostare la soglia (altrimenti ne escludono di giuste)
                    val visual = sc.copyOf() // per la soglia: senza le descrizioni (vedi cells)
                    // descrizioni (se ci sono): sale chi ha le parole cercate, scende un po' chi è descritta ma non le ha
                    // solo le parole che compaiono in qualche descrizione: le altre (una ricerca in inglese con le
                    // descrizioni in italiano, o una parola che il PC non usa mai) abbassavano tutte le foto sotto la soglia
                    val qw = desc?.let { d -> Descriptions.stems(phrase).filter { d.knows(it) } }.orEmpty()
                    if (desc != null && qw.isNotEmpty()) for (i in sc.indices) {
                        if (sc[i] <= -1f) continue
                        val m = desc.match(vi.ids[i], qw) ?: continue
                        // tutte le parole (o sinonimi): sale; solo alcune: resta dov'è; nessuna: scende un po'
                        sc[i] += when { m >= 1f -> AI_DESC_BONUS; m > 0f -> 0f; else -> -AI_DESC_BONUS / 2 }
                    }
                    val t4 = System.currentTimeMillis()
                    val top = sc.indices.sortedByDescending { sc[it] }.take(8)
                        .joinToString { "${idx.byId[vi.ids[it]]?.name ?: vi.ids[it]} %.3f".format(sc[it]) }
                    val line = "«$q» (${idx.library}): modello ${t1 - t0} ms, impronte ${t2 - t1} ms (${vi.ids.size} foto), " +
                        "frase ${t3 - t2} ms, confronto ${t4 - t3} ms, descrizioni ${desc?.text?.size ?: 0}; sopra ${"%.3f".format(AI_MIN)}: ${sc.count { it >= AI_MIN }}, " +
                        "sopra ${"%.3f".format(AI_MIN_MORE)}: ${sc.count { it >= AI_MIN_MORE }}; primi: $top"
                    android.util.Log.i("VcsAi", line)
                    logSearch(line)
                    aiVisualNext = HashMap<Int, Float>(vi.ids.size * 2).also { map -> vi.ids.forEachIndexed { i, id -> map[id] = visual[i] } }
                    HashMap<Int, Float>(vi.ids.size * 2).also { map -> vi.ids.forEachIndexed { i, id -> map[id] = sc[i] } }
                } }
            }
            if (aiJob == coroutineContext[Job]) aiBusy = false
            r.onSuccess { if (aiText.trim() == q) { aiVisual = aiVisualNext; aiScores = it; aiScoresFor = q; aiShowMore = false; memo = null } }
                .onFailure { e ->
                    if (e is CancellationException) return@onFailure // superata da una ricerca più nuova: non è un errore
                    android.util.Log.w("VcsAi", "ricerca non riuscita", e)
                    say("error", L.t("Ricerca IA non riuscita: ", "AI search failed: ") + (e.message ?: e.javaClass.simpleName))
                }
        }
    }

    /**
     * La frase data al modello: questi modelli rendono meglio con "una foto di …" che con la parola nuda (provato sulle
     * foto vere: «insetti» da 6 a 8 insetti veri nei primi 10). Se la frase parla già di foto si lascia com'è.
     */
    private fun aiPhrase(q: String, italian: Boolean): String {
        val l = q.lowercase()
        val already = listOf("foto", "una foto", "fotografia", "immagine", "photo", "a photo", "picture").any { l.startsWith(it) }
        // dopo un nome tolto la frase può cominciare con una preposizione («al mare»): «una foto al mare»
        val first = l.substringBefore(' ')
        // nella lingua della ricerca: «una foto di a cup of coffee» abbassava il punteggio delle foto giuste
        val en = !italian
        return when {
            already -> q
            first in PREPOSITIONS -> if (en) "a photo $q" else "una foto $q"
            else -> if (en) "a photo of $q" else "una foto di $q"
        }
    }

    /**
     * Il nome di una persona della libreria contenuto nella frase (parola intera, maiuscole indifferenti) e il resto
     * della frase senza il nome e senza congiunzioni all'inizio o alla fine («Marta e il cane» → «il cane»).
     */
    private fun splitPerson(idx: LibIndex, q: String): Pair<String?, String> {
        for (name in idx.people.sortedByDescending { it.length }) { // «Maria Grazia» prima di «Maria»
            val at = wordAt(q, name) ?: continue
            var rest = (q.substring(0, at) + " " + q.substring(at + name.length)).trim().replace(Regex("\\s+"), " ")
            val joins = setOf("e", "ed", "con", "and", "with", "&", ",")
            var words = rest.split(' ').filter { it.isNotEmpty() }
            while (words.isNotEmpty() && words.first().lowercase() in joins) words = words.drop(1)
            while (words.isNotEmpty() && words.last().lowercase() in joins) words = words.dropLast(1)
            rest = words.joinToString(" ")
            return name to rest
        }
        return null to q
    }

    /** Dove compare `word` in `text` come parola intera (maiuscole indifferenti), o null. */
    private fun wordAt(text: String, word: String): Int? {
        var from = 0
        while (true) {
            val i = text.indexOf(word, from, ignoreCase = true)
            if (i < 0) return null
            val before = i == 0 || !text[i - 1].isLetterOrDigit()
            val end = i + word.length
            val after = end >= text.length || !text[end].isLetterOrDigit()
            if (before && after) return i
            from = i + 1
        }
    }

    /** La descrizione della foto scritta dal PC (motore IA), o null. */
    fun aiDescription(id: Int): String? {
        val idx = index ?: return null
        return AiEngine.descriptions(AiStore.descriptionsFile(getApplication(), idx.library))?.text?.get(id)
            ?.substringBefore("Parole chiave:")?.trim()
    }

    /** Quante foto ha trovato la ricerca per soggetto in corso (dopo soglia e doppioni), o null se non attiva. */
    var aiFound by mutableStateOf<Int?>(null); private set
    /** Quante altre, meno somiglianti, si vedrebbero con "Mostra anche le meno somiglianti". */
    var aiMore by mutableStateOf(0); private set
    /** Mostrare anche le meno somiglianti (soglia più bassa) per la ricerca in corso. */
    var aiShowMore by mutableStateOf(false)

    /** Registro delle ricerche (frase, tempi, quanti risultati, i primi): per capire cosa migliorare. */
    private fun logSearch(line: String) {
        runCatching {
            val dir = getApplication<Application>().getExternalFilesDir(null) ?: return
            val f = java.io.File(dir, "ricerche-ia.log")
            if (f.length() > 2_000_000) f.delete()
            f.appendText("${java.time.LocalDateTime.now().withNano(0)} $line\n")
        }
    }

    /** Scarica il modello "testo" dal NAS (una volta; riprende se interrotto). */
    fun downloadAiModel() {
        val idx = index ?: return
        val m = aiManifest ?: return
        if (aiDownload != null || !configured) return
        val cfg = settings.nas
        viewModelScope.launch {
            aiDownload = 0L to AiStore.modelSize(m)
            val r = runCatching {
                AiStore.downloadModel(getApplication(), cfg, share, libRoot, idx.library, m) { d, t -> aiDownload = d to t }
            }
            aiDownload = null
            r.onSuccess {
                aiModelReady = AiStore.modelReady(getApplication(), m)
                warmUpAi()
                say("ok", L.t("Modello IA scaricato: ora puoi cercare per soggetto.", "AI model downloaded: you can now search by subject."))
                requestAi()
            }.onFailure { e ->
                say("warn", L.t("Download del modello interrotto: riprova, riparte da dove era arrivato. ", "Model download interrupted: try again, it resumes where it stopped. ") +
                    (e.message ?: ""))
            }
        }
    }

    fun deleteAiModel() {
        AiStore.deleteModels(getApplication())
        aiModelReady = false
        aiScores = null
        aiScoresFor = ""
        memo = null
    }

    /** Modifiche fatte sul telefono non ancora confermate dalla libreria di casa (id → modifica). */
    var edits by mutableStateOf<Map<Int, LibEdit>>(emptyMap()); private set

    /** La foto come la vede il telefono: con le modifiche in attesa sopra. */
    fun effective(p: LibPhoto) = edits[p.id]?.applyTo(p) ?: p

    private var sendJob: Job? = null

    /** Applica una modifica alle foto indicate: subito sul telefono, poi (dopo qualche secondo) sul NAS. */
    fun edit(ids: Collection<Int>, change: (LibEdit) -> LibEdit) {
        val idx = index ?: return
        val now = System.currentTimeMillis()
        val next = edits.toMutableMap()
        ids.forEach { id -> next[id] = change(next[id] ?: LibEdit()).copy(at = now, sent = 0) }
        // una modifica che riporta la foto com'è a casa non serve più
        ids.forEach { id -> val e = next[id]; val p = idx.byId[id]; if (e != null && p != null && !newDevelop(e, edits[id]) && isNoop(e, p)) next.remove(id) }
        edits = next
        memo = null
        LibraryEdits.save(getApplication(), idx.library, next)
        sendJob?.cancel()
        sendJob = viewModelScope.launch { delay(3000); sendPending() }
    }

    /**
     * Uno sviluppo appena salvato non può essere già arrivato a casa, anche se lì la firma è cambiata: succede riaprendo una
     * foto mentre il PC applica la modifica di prima (la seconda spariva senza essere mai inviata, 26/12/2026).
     */
    private fun newDevelop(e: LibEdit, before: LibEdit?) = e.develop != null && e.develop != before?.develop

    private fun isNoop(e: LibEdit, p: LibPhoto) = e.copy == null && e.settledIn(p, index?.stackOf?.get(p.id), developSig(p.id, e))

    /** La firma dello sviluppo della foto a casa (solo se c'è una modifica di sviluppo da controllare). */
    private fun developSig(id: Int, e: LibEdit): String? = if (e.develop == null) null else
        index?.let { DevelopStore.sigs(getApplication(), it.library)[id] }

    /**
     * Sviluppo cambiato sul telefono («Modifica»): parte come le altre modifiche; `result` è la foto sviluppata dal
     * telefono, mostrata finché il PC non applica le impostazioni (poi arriva la sua anteprima).
     */
    fun setDevelop(id: Int, settings: String, base: String, result: Bitmap?) {
        val idx = index ?: return
        if (result != null) runCatching { DevelopPending.save(getApplication(), idx.library, id, result, previews.sigs[id]) }
        pendingVersion++
        edit(listOf(id)) { it.copy(develop = DevelopEdit(settings, base)) }
    }

    /** Cambia quando cambia una foto sviluppata sul telefono (le immagini si ricaricano). */
    var pendingVersion by mutableStateOf(0); private set

    /** C'è uno sviluppo copiato da incollare (cambia quando si copia). */
    var clipboardLabel by mutableStateOf(""); private set

    fun copyDevelop(from: org.json.JSONObject, sections: List<String>, name: String) {
        DevelopClipboard.copy(from, sections, name)
        clipboardLabel = name
        say("ok", L.t("Sviluppo copiato da $name.", "Develop settings copied from $name."))
    }

    /**
     * Incolla lo sviluppo copiato sulle foto indicate: per ognuna le sue impostazioni (quelle modificate sul telefono e non
     * ancora applicate, se ci sono; altrimenti quelle del PC) con sopra quelle copiate, mandate al PC come le altre
     * modifiche. Poi, in sottofondo, il telefono le sviluppa una per una, così nella galleria si vede subito il risultato.
     */
    fun pasteDevelop(ids: Collection<Int>) {
        val idx = index ?: return
        val copied = DevelopClipboard.settings ?: return
        viewModelScope.launch {
            val entries = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                DevelopStore.entries(getApplication(), idx.library, ids.toSet())
            }
            val done = ArrayList<Int>()
            for (id in ids) {
                val e = entries[id] ?: continue
                val pending = edits[id]?.develop
                val merged = org.json.JSONObject(pending?.settings ?: e.settings.toString())
                DevelopStore.merge(merged, copied)
                edit(listOf(id)) { it.copy(develop = DevelopEdit(merged.toString(), pending?.base ?: e.sig)) }
                done += id
            }
            val missing = ids.size - done.size
            say(if (missing == 0) "ok" else "warn", L.t("Sviluppo incollato su ${done.size} foto." +
                (if (missing > 0) " $missing foto senza impostazioni pubblicate dal PC: saltate." else ""),
                "Develop settings pasted on ${done.size} photos." + (if (missing > 0) " $missing photos without settings published by the PC: skipped." else "")))
            renderPending(done, entries)
        }
    }

    /** Copia lo sviluppo di una foto della galleria (senza aprire l'editor): quello in attesa sul telefono o quello del PC. */
    fun copyDevelopFrom(id: Int, sections: List<String>) {
        val idx = index ?: return
        val p = idx.byId[id] ?: return
        viewModelScope.launch {
            val settings = edits[id]?.develop?.let { runCatching { org.json.JSONObject(it.settings) }.getOrNull() }
                ?: kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { DevelopStore.entry(getApplication(), idx.library, id)?.settings }
            if (settings == null) {
                say("warn", L.t("Impostazioni di sviluppo di questa foto non ancora pubblicate dal PC.", "This photo's develop settings aren't published by the PC yet."))
                return@launch
            }
            copyDevelop(settings, sections, p.name)
        }
    }

    /**
     * Toglie le modifiche di sviluppo fatte sul telefono. Se non sono ancora partite si cancellano e basta; se sono già sul
     * NAS si manda al PC lo sviluppo che aveva la foto (quello del PC), che prende il posto della modifica.
     */
    fun discardDevelop(ids: Collection<Int>) {
        val idx = index ?: return
        viewModelScope.launch {
            val entries = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                DevelopStore.entries(getApplication(), idx.library, ids.toSet())
            }
            for (id in ids) {
                val e = edits[id] ?: continue
                if (e.develop == null) continue
                val home = entries[id]
                if (e.copy != null && home != null) edit(listOf(id)) { it.copy(develop = DevelopEdit(home.settings.toString(), home.sig)) }
                else if (e.sent == 0L || home == null) edit(listOf(id)) { it.copy(develop = null) }
                else edit(listOf(id)) { it.copy(develop = DevelopEdit(home.settings.toString(), home.sig)) }
            }
            DevelopPending.forget(getApplication(), idx.library, ids)
            pendingVersion++
            renderPending(ids.filter { edits[it]?.copy != null }, emptyMap())
            say("ok", L.t("Modifiche di sviluppo del telefono tolte da ${ids.size} foto.", "The phone's develop changes removed from ${ids.size} photos."))
        }
    }

    /** «Annulla» dopo uno scorrimento nell'editor: la modifica della foto torna com'era (null = nessuna). */
    fun restoreEdit(id: Int, before: LibEdit?) {
        val idx = index ?: return
        if (before?.develop == null) {
            // prima non c'era uno sviluppo dal telefono: si toglie quello appena salvato
            discardDevelop(listOf(id))
            return
        }
        edit(listOf(id)) { it.copy(develop = before.develop) }
        DevelopPending.forget(getApplication(), idx.library, listOf(id))
        pendingVersion++
        renderPending(listOf(id), emptyMap())
    }

    /** Un solo filo per il motore di sviluppo fuori dall'editor (le foto incollate). */
    private val engine = java.util.concurrent.Executors.newSingleThreadExecutor().asCoroutineDispatcher()

    /**
     * Sviluppa sul telefono, una per una, le foto con una modifica di sviluppo in attesa e senza ancora l'immagine del
     * risultato (foto incollate): smart preview dal NAS, motore di LightCraft, 2048 pixel.
     */
    private fun renderPending(ids: List<Int>, known: Map<Int, DevelopStore.Entry>) {
        val idx = index ?: return
        if (ids.isEmpty() || !configured || !DevelopEngine.available) return
        val ctx: android.content.Context = getApplication()
        val cfg = settings.nas
        val share = libShare
        val libDir = listOf(libRoot, current).joinToString("\\")
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val profiles = runCatching { DevelopProfiles.list(ctx, cfg, share, libDir, idx.library) }.getOrDefault(emptyList())
            val entries = known.ifEmpty { DevelopStore.entries(ctx, idx.library, ids.toSet()) }
            var made = 0
            for (id in ids) {
                val dev = edits[id]?.develop ?: continue
                val smart = entries[id]?.takeIf { it.smart != null } ?: continue
                runCatching {
                    val json = org.json.JSONObject(dev.settings)
                    val pid = json.optJSONObject("profile")?.optString("id").orEmpty()
                    val prof = profiles.firstOrNull { it.id == pid }
                    prof?.let { DevelopProfiles.ensure(ctx, cfg, share, libDir, idx.library, it) }
                    // profilo della fotocamera (DCP): dall'originale, se è già sul telefono (qui non si scarica: il PC
                    // manderà comunque la sua anteprima); altrimenti dalla smart preview, approssimato
                    val rawBytes = if (pid.startsWith("dcp:")) idx.byId[id]?.let { OriginalCache.cached(ctx, idx.library, it) } else null
                    val dcp = if (rawBytes != null && prof != null) DevelopProfiles.dcp(ctx, cfg, share, libDir, idx.library, prof) else null
                    val bytes = if (rawBytes != null && dcp != null) null else SmartCache.get(ctx, cfg, share, libDir, smart)
                    val bmp = kotlinx.coroutines.withContext(engine) {
                        val h = if (bytes == null) DevelopEngine.openRaw(rawBytes!!, dcp, 2048) else DevelopEngine.open(bytes)
                        DevelopStore.applyLens(ctx, idx.library, id, h)
                        try { if (h == 0L) null else DevelopEngine.render(h, dev.settings, 2048, true)?.let { DevelopEngine.bitmap(it) } }
                        finally { if (h != 0L) DevelopEngine.close(h) }
                    }
                    if (bmp != null && edits[id]?.develop == dev) {
                        DevelopPending.save(ctx, idx.library, id, bmp, previews.sigs[id])
                        made++
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { pendingVersion++ }
                    }
                }
            }
        }
    }

    fun setRating(ids: Collection<Int>, r: Int) = edit(ids) { it.copy(rating = r) }
    fun setFlag(ids: Collection<Int>, f: String) = edit(ids) { it.copy(flag = f) }
    fun setLabel(ids: Collection<Int>, l: String) = edit(ids) { it.copy(label = l) }
    /** Nel cestino di LightCraft: la foto sparisce subito dal telefono, dalla libreria quando il PC la applica. */
    fun trash(ids: Collection<Int>) {
        val drafts = ids.filter { it < 0 && edits[it]?.copy != null && edits[it]?.sent == 0L }
        if (drafts.isNotEmpty()) {
            val idx = rawIndex
            val next = edits - drafts.toSet()
            edits = next
            idx?.let { LibraryEdits.save(getApplication(), it.library, next); DevelopPending.forget(getApplication(), it.library, drafts); index = withCopies(it, next) }
            memo = null
        }
        val rest = ids - drafts.toSet()
        if (rest.isNotEmpty()) edit(rest) { it.copy(trash = true) }
        clearSelection()
        say("info", L.t("${ids.size} foto nel cestino di LightCraft.\nLe toglie il PC di casa; i file restano sul NAS.",
            "${ids.size} photos to LightCraft's trash.\nThe home PC removes them; the files stay on the NAS."))
    }

    /** Ripensamento: se la richiesta non è ancora partita si toglie, altrimenti si chiede di ripristinare. */
    fun untrash(id: Int) {
        val e = edits[id] ?: return
        if (e.sent == 0L) edit(listOf(id)) { it.copy(trash = null) } else edit(listOf(id)) { it.copy(trash = false) }
    }

    // ---------------------------------------------------------------- cestino di LightCraft

    /** Il cestino è aperto (dal menu ⋮). */
    var showTrash by mutableStateOf(false)

    fun openTrash() { clearSelection(); showTrash = true }
    fun closeTrash() { clearSelection(); showTrash = false }

    /**
     * Le foto del cestino: quelle eliminate in LightCraft (tranne quelle che stai ripristinando) più quelle messe nel
     * cestino dal telefono e non ancora arrivate. Dalla più recente.
     */
    fun trashPhotos(): List<LibPhoto> {
        val idx = index ?: return emptyList()
        val home = idx.trash.filter { edits[it.id]?.trash != false }
        val pending = idx.photos.filter { edits[it.id]?.trash == true }
        return (home + pending).distinctBy { it.id }.sortedWith(compareByDescending<LibPhoto> { it.captured }.thenByDescending { it.id })
    }

    /** Quante foto sono nel cestino (per il pallino rosso). */
    val trashCount: Int get() = trashPhotos().size

    /** Ripristina le foto: tornano in galleria, nella loro pila e al loro posto, quando il PC di casa le applica. */
    fun restoreFromTrash(ids: Collection<Int>) {
        val idx = index ?: return
        val home = ids.filter { it in idx.trashById }
        val pending = ids.filter { it !in idx.trashById }
        if (home.isNotEmpty()) edit(home) { it.copy(trash = false) }
        pending.forEach { untrash(it) }
        clearSelection()
        say("ok", L.t("${ids.size} foto ripristinate.\nIn galleria quando il PC di casa le applica.",
            "${ids.size} photos restored.\nIn the gallery once the home PC applies it."))
    }

    /** Le pile ricreate da un ripristino già aperte: l'etichetta «Ripristinate» non si mostra più. */
    var seenRestored by mutableStateOf(
        getApplication<Application>().getSharedPreferences("library_ui", android.content.Context.MODE_PRIVATE)
            .getStringSet("seen_restored", emptySet())!!.mapNotNull { it.toIntOrNull() }.toSet())
        private set

    private fun markRestoredSeen(id: Int) {
        seenRestored = seenRestored + id
        getApplication<Application>().getSharedPreferences("library_ui", android.content.Context.MODE_PRIVATE).edit()
            .putStringSet("seen_restored", seenRestored.map { it.toString() }.toSet()).apply()
    }

    /**
     * Una pila delle foto selezionate; quelle già in una pila portano con sé la loro. Copertina: se tra le selezionate
     * c'è una pila, la sua copertina (le altre foto entrano in quella pila, come fa LightCraft); se no la prima scelta.
     */
    fun stack(ids: Collection<Int>) {
        if (ids.size < 2) return
        cells()
        val top = ids.mapNotNull { stacksNow[it] }.maxByOrNull { it.photos.size }?.photos?.first() ?: ids.first()
        edit(ids) { it.copy(stack = top) }
        clearSelection()
        expanded = expanded + (-top)
        say("info", L.t("Pila di ${ids.size} foto creata.\nIn LightCraft quando il PC di casa la applica.",
            "Stack of ${ids.size} photos created.\nIn LightCraft once the home PC applies it."))
    }

    /** Le foto selezionate sono tutte copertine di pile (almeno due): si possono unire. */
    fun canMerge(ids: Collection<Int>): Boolean {
        if (ids.size < 2) return false
        cells()
        return ids.all { id -> stacksNow[id]?.photos?.first() == id }
    }

    /** Unisce le pile selezionate (dalle loro copertine): copertina quella della pila più grande. */
    fun mergeStacks(ids: Collection<Int>) {
        if (!canMerge(ids)) return
        val top = ids.maxBy { stacksNow[it]?.photos?.size ?: 0 }
        val total = ids.sumOf { stacksNow[it]?.photos?.size ?: 1 }
        edit(ids) { it.copy(stack = top) }
        clearSelection()
        say("info", L.t("${ids.size} pile unite: $total foto.\nIn LightCraft quando il PC di casa le applica.",
            "${ids.size} stacks merged: $total photos.\nIn LightCraft once the home PC applies it."))
    }

    /** La foto è in una pila ma non ne è la copertina: può diventarlo. */
    fun canMakeCover(ids: Collection<Int>): Boolean {
        val id = ids.singleOrNull() ?: return false
        cells()
        val s = stacksNow[id] ?: return false
        return s.photos.first() != id
    }

    /** «Rendi copertina»: la foto diventa la prima della sua pila (la pila resta aperta). */
    fun makeCover(id: Int) {
        if (!canMakeCover(listOf(id))) return
        // le altre foto della pila con una richiesta di pila ancora in attesa ora puntano alla nuova copertina (se no
        // una vecchia «copertina» mai arrivata in LightCraft resterebbe in attesa per sempre)
        val others = stacksNow[id]?.photos.orEmpty().filter { it != id && (edits[it]?.stack ?: 0) != 0 }
        edit(listOf(id) + others) { it.copy(stack = id) }
        clearSelection()
        expanded = expanded + (-id)
        say("info", L.t("Nuova copertina della pila.\nIn LightCraft quando il PC di casa la applica.",
            "New stack cover.\nIn LightCraft once the home PC applies it."))
    }

    /** Le foto selezionate sono tutte in una pila: si possono togliere. */
    fun canUnstack(ids: Collection<Int>): Boolean {
        if (ids.isEmpty()) return false
        cells()
        return ids.all { stacksNow[it] != null }
    }

    /**
     * «Togli dalla pila»: le foto escono dalla loro pila e tornano singole in galleria (se era la copertina, lo diventa la
     * foto dopo; con una foto sola rimasta la pila non c'è più). Sul NAS «stack» = 0.
     */
    fun unstack(ids: Collection<Int>) {
        if (!canUnstack(ids)) return
        edit(ids) { it.copy(stack = 0) }
        clearSelection()
        say("info", L.t(if (ids.size == 1) "Foto tolta dalla pila.\nIn LightCraft quando il PC di casa la applica."
            else "${ids.size} foto tolte dalla pila.\nIn LightCraft quando il PC di casa le applica.",
            if (ids.size == 1) "Photo removed from the stack.\nIn LightCraft once the home PC applies it."
            else "${ids.size} photos removed from the stack.\nIn LightCraft once the home PC applies it."))
    }

    /** Le pile come le vede il telefono: quelle di casa più quelle create qui e non ancora in LightCraft. */
    private fun stackMap(idx: LibIndex): Map<Int, LibStack> {
        val groups = edits.entries.filter { (it.value.stack ?: 0) != 0 && it.key in idx.byId }.groupBy({ it.value.stack!! }, { it.key })
        // nel cestino o tolte dalla pila sul telefono, in attesa del PC: escono dalla pila subito
        val trashed = edits.entries.filter { it.value.trash == true || it.value.stack == 0 }.map { it.key }.toSet()
        if (groups.isEmpty() && trashed.isEmpty()) return idx.stackOf
        val out = idx.stackOf.toMutableMap()
        for ((top, members) in groups) {
            if (top !in idx.byId) continue
            val photos = LinkedHashSet<Int>()
            for (m in listOf(top) + members.filter { it != top }) { photos += m; out[m]?.photos?.let { photos += it } }
            if (photos.size < 2) continue
            val s = LibStack(-top, photos.toList(), collapsed = true)
            photos.forEach { out[it] = s }
        }
        // foto nel cestino in attesa del PC: escono dalla pila subito, come farà LightCraft. Se era la copertina, la
        // copertina diventa la foto successiva; con meno di due foto rimaste la pila non c'è più
        if (trashed.isNotEmpty()) for (s in out.values.filter { st -> st.photos.any { it in trashed } }.distinct()) {
            val left = s.photos.filter { it !in trashed }
            s.photos.forEach { out.remove(it) }
            if (left.size >= 2) LibStack(s.id, left, s.collapsed).let { ns -> left.forEach { out[it] = ns } }
        }
        return out
    }

    private var stacksNow: Map<Int, LibStack> = emptyMap()

    /** La pila della foto (comprese quelle create sul telefono). */
    fun stackOf(id: Int): LibStack? { cells(); return stacksNow[id] }

    /** Nome a un volto trovato da LightCraft ("" = toglie il nome): arriva in LightCraft come le altre modifiche. */
    fun setFaceName(id: Int, face: LibFace, name: String) =
        edit(listOf(id)) { it.copy(faces = (it.faces ?: emptyMap()) + (face.key to name.trim())) }

    fun setTexts(id: Int, title: String, caption: String, keywords: List<String>) =
        edit(listOf(id)) { it.copy(title = title, caption = caption, keywords = keywords) }

    /**
     * Titolo, didascalia e parole chiave per un gruppo di foto: titolo e didascalia (null = non toccati) uguali per
     * tutte; le parole chiave aggiunte o tolte per tutte, lasciando le altre di ogni foto.
     */
    fun setTextsGroup(ids: Collection<Int>, title: String?, caption: String?, add: List<String>, remove: List<String>) {
        val idx = index ?: return
        for (id in ids) {
            val p = idx.byId[id]?.let { effective(it) } ?: continue
            val kw = (p.keywords.filterNot { k -> remove.any { it.equals(k, ignoreCase = true) } } +
                add.filterNot { a -> p.keywords.any { it.equals(a, ignoreCase = true) } }).distinct()
            edit(listOf(id)) { e ->
                e.copy(title = title ?: e.title, caption = caption ?: e.caption,
                    keywords = if (add.isEmpty() && remove.isEmpty()) e.keywords else kw)
            }
        }
    }

    /** Lascia sul NAS le modifiche non ancora inviate. */
    fun sendPending() {
        val idx = index ?: return
        val unsent = edits.filter { it.value.sent == 0L }
        if (unsent.isEmpty() || !configured) return
        val cfg = settings.nas
        viewModelScope.launch {
            val r = runCatching { LibraryEdits.send(cfg, share, libRoot, idx.library, unsent) }
            r.onSuccess {
                val now = System.currentTimeMillis()
                edits = edits.mapValues { (id, e) -> if (id in unsent && e.at == unsent.getValue(id).at) e.copy(sent = now) else e }
                LibraryEdits.save(getApplication(), idx.library, edits)
                say("ok", L.t("Modifiche inviate.\nIn LightCraft quando il PC di casa le applica.",
            "Changes sent.\nIn LightCraft once the home PC applies them."))
            }.onFailure {
                say("warn", L.t("Modifiche salvate sul telefono: partono appena il NAS è raggiungibile.",
                    "Changes kept on the phone: they will be sent as soon as the NAS can be reached."))
            }
        }
    }

    /** Selezione multipla (id delle foto): si entra con la pressione lunga o con «Seleziona» nelle opzioni. */
    var selected by mutableStateOf(setOf<Int>())
    var selectMode by mutableStateOf(false)
    val selecting: Boolean get() = selectMode || selected.isNotEmpty()

    fun toggleSelect(id: Int) {
        selected = if (id in selected) selected - id else selected + id
    }

    fun selectAll() {
        selected = cells().map { it.photo.id }.toSet()
    }

    fun clearSelection() {
        selected = emptySet()
        selectMode = false
    }

    /** Scarica sul telefono le foto indicate (originale o JPEG), in background. */
    fun download(ids: Collection<Int>, jpeg: Boolean) {
        val lib = index?.library ?: return
        DownloadService.start(getApplication(), lib, ids, jpeg)
        say("info", L.t("Download di ${ids.size} foto avviato.\nIn ${DownloadService.FOLDER.trimEnd('/')}.",
            "Downloading ${ids.size} photos.\nTo ${DownloadService.FOLDER.trimEnd('/')}."))
        clearSelection()
    }

    /**
     * Pile aperte (id), ricordate per libreria anche chiudendo l'app. La prima volta che si apre una libreria: quelle
     * aperte anche in LightCraft.
     */
    private var expandedNow by mutableStateOf(setOf<Int>())
    var expanded: Set<Int>
        get() = expandedNow
        set(v) {
            expandedNow = v
            val lib = index?.library ?: return
            uiPrefs().edit().putStringSet(EXPANDED_KEY + lib, v.map { it.toString() }.toSet()).apply()
        }

    private fun uiPrefs() = getApplication<Application>().getSharedPreferences("library_ui", android.content.Context.MODE_PRIVATE)

    /** Le pile aperte l'ultima volta in questa libreria, o null se non è mai stata aperta. */
    private fun savedExpanded(lib: String): Set<Int>? =
        uiPrefs().getStringSet(EXPANDED_KEY + lib, null)?.mapNotNull { it.toIntOrNull() }?.toSet()

    val filtering: Boolean
        get() = filterCount > 0

    /** Quanti filtri sono attivi (la ricerca per soggetto non conta: ha il suo campo). */
    val filterCount: Int
        get() = listOf(stars != StarFilter.ANY, flag.isNotEmpty(), text.isNotBlank(), camera.isNotEmpty(),
            dateFrom != null || dateTo != null, fileType.isNotEmpty(), copies.isNotEmpty()).count { it } + labels.size

    /** Quanti filtri sono attivi tra quelli che stanno solo nel pannello "Tutti i filtri". */
    val advancedCount: Int
        get() = listOf(dateFrom != null || dateTo != null, labels.isNotEmpty(), camera.isNotEmpty(), flag.isNotEmpty(),
            fileType.isNotEmpty(), copies.isNotEmpty()).count { it }

    fun clearFilters() {
        stars = StarFilter.ANY; flag = ""; labels = emptySet(); text = ""; camera = ""; dateFrom = null; dateTo = null
        fileType = ""; copies = ""
    }

    /** Il campo "Cerca" sempre visibile: per soggetto (IA) se la libreria ha il catalogo, altrimenti nel testo. */
    var searchField: String
        get() = if (aiAvailable) aiText else text
        set(v) { if (aiAvailable) aiText = v else text = v }

    val cameras: List<String> get() = index?.photos?.map { it.camera }?.filter { it.isNotEmpty() }?.distinct()?.sorted() ?: emptyList()

    /** Il NAS e la cartella delle librerie sono impostati. */
    val configured: Boolean get() = settings.nas.complete && settings.libFolder.isNotEmpty()

    private val share: String get() = settings.libShare.ifEmpty { settings.nasShare }

    /** La cartella delle librerie sul NAS (trovata all'ultimo aggiornamento; prima, quella delle versioni recenti). */
    private var rootFound: String? = null
    val libRoot: String get() = rootFound ?: LibraryStore.defaultRoot(settings.libFolder)
    val libShare: String get() = share

    /** Le anteprime preparate dal PC (tutte le foto, o le sole ritoccate con un PresetCraftAppLicator vecchio). */
    var previews by mutableStateOf(LibraryStore.Previews()); private set

    /** Foto ritoccate in LightCraft (matita e «Originale»): id → firma della loro anteprima. */
    var developed by mutableStateOf<Map<Int, String>>(emptyMap()); private set

    private fun showPreviews(p: LibraryStore.Previews) {
        previews = p
        developed = p.sigs.filterKeys { it in p.edited }
        refreshHeld()
    }

    /**
     * Foto sviluppate sul telefono, già applicate dal PC ma senza ancora la sua anteprima nuova: si continua a vedere
     * l'immagine del telefono (altrimenti per un po' si rivedrebbe la foto com'era prima della modifica).
     */
    var heldPending by mutableStateOf<Set<Int>>(emptySet()); private set

    private fun refreshHeld() {
        val idx = index ?: return
        val waiting = edits.filterValues { it.develop != null }.keys
        val held = runCatching { DevelopPending.held(getApplication(), idx.library, previews.sigs, waiting, idx.byId.keys) }
            .getOrDefault(emptySet())
        if (held != heldPending) { heldPending = held; pendingVersion++ }
    }

    /** Come si vede la galleria (ricordato nelle impostazioni del telefono). */
    var gridMode by mutableStateOf(settings.libGrid); private set
    var gridSize by mutableStateOf(settings.libSize); private set
    var segment by mutableStateOf(settings.libSegment); private set
    var segmentBy by mutableStateOf(settings.libSegmentBy); private set
    fun setGrid(mode: String) { gridMode = mode; settings.libGrid = mode }
    fun setSize(size: Int) { gridSize = size.coerceIn(1, 5); settings.libSize = gridSize }
    fun setSegmented(on: Boolean) { segment = on; settings.libSegment = on }
    fun setSegmentKind(kind: String) { segmentBy = kind; settings.libSegmentBy = kind }

    /** L'ultima foto vista nel visualizzatore (evidenziata nella griglia) e quando lo si è chiuso. */
    var lastViewed by mutableStateOf<Int?>(null)
    var lastViewedAt by mutableStateOf(0L)

    /** Nel visualizzatore: l'anteprima della fotocamera (com'era allo scatto) invece di quella sviluppata. */
    var showOriginal by mutableStateOf(false)

    init {
        // le copie delle anteprime fatte con un modo vecchio si tolgono, quelle grandi si tengono entro un limite
        viewModelScope.launch(Dispatchers.IO) { RemotePreview.cleanup(getApplication()) }
        if (current.isNotEmpty()) openCached(current)
    }

    private fun openCached(name: String) {
        viewModelScope.launch {
            val idx = withContext(Dispatchers.IO) { LibraryStore.load(getApplication(), name) }
            if (idx != null && current == name) show(idx)
        }
    }

    /** L'indice com'è arrivato dal PC (senza le copie virtuali in attesa, aggiunte in [index]). */
    private var rawIndex: LibIndex? = null

    private fun show(idx: LibIndex) {
        val sameLibrary = index?.library == idx.library
        rawIndex = idx
        index = idx
        showPreviews(LibraryStore.previewList(getApplication(), idx.library))
        if (!sameLibrary) loadAiLocal(idx.library)
        if (!sameLibrary) expanded = savedExpanded(idx.library) ?: idx.stacks.filter { !it.collapsed }.map { it.id }.toSet()
        // le modifiche che la libreria di casa ormai contiene sono arrivate: si tolgono
        val stored = LibraryEdits.load(getApplication(), idx.library)
        val made = DevelopStore.copies(getApplication(), idx.library)
        // sviluppo arrivato anche quando a casa la foto ha proprio le impostazioni mandate dal telefono: con «Togli le
        // modifiche del telefono» (o una foto rimessa com'era) la firma torna quella di partenza e da sola non basta
        val devIds = stored.filter { it.value.develop != null && it.value.copy == null && it.key >= 0 }.keys
        val homeDev = if (devIds.isEmpty()) emptyMap() else DevelopStore.entries(getApplication(), idx.library, devIds)
        val sameAsHome = devIds.filter { id ->
            val h = homeDev[id] ?: return@filter false
            runCatching { jsonSame(h.settings, JSONObject(stored.getValue(id).develop!!.settings)) }.getOrDefault(false)
        }.toSet()
        // una richiesta di ripristino resta finché la foto è ancora nel cestino di casa; una copia virtuale finché il PC
        // non l'ha creata
        val kept = stored.filter { (id, e) ->
            if (e.copy != null) !copySettled(id, e, idx, made)
            // uno sviluppo ancora da inviare non può essere arrivato: resta, a meno che a casa la foto sia già così
            else if (e.develop != null && e.sent == 0L && id !in sameAsHome && id in idx.byId) true
            else idx.byId[id]?.let { !e.settledIn(it, idx.stackOf[id], if (id in sameAsHome) "=" + e.develop?.base else developSig(id, e)) }
                ?: (e.trash == false && id in idx.trashById)
        }
        if (kept.size != stored.size) LibraryEdits.save(getApplication(), idx.library, kept)
        // sviluppo arrivato a casa: la foto sviluppata dal telefono non serve più (arriva l'anteprima del PC)
        // (l'immagine del telefono resta finché il PC non pubblica l'anteprima nuova: vedi refreshHeld)
        edits = kept
        index = withCopies(idx, kept)
        memo = null
        refreshHeld()
    }

    /**
     * La copia virtuale in attesa è arrivata: il PC l'ha creata (token in develop.json) e ha ricevuto anche l'ultima
     * modifica fatta qui; la sua immagine passa alla copia vera. Una copia tolta prima che partisse non serve più.
     */
    private fun copySettled(id: Int, e: LibEdit, idx: LibIndex, made: Map<String, Int>): Boolean {
        val c = e.copy ?: return false
        if (e.sent == 0L || e.sent < e.at) return false
        if (e.trash == true) return true
        val real = made[c.token] ?: return false
        if (real in idx.byId) DevelopPending.move(getApplication(), idx.library, id, real)
        return real in idx.byId || real < 0
    }

    /** L'indice con le copie virtuali fatte sul telefono e non ancora create dal PC, subito dopo la loro foto (e nella sua pila). */
    private fun withCopies(idx: LibIndex, kept: Map<Int, LibEdit>): LibIndex {
        val pend = kept.filter { it.value.copy != null && it.value.trash != true }
        DevelopStore.virtual = pend.mapValues { (_, e) -> e.copy!!.parent to e.copy.token }
        if (pend.isEmpty()) return idx
        val extra = HashMap<Int, MutableList<LibPhoto>>()
        for ((id, e) in pend.entries.sortedByDescending { it.key }) {
            val p = idx.byId[e.copy!!.parent] ?: continue
            extra.getOrPut(p.id) { mutableListOf() } += p.copy(id = id, copyOf = p.id, copyName = e.copy.name, faces = emptyList(), edited = false)
        }
        if (extra.isEmpty()) return idx
        val photos = idx.photos.flatMap { listOf(it) + extra[it.id].orEmpty() }
        val stacks = idx.stacks.map { s ->
            if (s.photos.none { it in extra }) s else s.copy(photos = s.photos.flatMap { listOf(it) + extra[it].orEmpty().map { f -> f.id } })
        }
        return LibIndex(idx.library, idx.updated, idx.drives, photos, stacks, idx.trash)
    }

    /** Il nome proposto per una nuova copia virtuale della foto: «Copia 1», «Copia 2»… (il primo libero). */
    fun nextCopyName(parent: Int): String {
        val names = index?.photos?.filter { it.copyOf == parent }?.map { it.copyName }?.toSet().orEmpty()
        var n = names.size + 1
        while ("Copia $n" in names) n++
        return "Copia $n"
    }

    /**
     * Crea una copia virtuale della foto (o della foto da cui nasce, se è già una copia): compare subito, com'era la foto
     * all'importazione (nessun ritocco), e si può già sviluppare anche a PC spento; il PC la crea in LightCraft quando
     * applica le modifiche.
     */
    fun createCopy(photoId: Int, name: String) {
        val idx = rawIndex ?: return
        val parent = index?.byId?.get(photoId)?.let { it.copyOf ?: it.id } ?: return
        if (parent < 0) return
        viewModelScope.launch {
            val ctx: Application = getApplication()
            val (ready, cur) = withContext(Dispatchers.IO) { DevelopStore.hasFirst(ctx, idx.library) to DevelopStore.entry(ctx, idx.library, parent) }
            if (!ready || cur == null) {
                say("warn", L.t("Per le copie virtuali dal telefono serve PresetCraftAppLicator 1.30 (o più nuovo) sul PC, che abbia già pubblicato la libreria.",
                    "Virtual copies from the phone need PresetCraftAppLicator 1.30 (or newer) on the PC, after it has published the library."))
                return@launch
            }
            val clean = withContext(Dispatchers.IO) { DevelopStore.first(ctx, idx.library, parent) } ?: cur.settings
            val token = java.util.UUID.randomUUID().toString()
            var id = -((System.currentTimeMillis() / 1000) % 2_000_000_000L).toInt() - 1
            while (id in edits) id--
            val label = name.trim().ifEmpty { nextCopyName(parent) }
            edit(listOf(id)) { LibEdit(copy = CopyReq(token, parent, label), develop = DevelopEdit(clean.toString(), "copy:$token")) }
            index = withCopies(idx, edits)
            memo = null
            renderPending(listOf(id), emptyMap())
            say("ok", L.t("Copia virtuale «$label» creata: la trovi accanto alla foto, com'era all'importazione. In LightCraft quando il PC di casa applica le modifiche.",
                "Virtual copy «$label» created: it's next to the photo, as it was when imported. In LightCraft once the home PC applies the changes."))
        }
    }

    /**
     * Aggiorna l'elenco delle librerie sul NAS e (se cambiato) l'indice di quella scelta. `background`: controllo
     * automatico mentre la Libreria è aperta (si scarica solo ciò che è cambiato; nessun avviso se il NAS non risponde).
     */
    fun refresh(quiet: Boolean = true, background: Boolean = false) {
        if (!configured) return
        // già in corso (l'aggiornamento automatico): il tondo del gesto resta finché non finisce
        if (loading) { if (!quiet) pulling = true; return }
        val cfg = settings.nas
        viewModelScope.launch {
            loading = true
            pulling = !quiet
            val result = runCatching {
                val (root, names) = LibraryStore.list(cfg, share, settings.libFolder)
                rootFound = root
                if (names != libraries) libraries = names
                val name = current.takeIf { it in names } ?: names.firstOrNull() ?: ""
                if (name.isNotEmpty()) {
                    val fresh = LibraryStore.download(getApplication(), cfg, share, libRoot, name)
                    val idx = withContext(Dispatchers.IO) { LibraryStore.load(getApplication(), name) }
                    if (fresh && idx != null && index?.library == idx.library) showPreviews(LibraryStore.previewList(getApplication(), name))
                    if (current != name) { current = name; settings.library = name; index = null; clearFilters() }
                    if (idx != null && (index == null || index?.updated != idx.updated || index?.library != idx.library)) show(idx)
                    syncAi(name)
                }
                names
            }
            loading = false
            pulling = false
            result.onSuccess { names ->
                if (names.isEmpty() && !background) say("warn", L.t("Nessuna libreria nella cartella del NAS: in PresetCraftAppLicator, Importazione automatica › Librerie da consultare sul telefono.",
                    "No library in the NAS folder: in PresetCraftAppLicator, Automatic import › Libraries to browse on the phone."))
                else if (!quiet) say("ok", L.t("Libreria aggiornata.", "Library updated."))
                sendPending()
            }.onFailure { e ->
                if (background) return@onFailure
                if (index != null) say("warn", L.t("NAS non raggiungibile: mostro l'ultima copia della libreria sul telefono.",
                    "NAS not reachable: showing the last copy of the library on the phone."))
                else say("error", L.t("NAS non raggiungibile: ", "NAS not reachable: ") + (e.message ?: e.javaClass.simpleName))
            }
        }
    }

    fun choose(name: String) {
        if (name == current && index != null) return
        current = name
        settings.library = name
        index = null
        clearFilters()
        aiText = ""
        clearSelection()
        openCached(name)
        refresh()
    }

    private fun say(level: String, text: String) {
        messageLevel = level
        message = text
        Notices.post(level, text)
    }

    // ---------------------------------------------------------------- celle della griglia

    /** Una cella: la foto, la sua pila (se ne ha una), se è la copertina e se la pila è aperta. */
    data class Cell(val photo: LibPhoto, val stack: LibStack?, val cover: Boolean, val open: Boolean)

    private var memo: Pair<List<Any?>, List<Cell>>? = null

    private fun matches(p: LibPhoto, useText: Boolean = true): Boolean {
        if (stars != StarFilter.ANY) {
            if (stars.exact && p.rating != stars.min) return false
            if (!stars.exact && p.rating < stars.min) return false
        }
        if (flag.isNotEmpty() && p.flag != flag) return false
        if (labels.isNotEmpty() && p.label.lowercase() !in labels) return false
        if (camera.isNotEmpty() && p.camera != camera) return false
        if (fileType.isNotEmpty() && fileTypeOf(p.name) != fileType) return false
        if (copies.isNotEmpty() && (p.copyOf != null) != (copies == "copies")) return false
        if (dateFrom != null || dateTo != null) {
            val d = runCatching { LocalDate.parse(p.captured.take(10)) }.getOrNull() ?: return false
            if (dateFrom != null && d < dateFrom) return false
            if (dateTo != null && d > dateTo) return false
        }
        val q = if (useText) text.trim().lowercase() else ""
        if (q.isNotEmpty() && listOf(p.name, p.title, p.caption, p.copyName).none { it.lowercase().contains(q) } &&
            p.keywords.none { it.lowercase().contains(q) } && p.people.none { it.lowercase().contains(q) }) return false
        return true
    }

    /**
     * Le celle in ordine di scatto (dalla più recente). Senza filtri le pile si mostrano come in LightCraft: la copertina
     * con il numero di foto, e se la pila è aperta le altre subito dopo. Con un filtro si vedono le foto che corrispondono.
     */
    fun cells(): List<Cell> {
        val idx = index ?: return emptyList()
        val key = listOf(idx, stars, flag, labels, text, aiText, camera, dateFrom, dateTo, fileType, copies, expanded, edits, aiActive,
            aiScores, aiScoresFor, aiShowMore)
        memo?.let { (k, v) -> if (k == key) return v }
        val stackOf = stackMap(idx)
        stacksNow = stackOf
        val ordered = idx.photos.map { effective(it) }
            .sortedWith(compareByDescending<LibPhoto> { it.captured }.thenByDescending { it.id })
        val out = ArrayList<Cell>()
        aiFound = null
        val scores = aiScores
        if (aiActive && aiScoresFor != aiText.trim()) {
            // la frase scritta non è ancora stata cercata: niente risultati di una ricerca precedente
        } else if (aiActive && scores != null) {
            // per soggetto: le più somiglianti prima; dello stesso scatto in due formati (DNG + JPG) solo una. Solo quelle
            // vicine alla migliore e sopra una soglia minima: se il soggetto non c'è, nessun risultato (non 150 a caso)
            val seen = HashSet<String>()
            // solo tra le foto rimaste dopo i filtri (stelle, parole chiave, date…): la ricerca scava in quel gruppo
            val candidates = ordered.filter { edits[it.id]?.trash != true && it.id in scores && matches(it) }
            // soglia che si adatta alla ricerca: fissa, ma mai troppo sotto le 5 foto migliori (le ricerche con persone
            // hanno punteggi più alti per tutte le foto con persone: senza, «donna con il cappello» darebbe 600 foto)
            // le 5 migliori si contano nel gruppo filtrato: altrimenti foto giuste ma meno somiglianti delle migliori
            // di tutta la libreria (fuori dal filtro) restano sotto la soglia e il filtro non trova niente
            val visual = aiVisual
            val top5 = candidates.mapNotNull { visual[it.id] ?: scores[it.id] }.filter { it > -1f }
                .sortedDescending().take(5).let { if (it.isEmpty()) 0f else it.average().toFloat() }
            val normal = maxOf(minAiScore(), top5 - AI_BAND)
            val more = maxOf(minAiScoreMore(), top5 - AI_BAND_MORE)
            val cutoff = if (aiShowMore) more else normal
            aiMore = if (aiShowMore) 0 else candidates.count { scores.getValue(it.id) in more..<normal }
            candidates.asSequence()
                .filter { scores.getValue(it.id) >= cutoff }
                .sortedByDescending { scores.getValue(it.id) }
                .filter { p ->
                    // tutte le foto che corrispondono, anche della stessa pila (una pila è spesso una serie dello stesso
                    // soggetto: la Giulia, la piscina); si toglie solo lo stesso scatto in due formati (DNG + JPG)
                    seen.add(p.name.substringBeforeLast('.').lowercase() + "|" + p.copyName)
                }
                .take(AI_RESULTS)
                .forEach { out += Cell(it, stackOf[it.id], cover = false, open = false) }
            aiFound = out.size
        } else if (filtering) {
            for (p in ordered) if (edits[p.id]?.trash != true && matches(p)) out += Cell(p, stackOf[p.id], cover = false, open = false)
        } else {
            for (p in ordered) {
                if (edits[p.id]?.trash == true) continue // nel cestino (in attesa del PC)
                val s = stackOf[p.id]
                if (s == null) { out += Cell(p, null, cover = false, open = false); continue }
                if (s.photos.first() != p.id) continue // le altre foto della pila stanno dopo la copertina
                val open = s.id in expanded
                out += Cell(p, s, cover = true, open = open)
                if (open) s.photos.drop(1).mapNotNull { idx.byId[it] }.filter { edits[it.id]?.trash != true }
                    .forEach { out += Cell(effective(it), s, cover = false, open = true) }
            }
        }
        memo = key to out
        return out
    }

    /**
     * Punteggio minimo per essere tra i risultati, misurato sulle foto vere con MetaCLIP 2 giant e "una foto di …":
     * piscina, donna con il cappello, motorino rosso, auto d'epoca hanno le foto giuste fin verso 0,19-0,20; sotto
     * prevalgono quelle che non c'entrano. "Mostra anche le meno somiglianti" scende a 0,175.
     */
    private fun minAiScore(): Float = if (aiManifest?.optString("model") == "metaclip2-giant") AI_MIN else 0.15f
    private fun minAiScoreMore(): Float = if (aiManifest?.optString("model") == "metaclip2-giant") AI_MIN_MORE else 0.13f

    companion object {
        private val RAW = setOf("dng", "cr2", "cr3", "crw", "nef", "nrw", "arw", "srf", "orf", "rw2", "raf", "pef", "srw", "x3f", "3fr", "iiq")

        /** "raw", "jpeg", "tiff" o "altro" dall'estensione del file. */
        fun fileTypeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
            in RAW -> "raw"
            "jpg", "jpeg" -> "jpeg"
            "tif", "tiff", "psd" -> "tiff"
            else -> "altro"
        }

        /** Nelle preferenze «library_ui»: le pile aperte di ogni libreria. */
        private const val EXPANDED_KEY = "expanded:"
        /** Al massimo quanti risultati mostra la ricerca per soggetto. */
        const val AI_RESULTS = 600
        /** Quanto sale una foto con tutte le parole cercate nella descrizione (provato sulle foto vere: 0,04). */
        const val AI_DESC_BONUS = 0.04f
        /** Pausa di scrittura prima di cercare (con il modello veloce una ricerca costa ~0,1 s). */
        const val AI_PAUSE_MS = 350L
        /** Preposizioni con cui può cominciare il resto della frase dopo un nome. */
        val PREPOSITIONS = setOf("a", "al", "allo", "alla", "ai", "agli", "alle", "in", "nel", "nella", "nei", "sul",
            "sulla", "sui", "da", "dal", "dalla", "su", "per", "tra", "fra", "at", "in", "on", "with")
        /** Ogni quanto, con la Libreria aperta, si guarda se sul NAS è cambiato qualcosa (pochi byte se niente). */
        const val AUTO_REFRESH_MS = 60_000L
        /** Lettere minime per cercare mentre si scrive ("ga", "t" danno risultati a caso). */
        const val AI_MIN_CHARS = 3
        const val AI_MIN = 0.19f
        const val AI_MIN_MORE = 0.175f
        /** Quanto sotto la media delle 5 migliori si può stare (e con "meno somiglianti"). */
        const val AI_BAND = 0.05f
        const val AI_BAND_MORE = 0.065f
    }

    fun toggle(stack: LibStack) {
        if (stack.restored && stack.id !in seenRestored) markRestoredSeen(stack.id)
        expanded = if (stack.id in expanded) expanded - stack.id else expanded + stack.id
        toggledStack = stack.id
        toggledAt = System.currentTimeMillis()
    }

    /** L'ultima pila aperta o chiusa, e quando: le sue foto entrano in scena con un'animazione. */
    var toggledStack by mutableStateOf<Int?>(null); private set
    var toggledAt by mutableStateOf(0L); private set
}
