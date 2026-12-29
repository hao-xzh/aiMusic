package app.pipo.nativeapp.data.agent.runtime

import org.json.JSONObject
import org.json.JSONArray
import app.pipo.nativeapp.data.dj.station.DjMixGoal
import app.pipo.nativeapp.data.dj.station.DjMixEdit
import app.pipo.nativeapp.data.dj.station.DjBridgeClip
import app.pipo.nativeapp.BuildConfig
import app.pipo.nativeapp.data.CLOUD_SEARCH_SOURCE
import app.pipo.nativeapp.data.MusicProviders

/** Tool availability and parameter contracts, independent from turn control. */
internal object AgentToolCatalog {
    private const val PREPARE_STUDIO_AUDIO = "prepare_mixtape_audio"
    private const val DELIVER_STUDIO_MIXTAPE = "deliver_studio_mixtape"
    private const val PLAY_STUDIO_MIXTAPE = "play_studio_mixtape"
    private const val REFRESH_STUDIO_METADATA = "refresh_studio_mixtape_metadata"
    private const val OPEN_MIXTAPE = "open_mixtape_workbench"
    private const val READ_MIXTAPE = "get_mixtape_workbench"
    private const val CHECK_MIXTAPE = "check_mixtape_order"
    private const val MIXTAPE_TOOL = "publish_mixtape_workbench"
    const val LOAD_PRODUCTION = "load_production_tools"
    val productionTools = setOf(
        "get_studio_capabilities", "studio_tool", PREPARE_STUDIO_AUDIO, DELIVER_STUDIO_MIXTAPE,
        PLAY_STUDIO_MIXTAPE, REFRESH_STUDIO_METADATA, OPEN_MIXTAPE, READ_MIXTAPE, CHECK_MIXTAPE,
        MIXTAPE_TOOL, "inspect_mixtape_audio", "analyze_mixtape_pair", "try_mixtape_transition",
        "get_mixtape_quality",
    )

