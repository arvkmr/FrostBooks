$modelsDir = "src/main/assets/pocket_tts/models"
$voicesDir = "src/main/assets/pocket_tts/voices"

if (!(Test-Path $modelsDir)) { New-Item -ItemType Directory -Path $modelsDir -Force }
if (!(Test-Path $voicesDir)) { New-Item -ItemType Directory -Path $voicesDir -Force }

$models = @{
    "mimi_encoder.onnx" = "https://huggingface.co/lookbe/pocket-tts-onnx-multilingual/resolve/main/english/mimi_encoder.onnx"
    "mimi_decoder_int8.onnx" = "https://huggingface.co/lookbe/pocket-tts-onnx-multilingual/resolve/main/english/mimi_decoder_int8.onnx"
    "text_conditioner.onnx" = "https://huggingface.co/lookbe/pocket-tts-onnx-multilingual/resolve/main/english/text_conditioner.onnx"
    "flow_lm_main_int8.onnx" = "https://huggingface.co/lookbe/pocket-tts-onnx-multilingual/resolve/main/english/flow_lm_main_int8.onnx"
    "flow_lm_flow_int8.onnx" = "https://huggingface.co/lookbe/pocket-tts-onnx-multilingual/resolve/main/english/flow_lm_flow_int8.onnx"
    "tokenizer.model" = "https://huggingface.co/lookbe/pocket-tts-onnx-multilingual/resolve/main/english/tokenizer.model"
}

$voices = @{
    "ex04_narration_longform_00001.wav" = "https://huggingface.co/kyutai/tts-voices/resolve/main/unmute-prod-website/ex04_narration_longform_00001.wav"
    "ex04_narration_longform_00001.wav.1e68beda@240.safetensors" = "https://huggingface.co/kyutai/tts-voices/resolve/main/unmute-prod-website/ex04_narration_longform_00001.wav.1e68beda%40240.safetensors"
}

foreach ($item in $models.GetEnumerator()) {
    $dest = Join-Path $modelsDir $item.Key
    if (!(Test-Path $dest)) {
        Write-Host "Downloading $($item.Key)..."
        Invoke-WebRequest -Uri $item.Value -OutFile $dest
    }
}

foreach ($item in $voices.GetEnumerator()) {
    $dest = Join-Path $voicesDir $item.Key
    if (!(Test-Path $dest)) {
        Write-Host "Downloading $($item.Key)..."
        Invoke-WebRequest -Uri $item.Value -OutFile $dest
    }
}
