"""Report installed backends without inventing successful connections or renders."""
from __future__ import annotations

from importlib import metadata, util
import json
import os
from pathlib import Path
import shutil

from .project import PPQ, SCHEMA_VERSION, _PROJECT_FIELDS, _TRACK_FIELDS
from .settings import Settings


DIRECT_TOOLS = {"get_studio_capabilities", "list_projects", "open_project", "read_project",
                "apply_project_ops", "undo_project_ops", "redo_project_ops", "get_job",
                "list_jobs", "cancel_job", "retry_job", "apply_job_result", "scan_instruments"}

TIME_UNITS = {
    "ticks_per_quarter_note": PPQ,
    "ticks": "Project timeline under tempo_map. tick/start_tick are integers >=0; length_ticks is a duration >=1.",
    "source_frames": "Absolute PCM frames at the asset's own sample_rate. [source_start_frame, source_start_frame + source_frame_count) must stay inside the asset.",
    "project_frames": "Timeline PCM frames at the project's sample_rate, using tempo_map to convert ticks.",
    "milliseconds": "fade_in_ms and fade_out_ms are nonnegative durations.",
}

PROJECT_EDIT_OPERATIONS = {
    "format": "Each array item is {type: operation name, ...listed fields}; ? means optional. A batch is atomic.",
    "ids": "Nonempty, unique within the containing list. Direct add/register may omit id to generate one; nested entities need id. Updates cannot change id.",
    "operations": {
        "add_track": "{track: Track}",
        "update_track": "{track_id, changes: partial Track}",
        "remove_track": "{track_id}",
        "add_clip": "{track_id, clip: Clip}",
        "update_clip": "{track_id, clip_id, changes: partial Clip}",
        "remove_clip": "{track_id, clip_id}",
        "add_note": "{track_id, note: Note}",
        "update_note": "{track_id, note_id, changes: partial Note}",
        "remove_note": "{track_id, note_id}",
        "register_asset": "{asset: Asset}",
        "update_asset": "{asset_id, changes: {name?, metadata?}} (at least one)",
        "remove_asset": "{asset_id} (result cannot contain dangling clip references)",
        "set_track_routing": "{track_id, output?, sends?} (at least one)",
        **{operation: "{track_id, " + field + "}" for operation, field in _TRACK_FIELDS.items()},
        **{operation: "{" + field + "}" for operation, field in _PROJECT_FIELDS.items()},
    },
    "fields": {
        "Track": "id?, name?, kind? (audio/midi/bus), clips?:Clip[], notes?:Note[], gain_db?, pan? (-1..1), mute?/solo?/locked? (bool), output?, sends?, instrument?, fx?, automation?, midi_events?",
        "Clip": "id?, asset_id (registered), length_ticks, start_tick? (0), source_start_frame? (0), source_frame_count? (remaining frames; >=1), playback_rate? (>0), pitch_semitones?, gain_db?, fade_in_ms?, fade_out_ms?, reverse? (bool)",
        "Note": "id?, pitch (MIDI 0..127), length_ticks, start_tick? (0), velocity? (1..127; default 100), channel? (0..15; default 0)",
        "Asset": "id?, path (data-root-relative), sample_rate and channels (positive integers), frames (integer >=0), metadata? (object)",
        "tempo_map": "Whole array [{tick, bpm (>0), numerator? (positive integer), denominator? (power of two)}]; starts at tick 0, ticks strictly increase; meter defaults to 4/4.",
        "sections": "Whole array [{start_tick, length_ticks?}]. Additional JSON fields are preserved.",
        "metadata": "JSON object. set_project_metadata replaces the whole object.",
        "output/sends": "output: master or a track ID; sends: [{target_track_id, gain_db?}]. Targets must exist and routing cannot cycle.",
        "track_values": "instrument is an object; fx, automation and midi_events are object arrays. Their dedicated operations replace the whole field.",
    },
    "locked_tracks": "Edits to locked tracks are rejected except update_track with exactly {locked: false} in changes.",
}

