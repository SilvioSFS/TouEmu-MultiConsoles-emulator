# Arquitetura do TouEmu

O [POM raiz](../pom.xml) (`groupId: org.emu`) agrega nove módulos Maven sob o pacote raiz **`org.emu`**. Os sete módulos de consoles dependem de `core`. A interface Swing em `ui` depende dos oito. O [aplicativo Android](../android/app/build.gradle) (`namespace: org.emu.android`, `applicationId: org.emu`) usa Gradle e compartilha os fontes Java de `core` e dos sete consoles.

| Módulo | Responsabilidade | Tipos principais |
| --- | --- | --- |
| [core](../core) | Leitura de cartuchos e BIOS, relógio fiel ao hardware (`ConsoleClock`), contratos de emulação e vídeo (`GraphicsBackend`, `GpuRendererConfig`), emissor JIT (`JvmBytecodeEmitter`, `CodePageInvalidator`), telemetria (`FrameStageMetrics`, `DeveloperDiagnostics`), `AsyncDiscReader`, `FmvVideoPipeline`, `AudioResampler`/`DynamicRateControl`, `StateCodec` e pontes JNI (`mGBA`, `binjnes`, `touemu_vk`, símbolos `Java_org_emu_*`) | `RomLoader`, `RomImage`, `BootRom`, `Console`, `ConsoleClock`, `GraphicsBackend`, `GpuRendererConfig`, `HardwareProfile`, `JvmBytecodeEmitter`, `FrameStageMetrics`, `DeveloperDiagnostics`, `AsyncDiscReader`, `StateCodec`, `NativeLibrary`, `NativeVulkan` |
| [gba](../gba) | Associa ROM de GBA ao mGBA, com a configuração de BIOS de 16.384 bytes | `GbaConsole` |
| [gbc](../gbc) | Associa ROM de GB/GBC ao mGBA, com a configuração de boot ROM de 2.304 bytes | `GbcConsole` |
| [nes](../nes) | Associa a ROM de NES ao binjnes, com CPU, PPU, APU e entrada | `NesConsole` |
| [nds](../nds) | Núcleo experimental Java com duas CPUs + `ArmJit` A2/A3 (4 KiB/LRU/async/superblocos), telas, toque, contratos GPU (`DsGlBackend`, `DsShaderGen` `ds3d_main_v4`), save states e comunicação sem fio local na janela principal | `NdsConsole`, `LinkedNdsConsole`, `ArmCpu`, `ArmJit`, `DsMemory`, `DsVideo`, `DsGeometry`, `DsAudio`, `DsWireless`, `Eeprom` |
| [n64](../n64) | Núcleo experimental Java com CPU MIPS + `MipsJit` A2/A3 (4 KiB/LRU/async/superblocos/FPU), RSP/RDP + contratos GPU (`RdpGlBackend`, `RdpShaderGen`), `N64Audio` zero-alocação, save states e quatro portas | `N64Console`, `MipsCpu`, `MipsJit`, `N64Memory`, `Rsp`, `Rdp`, `N64Video`, `N64Audio`, `Pif`, `N64Controller` |
| [gamecube](../gamecube) | Núcleo em desenvolvimento (não jogável) em Java com PowerPC Gekko (`486 MHz`, `TB = ciclos/12`, `DEC` por borda, modo desempenho opcional `25–100%`) + `GekkoJit` A2/A3 (4 KiB/LRU/async/superblocos/HLE), MEM1 com dirty-page `4 KiB`, ARAM, DVD/ISO/NKit/CISO/GCZ/DOL + áudio DTK ADPCM, Flipper GX (11 formatos + mipmaps + TLUT + `EFB→Tex 0x0..0xC` + `FlipperShaderGen` GLSL 330/450), DSP HLE (AX + JAudio), 4 portas Joybus, Memory Card Slots A/B (YAGCD) e save states | `GameCubeConsole`, `GekkoCpu`, `GekkoJit`, `GekkoHleMemOps`, `GameCubeMemory`, `GameCubeDsp`, `GameCubeDvd`, `GameCubeDisc`, `FlipperGpu`, `FlipperShaderGen`, `GameCubeAudio`, `GameCubeMemoryCard`, `GameCubeFirmware` |
| [3ds](../3ds) | Núcleo em desenvolvimento (não jogável) em Java com ARM11/VFPv2 (`268,12 MHz`, modo desempenho opcional `25–100%`) + `Arm11Jit` A2/A3 (4 KiB/LRU/async/superblocos/HLE) e ARM9/PXI, descriptografia AES-128-CTR NCCH/RomFS, loader `.3dsx`/`.cro`, kernel HLE (`ArbitrateAddress 0..4`, `DSP:Event` 1:1, `HID:Pad`, serviços completos `gsp::Gpu`, `y2r:u`, `fs:USER`, `dsp::DSP`, `mvd:STD`, `ps:ps`, `csnd:SND`, `mic:u`, `soc:U`, `http:C`, `nwm::UDS`, `err:f`, `gsp::Lcd`, `news:u`), PICA200 (`PicaShaderGen` GLSL 330/450) + 3D estereoscópico, DSP 24 vozes, SaveData por metadados e save states | `N3dsConsole`, `Arm11Cpu`, `Arm11Jit`, `Arm11HleMemOps`, `Arm9Cpu`, `N3dsMemory`, `N3dsKernelHle`, `Pica200Gpu`, `PicaShaderGen`, `N3dsDspAudio`, `N3dsInput`, `N3dsFileSystem`, `N3dsKeys`, `N3dsFirmware` |
| [ui](../ui) | Interface Swing (temas JSON por geração + halo 3DS + `Fonte maior`, tamanho de janela lembrado, dicas de controle, assistente de BIOS na primeira execução), `EmulationLoop` + vigia `FreezeWatchdog` (5 s) + `RuntimeTelemetry` + `SlowSpeedAudioPolicy` (`< 90%`), **motor Vulkan 1.1+ nativo (`ui/vulkan/`, 0 erros Khronos Core+Sync)**, **motor OpenGL 3.3/4.4 (`ui/gl/`)**, áudio desktop (`AudioOutput`), entrada SDL3 (Bluetooth/4 modos GameSir Nova Lite), painel de desempenho (`F8`), Modo Desenvolvedor (`Ctrl+Shift+D`, Relatório v2 + PNGs + auto-relatório 60 s), `SmokeTestRunner` (`--smoke-test`) e benchmark de cenas | `Main`, `EmulatorWindow`, `DisplayPanel`, `RetroTheme`, `BiosAssistantDialog`, `ControlHints`, `EmulationLoop`, `FreezeWatchdog`, `RuntimeTelemetry`, `SlowSpeedAudioPolicy`, `EmulatedCpuClockConfig`, `SmokeTestRunner`, `OpenGlBackendFactory`, `VkContext`, `VkSwapchainWindow`, `GameCubeVulkanBackend`, `N3dsVulkanBackend`, `GameCubeGlBackend`, `N3dsGlBackend`, `N64GlBackend`, `NdsGlBackend`, `PerformancePanel`, `DeveloperDiagnosticsDialog` |