    fun productionLoader(): JSONObject = functionTool(
        LOAD_PRODUCTION,
        "Load tools and instructions for editing existing recordings, stems, transitions or working with Mixtapes. No playback or editing side effects. Unneeded for ordinary music playback.",
        JSONObject(), emptyList(),
    )
    val executionTools = setOf("playback_tool", "taste_memory", "commit_queue", "skip_current", "like_current", "like_track", "retry_favorite",
        "modify_playlist_current", "create_playlist_from_tracks", MIXTAPE_TOOL, "studio_tool", DELIVER_STUDIO_MIXTAPE, PLAY_STUDIO_MIXTAPE, REFRESH_STUDIO_METADATA)
    private const val FAVORITE_ROUTING_NOTE = "The result reports actual destinations. favorites_only chooses liked songs; otherwise configured language routing applies. Never claim writes absent from receipts."
    fun schemas(): JSONArray = JSONArray()
        .put(functionTool("taste_memory",
            "Search or update durable user music preferences. Search returns source evidence and revision. Write only a stable preference or explicit forget request supported by actual user words; temporary listening requests are not long-term preferences. Writes require expected_revision and verbatim evidence from source_sequence (0=original request; omit=latest user input). For corrections, search relevant memories: directly remember to change liked on the same dimension/value; for replacement with different wording, forget conflicting old keys then remember the new key, using the revision returned by each write. Never forget and re-add the same key from the same source; deletion barriers reject it. Preserve conditions and exceptions; never merely append contradictory rules. Derived playlists/behavior and assistant suggestions are not user evidence. Only claim remembered after success.",
            JSONObject().put("operation", enumSchema("Memory operation", listOf("search", "remember", "forget")))
                .put("query", stringSchema("Relevant preference topic; empty searches the compact preference index"))
                .put("dimension", enumSchema("Preference dimension; listening_style stores natural-language listening preferences for semantic selection, never hard filtering", listOf("artist", "genre", "language", "vocal", "category", "listening_style")))
                .put("value", stringSchema("Specific preference object (up to 80 characters); listening_style is a complete short preference preserving conditions, negation and exceptions (up to 240 characters), not a forced genre or invented acoustic number"))
                .put("key", stringSchema("Exact memory key returned by search, when forgetting"))
                .put("liked", booleanSchema("True preference or false dislike; only for remember"))
                .put("scope", enumSchema("Only durable preferences may be persisted", listOf("long_term")))
                .put("evidence", stringSchema("Verbatim words from the actual source user message"))
                .put("source_sequence", integerSchema("0=initial user request; positive=input sequence from get_execution_context(user_inputs)"))
                .put("expected_revision", integerSchema("Memory revision returned by search"))
                .put("offset", integerSchema("Search offset"))
                .put("limit", integerSchema("Search page size")), listOf("operation")))
        .put(functionTool("playback_tool",
            "Read or operate the real player. state reads the current song, progress, playback/buffering/error, live UI lyrics counts and actual cover-loader status when mounted, plus revision and a bounded queue page; use queue_query/queue_offset/queue_limit for the needed slice. Writes require expected_revision from state and a unique operation_id. Use ordered track_keys for insert/append/replace; anchor_key for stable insertion/movement. For a named song to play next, insert its track_key or ordered track_keys, omit anchor_key and set jump=false. This places the selection immediately after the current song and preserves the existing queue and playback. Use next without track keys for a request to skip to the already queued next song. " +
                (if (BuildConfig.THREE_CHANNELS) "With Apple Music enabled, play and replace also accept one track_key or ordered track_keys from any enabled platform. A queued track_key selects that song in place. The active mixed queue has one revision across playback backends. move and remove apply to tracks other than the current song in that queue. " else "") +
                "A successful applied playback command completes the playback action: report that playback has started without verifying speaker/headphone audibility or waiting for buffering to finish. isPlaying/actually_started are transient player observations, not additional completion gates after applied. Queue-only edits complete the queue action, not playback. Do not add routine audibility disclaimers or extra state checks after success. Accepted/pending is not applied; partial/unknown/failed receipts must be described accurately. Inspect state again when needed to resolve such a result or when the user reports a playback problem.",
            JSONObject().put("operation", enumSchema("Player primitive", listOf("state", "insert", "append", "replace", "remove", "move", "play", "pause", "seek", "set_mode", "next", "previous")))
                .apply {
                    if (BuildConfig.THREE_CHANNELS) {
                        put("platform", enumSchema(
                            "Omit for the current Pipo queue. Use apple to inspect or control a standalone Apple Music session when no mixed Pipo queue exists. In a mixed queue, all platforms share the same state and revision. Select the source through real track keys.",
                            listOf("pipo", MusicProviders.APPLE),
                        ))
                        put("keep_track_sources", booleanSchema("Set true for a new queue if the user explicitly specifies the catalog for the selected tracks"))
                    }
                }
                .put("track_keys", arraySchema("Ordered real track keys from search, selection or player state"))
                .put("anchor_key", stringSchema("Insert/move after this actual queued track; insert defaults to current track"))
                .put("track_key", stringSchema(if (BuildConfig.THREE_CHANNELS)
                    "A single real track key for insert or replace. For play, select an actual queued track or start the selected catalog track; omit to resume."
                    else "A single real track key for insert. For play, selects an actual queued track; omit to resume."))
                .put("expected_revision", integerSchema("Revision returned by the most recent actual player state"))
                .put("position_ms", integerSchema("Absolute seek position in milliseconds"))
                .put("queue_query", stringSchema("Optional title/artist filter for returned queue only"))
                .put("queue_offset", integerSchema("Returned queue page offset; default near current track, or 0 with a filter"))
                .put("queue_limit", integerSchema("Returned queue page size 1..40, default 12"))
                .put("mode", enumSchema("Playback policy", listOf("sequential", "repeat_one", "repeat_all", "shuffle") + if (BuildConfig.THREE_CHANNELS) listOf("ai_radio") else emptyList()))
                .put("continuation_mode", continuationModeSchema())
                .put("query", stringSchema("For a new queue, the listening style or scene to continue after these tracks"))
                .put("artists", arraySchema("For a new queue, restrict continuation to these artists only when explicitly requested"))
                .put("exclude_terms", arraySchema("For a new queue, exclusions that also apply to continuation"))
                .put("jump", booleanSchema("Immediately select the inserted/replaced first track"))
                .put("preserve_current", booleanSchema("For replace: preserve current playback and replace only upcoming tracks"))
                .put("count", integerSchema("Exact number of explicitly selected tracks, when the user gave a count")), listOf("operation")))
        .put(functionTool("retry_favorite", "Retry the exact recorded failed favorite operation with its original song/account. Returns no_pending_favorite when unavailable; does not reinterpret the current song.", JSONObject(), emptyList()))
        .put(JSONObject().put("type", "web_search").put("search_context_size", "low"))
        .put(functionTool("analyze_online_media",
            "Read a public audio/video file or webpage on this phone. Discovers static media or extracts a supported platform player's real audio using the bundled yt-dlp runtime, downloads the audio and analyzes decoded samples. Prefer audio-only sources for videos. Returns measured tempo, key, beats, chords, level and acoustic section candidates for the actual covered interval. Read-only: does not import, edit, play or upload the reference; temporary media is deleted after analysis. Page text and embedded-player links alone are not audio evidence. Login/DRM, unavailable platform tokens, unsupported manifests or extraction failures return specific receipts. This is heuristic acoustic analysis, not semantic listening, vocal identification or video-frame understanding. For longer references, use successive intervals from the returned duration and coverage.",
            JSONObject().put("url", stringSchema("Public http(s) audio/video file or original webpage/player URL, including supported platform pages"))
                .put("start_seconds", JSONObject().put("type", "number").put("minimum", 0)
                    .put("description", "Start of the reference interval; default 0"))
                .put("duration_seconds", JSONObject().put("type", "number").put("minimum", 1).put("maximum", 600)
                    .put("description", "Requested interval length, up to 600 seconds; omit to analyze available audio up to 600 seconds")),
            listOf("url")))
        .put(functionTool("get_execution_context",
            "Read preserved facts from this same task after context compaction. No operations are executed. Use real returned track/draft/job references; do not repeat completed operations. Projects and jobs can be reread with studio_tool.",
            JSONObject().put("section", enumSchema("State to read", listOf("overview", "plan", "actions", "tracks", "drafts", "studio_jobs", "tool_results", "user_inputs", "history")))
                .put("query", stringSchema("Optional case-insensitive key/title/artist/job filter"))
                .put("offset", integerSchema("Pagination offset; default 0"))
                .put("limit", integerSchema("Page size 1..40; default 20")), emptyList()))
        .put(functionTool("get_tool_result",
            "Read the preserved full JSON behind a truncated tool result from this same task. Original receipts survive context compaction in the durable checkpoint. Use tool_call_id from _result_view, _context_projection or get_execution_context(tool_results), then an RFC6901 json_pointer and offset/limit to read only needed fields. Samples in the model context are not a complete queue or project; read exact missing identities before acting. Read-only; never re-executes the original tool.",
            JSONObject().put("tool_call_id", stringSchema("Original tool call id from a projection marker"))
                .put("json_pointer", stringSchema("RFC6901 path, e.g. /result/analysis/bpm; avoid root unless necessary"))
                .put("json_pointers", arraySchema("Optional batch of up to 6 required paths from the same receipt, instead of separate reads").put("maxItems", 6))
                .put("offset", integerSchema("Array/object entry or string character offset, default 0"))
                .put("limit", integerSchema("Array/object entries per page, default 10, maximum 20"))
                .put("max_chars", integerSchema("String page size in Unicode characters, default 2000, range 1..4000")), listOf("tool_call_id")))
        .put(functionTool("get_studio_capabilities",
            "Discover existing-recording editing capabilities. Default returns a compact tool/availability index, not every argument schema. Pass tool_names (up to 6) for the exact tools needed in the next batch; reuse contracts already read. Android local execution needs no pairing; workstation is optional.",
            JSONObject().put("tool_names", arraySchema("Exact tool names whose argument contracts are needed now; omit for the compact index; maximum 6").put("maxItems", 6))
                .put("effect_names", arraySchema("When requesting set_fx_chain: up to 4 effect kinds for exact parameters; omit for available kind names only").put("maxItems", 4)), emptyList()))
        .put(functionTool("studio_tool",
            "Edit existing recordings using the active backend's registered tools. Original composition, MIDI instruments and recording new parts are unavailable. Inspect capabilities once per backend, reuse returned assets/analysis/stems, and batch independent project edits atomically. arrange_stem_handoff applies independently chosen per-stem handoff windows in one operation; write_automation supports exact-frame smooth/equal-power gain_linear curves. Jobs wait durably. Apply results only when requires_apply=true or proposed_operations is nonempty; cached/read-only results need no apply. No arbitrary code, paths, URLs or shell commands.",
            JSONObject().put("tool", stringSchema("Exact name from get_studio_capabilities"))
                .put("project_id", stringSchema("Project UUID; omit to use selected project; new project UUID belongs in arguments_json"))
                .put("expected_revision", JSONObject().put("type", "integer").put("description", "Latest project revision; required for edits/jobs"))
                .put("operation_id", stringSchema("Unique idempotency id; reuse only with exactly the same request"))
                .put("arguments_json", stringSchema("JSON object using that tool's documented arguments"))
                .put("action_complete", booleanSchema("For an optional compound plan: true only if this successful operation completes the entire planned user-level action, not merely an intermediate job"))
                .put("action_id", stringSchema("Corresponding plan action id when a plan exists")), listOf("tool", "arguments_json")))
        .put(functionTool(PREPARE_STUDIO_AUDIO,
            "Prepare a chosen real track's complete, version-pinned audio in the active production workspace (phone storage by default, no computer pairing). Returns a media path and source identity only; does not import, edit, arrange or play.",
            JSONObject().put("track_key", stringSchema("Real track key from search/current queue")), listOf("track_key")))
        .put(functionTool(DELIVER_STUDIO_MIXTAPE,
            "Deliver an already completed and applied render, preview, master or exported audio asset into this chat as a persistent version with audition and play controls. Does not start rendering or playback. Keeps earlier versions for later conversational edits.",
            JSONObject().put("project_id", stringSchema("Project UUID; defaults to this conversation's project"))
                .put("expected_revision", JSONObject().put("type", "integer"))
                .put("asset_id", stringSchema("Applied audio asset UUID from the completed job"))
                .put("job_id", stringSchema("Completed render_preview/render_song/normalize_master/export_deliverables job UUID"))
                .put("title", stringSchema("User-facing version title"))
                .put("preview", booleanSchema("True only for a render_preview excerpt"))
                .put("action_id", stringSchema("Optional compound action id")),
            listOf("expected_revision", "asset_id", "job_id", "title")))
        .put(functionTool(PLAY_STUDIO_MIXTAPE,
            "Play a delivered audio version from this conversation as a chapter queue in the main player when source mapping is available. Each song interval uses the same authored mix file, with previous/next and direct song selection; no re-rendering. Use when playback is requested; delivery alone already provides audition/play buttons. Does not regenerate or edit audio.",
            JSONObject().put("result_id", stringSchema("Delivered result UUID; omit for this conversation's latest version"))
                .put("action_id", stringSchema("Optional compound action id")), emptyList()))
        .put(functionTool(REFRESH_STUDIO_METADATA,
            "Repair a delivered Mixtape's source cover and synchronized lyric timeline from its saved render snapshot. Use for missing cover/lyrics. Updates the existing version without rendering, replacing audio, restarting playback or seeking. Returns mapping status; lyrics still depend on the real source lyric service.",
            JSONObject().put("result_id", stringSchema("Delivered result UUID; omit for this conversation's latest version")), emptyList()))
        .put(functionTool(
            "plan_actions",
            "Optionally track a compound request as user-level actions. If you use a plan, include all requested outcomes and reference its action IDs when executing. You decide the tools and order used to accomplish each action.",
            JSONObject().put("actions", JSONObject().put("type", "array").put("items",
                JSONObject().put("type", "object").put("properties", JSONObject()
                    .put("id", stringSchema("Unique action id, e.g. a1"))
                    .put("tool", stringSchema("Optional implementation tool; goals do not require a fixed tool"))
                    .put("description", stringSchema("What the user requested, including exact target and timing")))
                    .put("required", JSONArray(listOf("id", "description"))))),
            listOf("actions"),
        ))
        .put(functionTool("list_playlists", "Find real user playlists. Filter by query and optionally platform; returns a bounded page with next_offset. Do not enumerate all playlists when a name is known.",
            JSONObject().put("query", stringSchema("Playlist name substring; omit for index"))
                .put("platform", enumSchema("Named music platform", listOf(MusicProviders.NETEASE, MusicProviders.QQ)))
                .put("offset", integerSchema("Page offset, default 0"))
                .put("limit", integerSchema("Page size 1..40, default 20")), emptyList()))
        .put(
            functionTool(
                "get_playlist_tracks",
                "Load real tracks from a playlist/cloud disk. Use before committing a named playlist.",
                JSONObject()
                    .put("playlist_name", stringSchema("Playlist name, e.g. 我的网盘"))
                    .put("playlist_id", stringSchema("Playlist id from list_playlists when known"))
                    .put("platform", enumSchema("Only when the user names a platform (QQ 音乐 = qq, 网易云 = netease)", listOf(MusicProviders.NETEASE, MusicProviders.QQ)))
                    .put("query", stringSchema("Optional title/artist substring within this playlist"))
                    .put("offset", integerSchema("Page offset, default 0"))
                    .put("limit", integerSchema("Page size 1..50, default 20")),
                emptyList(),
            ),
        )
        .put(
            functionTool(
                "search_tracks",
                "Search enabled public catalogs and the signed-in NetEase cloud disk by default in one call. A close match from any source takes precedence over fuzzy results. Prefer preferred_platform for equivalent tracks. Read search_source and matching_sources to identify where a track was found. A source in unavailable_sources could not be searched; a source in no_match_sources returned no matching songs. Avoid low_selection_priority results for open selection. Use cloud disk keys for playback_tool and commit_queue. " +
                    (if (BuildConfig.THREE_CHANNELS) "Use Apple Music (apple) keys for playback_tool and commit_queue, including queues spanning platforms. Apple tracks are unavailable to Mixtape, audio production, favorites or playlist tools."
                     else ""),
                JSONObject()
                    .put("query", stringSchema("Search query"))
                    .put("limit", integerSchema("Max results per source, 1-20"))
                    .put("exact_match", booleanSchema("True when matching a track or version explicitly requested by the user. Keeps exact-match ranking ahead of recommendation history."))
                    .put("platform", enumSchema("Set only for a requested platform. netease includes its public catalog and the signed-in cloud disk. netease_cloud limits results to the private cloud disk. Omit to search all enabled sources.",
                        (if (BuildConfig.THREE_CHANNELS) MusicProviders.searchOptions else MusicProviders.nativeSearch).toList() + CLOUD_SEARCH_SOURCE)),
                listOf("query"),
            ),
        )
        .put(
            functionTool(
                "select_tracks",
                "Select and validate real tracks without changing playback. Optional recommendation/resolution engine; you may also search and choose explicit keys yourself. requested_tracks is an ordered exact list when intent_mode=exact_track.",
                queueDraftProperties(),
                listOf("intent_mode"),
            ),
        )
        .put(
            functionTool(
                "commit_queue",
                "Commit a validated draft or explicit track keys to playback. If it fails, observe the reason and repair with more tools.",
                queueCommitProperties(),
                emptyList(),
            ),
        )
        .put(
            functionTool(
                "skip_current",
                "Immediately skip to the next queued track for a plain next-song request. For a named song to play next, use playback_tool insert.",
                JSONObject(), emptyList(),
            ),
        )
        .put(
            functionTool(
                "like_current",
                "Like or unlike the currently playing track. $FAVORITE_ROUTING_NOTE",
                JSONObject()
                    .put("like", booleanSchema("true to like, false to unlike"))
                    .put("track_language", trackLanguageSchema())
                    .put("favorites_only", favoritesOnlySchema()),
                emptyList(),
            ),
        )
        .put(
            functionTool(
                "like_track",
                "Like or unlike a named track after resolving it. $FAVORITE_ROUTING_NOTE",
                JSONObject()
                    .put("like", booleanSchema("true to like, false to unlike"))
                    .put("title", stringSchema("Track title"))
                    .put("artist", stringSchema("Artist hint"))
                    .put("track_language", trackLanguageSchema())
                    .put("favorites_only", favoritesOnlySchema()),
                listOf("title"),
            ),
        )
        .put(
            functionTool(
                "modify_playlist_current",
                "Add/remove the currently playing track to/from a playlist on any connected platform (NetEase, QQ Music).",
                JSONObject()
                    .put("add", booleanSchema("true add, false remove"))
                    .put("playlist_name", stringSchema("Target playlist name, without the platform name"))
                    .put("replace_other_versions", booleanSchema("true when the user says that playlist holds a wrong version of this song: other versions of the same song are removed from it before the current track is added. Make sure the current track is the version the user wants first."))
                    .put("platform", enumSchema("Only when the user names a platform (QQ 音乐 = qq, 网易云 = netease)", listOf(MusicProviders.NETEASE, MusicProviders.QQ))),
                listOf("playlist_name"),
            ),
        )
        .put(
            functionTool(
                OPEN_MIXTAPE,
                "Create, update or resume the chat Mixtape draft for the ongoing task. For a user follow-up changing a published mix, set resume_previous=true to open a new revision, including after publishing in this task. Ordinary repeated opens keep the current workbench. revisionReuse contains the previous published order and exact takeIds already imported into this draft, plus per-pair rejection reasons. Keep those takeIds for unchanged adjacent pairs; render only user-affected or rejected pairs, preserving unchanged notes/timing/edits. previousPublishedWorkbench supplies the prior selected edits; use result_paths or exact saved-result paths for details. Recheck final order, source versions, trim policy and middle-track windows before publishing. Do not immediately get the same snapshot again. You choose the audio edits and final order.",
                JSONObject()
                    .put("resume_previous", booleanSchema("Continue the most recent linked Mixtape in this conversation. Leave false for a new project."))
                    .put("scene", stringSchema("Short faithful description of the current listening request. Use 按我的口味 if the user gave no direction."))
                    .put("artist", stringSchema("One named artist only when the user wants that artist's own songs. Omit for style likeness or multiple artists."))
                    .put("queries", arraySchema("Concrete real artist names or title + artist search terms. For mood/style, use suitable examples rather than generic mood words."))
                    .put("track_keys", arraySchema("Save real track references from this turn for reuse. You decide which tracks belong and how to mix them."))
                    .put("required_track_keys", arraySchema("Only songs the user actually requires. Omit for free selection. Candidate choices are replaceable. On revision omit to retain the existing requirement."))
                    .put("requested_track_count", integerSchema("Exact number of songs only if specified by the user. Omit to preserve an existing requirement; use 0 if the user explicitly removes it.").put("minimum", 0).put("maximum", app.pipo.nativeapp.data.dj.station.DjStationScheduler.MAX_CHAT_MIX_TRACKS))
                    .put("allow_unmixed", booleanSchema("New fusion workbenches default to false: all adjacent pairs need verified takes. Set true only for requested sequential playback, targeted edits with other pairs left alone, or user-authorized partial delivery. Omit on unchanged revisions."))
                    .put("mix_brief", stringSchema("Agreed transition and arrangement directions, including preferences from the user's current follow-up and their earlier still-applicable requests."))
                    .put("goals", JSONObject().put("type", "array")
                        .put("description", "Complete current requirements, retaining earlier still-applicable goals. Omit on an unchanged retry. Only remove a previous goal when the user cancels it. Technical evidence does not prove subjective quality.")
                        .put("items", JSONObject().put("type", "object").put("additionalProperties", false)
                            .put("required", JSONArray(listOf("description", "evidence")))
                            .put("properties", JSONObject()
                                .put("description", stringSchema("Short faithful requirement in the user's language"))
                                .put("evidence", enumSchema("Use generated_bridge only for newly composed notes; track_order compares the saved track_keys sequence (search before opening); qualitative for mood or perceived improvement", DjMixGoal.evidenceTypes))
                                .put("transition_index", integerSchema("Zero-based transition targeted by generated_bridge; required for a multi-transition mix. First=0, second=1.").put("minimum", 0).put("maximum", 78)))))
                    .put("allow_trim_intro", booleanSchema("Default true. Set false when the user wants the original intro preserved."))
                    .put("allow_trim_outro", booleanSchema("Default true. Set false when the user wants the original outro preserved.")),
                emptyList(),
            ),
        )
        .put(functionTool(
            READ_MIXTAPE,
            "Read prior trial results for an existing workbench, including failed renders and reusable tracks. Opening a workbench already returns this information; read again only after an external change or for a different linked workbench.",
            JSONObject().put("workbench_id", stringSchema("Optional workbench identifier returned by open or the current conversation")),
            emptyList(),
        ))
        .put(functionTool(
            CHECK_MIXTAPE,
            "Optionally check a proposed order and take IDs. Returns the exact track pair and reason for each missing or unusable edit, plus quality observations. Does not publish.",
            mixtapeOrderProperties(),
            listOf("order"),
        ))
        .put(functionTool(
            MIXTAPE_TOOL,
                "Publish the chosen order and verified take IDs. Missing or rejected takes keep a fusion draft open for repair; retain successful pairs and replace freely selected songs when needed. Intentional natural playback is available when the request allows unmixed transitions. Returns actual mixed/unmixed counts and goalResults.",
            mixtapeOrderProperties()
                .put("name", stringSchema("Short title reflecting the ordered music"))
                .put("tagline", stringSchema("Short one-line description of the mix")),
            listOf("order"),
        ))
        .put(functionTool(
            "inspect_mixtape_audio",
            "Inspect real tracks for a Mixtape discussion. mode=candidates screens 1-8 real keys without downloading or separating unselected songs: ready/local_complete means readable complete cached source; unverified/source_resolved means an exact non-trial full-source address is available for selection but not yet read; unknown source remains unverified. Reuse usableTrackKey for detailed analysis or making audio. Cached musical facts explicitly identify unverified version provenance and cannot select cut coordinates. Screening never proves fusion. Default detailed measures audio structure. analyze_mixtape_pair also prepares both selected tracks. Does not edit or play audio.",
            JSONObject().put("mode", enumSchema("Default detailed. candidates only checks sources and reuses explicitly qualified cached facts", listOf("detailed", "candidates")))
                .put("track_key", stringSchema("One real key; use either this or track_keys"))
                .put("track_keys", arraySchema("1-8 distinct real keys for a batch inspection").put("minItems", 1).put("maxItems", 8)),
            emptyList(),
        ))
        .put(functionTool(
            "analyze_mixtape_pair",
            "Read measured key, rhythm, vocal timing and phrase facts for two real tracks. Optional cut_window checks your exact proposed window and method against the render planner without separating or rendering audio. Use windowPreflight.rejections to change the window, method or a freely chosen song. A passing preflight is not a verified render.",
            mixtapePairEditProperties(),
            listOf("from_track_key", "to_track_key", "method"),
        ))
        .put(functionTool(
            "try_mixtape_transition",
            "Limited intro/outro handoff shortcut: for independently timed voices/drums/bass/accompaniment or interior phrases, use studio_tool(arrange_stem_handoff) instead. Separate and process the AI-specified cut_window, then render a measured fusion preview with the incoming song. You must choose outgoing_start_ms, incoming_start_ms and overlap_ms from real analysis facts, including when render=false. The tool never searches for or repairs musical transition windows or beat alignment. Harmony/rhythm layer handoff occurs at the midpoint of this overlap. Gapless queue playback requires codec frame alignment, reported explicitly in actualWindow and codecFrameAlignment; inspect these before selecting a take. Playback and original recordings are untouched.",
            mixtapePairEditProperties()
                .put("bridge_clip", DjBridgeClip.schema())
                .put("workbench_id", stringSchema("Active workbench identifier to keep the rendered version and its measurements. Uses the open draft by default."))
                .put("render", booleanSchema("Default true. False only prepares stems temporarily within your required cut_window and cannot be published.")),
            listOf("from_track_key", "to_track_key", "method", "cut_window"),
        ))
        .put(
            functionTool(
                "get_mixtape_quality",
                "Read the selected Mixtape's generation status and recorded transition measurements. Use when the user asks how the transitions or current Mixtape turned out. This does not listen to playback or modify it.",
                JSONObject().put("target", enumSchema(
                    "auto (default): current playing Mixtape if any, otherwise latest chat Mixtape; choose current or latest_chat when specified",
                    listOf("auto", "current", "latest_chat"),
                )),
                emptyList(),
            ),
        )
        .put(
            functionTool(
                "create_playlist_from_tracks",
                "Create a real playlist (NetEase by default, QQ Music when selected via platform) from the task and full conversation. Resolve real songs from search results, the current track or prior selections. No extra user authorization or repetition of names in the current message is required. Verify that all requested tracks were added. Track order is not managed.",
                JSONObject()
                    .put("playlist_name", stringSchema("Playlist name from the conversation, or a concise name chosen for the requested collection when none was specified; omit the platform name"))
                    .put("tracks", requestedTrackArraySchema())
                    .put("platform", enumSchema("Only when the user names a platform (QQ 音乐 = qq, 网易云 = netease)", listOf(MusicProviders.NETEASE, MusicProviders.QQ))),
                listOf("playlist_name", "tracks"),
            ),
        )

