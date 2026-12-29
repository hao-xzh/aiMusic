package app.pipo.nativeapp.data.studio.local

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.BigInteger
import java.util.ArrayDeque
import java.util.Locale

/** Schema-v1 editing and time conversion shared by the on-device studio tools. */
object LocalStudioProject {
    private const val PPQ = 960L
    private val uuidHex = Regex("[0-9a-fA-F]{32}")
    private val drivePrefix = Regex("^[a-zA-Z]:")
    private val projectFields = mapOf(
        "set_tempo_map" to "tempo_map",
        "set_sections" to "sections",
        "set_project_metadata" to "metadata",
    )
    private val trackFields = mapOf(
        "set_track_instrument" to "instrument",
        "set_track_fx" to "fx",
        "set_track_automation" to "automation",
        "set_track_midi_events" to "midi_events",
    )
    private val itemOperations = setOf("add_clip", "update_clip", "remove_clip", "add_note", "update_note", "remove_note")

    fun create(name: String, sampleRate: Int = 48000, channels: Int = 2, id: String): JSONObject =
        validate(JSONObject().put("schema_version", 1).put("id", id).put("name", name).put("revision", 0)
            .put("sample_rate", sampleRate).put("channels", channels).put("ppq", PPQ)
            .put("tempo_map", JSONArray().put(JSONObject().put("tick", 0).put("bpm", 120)
                .put("numerator", 4).put("denominator", 4)))
            .put("tracks", JSONArray()).put("assets", JSONArray()).put("sections", JSONArray())
            .put("metadata", JSONObject()))

    fun validate(project: JSONObject): JSONObject = normalize(copyValue(project, "project") as JSONObject)

    private fun normalize(project: JSONObject): JSONObject {
        integer(project.opt("schema_version"), "schema_version", 1, 1)
        project.put("id", projectId(text(project.opt("id"), "project.id")))
        text(project.opt("name"), "name")
        integer(project.opt("revision"), "revision", 0)
        integer(project.opt("sample_rate"), "sample_rate", 8_000, 384_000)
        integer(project.opt("channels"), "channels", 1, 2)
        integer(project.opt("ppq"), "ppq", PPQ, PPQ)
        tempoPoints(project.opt("tempo_map"))
        val assets = indexed(default(project, "assets", JSONArray()), "assets")
        assets.values.forEachIndexed { index, asset -> validateAsset(asset, "assets[$index]") }
        val tracks = indexed(default(project, "tracks", JSONArray()), "tracks")
        tracks.values.forEachIndexed { index, track -> validateTrack(track, "tracks[$index]", assets) }
        validateRouting(tracks)
        objectList(default(project, "sections", JSONArray()), "sections").forEachIndexed { index, section ->
            val path = "sections[$index]"
            val start = integer(section.opt("start_tick"), "$path.start_tick", 0)
            if (section.has("length_ticks")) integer(section.opt("length_ticks"), "$path.length_ticks", 1, Long.MAX_VALUE - start)
        }
        jsonObject(default(project, "metadata", JSONObject()), "metadata")
        return project
    }

    internal fun projectId(id: String): String {
        val compact = id.removePrefix("urn:uuid:").removeSurrounding("{", "}").replace("-", "")
        if (!uuidHex.matches(compact)) invalid("project.id", "必须为 UUID")
        return listOf(compact.substring(0, 8), compact.substring(8, 12), compact.substring(12, 16),
            compact.substring(16, 20), compact.substring(20)).joinToString("-").lowercase(Locale.ROOT)
    }

    private fun validateAsset(asset: JSONObject, path: String) {
        val file = text(asset.opt("path"), "$path.path")
        if ('\\' in file || '\u0000' in file || drivePrefix.containsMatchIn(file) ||
            file.split('/').any { it.isEmpty() || it == "." || it == ".." }
        ) invalid("$path.path", "必须是制作数据目录内的相对 POSIX 路径")
        integer(asset.opt("sample_rate"), "$path.sample_rate", 1, Int.MAX_VALUE.toLong())
        integer(asset.opt("channels"), "$path.channels", 1, Int.MAX_VALUE.toLong())
        integer(asset.opt("frames"), "$path.frames", 0)
        jsonObject(default(asset, "metadata", JSONObject()), "$path.metadata")
    }