`Console` conecta a ROM a `Video`, `Audio` e `Input`. O mGBA e o binjnes executam quadros em C via JNI. [ExperimentalConsole](../core/src/main/java/org/emu/core/ExperimentalConsole.java) implementa os contratos de console, CPU, memória, vídeo, entrada e armazenamento para DS, N64, GameCube e 3DS. Todos os quatro núcleos próprios suportam `runFrame()`, `batteryData()`/`restoreBatteryData()`, e captura/restauração de save states com CRC32 via `StateCodec` (habilitando slots e rebobinagem).

O diretório `src/main/resources/archetype-resources/` contém arquivos de modelo do Maven e fica fora dos módulos da aplicação.

## Da ROM à tela

```mermaid
flowchart LR
    A["Menu Abrir ROM ou linha de comando"] --> B["EmulatorWindow · SwingWorker"]
    B --> C["RomLoader · arquivo solto ou ZIP"]
    C --> D["RomImage · tipo, origem e bytes"]
    D --> E["GBA / GBC (mGBA) · NES (binjnes)"]
    D --> K["DS · N64 · GameCube · 3DS (Java + JIT)"]
    K --> V["GraphicsBackend (OpenGlBackendFactory)"]
    V -->|GC e 3DS · padrão| VK["Vulkan 1.1+ nativo (VMA + Shaderc SPIR-V)"]
    V -->|DS, N64 e fallback| GL["OpenGL 3.3 / 4.4 (buffers persistentes)"]
    V -->|Precisão / Android| SW["Software (CPU)"]
    VK -->|Janela Vulkan direta| SWP["VkSwapchainWindow · GLFW (0 readback)"]
    VK -->|Anel VMA assíncrono| G["EmulationLoop · avanço de quadros"]
    GL --> G
    SW --> G
    E --> G
    G --> H["DisplayPanel · BufferedImage (double buffer)"]
    G --> J["Buffer circular PCM16 · AudioOutput + DRC"]
    H --> I["Java2D · moldura, escala, filtro e scanlines"]
```