    private fun queueDraftProperties(): JSONObject =
        JSONObject()
            .put("intent_mode", intentModeSchema())
            .put("operation", enumSchema("Queue operation", listOf("replace_queue", "play_now", "insert_next")))
            .put("query", stringSchema("Natural language music query/style"))
            .put("catalog", catalogConstraintSchema())
            .put("playlist_name", stringSchema("Scope to a playlist/cloud disk when requested"))
            .put("artists", arraySchema("Primary real artist names"))
            .put(
                "artist_scope",
                enumSchema(
                    "Artist scope: direct named artist requests use Strict; Focus only when the user explicitly asks to mix in similar artists; Similar only for similar/style requests",
                    listOf("Strict", "Focus", "Similar"),
                ),
            )
            .put("count", integerSchema("Desired count. For insert_next: omit/1 = 插单首；>1 = 批量插播（整批排在当前歌后面）"))
            .put("strict_semantics", booleanSchema("True only when the user explicitly requires every track's language/genre to be verified (必须/只听/全部), or preserves that previous explicit requirement. Ordinary style recommendations use false."))
            .put("continuation_mode", continuationModeSchema())
            .put("target_title", stringSchema("Specific first/next track title. When choosing a returned track key, copy its complete title including version suffixes such as Live/Remaster."))
            .put("target_artist", stringSchema("Specific first/next artist hint"))
            .put("jump_to_inserted", booleanSchema("LLM semantic decision for insert_next: true means jump immediately, false means keep current song playing and only queue next"))
            .put("preserve_current", booleanSchema("True preserves the current song and replaces upcoming tracks. False starts the selected queue. Decide timing from the full conversation."))
            .put("similar", booleanSchema("true only for a similar/style continuation, never for an exact named catalog"))
            .put("reference_context", enumSchema("Context anchor", listOf("current_track", "current_style", "current_queue", "previous_intent", "mentioned_track")))
            .put("use_current_style_anchor", booleanSchema("Whether to continue from the current track/style context"))
            .put("must_include_titles", arraySchema("Compatibility shorthand for must_include: title strings, merged without duplicating structured titles; prefer must_include"))
            .put("requested_tracks", requestedTrackArraySchema())
            .put("must_include", requestedTrackArraySchema().put("description", "Canonical required tracks with title and optional artist; takes precedence over matching must_include_titles"))
            .put("first_track", JSONObject().put("type", "object").put("properties", JSONObject()
                .put("title", stringSchema("Required opening song of a multi-song queue; not the whole request"))
                .put("artist", stringSchema("Artist for the opening song only, not the entire queue"))))
            .put("closer", JSONObject().put("type", "object").put("description", "Canonical final track; takes precedence over closer_title").put("properties", JSONObject()
                .put("title", stringSchema("Required final track title"))
                .put("artist", stringSchema("Required final track artist"))))
            .put("include_artists", arraySchema("Additional artists that must appear alongside the primary set"))
            .put("closer_title", stringSchema("Compatibility shorthand for the final track title, used only when closer has no valid title; prefer closer"))
            .put("exclude_terms", arraySchema("Artists/languages/styles to avoid"))
            .put("moods", arraySchema("Mood words"))
            .put("scenes", arraySchema("Scene words"))
            .put("genres", arraySchema("Genre words"))
            .put("languages", arraySchema("Language hints"))
            .put("style", JSONObject().put("type", "object"))

