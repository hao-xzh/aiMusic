"""Controlled REAPER interchange with a relocatable build script and readback report."""

from __future__ import annotations

from collections import Counter
import json
import math
import os
from pathlib import Path
import shutil
import sys
from uuid import uuid4

from .capabilities import executable
from .errors import StudioError
from .media import _open_pcm, _pcm_dependencies, _read_block, _registered_info, asset_path
from .process import run
from .project import TempoMap
from .settings import Settings


_MAX_MEDIA_BYTES = 4 * 1024**3
_MAX_SCRIPT_BYTES = 24 * 1024**2
_MAX_REPORT_BYTES = 16 * 1024**2
_BLOCK = 32_768
_SUFFIXES = {".wav", ".flac", ".aiff", ".aif", ".ogg", ".mp3", ".m4a", ".aac"}
_SEND_MODE = {"post_fader": 0, "pre_fader": 3, "pre_fx": 1}


def _warn(warnings, code: str, **details):
    warnings.append({"code": code, **details})


def _finite(value) -> bool:
    return type(value) in (int, float) and -1e12 <= value <= 1e12


def _gain(value: float) -> float:
    if not _finite(value) or not -200 <= value <= 48:
        raise StudioError("reaper_gain_range", "REAPER 交换增益必须为 -200 到 48 dB。",
                          repair_actions=[{"action": "correct_gain_db"}])
    return 10 ** (value / 20)


def _lua(value) -> str:
    # Escape bytes rather than interpolating text as ReaScript. Every table key is quoted.
    if isinstance(value, str):
        encoded = value.encode("utf-8", errors="replace")
        return '"' + "".join(chr(byte) if 32 <= byte <= 126 and byte not in (34, 92) else f"\\{byte:03d}"
                             for byte in encoded) + '"'
    if type(value) is bool:
        return "true" if value else "false"
    if type(value) is int:
        return str(value)
    if type(value) is float and math.isfinite(value):
        return repr(value)
    if isinstance(value, list):
        return "{" + ",".join(map(_lua, value)) + "}"
    if isinstance(value, dict):
        return "{" + ",".join("[" + _lua(key) + "]=" + _lua(item)
                              for key, item in value.items() if item is not None) + "}"
    raise StudioError("invalid_reaper_payload", "工程包含不能安全传入 REAPER 的数值或数据。")


def _json(path: Path, value) -> None:
    path.write_text(json.dumps(value, ensure_ascii=True, indent=2, allow_nan=False), encoding="ascii")


def _write_bundle_media(project, settings, bundle, plans, progress):
    folder = bundle / "media"
    folder.mkdir()
    for index, plan in enumerate(plans):
        destination = bundle / plan["file"]
        asset = plan["asset"]
        source = asset_path(asset["id"], project, settings)
        settings.require_space(plan["bytes"] + 65_536)
        if plan["copy"]:
            with _open_pcm(source) as audio:
                _registered_info(asset, audio)
            shutil.copyfile(source, destination)
        else:
            _, sf = _pcm_dependencies()
            begin, count = plan["source_start_frame"], plan["source_frame_count"]
            with _open_pcm(source) as audio, sf.SoundFile(
                destination, mode="w", samplerate=asset["sample_rate"], channels=asset["channels"],
                subtype="FLOAT", format="WAV",
            ) as writer:
                _registered_info(asset, audio)
                for offset in range(0, count, _BLOCK):
                    block_count = min(_BLOCK, count - offset)
                    audio.seek(begin + (count - offset - block_count if plan["reverse"] else offset))
                    block = _read_block(audio, block_count)
                    writer.write(block[::-1].copy() if plan["reverse"] else block)
        asset_path(asset["id"], project, settings)
        progress(0.1 + 0.48 * (index + 1) / len(plans), "复制或裁出 REAPER 工程媒体")


def _media_plan(project: dict, settings: Settings) -> tuple[dict, list]:
    assets = {asset["id"]: asset for asset in project["assets"]}
    plans = {}
    size = 0
    for track in project["tracks"]:
        for clip in track["clips"]:
            key = (clip["asset_id"], clip["source_start_frame"], clip["source_frame_count"], clip["reverse"])
            if key in plans:
                continue
            asset = assets[key[0]]
            source = asset_path(asset["id"], project, settings)
            suffix = source.suffix.lower()
            copy = key[1] == 0 and key[2] == asset["frames"] and not key[3] and suffix in _SUFFIXES
            amount = source.stat().st_size if copy else key[2] * asset["channels"] * 4 + 4096
            size += amount
            if size > _MAX_MEDIA_BYTES or amount > 2 * 1024**3:
                raise StudioError("reaper_media_budget", "REAPER 交换媒体超过单文件 2 GiB 或整包 4 GiB 上限。",
                                  repair_actions=[{"action": "split_interchange_export"}])
            plans[key] = {"asset": asset, "file": f"media/{len(plans) + 1:04d}{suffix if copy else '.wav'}",
                          "source_start_frame": key[1], "source_frame_count": key[2], "reverse": key[3],
                          "copy": copy, "bytes": amount}
    settings.require_space(size + _MAX_SCRIPT_BYTES)
    return plans, list(plans.values())


def _plugin_specs(settings: Settings, warnings: list) -> dict:
    from .effects import _registry

    try:
        return _registry(settings)
    except StudioError as error:
        _warn(warnings, error.code)
        return {}