    private fun validateTrack(track: JSONObject, path: String, assets: Map<String, JSONObject>) {
        val kind = text(default(track, "kind", "audio"), "$path.kind")
        if (kind !in setOf("audio", "midi", "bus")) invalid("$path.kind", "必须为 audio、midi 或 bus")
        text(default(track, "name", kind.replaceFirstChar { it.uppercaseChar() }), "$path.name")
        indexed(default(track, "clips", JSONArray()), "$path.clips").values.forEachIndexed { index, clip ->
            validateClip(clip, "$path.clips[$index]", assets)
        }
        indexed(default(track, "notes", JSONArray()), "$path.notes").values.forEachIndexed { index, note ->
            val notePath = "$path.notes[$index]"
            integer(note.opt("pitch"), "$notePath.pitch", 0, 127)
            validateTimeline(note, notePath)
            integer(default(note, "velocity", 100), "$notePath.velocity", 1, 127)
            integer(default(note, "channel", 0), "$notePath.channel", 0, 15)
        }
        for (field in listOf("midi_events", "fx", "automation", "sends")) {
            objectList(default(track, field, JSONArray()), "$path.$field")
        }
        jsonObject(default(track, "instrument", JSONObject()), "$path.instrument")
        number(default(track, "gain_db", 0.0), "$path.gain_db")
        val pan = number(default(track, "pan", 0.0), "$path.pan")
        if (pan !in -1.0..1.0) invalid("$path.pan", "必须在 -1 到 1 之间")
        boolean(default(track, "mute", false), "$path.mute")
        boolean(default(track, "solo", false), "$path.solo")
        if (track.has("locked")) boolean(track.opt("locked"), "$path.locked")
        text(default(track, "output", "master"), "$path.output")
    }

    private fun validateClip(clip: JSONObject, path: String, assets: Map<String, JSONObject>) {
        val assetId = text(clip.opt("asset_id"), "$path.asset_id")
        val asset = assets[assetId] ?: invalid("$path.asset_id", "引用了不存在的素材")
        val frames = asset.getLong("frames")
        validateTimeline(clip, path)
        val sourceStart = integer(default(clip, "source_start_frame", 0), "$path.source_start_frame", 0, frames)
        val remaining = frames - sourceStart
        integer(default(clip, "source_frame_count", remaining), "$path.source_frame_count", 1, remaining)
        if (number(default(clip, "playback_rate", 1.0), "$path.playback_rate") <= 0) {
            invalid("$path.playback_rate", "必须为正数")
        }
        for (field in listOf("pitch_semitones", "gain_db")) number(default(clip, field, 0.0), "$path.$field")
        for (field in listOf("fade_in_ms", "fade_out_ms")) {
            if (number(default(clip, field, 0.0), "$path.$field") < 0) invalid("$path.$field", "不能小于零")
        }
        boolean(default(clip, "reverse", false), "$path.reverse")
    }

    private fun validateTimeline(item: JSONObject, path: String) {
        val start = integer(default(item, "start_tick", 0), "$path.start_tick", 0)
        integer(item.opt("length_ticks"), "$path.length_ticks", 1, Long.MAX_VALUE - start)
    }

    private fun validateRouting(tracks: Map<String, JSONObject>) {
        val edges = HashMap<String, Set<String>>()
        val incoming = tracks.keys.associateWith { 0 }.toMutableMap()
        for ((id, track) in tracks) {
            val path = "tracks[$id]"
            if (id == "master") invalid("$path.id", "master 是保留输出名称")
            val targets = mutableSetOf<String>()
            val output = track.getString("output")
            if (output != "master") {
                if (output !in tracks) invalid("$path.output", "引用了不存在的音轨")
                targets += output
            }
            track.getJSONArray("sends").objects().forEachIndexed { index, send ->
                val field = "$path.sends[$index]"
                val target = text(send.opt("target_track_id"), "$field.target_track_id")
                if (target !in tracks) invalid("$field.target_track_id", "引用了不存在的音轨")
                number(default(send, "gain_db", 0.0), "$field.gain_db")
                targets += target
            }
            edges[id] = targets
            for (target in targets) incoming[target] = incoming.getValue(target) + 1
        }
        val ready = ArrayDeque(incoming.filterValues { it == 0 }.keys)
        var visited = 0
        while (ready.isNotEmpty()) {
            val id = ready.removeFirst()
            visited += 1
            for (target in edges.getValue(id)) {
                val count = incoming.getValue(target) - 1
                incoming[target] = count
                if (count == 0) ready.addLast(target)
            }
        }
        if (visited != tracks.size) throw LocalStudioException("routing_cycle", "轨道输出和发送形成循环。")
    }