    private fun continuationModeSchema() = enumSchema(
        "New main queue defaults to same_intent, even for named songs or a count. Use disabled only for an explicit finite list, stop request or finale, and single_loop only for explicit repeat-one. Insert/append preserve the current policy.",
        listOf("same_intent", "disabled", "single_loop"),
    )

    private fun queueCommitProperties(): JSONObject =
        queueDraftProperties()
            .put("draft_id", stringSchema("draftId returned by select_tracks, including its listening and continuation policy"))
            .put("track_keys", arraySchema("Explicit track keys returned by search/get_playlist/draft, or [key] shown in the current-queue context. For insert_next, ALL keys are inserted in order right after the current song"))

    private fun mixtapeOrderProperties(): JSONObject = JSONObject()
        .put("workbench_id", stringSchema("Current draft identifier, optional within the open draft"))
        .put("order", arraySchema("One or more distinct known track keys, in your chosen order"))
        .put("take_ids", arraySchema("Take ID for each pair in order. Use an empty string at any position you want to play naturally."))

    private fun mixtapePairEditProperties(): JSONObject = JSONObject()
        .put("from_track_key", stringSchema("Real key of the outgoing track"))
        .put("to_track_key", stringSchema("Real key of the incoming track"))
        .put("method", enumSchema("Fusion approach", DjMixEdit.Method.entries.map { it.key }))
        .put("trim_intro", booleanSchema("Allow shortening the incoming intro; defaults to the current workbench policy, or true without a workbench"))
        .put("trim_outro", booleanSchema("Allow shortening the outgoing outro; defaults to the current workbench policy, or true without a workbench"))
        .put("max_overlap_ms", integerSchema("Optional ceiling for your explicit cut_window.overlap_ms, 600–9000 milliseconds; does not select or shorten a window"))
        .put("cut_window", DjMixEdit.cutWindowSchema())
        .put("melody_edit", DjMixEdit.melodyEditSchema())