# Only implemented functions are inserted here. Optional dependencies remain explicit.
OPERATION_MODULES: dict[str, tuple[str, str]] = {
    "import_audio": ("media", "import_audio"), "get_waveform": ("media", "get_waveform"),
    "import_midi": ("midi", "import_midi"), "export_midi": ("midi", "export_midi"),
    "edit_midi": ("midi", "edit_midi"),
    "search_assets": ("library", "search_assets"), "tag_assets": ("library", "tag_assets"),
    "preview_asset": ("library", "preview_asset"), "remove_assets": ("library", "remove_assets"),
    "analyze_audio": ("analysis", "analyze_audio"), "correct_analysis": ("analysis", "correct_analysis"),
    "stretch_pitch": ("warp", "stretch_pitch"),
    "scan_instruments": ("instruments", "scan_instruments"), "render_instrument": ("instruments", "render_instrument"),
    "list_models": ("separation", "list_models"), "separate_stems": ("separation", "separate_stems"),
    "transcribe_notes": ("separation", "transcribe_notes"),
    "edit_stems": ("audio_edit", "edit_stems"), "detect_slices": ("audio_edit", "detect_slices"),
    "edit_audio_clips": ("audio_edit", "edit_audio_clips"), "repair_audio": ("audio_edit", "repair_audio"),
    "compose_parts": ("composition", "compose_parts"), "arrange_sections": ("composition", "arrange_sections"),
}
TOOL_ARGUMENTS: dict[str, dict] = {
    "scan_instruments": {"query": "optional instrument name; read-only immediate query, no project_id, track_id, expected_revision or operation_id needed"},
    "open_project": {"project_id": "new UUID if creating", "name": "project name", "sample_rate": "default 48000", "channels": "1 or 2"},
    "apply_project_ops": {"operations": "atomic array; see project_edit_operations and time_units. Requires project_id, expected_revision and operation_id in the tool request."},
    "apply_job_result": {"job_id": "completed job from the same project and source revision"},
    "get_job": {"job_id": "job UUID"}, "cancel_job": {"job_id": "job UUID"},
    "retry_job": {"job_id": "job UUID", "expected_attempt": "Recommended: the current retryable job's attempt from get_job; repeat the same value after a lost response to retrieve the next attempt without retrying it."},
    "import_audio": {"path": "uploaded media/...", "name": "optional original display name", "track_id": "optional existing audio track", "create_track": "boolean", "start_tick": "default 0"},
    "get_waveform": {"asset_id": "registered asset", "bins": "1..4096", "start_frame": "optional", "frame_count": "optional"},
    "import_midi": {"path": "uploaded media/...mid", "adopt_tempo": "defaults true only for empty project", "start_tick": "default 0", "text_encoding": "auto (UTF-8 with Latin-1 fallback), utf-8 or latin1"},
    "export_midi": {"track_ids": "optional array; defaults all MIDI tracks"},
    "edit_midi": {"track_id": "MIDI track", "mode": "transpose/scale/quantize/humanize/delete/append_events", "note_ids": "optional", "start_tick": "optional", "end_tick": "optional", "semitones": "-48..48", "grid_ticks": "default 240", "swing": "0..0.75", "seed": "reproducible humanize seed", "timing_ticks": "jitter maximum", "velocity_range": "jitter maximum", "root_pitch_class": "0=C..11=B", "scale": "major/minor/dorian/pentatonic", "events": "array of {tick,message} for append_events"},
    "search_assets": {"query": "name/tag/timbre substring", "tags": "all required tags", "favorite_only": "boolean", "bpm_min": "optional", "bpm_max": "optional", "key": "optional", "limit": "1..200"},
    "tag_assets": {"asset_ids": "array", "metadata": "tags/favorite/name/timbre/notes"},
    "preview_asset": {"asset_id": "registered asset"},
    "remove_assets": {"asset_ids": "unreferenced assets; preserves files for undo"},
    "analyze_audio": {"asset_id": "registered asset", "start_frame": "optional absolute source frame", "frame_count": "optional"},
    "correct_analysis": {"asset_id": "asset with applied analysis", "corrections": "bpm/key/beats absolute source frames/sections {source_frame,label}"},
    "stretch_pitch": {"asset_id": "registered audio", "start_frame": "optional", "frame_count": "optional", "speed": "0.25..4; higher means shorter", "pitch_semitones": "-24..24", "preserve_formants": "default true", "warp_markers": "optional [{source_frame,target_frame}] relative selected range, covering both endpoints"},
    "render_instrument": {"track_id": "MIDI track", "start_tick": "optional", "end_tick": "optional", "include_tail": "default true"},
    "separate_stems": {"asset_id": "audio", "model_id": "locally registered Audio Separator model", "start_frame": "optional", "frame_count": "optional"},
    "transcribe_notes": {"asset_id": "audio", "model_id": "locally registered Basic Pitch model", "start_frame": "optional", "frame_count": "optional", "start_tick": "project placement", "onset_threshold": "0..1", "frame_threshold": "0..1", "minimum_note_length_ms": "10..2000"},
    "edit_stems": {"mode": "string: place|mix|replace; default place", "asset_ids": "string[]: required for place; 1..16 distinct aligned assets from the same stem_group", "start_tick": "integer: optional for place, 0..100000000; default 0", "track_id": "string: required audio track ID for mix/replace", "clip_id": "string: required clip ID within track_id for replace", "asset_id": "string: required replacement asset ID for replace; same frame count as clip source_frame_count and same sample_rate as original asset", "mute": "boolean: optional for mix", "solo": "boolean: optional for mix", "gain_db": "number: optional finite gain in dB for mix", "pan": "number: optional -1..1 for mix; mix requires at least one of mute, solo, gain_db, pan"},
    "detect_slices": {"asset_id": "audio", "mode": "transient/beat/equal/manual/lyrics", "start_frame": "optional", "frame_count": "optional", "parts": "equal slice count", "markers": "manual/lyrics absolute source frames", "snap_zero": "default true"},
    "edit_audio_clips": {"track_id": "audio track", "edits": "[{mode:add|update|remove,asset_id?,slice_id?,clip?,clip_id?,changes?,repeat?,gap_ticks?}]"},
    "repair_audio": {"asset_id": "string: required registered audio asset ID", "start_frame": "integer: optional absolute source frame, 0..asset.frames-1; default 0", "frame_count": "integer: optional 1..asset.frames-start_frame; default remaining frames", "operations": "string[]: nonempty array of remove_dc|dehum|declick|denoise|deess|silence_gate; default [\"remove_dc\"]; not a string or object array", "hum_hz": "number: 40..70; default 50; used by dehum", "noise_reduction": "number: 0..1; default 0.5; used by denoise", "deess_threshold_db": "number: -60..0; default -24; used by deess", "gate_threshold_db": "number: -90..-10; default -55; used by silence_gate"},
    "compose_parts": {"parts": "drums/bass/chords/melody", "seed": "integer", "key": "C major etc", "progression": "degrees or chord names", "start_tick": "optional", "bars": "1..128", "section_id": "target existing section", "track_ids": "{part:track_id}", "replace_existing": "explicit opt-in", "ranges": "{part:[min,max]}", "swing": "optional", "humanize_ticks": "optional", "reference_tracks": "{melody/chords/drums:id}", "energy": "0..1", "fill": "boolean"},
    "arrange_sections": {"sections": "[{kind,name?,bars,repeat?,energy?,energy_end?,progression?,fill?,break_last_beat?}]", "section_id": "optional targeted revision", "seed/key/parts/track_ids": "same as compose_parts"},
}
OPERATION_REQUIREMENTS = {
    "import_audio": ["numpy", "soundfile"], "get_waveform": ["numpy", "soundfile"],
    "import_midi": ["mido"], "export_midi": ["mido"], "edit_midi": ["mido"],
    "analyze_audio": ["numpy", "scipy", "soundfile"],
    "stretch_pitch": ["numpy", "soundfile", "pedalboard"],
    "render_instrument": ["numpy", "soundfile"], "scan_instruments": ["numpy", "soundfile"],
    "separate_stems": ["numpy", "soundfile", "audio_separator"],
    "transcribe_notes": ["numpy", "soundfile", "basic_pitch"],
}

