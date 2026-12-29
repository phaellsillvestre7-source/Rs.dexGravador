# Rs.dexGravador

Aplicativo Android desenvolvido em **Kotlin**, projetado especialmente para **Samsung DeX**, permitindo gravar a tela em alta qualidade com uma **barra flutuante sobreposta** e ferramentas completas de desenho e apresentação em tempo real.

## Principais Recursos

### Gravação otimizada para Samsung DeX
- **Detecção automática de monitor externo / Samsung DeX**: a barra flutuante e a camada de desenho abrem diretamente no monitor do DeX (com seletor manual para alternar entre celular e monitor).
- **Resoluções**: Automática (até 1440p), 720p HD, 1080p Full HD e 1440p QHD (sempre mantendo proporção e dimensões pares seguras para H.264).
- **FPS e Qualidade configuráveis**: 24 / 30 / 60 fps e bitrate de 4 a 18 Mbps.
- **Fontes de áudio**:
  - Sem áudio
  - Microfone
  - Áudio interno do sistema (Android 10+ via `AudioPlaybackCapture`)
  - Áudio interno + Microfone (mixagem PCM 16-bit em tempo real com proteção contra clipping)
- **Contagem regressiva** opcional (Off, 3s ou 5s) exibida no centro da tela.
- **Pausar e Retomar** durante a gravação.
- **Salvamento seguro** via `MediaStore` em `Filmes/Rs.dexGravador/` (MP4 / H.264 + AAC).
- **Galeria integrada**: miniaturas, reproduzir, compartilhar e excluir gravações dentro do próprio app.

### Barra Flutuante Sobreposta e Ferramentas de Desenho
- Permanece **por cima de todos os aplicativos** (Android 10 a 15).
- Pode ser **arrastada livremente**, **rotacionada (Vertical ↔ Horizontal)** e **minimizada** em uma pílula compacta com cronômetro.
- **Modo Cursor (pass-through)**: permite clicar, rolar e digitar nos apps do DeX enquanto suas anotações continuam visíveis na tela.
- **Ferramentas incluídas**:
  - **Pincel** (traço suave com curvas Bézier)
  - **Marca-texto** (semitransparente)
  - **Seta** (ponta preenchida e nítida)
  - **Linha reta**
  - **Círculo / Elipse** (contorno ou preenchido translúcido)
  - **Retângulo** (cantos arredondados, contorno ou preenchido)
  - **Texto** (etiquetas com fundo escuro para legibilidade sobre qualquer tela)
  - **Apontador Laser** (rastro luminoso que desaparece automaticamente)
  - **Borracha inteligente** (apaga o objeto tocado inteiro, sem deixar manchas)
- **Desfazer / Refazer / Ocultar desenhos (Olho) / Limpar tudo**
- **Paleta com 8 cores vibrantes**, controle de **espessura** e opção de **preencher formas**.
- **Preview do cursor do mouse** ao passar o mouse em modo desenho no Samsung DeX.

## Estrutura do Projeto

- `app/src/main/java/com/rs/dexgravador/ui/MainActivity.kt` — Painel principal (status DeX, permissões, configurações e galeria).
- `app/src/main/java/com/rs/dexgravador/ui/ProjectionPermissionActivity.kt` — Trampolim transparente para consentimento `MediaProjection` compatível com Android 14/15.
- `app/src/main/java/com/rs/dexgravador/service/OverlayRecordingService.kt` — Serviço em primeiro plano (`specialUse|mediaProjection|microphone`), janelas flutuantes, popovers e cronômetro.
- `app/src/main/java/com/rs/dexgravador/overlay/DrawingOverlayView.kt` — Canvas transparente acelerado por hardware com todas as ferramentas.
- `app/src/main/java/com/rs/dexgravador/overlay/AnnotationModels.kt` — Geometria pura, hit-testing e pilha de Desfazer/Refazer.
- `app/src/main/java/com/rs/dexgravador/recording/ScreenRecorder.kt` — Motor duplo (`MediaRecorder` e `MediaCodec` + `MediaMuxer`).
- `app/src/main/java/com/rs/dexgravador/recording/PcmMixer.kt` — Mixador PCM 16-bit para áudio interno + microfone.
- `app/src/main/java/com/rs/dexgravador/util/DisplayHelper.kt` — Detecção de displays DeX e cálculo de dimensões seguras para encoder.

## Como compilar

```bash
gradle testDebugUnitTest assembleDebug
```

O APK de depuração será gerado em:
`app/build/outputs/apk/debug/app-debug.apk`

## Permissões e Primeiro Uso

1. Instale o APK no aparelho Samsung.
2. Abra **Rs.dexGravador** e ative:
   - **Sobreposição sobre outros apps** (obrigatória)
   - **Microfone** (opcional, para narração)
   - **Notificações** (recomendada no Android 13+)
3. Toque em **Iniciar Barra Flutuante** ou **Gravar Agora**.
4. Ao tocar no botão de gravar no Android 14/15, escolha gravar **A tela inteira** (ou o monitor do DeX).