1. `Main` interpreta `--bios-dir`, `--help` e um caminho opcional de ROM. Abre a janela na thread de eventos do Swing. Pelo menu ou pela linha de comando, `EmulatorWindow` inicia o carregamento em um `SwingWorker`.
2. `RomLoader` usa a extensão para escolher a validação do cabeçalho. Para ZIPs com várias candidatas, a janela apresenta a lista na thread de eventos e inicia a leitura em segundo plano após a escolha. `RomImage` conserva o caminho externo e, quando aplicável, o caminho interno da entrada.
3. A janela instancia a classe do console. `BiosSettings` e `BootRom` resolvem o firmware do GBA ou GB/GBC, e `MgbaConsole` entrega ROM e BIOS ao JNI. `NesConsole` entrega os bytes do cartucho à ponte do binjnes. [Ponte mGBA](../core/src/main/native/mgba_bridge.c) · [Ponte binjnes](../core/src/main/native/nes_bridge.c)
4. Na janela principal, `EmulationLoop` executa quadros em uma thread dedicada, usando a taxa do console. A cada quadro drena o PCM e publica a imagem mais recente na thread Swing. A pausa, o reset e a troca de cartucho interrompem o loop antes de alterar o núcleo.
5. `DisplayPanel` copia os pixels para uma `BufferedImage` e solicita a repintura. Java2D usa a escala, o filtro e as scanlines escolhidos. A janela principal exibe os FPS. As prévias de DS e N64 mostram o número de passos executados.

`AudioOutput` consome PCM16 em outra thread por uma `SourceDataLine` de Java Sound. O consumidor inicia com uma fila curta e ajusta o ganho gradualmente. O loop corrige pequenas diferenças de relógio do dispositivo pela ocupação da fila. O NES produz PCM mono, duplicado na saída estéreo do desktop.

`InputController` consulta os dispositivos do SDL3 e recebe eventos de teclado na thread de eventos do Swing. Ele resolve os perfis, envia os botões para cada porta `Input` disponível e encaminha os atalhos do jogador 1 para os menus. O mGBA sinaliza quando um cartucho pede vibração e a interface envia os pulsos ao SDL3.

`LinkedConsole` agrupa duas instâncias do mGBA no mesmo loop de emulação e compõe os dois quadros lado a lado. A ponte nativa alterna o avanço dos núcleos conforme as esperas e os eventos do subsistema serial do mGBA.

## Execução experimental de DS e N64