def _effects(track, specs, warnings, midi):
    effects = []
    chain = track["fx"]
    instrument = track.get("instrument", {})
    if midi and track["kind"] == "midi":
        if instrument.get("backend") == "plugin":
            chain = [{**instrument, "kind": "external", "id": "midi_instrument", "instrument": True}, *chain]
        else:
            _warn(warnings, "reaper_instrument_not_restored", track_id=track["id"],
                  backend=instrument.get("backend", "builtin"), preset=instrument.get("preset"))
    for index, fx in enumerate(chain):
        fx_id, kind = fx.get("id", str(index)), fx.get("kind")
        common = {"track_id": track["id"], "fx_id": fx_id, "kind": kind}
        if kind != "external":
            _warn(warnings, "reaper_fx_mapping_unavailable", **common)
            continue
        plugin_id = fx.get("plugin_id")
        common["plugin_id"] = plugin_id
        spec = specs.get(plugin_id) if isinstance(plugin_id, str) else None
        if spec is None:
            _warn(warnings, "reaper_plugin_not_registered", **common)
            continue
        if spec.get("kind", "effect") != ("instrument" if fx.get("instrument") else "effect"):
            _warn(warnings, "reaper_plugin_kind_mismatch", **common)
            continue
        path = spec.get("path")
        if not isinstance(path, str) or not Path(path).is_absolute() or not Path(path).exists():
            _warn(warnings, "reaper_plugin_not_installed", **common)
            continue
        host_name, host_ident = spec.get("reaper_fx_name"), spec.get("reaper_fx_ident")
        if (not isinstance(host_name, str) or not host_name.startswith(
                ("VST3: ", "VST: ", "AU: ", "CLAP: ", "VST3i: ", "VSTi: ", "AUi: ", "CLAPi: "))
                or not isinstance(host_ident, str) or not host_ident or "\x00" in host_name or "\x00" in host_ident):
            _warn(warnings, "reaper_plugin_binding_required", **common)
            continue
        if any(fx.get(key) is not None for key in ("preset_data", "preset_path", "sidechain_track_id")):
            _warn(warnings, "reaper_plugin_state_or_sidechain_unmapped", **common)
            continue
        if fx.get("plugin_version") is not None and fx["plugin_version"] != spec.get("version"):
            _warn(warnings, "reaper_plugin_version_mismatch", **common)
            continue
        if fx.get("plugin_identifier") is not None and fx["plugin_identifier"] != spec.get("identifier"):
            _warn(warnings, "reaper_plugin_identifier_mismatch", **common)
            continue
        params = fx.get("params", {})
        indices = spec.get("reaper_parameter_indices", {})
        mix = fx.get("mix", 1.0)
        bypass = fx.get("bypass", False)
        if (not isinstance(params, dict) or not isinstance(indices, dict) or type(bypass) is not bool
                or not _finite(mix) or not 0 <= mix <= 1
                or any(type(indices.get(key)) is not int or not 0 <= indices[key] <= 4095
                       or not _finite(value) or not 0 <= value <= 1 for key, value in params.items())):
            _warn(warnings, "reaper_plugin_parameters_unmapped", **common)
            continue
        effects.append({"id": str(fx_id), "plugin_id": plugin_id, "name": host_name, "ident": host_ident,
                        "enabled": not bypass, "mix": mix,
                        "params": [{"index": indices[key], "value": value} for key, value in sorted(params.items())]})
    return effects


def _automation(track, tempo, warnings):
    result = []
    used = set()
    for lane in track["automation"]:
        target = lane.get("target")
        points = lane.get("points")
        if target not in ("gain_db", "pan") or target in used or not isinstance(points, list) or not points:
            _warn(warnings, "reaper_automation_unmapped", track_id=track["id"], target=target)
            continue
        values = []
        accepted = 0
        previous = -1
        for point in points:
            if not isinstance(point, dict):
                break
            tick, value, curve = point.get("tick"), point.get("value"), point.get("curve", "linear")
            bounds = (-200, 48) if target == "gain_db" else (-1, 1)
            if (type(tick) is not int or tick <= previous or not _finite(value) or not bounds[0] <= value <= bounds[1]
                    or curve not in ("linear", "step")):
                break
            previous = tick
            node = {"time": tempo.tick_to_frame(tick) / tempo.sample_rate, "shape": 1 if curve == "step" else 0,
                    "value": _gain(value) if target == "gain_db" else value}
            if values and values[-1]["time"] == node["time"]:
                values[-1] = node
            else:
                values.append(node)
            accepted += 1
        if accepted != len(points):
            _warn(warnings, "reaper_automation_unmapped", track_id=track["id"], target=target)
            continue
        used.add(target)
        if values[0]["time"] > 0:
            base = _gain(track["gain_db"]) if target == "gain_db" else track["pan"]
            values.insert(0, {"time": 0, "value": base, "shape": 1})
        result.append({"target": target, "points": values})
    return result


def _midi(track, ppq: int, warnings):
    notes, raw = [], []
    ignored = Counter()
    for note in track["notes"]:
        notes.append({"start": note["start_tick"] / ppq, "end": (note["start_tick"] + note["length_ticks"]) / ppq,
                      "channel": note["channel"], "pitch": note["pitch"], "velocity": note["velocity"]})
    for event in track["midi_events"]:
        event_type, tick, data = event.get("type"), event.get("tick"), event.get("bytes")
        if event_type in ("set_tempo", "time_signature", "track_name", "end_of_track"):
            continue
        if (type(tick) is int and tick >= 0 and isinstance(data, list) and len(data) in (2, 3)
                and all(type(byte) is int for byte in data)
                and data[0] in range(0xA0, 0xF0)
                and len(data) == (2 if data[0] & 0xF0 in (0xC0, 0xD0) else 3)
                and all(0 <= byte <= 127 for byte in data[1:])):
            raw.append({"position": tick / ppq, "bytes": data})
        else:
            ignored[str(event_type)[:48]] += 1
    if ignored:
        _warn(warnings, "reaper_midi_events_unmapped", track_id=track["id"],
              event_counts=dict(ignored.most_common(24)), total=sum(ignored.values()))
    if not notes and not raw:
        return None
    positions = [note["start"] for note in notes] + [event["position"] for event in raw]
    ends = [note["end"] for note in notes] + [event["position"] + 1 / ppq for event in raw]
    return {"start": min(positions), "end": max(ends), "notes": notes, "events": raw}


