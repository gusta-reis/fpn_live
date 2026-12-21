# FPN Live

Aplicativo Android nativo (Kotlin) para transformar um **Xiaomi 13 Pro** (ou outro Android 11+) em câmera IP de baixa latência para o **OBS Studio** em rede Wi-Fi local, com:

- **Vídeo-only** em **1080p60** (ou 30 fps), codificação por hardware **H.264** ou **HEVC (H.265)** via `MediaCodec`.
- **Latência constante sem acúmulo ao longo de 2h**: transporte **SRT Live** (`tlpktdrop=1`, latência fixa configurável, fila interna mínima e GOP curto).
- **Troca automática de zoom por cena do OBS** usando `Camera2` (`CONTROL_ZOOM_RATIO`) e **OBS WebSocket v5**.
- **Portas dedicadas** (fora da `8080`):
  - **Vídeo SRT (UDP):** `19350` (configurável)
  - **Painel Web / OBS Dock (TCP):** `18765` (configurável)
  - **OBS WebSocket (TCP):** `4455` (padrão do OBS)

## Interfaces

1. **Dock dentro do OBS (`/dock`):**
   - Menu do OBS → *Docks* → *Docks de Navegador Personalizados*
   - URL: `http://<IP-DO-CELULAR>:18765/dock`
   - Permite ajustar zoom rápido (`0.6x`, `1.0x`, `1.5x`, `2.0x`, `3.2x`, `5.0x`), travas AE/AWB/AF, iniciar/parar stream e clicar em **Salvar zoom nesta cena**.
2. **Configurações no navegador (`/config`):**
   - URL: `http://<IP-DO-CELULAR>:18765/config`
   - Codec (H.264 / H.265), bitrate (Mbps), FPS, GOP, latência SRT, portas, OBS WebSocket, gerenciamento de presets e diagnóstico das lentes da câmera.
3. **Tela do celular (modo tripé):**
   - Preview em paisagem, status OBS/SRT, botão Iniciar/Parar e modo **Tela Escura** (segure na tela preta para desbloquear).

## Configuração no OBS Studio

1. **Ativar OBS WebSocket:**
   - *Ferramentas* → *Configurações do servidor WebSocket* → marcar *Ativar servidor WebSocket* (porta `4455`).
2. **Adicionar Fonte de Mídia (SRT Listener):**
   - Desmarcar *Arquivo local*.
   - **Entrada:**
     ```text
     srt://0.0.0.0:19350?mode=listener&transtype=live&latency=120000&tlpktdrop=1
     ```
   - **Formato de entrada:** `mpegts`
   - **Buffering de rede:** `0 MB`
   - Opcional: no Windows Firewall, liberar entrada **UDP `19350`**.

## Como compilar o APK

Requer JDK 17 e Android SDK (`compileSdk 34`).

```powershell
.\gradlew.bat assembleDebug
```

O APK será gerado em:
`app\build\outputs\apk\debug\app-debug.apk`

## Instalar no Xiaomi 13 Pro via ADB

```powershell
adb install -r app\build\outputs\apk\debug\app-debug.apk
```