OPERATION_MODULES.update({
    "map_sampler": ("sampler", "map_sampler"),
    "scan_plugins": ("effects", "scan_plugins"), "set_fx_chain": ("effects", "set_fx_chain"),
    "write_automation": ("effects", "write_automation"), "set_routing": ("render", "set_routing"),
    "render_song": ("render", "render_song"), "render_preview": ("render", "render_preview"), "freeze_track": ("render", "freeze_track"),
    "measure_audio": ("metering", "measure_audio"), "normalize_master": ("metering", "normalize_master"),
    "list_audio_inputs": ("vocals", "list_audio_inputs"), "record_take": ("vocals", "record_take"),
    "recover_recordings": ("vocals", "recover_recordings"), "register_take": ("vocals", "register_take"),
    "select_take": ("vocals", "select_take"), "compose_vocals": ("vocals", "compose_vocals"), "edit_vocals": ("vocals", "edit_vocals"),
    "save_daw_project": ("reaper", "save_daw_project"), "compare_versions": ("delivery", "compare_versions"),
    "archive_project": ("delivery", "archive_project"), "restore_project": ("delivery", "restore_project"),
    "export_deliverables": ("delivery", "export_deliverables"),
    "plan_song": ("producer", "plan_song"), "produce_song": ("producer", "produce_song"), "revise_song": ("producer", "revise_song"),
    "record_preference": ("producer", "record_preference"), "analyze_render_audio": ("producer", "analyze_render_audio"),
})
TOOL_ARGUMENTS.update({
    "map_sampler": {"track_id": "MIDI track", "mappings": "[{note,asset_id,source_start_frame,source_frame_count,root_note,mode:one_shot|gate|loop,gain_db,choke_group}]", "attack_seconds": "optional", "release_seconds": "optional"},
    "set_fx_chain": {"track_id": "track", "fx": "[{id,kind,params,bypass,mix,plugin_id?,preset_data?,preset_path?,sidechain_track_id?}]"},
    "write_automation": {"track_id": "track", "automation": "[{target:gain_db|pan|fx.<id>.<parameter>,points:[{tick,value,curve:linear|step}]}]"},
    "set_routing": {"track_id": "track", "output": "master or track id", "sends": "[{target_track_id,gain_db}]"},
    "render_song": {"start_tick": "default 0", "end_tick": "default song end", "tail_seconds": "0..30 default 2", "track_ids": "optional solo subset", "include_stems": "boolean"},
    "render_preview": {"start_tick": "range start", "end_tick": "range end", "track_ids": "optional solo subset", "tail_seconds": "0..30"},
    "freeze_track": {"track_id": "target", "unfreeze": "boolean default false", "tail_seconds": "0..30"},
    "measure_audio": {"asset_id": "registered audio OR path", "path": "renders/...wav", "start_frame": "optional", "frame_count": "optional"},
    "normalize_master": {"asset_id": "audio OR path", "path": "renders/...wav", "target_lufs": "required -70..-5", "target_true_peak_dbtp": "required -9..0", "target_lra_lu": "required 1..50", "sample_rate": "8000..192000", "bit_depth": "16/24", "dither": "none/rectangular/triangular/triangular_hp", "prefer_linear": "boolean"},
    "record_take": {"recording_authorized": "required explicit user permission", "device": "input index/name", "duration_seconds": "1..600", "loops": "1..16 total <=600s", "count_in_beats": "0..32", "channels": "1/2"},
    "register_take": {"asset_id": "imported recording", "track_id": "optional existing audio track", "name": "optional", "start_tick": "default0", "latency_offset_frames": "default0"},
    "select_take": {"track_id": "audio track", "take_id": "registered take"},
    "compose_vocals": {"track_id": "take source", "segments": "[{take_id,source_start_frame,frame_count,start_tick}]", "name": "optional"},
    "edit_vocals": {"asset_id": "vocal source", "regions": "[{start_frame,frame_count,pitch_semitones,speed,strength,gain_db}]", "harmony_semitones": "optional -12..12"},
    "save_daw_project": {"execute": "boolean; false exports script only; true requires available REAPER desktop"},
    "compare_versions": {"asset_ids": "2..4 same-format versions", "start_frame": "optional", "frame_count": "optional common range"},
    "restore_project": {"path": "uploaded media/...zip; target project must be empty with matching rate/channels"},
    "export_deliverables": {"mastering": "optional normalize_master targets", "variant_track_ids": "optional {vocals:[ids],instrumental:[ids]}", "start_tick/end_tick/tail_seconds": "render range"},
    "plan_song": {"brief": "required creative brief", "seed": "fixed integer", "key": "C major etc", "parts": "drums/bass/chords/melody", "sections": "arrangement section array", "constraints": "{excluded_parts?,locked_track_ids?,max_duration_seconds?,ranges?}", "max_revision_candidates": "1..5 default3"},
    "produce_song": {"section_id/start_tick/track_ids/reference_tracks/replace_existing/ranges/swing": "optional arrangement controls; uses applied production_plan"},
    "revise_song": {"track_ids": "explicit targets", "operations": "atomic note/clip/fx/fader edits restricted to targets", "reason": "revision request"},
    "record_preference": {"user_confirmed": "required actual user choice", "asset_id": "chosen version", "compared_asset_ids": "alternatives", "reason": "user feedback", "remove_id": "optional undo prior preference"},
    "analyze_render_audio": {"asset_id": "real render", "allow_audio_upload": "explicit user permission only", "focus": "review request; no provider falls back to local metering"},
})
for _tool in ("edit_stems", "detect_slices", "edit_audio_clips", "repair_audio", "map_sampler", "render_song", "render_preview", "freeze_track", "edit_vocals"):
    OPERATION_REQUIREMENTS[_tool] = ["numpy", "scipy", "soundfile"]