    fun applyOperations(project: JSONObject, operations: JSONArray): JSONObject {
        val edited = validate(project)
        val original = canonicalJson(edited)
        for (index in 0 until operations.length()) {
            try {
                applyOne(edited, jsonObject(copyValue(operations.opt(index), "operations[$index]"), "operations[$index]"))
            } catch (error: LocalStudioException) {
                error.details.put("operation_index", index)
                throw error
            }
        }
        normalize(edited)
        if (original != canonicalJson(edited)) edited.put("revision", nextRevision(edited.getLong("revision")))
        return edited
    }

    private fun applyOne(project: JSONObject, operation: JSONObject) {
        val type = operation.opt("type") as? String ?: operationError("操作类型必须为字符串。")
        val tracks = project.getJSONArray("tracks")
        val assets = project.getJSONArray("assets")
        when (type) {
            "add_track" -> {
                val track = jsonObject(operation.opt("track"), "track")
                default(track, "clips", JSONArray())
                default(track, "notes", JSONArray())
                add(tracks, track, "track")
                return
            }
            "register_asset" -> {
                add(assets, jsonObject(operation.opt("asset"), "asset"), "asset")
                return
            }
            "update_asset", "remove_asset" -> {
                val index = find(assets, operation.opt("asset_id"), "asset")
                if (type == "remove_asset") assets.remove(index) else {
                    val changes = jsonObject(operation.opt("changes"), "changes")
                    if (changes.length() == 0 || changes.keys().asSequence().any { it != "name" && it != "metadata" }) {
                        operationError("素材只能修改 name 和 metadata。")
                    }
                    update(assets.getJSONObject(index), changes)
                }
                return
            }
        }
        projectFields[type]?.let { field ->
            project.put(field, operation.opt(field) ?: JSONObject.NULL)
            return
        }
        if (type !in trackFields && type !in itemOperations &&
            type != "update_track" && type != "remove_track" && type != "set_track_routing"
        ) operationError("未知工程操作类型。")
        val trackIndex = find(tracks, operation.opt("track_id"), "track")
        val track = tracks.getJSONObject(trackIndex)
        val changes = operation.optJSONObject("changes")
        if (track.opt("locked") == true &&
            !(type == "update_track" && changes != null && changes.length() == 1 && changes.opt("locked") == false)
        ) throw LocalStudioException("track_locked", "请先明确解除音轨锁定。", JSONObject().put("track_id", track.getString("id")))
        when (type) {
            "update_track" -> update(track, jsonObject(changes, "changes"))
            "remove_track" -> tracks.remove(trackIndex)
            "set_track_routing" -> {
                if (!operation.has("output") && !operation.has("sends")) operationError("路由需要 output 或 sends。")
                for (field in listOf("output", "sends")) if (operation.has(field)) track.put(field, operation.opt(field))
            }
            in trackFields -> {
                val field = trackFields.getValue(type)
                track.put(field, operation.opt(field) ?: JSONObject.NULL)
            }
            else -> {
                val action = type.substringBefore('_')
                val entity = type.substringAfter('_')
                val items = jsonArray(track.opt("${entity}s"), "track.${entity}s")
                when (action) {
                    "add" -> add(items, jsonObject(operation.opt(entity), entity), entity)
                    "remove" -> items.remove(find(items, operation.opt("${entity}_id"), entity))
                    "update" -> update(items.getJSONObject(find(items, operation.opt("${entity}_id"), entity)),
                        jsonObject(operation.opt("changes"), "changes"))
                }
            }
        }
    }

    private fun add(items: JSONArray, item: JSONObject, kind: String) {
        val id = text(if (item.has("id")) item.opt("id") else newStudioId().also { item.put("id", it) }, "$kind.id")
        if (indexOf(items, id) >= 0) throw LocalStudioException("duplicate_id", "对象 ID 已存在。",
            JSONObject().put("entity", kind).put("id", id))
        items.put(item)
    }

    private fun update(item: JSONObject, changes: JSONObject) {
        if (changes.has("id")) operationError("对象 ID 不能修改。")
        for (field in changes.keys()) item.put(field, changes.get(field))
    }

    private fun find(items: JSONArray, value: Any?, kind: String): Int {
        val id = text(value, "${kind}_id")
        val index = indexOf(items, id)
        if (index < 0) throw LocalStudioException("entity_not_found", "工程中没有指定对象。",
            JSONObject().put("entity", kind).put("id", id))
        return index
    }

