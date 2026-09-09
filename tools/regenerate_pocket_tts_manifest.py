#!/usr/bin/env python3
"""Regenerates PocketTtsAssetManifest.kt from the published HuggingFace model repo.

FrostBooks downloads its TTS models and voice sources at runtime and hands the bytes
straight to native ONNX Runtime, so each file's content hash is pinned in the app and
verified after download. Run this after publishing a new revision of the model repo:

    python3 tools/regenerate_pocket_tts_manifest.py            # newest commit on main
    python3 tools/regenerate_pocket_tts_manifest.py <revision>  # a specific commit

Large files are LFS-backed and their SHA-256 comes from the API without downloading;
the handful of small non-LFS blobs (bundle.json, the .mp3 voice sources) are fetched
and hashed directly.
"""

import hashlib
import json
import pathlib
import sys
import urllib.request

REPO = "akrv/pocket-tts-onnx"
API = f"https://huggingface.co/api/models/{REPO}"
RESOLVE = f"https://huggingface.co/{REPO}/resolve"

# Mirrors PocketTtsLanguage.modelPath.
MODEL_PATHS = [
    "english_2026-04",
    "french_24l",
    "german_24l",
    "italian_24l",
    "portuguese_24l",
    "spanish_24l",
]

# Mirrors PocketTtsAssetManager.MODEL_FILES.
MODEL_FILES = [
    "bos_before_voice.npy",
    "bundle.json",
    "flow_lm_flow_int8.onnx",
    "flow_lm_main_int8.onnx",
    "mimi_decoder_int8.onnx",
    "mimi_encoder_int8.onnx",
    "text_conditioner_int8.onnx",
    "tokenizer.model",
]

OUTPUT = pathlib.Path(__file__).resolve().parent.parent / (
    "app/src/main/java/com/krossreg/frostbooksplayer/PocketTtsAssetManifest.kt"
)


def get_json(url):
    with urllib.request.urlopen(url, timeout=60) as response:
        return json.load(response)


def download(url):
    with urllib.request.urlopen(url, timeout=120) as response:
        return response.read()


def describe(revision, directory, names=None):
    """Returns {fileName: (sha256, sizeBytes)} for one directory in the repo."""
    entries = get_json(f"{API}/tree/{revision}/onnx/{directory}")
    described = {}
    for entry in entries:
        if entry["type"] != "file":
            continue
        name = entry["path"].split("/")[-1]
        if names is not None and name not in names:
            continue
        lfs = entry.get("lfs")
        if lfs:
            described[name] = (lfs["oid"], int(lfs["size"]))
        else:
            # Not LFS-backed: the API reports a git blob id, so hash the content itself.
            content = download(f"{RESOLVE}/{revision}/onnx/{directory}/{name}")
            described[name] = (hashlib.sha256(content).hexdigest(), len(content))
    return described


def kotlin_asset(name, sha256, size):
    return f'            "{name}" to RemoteAsset("{sha256}", {size}L),'


def main():
    revision = sys.argv[1] if len(sys.argv) > 1 else get_json(API)["sha"]
    print(f"Pinning {REPO} at {revision}", file=sys.stderr)

    models = {}
    for model_path in MODEL_PATHS:
        described = describe(revision, model_path, names=set(MODEL_FILES))
        missing = set(MODEL_FILES) - described.keys()
        if missing:
            raise SystemExit(f"{model_path} is missing {sorted(missing)}")
        models[model_path] = described
        print(f"  {model_path}: {len(described)} files", file=sys.stderr)

    voices = describe(revision, "wavs")
    voices = {name: value for name, value in voices.items() if not name.startswith(".")}
    print(f"  wavs: {len(voices)} files", file=sys.stderr)

    lines = []
    lines.append("package com.krossreg.frostbooksplayer")
    lines.append("")
    lines.append("/**")
    lines.append(" * Pinned content hashes and sizes for every asset [PocketTtsAssetManager] downloads.")
    lines.append(" *")
    lines.append(" * The downloaded ONNX graphs are handed straight to native ONNX Runtime, so their bytes are")
    lines.append(" * verified against these hashes before they are accepted. The sizes also let the app refuse a")
    lines.append(" * download up front when the device does not have room for it, instead of failing part-way.")
    lines.append(" *")
    lines.append(" * GENERATED FILE -- do not edit by hand. Regenerate after publishing a new model revision:")
    lines.append(" *     python3 tools/regenerate_pocket_tts_manifest.py")
    lines.append(" */")
    lines.append("object PocketTtsAssetManifest {")
    lines.append("")
    lines.append("    /**")
    lines.append("     * Immutable commit in the model repository. Downloading from `main` would let the bytes")
    lines.append("     * change underneath an already-published release, which is exactly what the hashes exist")
    lines.append("     * to prevent.")
    lines.append("     */")
    lines.append(f'    const val REVISION = "{revision}"')
    lines.append("")
    lines.append("    data class RemoteAsset(val sha256: String, val sizeBytes: Long)")
    lines.append("")
    lines.append("    /** Keyed by `PocketTtsLanguage.modelPath`, then by file name. */")
    lines.append("    private val models: Map<String, Map<String, RemoteAsset>> = mapOf(")
    for model_path in MODEL_PATHS:
        lines.append(f'        "{model_path}" to mapOf(')
        for name in MODEL_FILES:
            sha256, size = models[model_path][name]
            lines.append(kotlin_asset(name, sha256, size))
        lines.append("        ),")
    lines.append("    )")
    lines.append("")
    lines.append("    /** Keyed by the remote file name used in `VoiceCatalog.wavUrl`. */")
    lines.append("    private val voiceSources: Map<String, RemoteAsset> = mapOf(")
    for name in sorted(voices):
        sha256, size = voices[name]
        lines.append(kotlin_asset(name, sha256, size).replace("            ", "        "))
    lines.append("    )")
    lines.append("")
    lines.append("    fun model(modelPath: String, fileName: String): RemoteAsset? = models[modelPath]?.get(fileName)")
    lines.append("")
    lines.append("    /** Total bytes a full model download for [modelPath] writes to disk. */")
    lines.append("    fun modelDownloadBytes(modelPath: String): Long =")
    lines.append("        models[modelPath]?.values?.sumOf { it.sizeBytes } ?: 0L")
    lines.append("")
    lines.append("    fun voiceSource(remoteFileName: String): RemoteAsset? = voiceSources[remoteFileName]")
    lines.append("}")

    OUTPUT.write_text("\n".join(lines) + "\n")
    print(f"Wrote {OUTPUT}", file=sys.stderr)


if __name__ == "__main__":
    main()