def _payload(project, plans, settings, warnings):
    tempo = TempoMap(project)
    seconds = lambda tick: float(tempo.tick_to_seconds(tick))
    ppq = project["ppq"]
    tracks = []
    has_external = any(track.get("instrument", {}).get("backend") == "plugin"
                       or any(fx.get("kind") == "external" for fx in track["fx"]) for track in project["tracks"])
    specs = _plugin_specs(settings, warnings) if has_external else {}
    for track in project["tracks"]:
        clips, sends = [], []
        for clip in track["clips"]:
            key = (clip["asset_id"], clip["source_start_frame"], clip["source_frame_count"], clip["reverse"])
            plan = plans[key]
            start_frame = tempo.tick_to_frame(clip["start_tick"])
            end_frame = tempo.tick_to_frame(clip["start_tick"] + clip["length_ticks"])
            start = start_frame / tempo.sample_rate
            duration = (end_frame - start_frame) / tempo.sample_rate
            if duration <= 0:
                raise StudioError("reaper_clip_time_resolution", "片段起止在 REAPER 秒时间精度下重合。",
                                  details={"clip_id": clip["id"]})
            clips.append({"id": clip["id"], "asset_id": clip["asset_id"], "file": plan["file"],
                          "source_start_frame": key[1], "source_frame_count": key[2], "reverse": key[3],
                          "start_tick": clip["start_tick"], "length_ticks": clip["length_ticks"],
                          "start": start, "duration": duration, "rate": clip["playback_rate"],
                          "pitch": clip["pitch_semitones"], "gain": _gain(clip["gain_db"]),
                          "fade_in": min(duration, clip["fade_in_ms"] / 1000),
                          "fade_out": min(duration, clip["fade_out_ms"] / 1000)})
        if track["output"] != "master":
            sends.append({"target": track["output"], "gain": 1, "mode": 0})
        for send in track["sends"]:
            mode = send.get("mode", "post_fader")
            if not isinstance(mode, str) or mode not in _SEND_MODE or send.get("sidechain") or send.get("kind") == "sidechain":
                _warn(warnings, "reaper_send_unmapped", track_id=track["id"], target=send["target_track_id"])
                continue
            sends.append({"target": send["target_track_id"], "gain": _gain(send["gain_db"]),
                          "mode": _SEND_MODE[mode]})
        midi = _midi(track, ppq, warnings)
        tracks.append({"id": track["id"], "name": track["name"], "kind": track["kind"], "clips": clips,
                       "midi": midi, "volume": _gain(track["gain_db"]), "pan": track["pan"], "mute": track["mute"],
                       "solo": track["solo"], "master": track["output"] == "master", "sends": sends,
                       "automation": _automation(track, tempo, warnings), "fx": _effects(track, specs, warnings, midi)})
    sections = [{"id": str(section.get("id", index)), "start": seconds(section["start_tick"]),
                 "end": seconds(section["start_tick"] + section.get("length_ticks", 0)),
                 "region": "length_ticks" in section, "name": str(section.get("name", f"Section {index + 1}"))}
                for index, section in enumerate(project["sections"])]
    tempo_map = []
    previous_signature = None
    for marker in project["tempo_map"]:
        signature = (marker["numerator"], marker["denominator"])
        changed = signature != previous_signature
        tempo_map.append({"time": seconds(marker["tick"]), "bpm": marker["bpm"],
                          "numerator": signature[0] if changed else 0, "denominator": signature[1] if changed else 0,
                          "tick": marker["tick"]})
        previous_signature = signature
    return {"project_id": project["id"], "revision": project["revision"], "name": project["name"],
            "sample_rate": project["sample_rate"], "channels": project["channels"], "ppq": ppq,
            "tracks": tracks, "sections": sections, "tempo": tempo_map}