O [carregador](../core/src/main/java/org/emu/core/RomLoader.java) valida as seções do DS ou normaliza a ordem dos bytes do N64 antes de construir `RomImage`. O hash dessa imagem identifica o cartucho na biblioteca e no armazenamento. Os arquivos de [firmware](BIOS.md#firmware-experimental-de-nintendo-ds-e-nintendo-64) são inspecionados na criação do console. O reset usa os dados do cartucho.

| Componente | [Nintendo DS](../nds/src/main/java/org/emu/nds/NdsConsole.java) | [Nintendo 64](../n64/src/main/java/org/emu/n64/N64Console.java) |
| --- | --- | --- |
| Inicialização e CPU | `DsFirmware` identifica os arquivos locais. `DsSecureArea` usa a BIOS ARM7 quando necessário e prepara a cópia privada do cartucho. O reset copia as seções ARM9 e ARM7 para a RAM. Há dois ciclos do ARM9 por ciclo do ARM7. Os dois interpretam ARM e Thumb com cobertura parcial. O ARM9 tem CP15, TCM e caches de instruções e dados para a RAM principal | Boot HLE. O VR4300 interpreta instruções inteiras, desvios com atraso, operações parciais de ponto flutuante, LL/SC, acessos desalinhados por pares de instruções e exceções de TLB |
| Memória e periféricos | RAM principal de 4 MiB, memória compartilhada, FIFO, DMA, temporizadores, interrupções e leitura do cartão. `DsSerial` atende SPI, toque, energia, leitura do firmware e relógio do sistema hospedeiro | RDRAM de 4 MiB, DMA por PI, SI e SP, interrupções MI/VI e contador do CP0. O RSP executa parte das instruções escalares e vetoriais. `Pif` processa comandos Joybus das quatro portas e da EEPROM do cartucho. A PI acessa SRAM ou FlashRAM |
| Vídeo por software | Motores A e B, fundos, sprites, matrizes, polígonos com profundidade e texturas. `DsVideo` combina as duas telas de 256 × 192 conforme a disposição escolhida | O RDP rasteriza retângulos e triângulos com suporte parcial a texturas, cores interpoladas, profundidade e mistura. A VI lê RGBA5551 ou RGBA8888 da RDRAM e produz 320 × 240 ou 640 × 480 pixels |
| Áudio | Mixer de 16 canais com PCM8, PCM16, IMA-ADPCM e síntese básica | A interface de áudio (AI) consome PCM16 estéreo de duas entradas DMA. A execução do microcódigo de áudio do RSP ainda é parcial |

No N64, `N64Memory` copia 4 KiB para a DMEM do RSP e identifica o [IPL3 pelo CRC32](https://fileformats.org/code/firmware/n64/cic/) dos bytes `0x40–0xFFF`. Para as variantes 6101, 6102, 6103, 6105, 6106 e 7102, valida o destino, copia 1 MiB a partir de `0x1000` para a RDRAM e transfere o controle ao programa. Os demais cartuchos começam em `0xA4000040` com o registrador `t3` apontando para o início do código. A PIF ROM permanece opcional.

`N64Console.runFrame()` avança o contador do CP0 a 46.875.000 Hz: aproximadamente 59,94 campos/s para NTSC e 50 para PAL. No NTSC, guarda a fração entre quadros para não arredondar o relógio nem acumular erro. O desktop e o Android programam a execução usando essa taxa. A AI avança em lotes de até 4.096 ticks com saldo fracionário. Quando o computador atrasa, a reprodução ao vivo pode alongar o som em até 2× por interpolação. Isso muda o tom e preserva as amostras originais na gravação. Um desvio da CPU para si mesma seguido de NOP permite adiantar pares de instruções enquanto o RSP continua trabalhando. A espera termina antes de uma linha da VI ou do alarme do CP0, ou ao surgir uma interrupção.

O RDP lê comandos da RDRAM ou da DMEM do RSP. O modo 640 × 480 rasteriza triângulos em quatro posições por pixel e aplica filtragem de três pontos quando solicitada. A primeira amostra fica na RDRAM e as três auxiliares de cor e profundidade ocupam mais 12 MiB. O modo 320 × 240 usa amostragem pontual. O 16:9 é um ajuste da apresentação.

`CartridgeSave` atende à [EEPROM via Joybus](https://libdragon.dev/ref/group__joybus__commands.html), à SRAM e a um subconjunto dos comandos da [FlashRAM](https://n64brew.dev/wiki/Flash) MX29L1100. Apagar e programar são operações síncronas. O tipo é determinado pelo tamanho do save ou pela opção para novos cartuchos.

A temporização ainda é aproximada. O recíproco vetorial, as operações de ponto flutuante, a amostragem de texturas, a profundidade e a mistura de cores têm precisão limitada. Referências técnicas incluem o [manual do VR4300](https://n64dev.org/p/U10504EJ7V0UMJ1.pdf), o [guia do RSP](https://ultra64.ca/files/documentation/silicon-graphics/SGI_Nintendo_64_RSP_Programmers_Guide.pdf) e os [comandos do RDP](https://ultra64.ca/files/documentation/silicon-graphics/SGI_RDP_Command_Summary.pdf).

No fluxo normal do DS, `NdsConsole.runFrame()` avança 263 linhas de 2.130 ciclos de barramento e calcula o PCM por linha com o saldo fracionário do quadro anterior, a aproximadamente 59,83 Hz. A composição das imagens dos motores A e B ocorre ao exibir ou gravar o quadro; o Swing monta a disposição e `DsTouch` usa os mesmos retângulos para converter o mouse. A temporização dos caches e o processamento imediato da fila 3D são aproximações. Referência de hardware para [registradores, SPI, cache e vídeo do DS](https://mgba-emu.github.io/gbatek/).

No desktop, a prévia exige o modo desenvolvedor do DS ou do N64 em **Preferências**. `EmulatorWindow` suspende a sessão principal enquanto [ExperimentalVideoDialog](../ui/src/main/java/org/emu/ui/ExperimentalVideoDialog.java) está aberto. O temporizador Swing solicita uma atualização a cada 33 ms. O DS e os cartuchos de N64 com inicialização própria avançam 256 passos. Para o N64 com entrada direta, `advancePreview` limita o lote a 1.562.500 passos e verifica o tempo a cada 4.096 passos, com meta de 12 ms. O avanço rápido dobra esses limites. O botão manual sempre executa 256 passos sem reproduzir áudio.

[ExperimentalControls](../ui/src/main/java/org/emu/ui/ExperimentalControls.java) combina os perfis de teclado e gamepad com a entrada de cada jogador. O segundo DS compartilha o temporizador e troca dados por `DsWireless` no mesmo processo. Somente a instância principal fornece o áudio da sessão e grava o [save de bateria](FORMATOS.md#saves-de-ds-e-n64). A falta de quadros determinísticos e estados completos limita a integração com rebobinagem e [netplay](MULTIPLAYER.md#multiplayer-local-experimental-de-ds-e-n64).

No Android, [GameSession](../android/app/src/main/java/org/emu/android/GameSession.java) agenda o trabalho em uma única thread no ritmo de `Console.frameRate()`. [Preview](../android/app/src/main/java/org/emu/android/Preview.java) aplica toque ou analógico; DS e N64 então executam o quadro completo, avançam seu próprio mixer e entregam a imagem a `GameSurface` e o PCM a `AudioTrack`. O celular pode não acompanhar o ritmo nativo; a execução não substitui quadros por lotes reduzidos de instruções.

## Build e dependências

- O POM raiz (`groupId: org.emu`) fixa `maven.compiler.release=17` e UTF-8. Gerencia Clean 3.2.0, Resources 3.4.0, Compiler 3.14.1, Surefire 3.5.4 e JAR 3.5.0.
- O POM de `core` usa Exec Maven Plugin 3.5.0 em `generate-resources`. O CMake verifica o SHA-256 dos fontes e compila `touemu_mgba` (mGBA 0.10.5 + `blip_buf` + `inih`), `touemu_nes` (binjnes) e `touemu_vk` (sondagem dinâmica Vulkan 1.1+ via `libvulkan.so.1`/`vulkan-1.dll`, sem SDK em build), gerando recursos nativos em `org/emu/core/native/` e copiando as licenças para `META-INF/licenses/`. [POM](../core/pom.xml) · [CMake](../core/src/main/native/CMakeLists.txt) · [Integração binjnes](../core/src/main/native/binjnes.cmake) · [Avisos de terceiros](../THIRD-PARTY-NOTICES.md)
- O POM de `ui` usa LWJGL 3.4.3 (`lwjgl-sdl`, `lwjgl-opengl`, `lwjgl-vulkan`, `lwjgl-vma`, `lwjgl-shaderc` e `lwjgl-glfw`) com **perfis Maven ativados por SO e arquitetura** (`lwjgl-linux-x64`, `lwjgl-linux-arm64`, `lwjgl-windows-x64`, `lwjgl-windows-arm64`, além de `-Plwjgl-all` opcional), garantindo que cada instalador embuta apenas os nativos da própria plataforma. O perfil `jpackage-jdk25-ffm` ativa automaticamente `-Dorg.lwjgl.system.memoryBackend=ffm` em JDK 25+. Nenhum módulo fora de `ui/` importa `org.lwjgl.*`, mantendo o build Android 100% isolado. Assembly Plugin 3.7.1 gera o fat JAR `1.0.0` e `jpackage` gera `.deb` (declarando `libvulkan1, mesa-vulkan-drivers | vulkan-icd`, sem SDK Vulkan, com `-Xms256m -Xmx3g`, G1GC `MaxGCPauseMillis=10`, `ParallelGCThreads=2`, `ConcGCThreads=1`, `CICompilerCount=2`, `ReservedCodeCacheSize=384m` e `-Dsun.java2d.xrender=true`) e `.exe` (WiX 3, `-Dsun.java2d.d3d=true`) com `--add-modules java.desktop,java.management,jdk.unsupported,jdk.jfr` e validação ponta a ponta via `--smoke-test` no CI (executando GBA, GBC, NES, `touemu_vk` e conferindo nativos por plataforma e `12/12` licenças). [POM](../ui/pom.xml) · [Instaladores](INSTALADORES.md) · [Estudo Vulkan](ESTUDO-VULKAN.md)
- O aplicativo Android (`namespace: org.emu.android`, `applicationId: org.emu`) inclui `core`, `gba`, `gbc`, `nes`, `nds`, `n64`, `3ds` e `gamecube` em Java 17 puro, compila `touemu_mgba`, `touemu_nes` e `touemu_vk` via NDK/CMake para `arm64-v8a`, `armeabi-v7a` e `x86_64`, empacota as licenças em `assets/licenses/` e mantém regras ProGuard para todos os entrypoints JNI (`org.emu.core.MgbaConsole`, `org.emu.core.NativeVulkan`, `org.emu.nes.NesConsole`). [Módulo Android](ANDROID.md)

## Como adicionar um console

1. Crie o módulo Maven que depende de `core`, registre-o no POM raiz e declare sua dependência no POM de `ui`.
2. Adicione o tipo a `ConsoleType`. Inclua extensões, leitura de cabeçalho e validações no `RomLoader`. O reconhecimento do ZIP reutiliza as extensões do carregador. Atualize também o filtro do seletor na janela.
3. Implemente `Console`. Conecte o cartucho e o reset ao núcleo, forneça a taxa de quadros, implemente `runFrame()`, retorne o framebuffer por `Video` e o PCM por `Audio`, receba ações por `Input` e libere os recursos em `close()`. Para firmware externo, integre `BootRom` e `BiosSettings`.
4. Registre o console na criação de sessões em `EmulatorWindow`, no rodapé, na moldura de `DisplayPanel` e na lista inicial. Valide um cartucho solto, um em ZIP, um cabeçalho inválido e a renderização. Verifique o boot com e sem firmware quando aplicável.
5. Para o Android, inclua os fontes em `android/app/build.gradle` e registre o console no carregamento em `GameSession` e nos controles de `MainActivity`. Confira os testes de [integração das prévias](../android/app/src/test/java/org/emu/android/PreviewTest.java).