for _tool in ("scan_plugins", "set_fx_chain", "write_automation"):
    OPERATION_REQUIREMENTS[_tool] = ["pedalboard", "numpy", "scipy"]
for _tool in ("measure_audio", "normalize_master", "compare_versions", "export_deliverables", "produce_song", "revise_song", "analyze_render_audio"):
    OPERATION_REQUIREMENTS[_tool] = ["numpy", "soundfile", "ffmpeg"]
OPERATION_REQUIREMENTS.update({"record_take": ["sounddevice", "numpy", "soundfile"], "list_audio_inputs": ["sounddevice"]})


def executable(name: str) -> str | None:
    configured = os.environ.get(f"PIPO_STUDIO_{name.upper()}")
    if configured:
        path = Path(configured).expanduser()
        return str(path) if path.is_file() and os.access(path, os.X_OK) else None
    found = shutil.which(name)
    if found:
        return found
    if name == "ffmpeg":
        try:
            from imageio_ffmpeg import get_ffmpeg_exe
            return get_ffmpeg_exe()
        except (ImportError, RuntimeError):
            return None
    return None


def module_version(module: str, distribution: str | None = None) -> dict:
    try:
        present = util.find_spec(module) is not None
    except (ImportError, ModuleNotFoundError, ValueError):
        present = False
    try:
        version = metadata.version(distribution or module) if present else None
    except metadata.PackageNotFoundError:
        version = None
    return {"available": present, "version": version}


