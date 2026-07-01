$assetsDir = "src/main/assets/pocket_tts"
$modelsDir = "$assetsDir/models"

if (!(Test-Path $modelsDir)) { New-Item -ItemType Directory -Path $modelsDir -Force }

# Model file URLs (one set per language)
$languageModels = @{
    "english_2026-04" = "https://huggingface.co/akrv/pocket-tts-onnx/resolve/main/onnx/english_2026-04"
    "german"           = "https://huggingface.co/akrv/pocket-tts-onnx/resolve/main/onnx/german"
    "spanish"          = "https://huggingface.co/akrv/pocket-tts-onnx/resolve/main/onnx/spanish"
    "portuguese"       = "https://huggingface.co/akrv/pocket-tts-onnx/resolve/main/onnx/portuguese"
    "italian"          = "https://huggingface.co/akrv/pocket-tts-onnx/resolve/main/onnx/italian"
}

$modelFiles = @(
    "bos_before_voice.npy",
    "bundle.json",
    "flow_lm_flow_int8.onnx",
    "flow_lm_main_int8.onnx",
    "mimi_decoder_int8.onnx",
    "mimi_encoder_int8.onnx",
    "text_conditioner_int8.onnx",
    "tokenizer.model"
)

# Download model files for each language
foreach ($lang in $languageModels.Keys) {
    $langDir = Join-Path $modelsDir $lang
    if (!(Test-Path $langDir)) { New-Item -ItemType Directory -Path $langDir -Force }

    Write-Host "Downloading model assets for $lang..."
    foreach ($fileName in $modelFiles) {
        $dest = Join-Path $langDir $fileName
        if (!(Test-Path $dest)) {
            $url = "$($languageModels[$lang])/$fileName"
            Write-Host "  $fileName..."
            try {
                Invoke-WebRequest -Uri $url -OutFile $dest
            } catch {
                Write-Host "  FAILED: $fileName - $_"
            }
        } else {
            Write-Host "  Skipping $fileName (already exists)"
        }
    }
}

Write-Host "`nAll model downloads complete."
Write-Host "Voice WAV files are downloaded at runtime via the app (walkthrough or Settings > Language picker)."
Write-Host "Safetensors are generated on-device from WAV files on first voice selection."
