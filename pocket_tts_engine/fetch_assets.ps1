$modelsDir = "src/main/assets/pocket_tts/models"
$voicesDir = "src/main/assets/pocket_tts/voices"

if (!(Test-Path $modelsDir)) { New-Item -ItemType Directory -Path $modelsDir -Force }
if (!(Test-Path $voicesDir)) { New-Item -ItemType Directory -Path $voicesDir -Force }

# Base URLs for the repositories
$modelsBaseUrlEnglish = "https://huggingface.co/akrv/pocket-tts-onnx/resolve/main/onnx/english_2026-04"
$modelsBaseUrlGerman = "https://huggingface.co/akrv/pocket-tts-onnx/resolve/main/onnx/german"
$modelsBaseUrlSpanish = "https://huggingface.co/akrv/pocket-tts-onnx/resolve/main/onnx/spanish"
$modelsBaseUrlPortuguese = "https://huggingface.co/akrv/pocket-tts-onnx/resolve/main/onnx/portuguese"
$modelsBaseUrlItalian = "https://huggingface.co/akrv/pocket-tts-onnx/resolve/main/onnx/italian"


$modelsBaseUrl = "https://huggingface.co/akrv/pocket-tts-onnx/resolve/main/onnx/english_2026-04"
$voicesBaseUrl = "https://huggingface.co/akrv/pocket-tts-onnx/resolve/main/onnx/voices"

# List of all files to download from the models directory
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

# List of all voices to download
$voiceFiles = @(
    "alba.safetensors",
    "anna.safetensors",
    "azelma.safetensors",
    "bill_boerst.safetensors",
    "caro_davy.safetensors",
    "charles.safetensors",
    "cosette.safetensors",
    "eponine.safetensors",
    "eve.safetensors",
    "fantine.safetensors",
    "george.safetensors",
    "jane.safetensors",
    "javert.safetensors",
    "jean.safetensors",
    "marius.safetensors",
    "mary.safetensors",
    "michael.safetensors",
    "paul.safetensors",
    "peter_yearsley.safetensors",
    "stuart_bell.safetensors",
    "vera.safetensors"
)

Write-Host "Downloading model assets from $modelsBaseUrl..."
foreach ($fileName in $modelFiles) {
    $dest = Join-Path $modelsDir $fileName
    $url = "$modelsBaseUrl/$fileName"
    Write-Host "Downloading $fileName..."
    Invoke-WebRequest -Uri $url -OutFile $dest
}

Write-Host "`nDownloading voice assets from $voicesBaseUrl..."
foreach ($fileName in $voiceFiles) {
    $dest = Join-Path $voicesDir $fileName
    $url = "$voicesBaseUrl/$fileName"
    if (!(Test-Path $dest)) {
        Write-Host "Downloading $fileName..."
        Invoke-WebRequest -Uri $url -OutFile $dest
    } else {
        Write-Host "Skipping $fileName (already exists)."
    }
}