    private fun indexOf(items: JSONArray, id: String): Int =
        (0 until items.length()).firstOrNull { items.optJSONObject(it)?.opt("id") == id } ?: -1

    private fun tempoPoints(value: Any?): List<JSONObject> {
        val points = objectList(value, "tempo_map")
        if (points.isEmpty()) invalid("tempo_map", "必须从 tick 0 开始")
        var previous = -1L
        for ((index, point) in points.withIndex()) {
            val field = "tempo_map[$index]"
            val tick = integer(point.opt("tick"), "$field.tick", 0)
            if ((index == 0 && tick != 0L) || tick <= previous) invalid("$field.tick", "必须从零开始并严格递增")
            previous = tick
            if (number(point.opt("bpm"), "$field.bpm") <= 0) invalid("$field.bpm", "必须为正数")
            integer(default(point, "numerator", 4), "$field.numerator", 1)
            val denominator = integer(default(point, "denominator", 4), "$field.denominator", 1)
            if ((denominator and (denominator - 1L)) != 0L) invalid("$field.denominator", "必须为 2 的幂")
        }
        return points
    }

    fun tickToFrame(project: JSONObject, tick: Long, sampleRate: Int = project.getInt("sample_rate")): Long =
        tempoMap(project, sampleRate).tickToFrame(tick)

    fun frameToTick(project: JSONObject, frame: Long, sampleRate: Int = project.getInt("sample_rate")): Long =
        tempoMap(project, sampleRate).frameToTick(frame)

    internal fun tempoMap(project: JSONObject, sampleRate: Int = project.getInt("sample_rate")): TempoMap {
        integer(project.opt("ppq"), "ppq", PPQ, PPQ)
        integer(project.opt("sample_rate"), "sample_rate", 8_000, 384_000)
        if (sampleRate <= 0) invalid("sample_rate", "必须为正整数")
        val points = tempoPoints(copyValue(project.opt("tempo_map"), "tempo_map"))
        return TempoMap(points, sampleRate)
    }

    internal class TempoMap(points: List<JSONObject>, private val sampleRate: Int) {
        private val ticks = points.map { it.getLong("tick") }
        private val timePerTick = points.map { point -> Fraction.of(60, PPQ) / Fraction.of(BigDecimal(point.get("bpm").toString())) }
        private val times: List<Fraction> = buildList {
            add(Fraction.of(0))
            for (index in 1 until ticks.size) add(last() + timePerTick[index - 1] * Fraction.of(ticks[index] - ticks[index - 1]))
        }

        fun tickToFrame(tick: Long): Long {
            if (tick < 0) invalid("tick", "不能小于零")
            val index = floorIndex(ticks.binarySearch(tick))
            val time = times[index] + timePerTick[index] * Fraction.of(tick - ticks[index])
            return (time * Fraction.of(sampleRate.toLong())).rounded("frame")
        }

        fun frameToTick(frame: Long): Long {
            if (frame < 0) invalid("frame", "不能小于零")
            val time = Fraction.of(frame, sampleRate.toLong())
            val index = floorIndex(times.binarySearch(time))
            return (Fraction.of(ticks[index]) + (time - times[index]) / timePerTick[index]).rounded("tick")
        }

        private fun floorIndex(search: Int): Int = if (search >= 0) search else -search - 2
    }

    fun endTick(project: JSONObject): Long {
        var end = 0L
        for (track in project.optJSONArray("tracks").objects()) {
            for (field in listOf("clips", "notes")) {
                for (item in track.optJSONArray(field).objects()) {
                    val start = integer(item.opt("start_tick"), "start_tick", 0)
                    val length = integer(item.opt("length_ticks"), "length_ticks", 1, Long.MAX_VALUE - start)
                    end = maxOf(end, start + length)
                }
            }
        }
        return end
    }

    internal fun nextRevision(revision: Long): Long {
        if (revision == Long.MAX_VALUE) invalid("revision", "超过手机工程修订范围")
        return revision + 1
    }

    private class Fraction private constructor(private val n: BigInteger, private val d: BigInteger) : Comparable<Fraction> {
        operator fun plus(other: Fraction) = create(n * other.d + other.n * d, d * other.d)
        operator fun minus(other: Fraction) = create(n * other.d - other.n * d, d * other.d)
        operator fun times(other: Fraction) = create(n * other.n, d * other.d)
        operator fun div(other: Fraction) = create(n * other.d, d * other.n)
        override fun compareTo(other: Fraction): Int = (n * other.d).compareTo(other.n * d)