    private fun intentModeSchema(): JSONObject =
        enumSchema(
            "Required semantic classification: exact_catalog for a named album/soundtrack/musical/work; exact_track for one named song; artist_focus for an artist; playlist for an existing playlist; open_recommendation for mood/scene/genre discovery; contextual_continuation for similar/current-context discovery.",
            listOf(
                "exact_catalog",
                "exact_track",
                "artist_focus",
                "playlist",
                "open_recommendation",
                "contextual_continuation",
            ),
        )

    private fun catalogConstraintSchema(): JSONObject =
        JSONObject()
            .put("type", "object")
            .put(
                "description",
                "Only for an exact named catalog object (album, soundtrack, musical, film/game/anime work, franchise, compilation, or another named work). Leave absent for mood/scene/genre/similar/open recommendations.",
            )
            .put(
                "properties",
                JSONObject()
                    .put("name", stringSchema("The exact named object from the user's meaning"))
                    .put("aliases", arraySchema("Complete canonical/original/translated catalog names that can be verified against album metadata; include at least one full metadata-level name, never a shared keyword or surname"))
                    .put("search_queries", arraySchema("1-4 precise catalog queries, ordered from most exact to broader fallback")),
            )
            .put("required", JSONArray(listOf("name", "aliases", "search_queries")))