_SCRIPT = r'''
local r = reaper
local script_path = debug.getinfo(1, "S").source
local base = assert(script_path:match("^@(.+)[/\\][^/\\]+$"), "script_path_unavailable")
local out = base .. "/Project.rpp"
if r.file_exists(out) and not PIPO_STUDIO_REAPER_AUTOMATED then
  r.ShowConsoleMsg("Pipo REAPER interchange: Project.rpp already exists.\n")
  return
end
local report = assert(io.open(base .. "/readback.jsonl", "w"))
local mismatch_count, omission_count = 0, 0

local function quoted(value)
  return '"' .. tostring(value):gsub('[%z\1-\31\\"]', function(c)
    return string.format("\\u%04x", c:byte())
  end) .. '"'
end

local function row(kind, ...)
  local fields = {quoted(kind)}
  for i = 1, select("#", ...) do
    local value = select(i, ...)
    if type(value) == "number" and value == value and math.abs(value) < math.huge then
      fields[#fields+1] = string.format("%.17g", value)
    elseif type(value) == "boolean" then
      fields[#fields+1] = tostring(value)
    elseif value == nil then
      fields[#fields+1] = "null"
    else
      fields[#fields+1] = quoted(value)
    end
  end
  report:write("[", table.concat(fields, ","), "]\n")
end

local function require_ok(value, code)
  if not value then error(code, 0) end
  return value
end

local function check(label, expected, actual, tolerance)
  local same = expected == actual
  if type(expected) == "number" and type(actual) == "number" then
    same = math.abs(expected - actual) <= (tolerance or 0.000001)
  end
  if not same then
    mismatch_count = mismatch_count + 1
    if mismatch_count <= 128 then row("mismatch", label, expected, actual) end
  end
end

local function omit(code, ...)
  omission_count = omission_count + 1
  if omission_count <= 128 then row("omission", code, ...) end
end

local function envelope(track, target, create)
  local is_gain = target == "gain_db"
  local chunk, label = is_gain and "<VOLENV2" or "<PANENV2", is_gain and "Volume" or "Pan"
  local env = r.GetTrackEnvelopeByChunkName(track, chunk) or r.GetTrackEnvelopeByName(track, label)
  if env or not create then return env end
  local action = is_gain and 40406 or 40407
  local action_name = r.kbd_getTextFromCmd(action, r.SectionFromUniqueID(0)) or ""
  if not action_name:lower():find(label:lower() .. " envelope", 1, true) then return nil end
  r.SetOnlyTrackSelected(track)
  r.Main_OnCommand(action, 0)
  return r.GetTrackEnvelopeByChunkName(track, chunk) or r.GetTrackEnvelopeByName(track, label)
end

local function build(p)
  require_ok(r.GetSetProjectInfo_String(p, "PROJECT_TITLE", data.name, true), "set_project_title_failed")
  r.GetSetProjectInfo(p, "PROJECT_SRATE", data.sample_rate, true)
  r.GetSetProjectInfo(p, "PROJECT_SRATE_USE", 1, true)
  r.GetSetProjectInfo(p, "RENDER_CHANNELS", data.channels, true)
  for i, mark in ipairs(data.tempo) do
    local point = i == 1 and r.CountTempoTimeSigMarkers(p) == 1 and 0 or -1
    require_ok(r.SetTempoTimeSigMarker(p, point, mark.time, -1, -1, mark.bpm,
                                      mark.numerator, mark.denominator, false), "set_tempo_failed")
  end
  for i, section in ipairs(data.sections) do
    local number = r.AddProjectMarker2(p, section.region, section.start, section["end"], section.name, i, 0)
    require_ok(number >= 0, "add_section_failed")
  end

  local tracks, loaded, lanes = {}, {}, {}
  for i, track in ipairs(data.tracks) do
    r.InsertTrackAtIndex(i - 1, false)
    local tr = require_ok(r.GetTrack(p, i - 1), "insert_track_failed")
    tracks[track.id], loaded[track.id], lanes[track.id] = tr, {}, {}
    require_ok(r.GetSetMediaTrackInfo_String(tr, "P_NAME", track.name, true), "set_track_name_failed")
    require_ok(r.GetSetMediaTrackInfo_String(tr, "P_EXT:PIPO_TRACK_ID", track.id, true), "set_track_id_failed")
    r.SetMediaTrackInfo_Value(tr, "D_VOL", track.volume)
    r.SetMediaTrackInfo_Value(tr, "D_PAN", track.pan)
    r.SetMediaTrackInfo_Value(tr, "B_MUTE", track.mute and 1 or 0)
    r.SetMediaTrackInfo_Value(tr, "I_SOLO", track.solo and 2 or 0)
    r.SetMediaTrackInfo_Value(tr, "B_MAINSEND", track.master and 1 or 0)

    for _, clip in ipairs(track.clips) do
      local item = require_ok(r.AddMediaItemToTrack(tr), "add_audio_item_failed")
      local take = require_ok(r.AddTakeToMediaItem(item), "add_audio_take_failed")
      local source = require_ok(r.PCM_Source_CreateFromFile(base .. "/" .. clip.file), "load_bundle_media_failed")
      require_ok(r.SetMediaItemTake_Source(take, source), "set_take_source_failed")
      require_ok(r.GetSetMediaItemInfo_String(item, "P_EXT:PIPO_CLIP_ID", clip.id, true), "set_clip_id_failed")
      r.SetMediaItemInfo_Value(item, "C_BEATATTACHMODE", 0)
      r.SetMediaItemInfo_Value(item, "B_LOOPSRC", 0)
      r.SetMediaItemInfo_Value(item, "D_POSITION", clip.start)
      r.SetMediaItemInfo_Value(item, "D_LENGTH", clip.duration)
      r.SetMediaItemInfo_Value(item, "D_FADEINLEN", clip.fade_in)
      r.SetMediaItemInfo_Value(item, "D_FADEOUTLEN", clip.fade_out)
      r.SetMediaItemInfo_Value(item, "D_FADEINLEN_AUTO", -1)
      r.SetMediaItemInfo_Value(item, "D_FADEOUTLEN_AUTO", -1)
      r.SetMediaItemTakeInfo_Value(take, "D_STARTOFFS", 0)
      r.SetMediaItemTakeInfo_Value(take, "D_PLAYRATE", clip.rate)
      r.SetMediaItemTakeInfo_Value(take, "D_PITCH", clip.pitch)
      r.SetMediaItemTakeInfo_Value(take, "B_PPITCH", 1)
      r.SetMediaItemTakeInfo_Value(take, "D_VOL", clip.gain)
    end

    if track.midi then
      local midi = track.midi
      local item = require_ok(r.CreateNewMIDIItemInProj(tr, midi.start, midi["end"], true), "add_midi_item_failed")
      r.SetMediaItemInfo_Value(item, "B_LOOPSRC", 0)
      require_ok(r.GetSetMediaItemInfo_String(item, "P_EXT:PIPO_MIDI_TRACK_ID", track.id, true), "set_midi_id_failed")
      local take = require_ok(r.GetActiveTake(item), "get_midi_take_failed")
      r.MIDI_DisableSort(take)
      for _, note in ipairs(midi.notes) do
        local left = r.MIDI_GetPPQPosFromProjQN(take, note.start)
        local right = r.MIDI_GetPPQPosFromProjQN(take, note["end"])
        require_ok(r.MIDI_InsertNote(take, false, false, left, right, note.channel, note.pitch,
                                     note.velocity, true), "insert_midi_note_failed")
      end
      for _, event in ipairs(midi.events) do
        require_ok(r.MIDI_InsertEvt(take, false, false, r.MIDI_GetPPQPosFromProjQN(take, event.position),
                                    string.char(table.unpack(event.bytes))), "insert_midi_event_failed")
      end
      r.MIDI_Sort(take)
    end

    for _, lane in ipairs(track.automation) do
      local env = envelope(tr, lane.target, true)
      if not env then
        omit("automation_envelope_unavailable", track.id, lane.target)
      else
        r.DeleteEnvelopePointRange(env, -1e12, 1e12)
        local mode = r.GetEnvelopeScalingMode(env)
        for _, point in ipairs(lane.points) do
          require_ok(r.InsertEnvelopePoint(env, point.time, r.ScaleToEnvelopeMode(mode, point.value),
                                           point.shape, 0, false, true), "insert_automation_point_failed")
        end
        r.Envelope_SortPoints(env)
        r.SetTrackAutomationMode(tr, 1)
        lanes[track.id][#lanes[track.id]+1] = lane
      end
    end

    for _, fx in ipairs(track.fx) do
      local index = r.TrackFX_AddByName(tr, fx.name, false, -1)
      if index < 0 then
        omit("plugin_unavailable_in_reaper", track.id, fx.id, fx.plugin_id)
      else
        local valid, ident = r.TrackFX_GetNamedConfigParm(tr, index, "fx_ident")
        if not valid or ident ~= fx.ident or r.TrackFX_GetOffline(tr, index) then
          r.TrackFX_Delete(tr, index)
          omit("plugin_identity_mismatch_or_offline", track.id, fx.id, fx.plugin_id)
        else
          local mapped = true
          for _, parameter in ipairs(fx.params) do
            if parameter.index >= r.TrackFX_GetNumParams(tr, index)
                or not r.TrackFX_SetParamNormalized(tr, index, parameter.index, parameter.value) then
              mapped = false
              break
            end
          end
          local wet = r.TrackFX_GetParamFromIdent(tr, index, ":wet")
          if (wet < 0 and fx.mix ~= 1) or (wet >= 0 and not r.TrackFX_SetParamNormalized(tr, index, wet, fx.mix)) then
            mapped = false
          end
          if not mapped then
            r.TrackFX_Delete(tr, index)
            omit("plugin_parameter_mapping_rejected", track.id, fx.id, fx.plugin_id)
          else
            r.TrackFX_SetEnabled(tr, index, fx.enabled)
            loaded[track.id][#loaded[track.id]+1] = fx
          end
        end
      end
    end
  end
  for _, track in ipairs(data.tracks) do
    for _, send in ipairs(track.sends) do
      local tr = tracks[track.id]
      local index = r.CreateTrackSend(tr, tracks[send.target])
      require_ok(index >= 0, "create_track_send_failed")
      require_ok(r.SetTrackSendInfo_Value(tr, 0, index, "D_VOL", send.gain), "set_send_gain_failed")
      require_ok(r.SetTrackSendInfo_Value(tr, 0, index, "I_SENDMODE", send.mode), "set_send_mode_failed")
      require_ok(r.SetTrackSendInfo_Value(tr, 0, index, "I_MIDIFLAGS", 31), "disable_midi_send_failed")
    end
  end
  r.UpdateTimeline()
  r.UpdateArrange()
  return loaded, lanes
end

local function notes_by_position(left, right)
  if left.start ~= right.start then return left.start < right.start end
  if left.channel ~= right.channel then return left.channel < right.channel end
  if left.pitch ~= right.pitch then return left.pitch < right.pitch end
  if left["end"] ~= right["end"] then return left["end"] < right["end"] end
  return left.velocity < right.velocity
end

local function read_midi(track, take)
  local valid, note_count, cc_count = r.MIDI_CountEvts(take)
  require_ok(valid, "readback_midi_failed")
  check("midi.note_count", #track.midi.notes, note_count, 0)
  check("midi.channel_event_count", #track.midi.events, cc_count, 0)
  local actual = {}
  for i = 0, note_count - 1 do
    local ok, _, _, left, right, channel, pitch, velocity = r.MIDI_GetNote(take, i)
    if ok then
      actual[#actual+1] = {start=r.MIDI_GetProjQNFromPPQPos(take, left),
                         ["end"]=r.MIDI_GetProjQNFromPPQPos(take, right), channel=channel, pitch=pitch, velocity=velocity}
    end
  end
  table.sort(actual, notes_by_position)
  table.sort(track.midi.notes, notes_by_position)
  local quantum = 0.51 / data.ppq
  for i, note in ipairs(actual) do
    local target = track.midi.notes[i]
    if target then
      check("midi.note_start_qn", target.start, note.start, quantum)
      check("midi.note_end_qn", target["end"], note["end"], quantum)
      check("midi.note_channel", target.channel, note.channel, 0)
      check("midi.note_pitch", target.pitch, note.pitch, 0)
      check("midi.note_velocity", target.velocity, note.velocity, 0)
    end
  end
  row("midi", track.id, note_count, cc_count, actual[1] and actual[1].start, actual[#actual] and actual[#actual]["end"])
end

local function readback(p, loaded, lanes)
  local read_count = r.CountTempoTimeSigMarkers(p)
  check("tempo.count", #data.tempo, read_count, 0)
  for i = 0, read_count - 1 do
    local ok, time, _, _, bpm, numerator, denominator, linear = r.GetTempoTimeSigMarker(p, i)
    local expected = data.tempo[i+1]
    if ok and expected then
      row("tempo", i, time, bpm, numerator, denominator, linear)
      check("tempo.time", expected.time, time)
      check("tempo.qn", expected.tick / data.ppq, r.TimeMap2_timeToQN(p, time), 0.00001)
      check("tempo.bpm", expected.bpm, bpm)
      if expected.numerator > 0 then
        check("tempo.numerator", expected.numerator, numerator, 0)
        check("tempo.denominator", expected.denominator, denominator, 0)
      end
    end
  end
  check("project.sample_rate", data.sample_rate, r.GetSetProjectInfo(p, "PROJECT_SRATE", 0, false), 0)
  check("project.render_channels", data.channels, r.GetSetProjectInfo(p, "RENDER_CHANNELS", 0, false), 0)
  local marker_count = r.CountProjectMarkers(p)
  check("section.count", #data.sections, marker_count, 0)
  for i = 0, marker_count - 1 do
    local ok, region, start, ending, name, number = r.EnumProjectMarkers3(p, i)
    if ok > 0 then
      row("section", number, region, start, ending, name)
      local section = data.sections[number]
      if section then
        check("section.region", section.region, region)
        check("section.name", section.name, name)
        check("section.start", section.start, start)
        if region then check("section.end", section["end"], ending) end
      end
    end
  end
  check("track.count", #data.tracks, r.CountTracks(p), 0)
  local by_id = {}
  for i = 0, r.CountTracks(p) - 1 do
    local track = r.GetTrack(p, i)
    local _, id = r.GetSetMediaTrackInfo_String(track, "P_EXT:PIPO_TRACK_ID", "", false)
    by_id[id] = track
  end
  for _, track in ipairs(data.tracks) do
    local tr = require_ok(by_id[track.id], "readback_track_missing")
    local _, name = r.GetTrackName(tr)
    local volume, pan = r.GetMediaTrackInfo_Value(tr, "D_VOL"), r.GetMediaTrackInfo_Value(tr, "D_PAN")
    local mute, solo = r.GetMediaTrackInfo_Value(tr, "B_MUTE") ~= 0, r.GetMediaTrackInfo_Value(tr, "I_SOLO") ~= 0
    local master = r.GetMediaTrackInfo_Value(tr, "B_MAINSEND") ~= 0
    local send_count, item_count = r.GetTrackNumSends(tr, 0), r.CountTrackMediaItems(tr)
    row("track", track.id, name, volume, pan, mute, solo, master, send_count, item_count)
    check("track.name", track.name, name)
    check("track.volume", track.volume, volume)
    check("track.pan", track.pan, pan)
    check("track.mute", track.mute, mute)
    check("track.solo", track.solo, solo)
    check("track.master", track.master, master)
    check("track.send_count", #track.sends, send_count, 0)
    for i, send in ipairs(track.sends) do
      local gain = r.GetTrackSendInfo_Value(tr, 0, i - 1, "D_VOL")
      local mode = r.GetTrackSendInfo_Value(tr, 0, i - 1, "I_SENDMODE")
      local dest = r.GetTrackSendInfo_Value(tr, 0, i - 1, "P_DESTTRACK")
      local actual_id = ""
      if type(dest) == "userdata" then
        local valid, id = r.GetSetMediaTrackInfo_String(dest, "P_EXT:PIPO_TRACK_ID", "", false)
        if valid then actual_id = id end
      end
      row("send", track.id, actual_id, gain, mode)
      check("send.destination", send.target, actual_id)
      check("send.gain", send.gain, gain)
      check("send.mode", send.mode, mode, 0)
    end

    local clips, found = {}, {}
    for _, clip in ipairs(track.clips) do clips[clip.id] = clip end
    check("track.item_count", #track.clips + (track.midi and 1 or 0), item_count, 0)
    for i = 0, item_count - 1 do
      local item = r.GetTrackMediaItem(tr, i)
      local take = require_ok(r.GetActiveTake(item), "readback_item_take_missing")
      if r.TakeIsMIDI(take) and track.midi then
        read_midi(track, take)
      else
        local _, id = r.GetSetMediaItemInfo_String(item, "P_EXT:PIPO_CLIP_ID", "", false)
        local clip = require_ok(clips[id], "readback_clip_id_missing")
        found[id] = true
        local source = require_ok(r.GetMediaItemTake_Source(take), "readback_clip_source_missing")
        local file = r.GetMediaSourceFileName(source)
        local position, length = r.GetMediaItemInfo_Value(item, "D_POSITION"), r.GetMediaItemInfo_Value(item, "D_LENGTH")
        local speed, pitch = r.GetMediaItemTakeInfo_Value(take, "D_PLAYRATE"), r.GetMediaItemTakeInfo_Value(take, "D_PITCH")
        local fade_in, fade_out = r.GetMediaItemInfo_Value(item, "D_FADEINLEN"), r.GetMediaItemInfo_Value(item, "D_FADEOUTLEN")
        local gain = r.GetMediaItemTakeInfo_Value(take, "D_VOL")
        row("clip", track.id, id, file, position, length, speed, pitch, gain, fade_in, fade_out)
        check("clip.media", true, file == base .. "/" .. clip.file or file == clip.file)
        check("clip.start", clip.start, position)
        check("clip.duration", clip.duration, length)
        check("clip.rate", clip.rate, speed)
        check("clip.pitch", clip.pitch, pitch)
        check("clip.gain", clip.gain, gain)
        check("clip.fade_in", clip.fade_in, fade_in)
        check("clip.fade_out", clip.fade_out, fade_out)
      end
    end
    for id in pairs(clips) do check("clip.present:" .. id, true, found[id] == true) end
    for _, lane in ipairs(lanes[track.id]) do
      local env = envelope(tr, lane.target, false)
      local count = env and r.CountEnvelopePoints(env) or 0
      check("automation.point_count", #lane.points, count, 0)
      row("automation", track.id, lane.target, count)
      if env then
        local mode = r.GetEnvelopeScalingMode(env)
        for i = 0, count - 1 do
          local ok, time, value, shape = r.GetEnvelopePoint(env, i)
          local point = lane.points[i+1]
          if ok and point then
            local linear = r.ScaleFromEnvelopeMode(mode, value)
            row("automation_point", track.id, lane.target, time, linear, shape)
            check("automation.time", point.time, time)
            check("automation.value", point.value, linear)
            check("automation.shape", point.shape, shape, 0)
          end
        end
      end
    end
    check("fx.count", #loaded[track.id], r.TrackFX_GetCount(tr), 0)
    for i, fx in ipairs(loaded[track.id]) do
      local index = i - 1
      local _, ident = r.TrackFX_GetNamedConfigParm(tr, index, "fx_ident")
      local enabled, offline = r.TrackFX_GetEnabled(tr, index), r.TrackFX_GetOffline(tr, index)
      local wet = r.TrackFX_GetParamFromIdent(tr, index, ":wet")
      local mix = wet >= 0 and r.TrackFX_GetParamNormalized(tr, index, wet) or 1
      row("fx", track.id, fx.id, ident, enabled, offline, mix)
      check("fx.identity", fx.ident, ident)
      check("fx.enabled", fx.enabled, enabled)
      check("fx.offline", false, offline)
      check("fx.mix", fx.mix, mix)
      for _, param in ipairs(fx.params) do
        local actual = r.TrackFX_GetParamNormalized(tr, index, param.index)
        row("fx_parameter", track.id, fx.id, param.index, actual)
        check("fx.parameter", param.value, actual, 0.0001)
      end
    end
  end
end

local function main()
  local p, name = r.EnumProjects(-1, "")
  require_ok(p and name == "" and r.CountTracks(p) == 0 and r.CountProjectMarkers(p) == 0
             and r.CountTempoTimeSigMarkers(p) <= 1 and r.IsProjectDirty(p) == 0,
             "open_clean_empty_project_tab_before_running")
  require_ok(not r.file_exists(out), "rpp_already_exists")
  local loaded, lanes = build(p)
  -- Save a copy, leaving the active scratch project unnamed so reopening loads from disk.
  r.Main_SaveProjectEx(p, out, 0)
  require_ok(r.file_exists(out), "rpp_save_failed")
  r.Main_openProject("noprompt:" .. out)
  local reopened, filename = r.EnumProjects(-1, "")
  require_ok(reopened and filename == out, "rpp_reopen_failed")
  readback(reopened, loaded, lanes)
  row("status", "reopened", mismatch_count, omission_count)
end

row("header", data.project_id, data.revision, r.GetAppVersion())
local success, reason = pcall(main)
if not success then row("status", "failed", tostring(reason):sub(1, 512)) end
report:close()
if PIPO_STUDIO_REAPER_AUTOMATED then
  r.defer(function() r.Main_OnCommand(40004, 0) end)
elseif not success then
  r.ShowConsoleMsg("Pipo REAPER interchange: " .. tostring(reason) .. "\n")
end
'''


