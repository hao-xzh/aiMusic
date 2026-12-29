package app.pipo.nativeapp.data.agent.runtime

import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.NativeTrackJson
import app.pipo.nativeapp.data.AiQueueContinuationSnapshot
import app.pipo.nativeapp.data.PipoRepository
import app.pipo.nativeapp.data.agent.domain.ActionExecutionResult
import app.pipo.nativeapp.data.agent.domain.CommittedQueueSummary
import app.pipo.nativeapp.data.agent.domain.PlannedAction
import app.pipo.nativeapp.data.agent.domain.PlayMode
import app.pipo.nativeapp.data.agent.domain.QueueValidation
import app.pipo.nativeapp.data.agent.domain.QueueRequirementIssue
import app.pipo.nativeapp.data.agent.domain.TrackRequirement
import app.pipo.nativeapp.data.agent.domain.TrackPlacement
import org.json.JSONArray
import org.json.JSONObject

/** Durable execution facts. Restoring these never executes the underlying action. */
internal object StudioReceiptCodec {
    fun requirement(value: TrackRequirement): JSONObject = JSONObject()
        .put("title", value.title).put("artist", value.artist)
        .put("placement", value.placement.name)

    fun readRequirement(row: JSONObject) = TrackRequirement(row.getString("title"), string(row, "artist"),
        TrackPlacement.valueOf(row.getString("placement")))

    fun play(value: PlannedAction.PlayTracks, userText: String, plannerRaw: String): JSONObject = JSONObject()
        .put("actionId", value.actionId).put("mode", value.mode.name)
        .put("tracks", JSONArray(value.tracks.map(::track)))
        .put("goal", AiQueueContinuationSnapshot(value.primaryGoal, userText, plannerRaw).toJson())
        .put("continuous", value.continuous?.let { source ->
            (source.snapshot() ?: AiQueueContinuationSnapshot(value.primaryGoal, userText, plannerRaw)).toJson()
        })
        .put("target", value.target?.let(::requirement)).put("similar", value.similar)
        .put("jumpToInserted", value.jumpToInserted).put("preserveCurrent", value.preserveCurrent)
        .put("desiredCount", value.desiredCount)

    fun readPlay(row: JSONObject, repository: PipoRepository): PlannedAction.PlayTracks {
        val tracks = objects(row.getJSONArray("tracks")).map(::readTrack)
        val goal = requireNotNull(AiQueueContinuationSnapshot.fromJson(row.getJSONObject("goal")))
        val continuation = row.optJSONObject("continuous")?.let {
            requireNotNull(AiQueueContinuationSnapshot.fromJson(it)).restoreSource(repository, null, tracks)
        }
        return PlannedAction.PlayTracks(row.getString("actionId"), PlayMode.valueOf(row.getString("mode")),
            tracks, continuation, goal.goal, row.optJSONObject("target")?.let(::readRequirement),
            row.getBoolean("similar"), row.getBoolean("jumpToInserted"), row.getBoolean("preserveCurrent"),
            desiredCount = row.optInt("desiredCount").takeIf { it > 0 })
    }

    fun validation(value: QueueValidation): JSONObject = JSONObject()
        .put("passed", value.passed).put("messages", JSONArray(value.messages))
        .put("primarySatisfied", value.primarySatisfied).put("mustIncludeSatisfied", value.mustIncludeSatisfied)
        .put("closerSatisfied", value.closerSatisfied).put("matchedAcceptedIds", JSONArray(value.matchedAcceptedIds))
        .put("missingRequirements", JSONArray(value.missingRequirements.map { issue ->
            JSONObject().put("requirement", requirement(issue.requirement)).put("placement", issue.placement)
                .put("stage", issue.stage).put("candidates", JSONArray(issue.candidates.map(::track)))
        }))

    fun readValidation(row: JSONObject) = QueueValidation(row.getBoolean("passed"), strings(row.optJSONArray("messages")),
        row.getBoolean("primarySatisfied"), row.getBoolean("mustIncludeSatisfied"), row.getBoolean("closerSatisfied"),
        objects(row.optJSONArray("missingRequirements")).map { issue ->
            QueueRequirementIssue(readRequirement(issue.getJSONObject("requirement")), issue.getString("placement"),
                issue.getString("stage"), objects(issue.getJSONArray("candidates")).map(::readTrack))
        }, strings(row.optJSONArray("matchedAcceptedIds")))