        fun rounded(field: String): Long {
            val parts = n.divideAndRemainder(d)
            val rounded = if (parts[1].shiftLeft(1) >= d) parts[0] + BigInteger.ONE else parts[0]
            return try { rounded.longValueExact() } catch (_: ArithmeticException) {
                invalid(field, "超出手机支持的时间坐标范围")
            }
        }

        companion object {
            fun of(value: Long, denominator: Long = 1): Fraction =
                create(BigInteger.valueOf(value), BigInteger.valueOf(denominator))

            fun of(value: BigDecimal): Fraction = if (value.scale() >= 0) {
                create(value.unscaledValue(), BigInteger.TEN.pow(value.scale()))
            } else create(value.unscaledValue() * BigInteger.TEN.pow(-value.scale()), BigInteger.ONE)

            private fun create(numerator: BigInteger, denominator: BigInteger): Fraction {
                val gcd = numerator.gcd(denominator)
                return Fraction(numerator / gcd, denominator / gcd)
            }
        }
    }

    internal fun canonicalJson(value: Any?): String = when (value) {
        is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") { key ->
            JSONObject.quote(key) + ":" + canonicalJson(value.get(key))
        }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonicalJson(value.opt(it)) }
        is String -> JSONObject.quote(value)
        is Boolean, is Byte, is Short, is Int, is Long -> value.toString()
        is Float, is Double -> {
            number(value, "json")
            value.toString()
        }
        null, JSONObject.NULL -> "null"
        else -> invalid("json", "必须包含有限 JSON 数值和标准 JSON 类型")
    }

    private fun copyValue(value: Any?, field: String): Any = when (value) {
        is JSONObject -> JSONObject().also { copy ->
            for (key in value.keys()) copy.put(key, copyValue(value.get(key), "$field.$key"))
        }
        is JSONArray -> JSONArray().also { copy ->
            for (index in 0 until value.length()) copy.put(copyValue(value.opt(index), "$field[$index]"))
        }
        is String, is Boolean, is Byte, is Short, is Int, is Long -> value
        is Float, is Double -> value.also { number(it, field) }
        null, JSONObject.NULL -> JSONObject.NULL
        else -> invalid(field, "必须包含有限 JSON 数值和标准 JSON 类型")
    }

    private fun indexed(value: Any?, path: String): Map<String, JSONObject> {
        val result = LinkedHashMap<String, JSONObject>()
        objectList(value, path).forEachIndexed { index, item ->
            val field = "$path[$index].id"
            val id = text(item.opt("id"), field)
            if (result.put(id, item) != null) invalid(field, "对象 ID 重复")
        }
        return result
    }

    private fun default(parent: JSONObject, key: String, fallback: Any): Any =
        if (parent.has(key)) parent.get(key) else fallback.also { parent.put(key, it) }

    private fun jsonObject(value: Any?, field: String): JSONObject = value as? JSONObject ?: invalid(field, "必须为对象")
    private fun jsonArray(value: Any?, field: String): JSONArray = value as? JSONArray ?: invalid(field, "必须为数组")
    private fun objectList(value: Any?, field: String): List<JSONObject> =
        jsonArray(value, field).let { array -> (0 until array.length()).map { jsonObject(array.opt(it), "$field[$it]") } }

    internal fun text(value: Any?, field: String): String =
        (value as? String)?.takeIf { it.isNotBlank() && Charsets.UTF_8.newEncoder().canEncode(it) }
            ?: invalid(field, "必须是有效的非空 Unicode 文本")

    private fun integer(value: Any?, field: String, minimum: Long, maximum: Long = Long.MAX_VALUE): Long {
        if (value !is Byte && value !is Short && value !is Int && value !is Long) invalid(field, "必须为整数")
        val result = (value as Number).toLong()
        if (result !in minimum..maximum) invalid(field, "超出允许的整数范围")
        return result
    }

    private fun number(value: Any?, field: String): Double =
        (value as? Number)?.toDouble()?.takeIf { it.isFinite() } ?: invalid(field, "必须为有限数值")

    private fun boolean(value: Any?, field: String): Boolean = value as? Boolean ?: invalid(field, "必须为布尔值")

    private fun operationError(message: String): Nothing = throw LocalStudioException("invalid_operation", message)
    private fun invalid(field: String, reason: String): Nothing =
        throw LocalStudioException("invalid_project", "$field $reason。", JSONObject().put("field", field))
}