def _desktop_available() -> bool:
    if sys.platform == "darwin":
        try:
            return Path("/dev/console").stat().st_uid == os.getuid() and os.getuid() != 0
        except OSError:
            return False
    return bool(os.environ.get("DISPLAY") or os.environ.get("WAYLAND_DISPLAY"))


def _read_report(path: Path, project: dict) -> tuple[list, list]:
    if not path.is_file() or path.stat().st_size > _MAX_REPORT_BYTES:
        return [], []
    try:
        rows = [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines()]
    except (OSError, ValueError):
        return [], []
    if len(rows) < 2 or not all(isinstance(row, list) and row for row in rows):
        return [], []
    if rows[0][:3] != ["header", project["id"], project["revision"]] or rows[-1][0] != "status":
        return [], []
    return rows[0], rows[-1]


def _rpp_written(path: Path) -> bool:
    if not path.is_file() or not path.stat().st_size:
        return False
    with path.open("rb") as file:
        return file.read(128).lstrip().startswith(b"<REAPER_PROJECT ")


def _execute(bundle: Path, configured: str, project: dict, settings: Settings) -> dict:
    from tempfile import TemporaryDirectory

    result = {"execution_status": "failed", "readback_verified": False, "daw_project_saved": False}
    root = settings.data_root.resolve()
    workspace = os.environ.get("PIPO_STUDIO_JOB_DIR")
    relative = Path(workspace).relative_to(root) if workspace else Path("tmp")
    scratch = settings.resolve(str(relative), must_exist=False)
    scratch.mkdir(parents=True, exist_ok=True)
    process_error = None
    with TemporaryDirectory(prefix="reaper-profile-", dir=scratch) as directory:
        configuration = Path(directory) / "reaper.ini"
        configuration.write_text("[REAPER]\n", encoding="ascii")
        launcher = Path(directory) / "launch.lua"
        launcher.write_text("PIPO_STUDIO_REAPER_AUTOMATED = true\ndofile(" + _lua(str(bundle / "build.lua")) + ")\n",
                            encoding="ascii")
        try:
            run([configured, "-newinst", "-cfgfile", str(configuration), "-new", "-nosplash", str(launcher)],
                timeout=min(90, max(1, settings.job_timeout_seconds - 2)), cwd=bundle)
        except StudioError as exc:
            process_error = exc

    header, report = _read_report(bundle / "readback.jsonl", project)
    saved = _rpp_written(bundle / "Project.rpp")
    if saved and len(report) == 4 and report[1] == "reopened" and all(type(item) is int for item in report[2:]):
        mismatches, omissions = report[2:]
        result.update(execution_status="saved_readback" if not mismatches and not omissions else "saved_partial",
                      daw_project_saved=True, readback_verified=mismatches == 0 and omissions == 0,
                      readback={"mismatches": mismatches, "omissions": omissions, "reaper_version": header[3] if len(header) > 3 else None})
        if process_error is not None:
            result["process_warning"] = process_error.to_observation(stage="reaper_exit")
        return result
    if len(report) >= 3 and report[1] == "failed":
        error = StudioError("reaper_script_failed", "REAPER 脚本未完成保存后的对象读回。",
                            details={"script_reason": report[2], "rpp_file_present": saved},
                            repair_actions=[{"action": "inspect_reaper_readback_report"}])
    elif process_error is not None:
        error = process_error
    else:
        error = StudioError("reaper_readback_missing", "REAPER 退出时未收到可确认工程保存的读回。",
                            details={"rpp_file_present": saved},
                            repair_actions=[{"action": "run_script_in_clean_reaper_project_tab"}])
    result["execution_error"] = error.to_observation(stage="reaper")
    return result