    fun track(value: NativeTrack): JSONObject = NativeTrackJson.encode(value,
        includeStreamUrl = value.streamUrl.startsWith("file:") || value.streamUrl.startsWith("content:"))
        .put("streamCacheKey", value.streamCacheKey)

    fun readTrack(value: JSONObject): NativeTrack = requireNotNull(NativeTrackJson.decode(value, includeStreamUrl = true))
        .copy(streamCacheKey = string(value, "streamCacheKey"))

    fun strings(value: JSONArray?): List<String> = value?.let { array ->
        List(array.length()) { array.getString(it) }
    }.orEmpty()

    fun objects(value: JSONArray?): List<JSONObject> = value?.let { array ->
        List(array.length()) { array.getJSONObject(it) }
    }.orEmpty()

    fun string(value: JSONObject, key: String): String? =
        if (value.has(key) && !value.isNull(key)) value.getString(key) else null

    fun result(value: ActionExecutionResult): JSONObject = JSONObject()
        .put("actionId", value.actionId).put("type", value.type).put("success", value.success)
        .put("message", value.message).put("acceptedByPlayer", value.acceptedByPlayer)
        .put("actuallyStarted", value.actuallyStarted).put("tracks", JSONArray(value.tracks.map(::track)))
        .put("queueSnapshot", JSONArray(value.queueSnapshot.map(::track)))
        .put("currentTrack", value.currentTrack?.let(::track)).put("insertedTrack", value.insertedTrack?.let(::track))
        .put("likedTrack", value.likedTrack?.let(::track)).put("playlistName", value.playlistName)
        .put("insert", value.insert).put("similar", value.similar).put("warnings", JSONArray(value.warnings))
        .put("errorMessage", value.errorMessage).put("stationId", value.stationId)
        .put("studioResultId", value.studioResultId)
        .put("committedQueueSummary", value.committedQueueSummary?.let { q ->
            JSONObject().put("requestId", q.requestId).put("queueVersion", q.queueVersion)
                .put("operation", q.operation).put("accepted", q.accepted).put("trackCount", q.trackCount)
                .put("firstTitle", q.firstTitle).put("insertedTitle", q.insertedTitle).put("mixMode", q.mixMode)
                .put("transitionFeel", q.transitionFeel).put("energyCurve", q.energyCurve)
                .put("smoothnessAvg", q.smoothnessAvg).put("validationPassed", q.validationPassed)
                .put("reordered", q.reordered).put("warnings", JSONArray(q.warnings))
        })

    fun readResult(row: JSONObject): ActionExecutionResult = ActionExecutionResult(
        actionId = row.getString("actionId"), type = row.getString("type"), success = row.getBoolean("success"),
        message = row.getString("message"), acceptedByPlayer = row.getBoolean("acceptedByPlayer"),
        actuallyStarted = row.optBoolean("actuallyStarted"), tracks = objects(row.optJSONArray("tracks")).map(::readTrack),
        queueSnapshot = objects(row.optJSONArray("queueSnapshot")).map(::readTrack),
        currentTrack = row.optJSONObject("currentTrack")?.let(::readTrack),
        insertedTrack = row.optJSONObject("insertedTrack")?.let(::readTrack),
        likedTrack = row.optJSONObject("likedTrack")?.let(::readTrack), playlistName = string(row, "playlistName"),
        insert = row.optBoolean("insert"), similar = row.optBoolean("similar"), warnings = strings(row.optJSONArray("warnings")),
        errorMessage = string(row, "errorMessage"), stationId = string(row, "stationId"),
        studioResultId = string(row, "studioResultId"),
        committedQueueSummary = row.optJSONObject("committedQueueSummary")?.let { q ->
            CommittedQueueSummary(q.getString("requestId"), q.getLong("queueVersion"), q.getString("operation"),
                q.getBoolean("accepted"), q.getInt("trackCount"), q.getString("firstTitle"),
                q.optString("insertedTitle"), q.optString("mixMode"), q.optString("transitionFeel"),
                q.optString("energyCurve"), q.optDouble("smoothnessAvg", 1.0), q.optBoolean("validationPassed", true),
                q.optBoolean("reordered"), strings(q.optJSONArray("warnings")))
        },
    )
}