def plugin_registry(settings: Settings) -> list[dict]:
    path = settings.data_root / "plugins" / "registry.json"
    if not path.is_file():
        return []
    try:
        entries = json.loads(path.read_text())
        if not isinstance(entries, list):
            return []
        return [{"id": p["id"], "name": p.get("name", p["id"]), "kind": p.get("kind", "effect"),
                 "installed": Path(p["path"]).exists(), "load_verified": False, "version": p.get("version"),
                 "license": p.get("license", "user_managed")}
                for p in entries if isinstance(p, dict) and isinstance(p.get("id"), str)
                and isinstance(p.get("path"), str)]
    except (OSError, ValueError, KeyError, TypeError):
        return []


def capabilities(settings: Settings) -> dict:
    backends = {name: module_version(module, distribution) for name, module, distribution in (
        ("numpy", "numpy", "numpy"), ("scipy", "scipy", "scipy"),
        ("soundfile", "soundfile", "soundfile"), ("mido", "mido", "mido"),
        ("pedalboard", "pedalboard", "pedalboard"),
        ("audio_separator", "audio_separator", "audio-separator"),
        ("basic_pitch", "basic_pitch", "basic-pitch"), ("sounddevice", "sounddevice", "sounddevice"))}
    backends.update({name: {"available": bool(executable(name))} for name in ("ffmpeg", "ffprobe", "reaper")})
    tools = [{"name": name, "arguments": TOOL_ARGUMENTS.get(name, {}),
              "available": all(backends.get(backend, {}).get("available", False) for backend in OPERATION_REQUIREMENTS.get(name, [])),
              "missing_backends": [backend for backend in OPERATION_REQUIREMENTS.get(name, []) if not backends.get(backend, {}).get("available", False)],
              "requires_project": name not in DIRECT_TOOLS, "requires_revision": name not in DIRECT_TOOLS,
              "requires_operation_id": name not in DIRECT_TOOLS,
              "execution": "direct" if name in DIRECT_TOOLS else "job"}
             for name in sorted(OPERATION_MODULES)]
    return {"schema_version": 1, "project_schema_version": SCHEMA_VERSION,
            "project_edit_operations": PROJECT_EDIT_OPERATIONS, "time_units": TIME_UNITS,
            "direct_tools": sorted(DIRECT_TOOLS), "tools": tools,
            "job_tools": sorted(set(OPERATION_MODULES) - DIRECT_TOOLS), "arguments": TOOL_ARGUMENTS, "backends": backends,
            "plugins": plugin_registry(settings), "audio_review": {"available": False, "adapter_configured": (settings.data_root / "audio-review.json").is_file(),
            "reason": "尚未配置能真实接收音频的分析 provider；技术测量不代表模型听评。"},
            "listening_verified": False}