    private fun trackLanguageSchema(): JSONObject =
        enumSchema(
            "Language of this exact song's vocals, from your knowledge of the song itself (title + artist), " +
                "not from the script of its title: 周杰伦《Mojito》 = mandarin, 陈奕迅《浮夸》 = cantonese. " +
                "Use unknown only when you really do not know.",
            listOf("mandarin", "english", "cantonese", "japanese", "korean", "other", "unknown"),
        )

    private fun favoritesOnlySchema(): JSONObject =
        booleanSchema(
            "true only when the user explicitly names 我喜欢 / 红心 / liked songs as the destination " +
                "(e.g. 加到我喜欢、点个红心). A plain 我喜欢这首 / 收藏这首 is false and is routed by language.",
        )

    private fun requestedTrackArraySchema(): JSONObject =
        JSONObject()
            .put("type", "array")
            .put("description", "All explicitly named songs, in the required playback order. Never add recommendations for an exact list. Include artist/version when required.")
            .put("minItems", 1)
            .put("maxItems", 50)
            .put(
                "items",
                JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put("title", stringSchema("Exact song title"))
                            .put("artist", stringSchema("Artist name when known")),
                    )
                    .put("required", JSONArray(listOf("title"))),
            )

    private fun functionTool(
        name: String,
        description: String,
        properties: JSONObject,
        required: List<String>,
    ): JSONObject =
        JSONObject()
            .put("type", "function")
            .put(
                "function",
                JSONObject()
                    .put("name", name)
                    .put("description", description)
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "object")
                            .put("properties", properties.apply {
                                if (name !in setOf("get_tool_result", "get_studio_capabilities", LOAD_PRODUCTION)) {
                                    put("result_paths", arraySchema("Optional RFC6901 output fields (up to 8); execution unchanged.").put("maxItems", 8)
                                        .apply { getJSONObject("items").put("maxLength", 1024) })
                                }
                                if (name in executionTools || name == "select_tracks") {
                                    put("action_id", stringSchema("Optional goal id; multiple operations may work on the same goal"))
                                    put("operation_id", stringSchema("Unique operation id; reuse with identical parameters only for interrupted retries"))
                                    put("action_complete", booleanSchema("True only when this actual result completes the entire associated goal"))
                                }
                            })
                            .put("required", JSONArray(required)),
                    ),
            )

    private fun stringSchema(description: String): JSONObject =
        JSONObject().put("type", "string").put("description", description)

    private fun integerSchema(description: String): JSONObject =
        JSONObject().put("type", "integer").put("description", description)

    private fun booleanSchema(description: String): JSONObject =
        JSONObject().put("type", "boolean").put("description", description)

    private fun arraySchema(description: String): JSONObject =
        JSONObject()
            .put("type", "array")
            .put("description", description)
            .put("items", JSONObject().put("type", "string"))

    private fun enumSchema(description: String, values: List<String>): JSONObject =
        stringSchema(description).put("enum", JSONArray(values))

}