def _midi_interchange(bundle: Path, project: dict, warnings: list) -> bool:
    if not any(track["notes"] or track["midi_events"] for track in project["tracks"]):
        return False
    target = bundle / "Project.mid"
    try:
        from .midi import midi_file

        midi_file(project).save(str(target))
        return True
    except (StudioError, OSError, ValueError, ImportError, OverflowError) as error:
        target.unlink(missing_ok=True)
        _warn(warnings, "reaper_bundle_midi_unavailable", reason=getattr(error, "code", type(error).__name__))
        return False


def save_daw_project(project: dict, args: dict, settings: Settings, progress) -> dict:
    """Create a controlled REAPER interchange bundle and optionally execute its fixed script."""
    execute = args.get("execute", True)
    if type(execute) is not bool:
        raise StudioError("invalid_reaper_execute", "execute 必须为布尔值。")
    if set(args) - {"execute"}:
        raise StudioError("invalid_reaper_arguments", "REAPER 导出仅接受 execute 选项，媒体和脚本位置由工作站生成。")
    tracks = project["tracks"]
    automation_points = sum(len(lane["points"]) for track in tracks for lane in track["automation"]
                            if isinstance(lane.get("points"), list))
    if (len(tracks) > 128 or sum(len(track["clips"]) for track in tracks) > 4096
            or sum(len(track["notes"]) + len(track["midi_events"]) for track in tracks) > 100_000
            or sum(len(track["fx"]) + len(track["sends"]) for track in tracks) > 4096
            or len(project["sections"]) > 512 or len(project["tempo_map"]) > 2048 or automation_points > 60_000):
        raise StudioError("reaper_project_budget", "轨道、片段、路由或 MIDI 数量超过单次 REAPER 交换预算。",
                          repair_actions=[{"action": "split_interchange_export"}])

    warnings: list[dict] = []
    plans, media = _media_plan(project, settings)
    payload = _payload(project, plans, settings, warnings)
    script = ("local data = " + _lua(payload) + "\n" + _SCRIPT).encode("ascii")
    if len(script) > _MAX_SCRIPT_BYTES:
        raise StudioError("reaper_script_budget", "工程交换脚本超过 24 MiB。",
                          repair_actions=[{"action": "split_interchange_export"}])
    relative = f"renders/reaper-{uuid4()}"
    bundle = settings.resolve(relative, must_exist=False)
    bundle.mkdir(parents=True)
    try:
        progress(0.08, "准备 REAPER 交换文件")
        _write_bundle_media(project, settings, bundle, media, progress)
        (bundle / "build.lua").write_bytes(script)
        midi = _midi_interchange(bundle, project, warnings)
        cues = {"project_id": project["id"], "revision": project["revision"], "ppq": project["ppq"],
                "sample_rate": project["sample_rate"], "channels": project["channels"],
                "tempo_map": project["tempo_map"], "sections": project["sections"],
                "clips": [{"track_id": track["id"], **clip} for track in payload["tracks"] for clip in track["clips"]],
                "warnings": warnings}
        _json(bundle / "cues.json", cues)
    except Exception:
        shutil.rmtree(bundle)
        raise

    artifacts = [f"{relative}/build.lua", f"{relative}/cues.json"]
    if midi:
        artifacts.append(f"{relative}/Project.mid")
    configured = executable("reaper") if execute else None
    if not execute:
        reason = "execution_disabled"
    elif not configured:
        reason = "reaper_executable_not_configured"
    elif not _desktop_available():
        reason = "desktop_session_unavailable"
    else:
        reason = None

    if reason is None:
        progress(0.66, "启动隔离 REAPER 并核对重开后的对象")
        status = _execute(bundle, configured, project, settings)
    else:
        status = {"execution_status": "not_run", "execution_reason": reason,
                  "daw_project_saved": False, "readback_verified": False,
                  "repair_actions": [{"action": "open_clean_empty_reaper_project_tab_and_run_build_script"}]}
    if (bundle / "readback.jsonl").is_file():
        artifacts.append(f"{relative}/readback.jsonl")
    if _rpp_written(bundle / "Project.rpp"):
        status["rpp_artifact" if status["daw_project_saved"] else "unverified_rpp_artifact"] = f"{relative}/Project.rpp"
        artifacts.append(f"{relative}/Project.rpp")
    status["unmapped_items"] = len(warnings)
    status["mapped_objects_readback_verified"] = status["readback_verified"]
    if warnings and status["execution_status"] == "saved_readback":
        status["execution_status"] = "saved_partial"
        status["readback_verified"] = False
    progress(1, "REAPER 交换文件已生成")
    return {
        **status, "bundle": relative, "artifacts": artifacts, "media_count": len(media),
        "media_artifacts": [f"{relative}/{plan['file']}" for plan in media],
        "script_artifact": f"{relative}/build.lua", "cue_artifact": f"{relative}/cues.json",
        "warnings": warnings[:128], "additional_warnings": max(0, len(warnings) - 128),
        "mapping_limits": {"native_dsp_equivalence_verified": False,
                           "gain_envelope_interpolation": "reaper_native_scaling",
                           "reaper_fx_registry_fields": ["reaper_fx_name", "reaper_fx_ident", "reaper_parameter_indices"]},
        "manual_instructions": "在 REAPER 新建空白工程标签页，通过 Actions 加载并运行 build.lua。保留同目录 media 文件夹。",
    }
