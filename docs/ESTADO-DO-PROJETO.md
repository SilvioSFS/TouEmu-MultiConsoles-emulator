# Estado do projeto

Atualizado em 20 de dezembro de 2026.

## Paridade completa do aplicativo Android com Windows e Linux · parcial (sem Android SDK neste ambiente)

O aplicativo Android em `android/app/` recebeu todas as funcionalidades presentes nas versões desktop (Windows e Linux), organizadas em módulos Java 17 puros testáveis na JVM e integradas na interface nativa Material (`MainActivity`, `AndroidDialogs`, `GameSession`, `GameSurface`):

- **Arquivo, Biblioteca e BIOS (`AndroidLibrary`, `AndroidBiosManager`):** biblioteca persistente com busca, filtro por console, favoritos, tempo jogado e recentes (com cópia privada opcional para ROMs de até 32 MiB e permissão persistente SAF); importação e validação de BIOS/firmware para GBA (16 KiB), GBC (2.304 B), DS (`bios9`/`bios7`/`firmware.bin` ou `.zip`) e N64 (`pif.rom`), além de relatório completo de BIOS.
- **Save states, Rewind, Velocidade, Turbo e Trapaças (`AndroidStateStore`, `AndroidRewind`, `AndroidSpeed`, `AndroidCheats`):** estado rápido em memória, 5 slots persistentes com miniatura 120×80 ARGB e verificação SHA-256, estado automático (`auto.state`) ao pausar/fechar e retomada ao abrir, rebobinagem com intervalo adaptativo (4 quadros GBA/GBC/NES, 12 quadros DS/N64, 0–64 MiB), velocidades (`0,5×`, `1×`, `2×`, `4×`, `8×`, `Sem limite`), Turbo A/B (12 Hz) e editor/aplicação de trapaças em `cheats.txt` para todos os 5 consoles.
- **Controles Bluetooth, GameSir Nova Lite e Multiplayer (`AndroidGamepadRegistry`, `AndroidGamepadMapper`):** classificação por modelo (Xbox, PlayStation, Switch com troca natural A↔B/X↔Y, 8BitDo, GameSir Nova Lite nos 4 modos e genéricos), reconexão estável por `descriptor` preservando o mesmo jogador (1–4), perfis personalizados persistentes, assistente passo a passo **Mapear controle** (disparado automaticamente para controles genéricos desconhecidos), tela de **Diagnóstico em tempo real** (nome, `descriptor`, `VID:PID`, tipo, bateria via `InputDevice.getBatteryState()`, eixos/botões e botão **Copiar relatório**), zonas mortas separadas esquerda/direita, limiar de gatilhos, vibração configurável (`0–100%` via `InputDevice.getVibratorManager()` com fallback do aparelho) e ocultação/opacidade dos botões virtuais.
- **Áudio, Tela, Captura, Desempenho, Temas, Idioma, Link e Netplay (`GameSurface`, `AndroidMediaCapture`, `AndroidTheme`, `AndroidText`, `AndroidNetplay`, `AndroidSettings`):** volume (0–100%), mudo, taxa 44,1/48 kHz e canais individuais; filtros Pixel/Suavizado/Scanlines/LCD/CRT, proporção Original/4:3/Esticar, escala inteira, paletas GB/GBC, layouts DS (Auto/Vertical/Horizontal/Uma tela + Inverter), N64 320×240 vs 640×480 + 16:9 + acessórios portas 1–4 + seletor de memória DS/N64; captura PNG e gravação assíncrona WAV/AVI; Modo desempenho + pulo de quadros (0–2) + HUD `FPS · % · ms`; temas por console e idioma PT/EN; Cabo Link GBA/GBC (`LinkedConsole`), 2º DS sem fio local (`openLocalPeer`) e Netplay TCP experimental (`TOUN` rev 2).
- **Manifesto e R8:** adicionadas permissões `INTERNET` e `VIBRATE` em `AndroidManifest.xml` e regra `-keepclassmembers enum` em `proguard-rules.pro`.

**Verificação e itens não verificados:**

- **Verificado:**
  - Todos os 14 módulos Java 17 puros do Android compilaram sem erros com `javac --release 17` junto com `core`, `gba`, `gbc`, `nes`, `nds` e `n64`.
  - Todos os **9 testes unitários** de [PreviewTest.java](../android/app/src/test/java/org/example/touemu/android/PreviewTest.java) passaram na JVM (cobrindo toque DS em todos os layouts, analógico N64, mapeamento/classificação/reconexão/perfis de controles, save states + rewind + rejeição de corrupção, trapaças, biblioteca, importação de BIOS/ZIP, temas, idioma, gravação WAV/AVI e protocolo Netplay).
  - Todas as 5 classes de UI/plataforma Android (`MainActivity`, `AndroidDialogs`, `GameSession`, `GameSurface`, `VirtualStick`) passaram na checagem de compilação `--release 17` contra stubs da API 33+.
  - `mvn -o -pl ui -am -Djava.awt.headless=true verify` passou em **132 testes** (0 falhas, 0 erros) no desktop sem regressões.
- **Não verificado:** build Gradle/APK (`./gradlew :app:testDebugUnitTest :app:assembleDebug` / `assembleRelease` com R8) e execução/testes em aparelho Android real ou emulador Android (sem Android SDK instalado neste ambiente; validação completa ocorrerá via Android Studio ou GitHub Actions + aparelho real).

### Como validar o aplicativo Android

1. Em um ambiente com Android SDK (API 37.2, NDK 28.2, CMake 3.31.6) ou via workflow do GitHub Actions, execute:
   `cd android && ./gradlew :app:testDebugUnitTest :app:assembleDebug`
2. Instale `android/app/build/outputs/apk/debug/app-debug.apk` em um aparelho Android 13+ e teste:
   - **Arquivo:** abrir ROM/ZIP, reabrir pela **Biblioteca** e **Recentes**, importar BIOS do DS/GBA/GBC/N64.
   - **Emulação:** estado rápido, 5 slots com miniatura, estado automático, **Rebobinar (⏪)**, avanço rápido **(⏩)**, Turbo A/B e **Códigos de trapaça**.
   - **Controles:** parear o GameSir Nova Lite (nos modos DS4, XInput, Switch e Android), abrir **Controles → Diagnóstico**, testar reconexão após hibernação, vibração e o assistente **Mapear controle**.
   - **Tela, Áudio, Preferências e Multiplayer:** filtros/proporção/paleta GB, telas do DS (Vertical/Horizontal/Uma tela/Inverter), captura PNG e gravação WAV/AVI, Modo desempenho + HUD `FPS · % · ms`, temas por console, Cabo Link local e Netplay TCP.

**Commit sugerido:** `feat(android): implementa paridade completa de recursos com desktop no app Android`

## Correção de vídeo do DS (*Metroid Prime Hunters*) e desempenho de DS/N64 (2ª rodada) · verificado em benchmark

Após testar e descartar um protótipo de JIT por classes ocultas (`defineHiddenClass`) — que mostrou
regressão em testes A/B em jogos reais devido a verificação de classes, despacho megamórfico e
barreiras de escrita frente ao interpretador compilado pelo HotSpot C2 — corrigimos três falhas de
hardware DS que bloqueavam o vídeo de *Metroid Prime Hunters* e otimizamos os gargalos reais
apontados pelo JFR em *New Super Mario Bros.*, *Metroid Prime Hunters* e *Zelda: Ocarina of Time*
(detalhes completos em [DESEMPENHO.md](DESEMPENHO.md#4-rodada-2--avaliação-de-jit-em-bytecode-jvm-e-otimizações-guiadas-por-jfr-em-jogos-reais)):

- **Nintendo DS — correções de vídeo e cartucho (verificadas visualmente em *Metroid Prime Hunters* até o quadro 3000):**
  - **DMA repetitivo do slot de cartucho (`DsMemory.drainCardDma`):** drena todo o bloco de 512 bytes
    quando o jogo usa DMA modo 5 (ARM9) / modo 2 (ARM7) com `Repeat=1` e contagem de 1 palavra por
    disparo, disparando a IRQ 19 ao final (e também em comandos de 0 bytes com `AUXSPICNT` bit 14).
    Destravou o congelamento em tela preta logo após o aviso da ESRB em *Metroid Prime Hunters*.
  - **Sprites bitmap 2D (`DsVideo.drawSprites`):** implementa o mapeamento 2D (`DISPCNT` bit 6 = 0,
    largura 128 px ou 256 px via bit 5), eliminando as faixas horizontais na tela inferior durante a
    cutscene Actimagine.
  - **Captura de tela (`DISPCAPCNT` / `0x04000064`), composição no VBlank e `SWAP_BUFFERS` adiado:**
    renderiza os motores 2D/3D, executa `DISPCAPCNT` para VRAM LCDC e troca os buffers 3D (`0x50`)
    no início do VBlank (linha 192), antes que as rotinas de VBlank alterem `POWCNT1`/VRAM para o
    próximo quadro. Restaurada a renderização 3D correta nas duas telas (tela de título *Touch to
    Start* e menu *Select a Game Mode* verificados por captura de quadro). Versão do snapshot DS
    atualizada para `STATE_VERSION = 2` preservando o quadro renderizado no VBlank.
- **Nintendo DS — otimizações JFR (`Arm9Cache`, `ArmCpu`, `NdsConsole`, `DsVideo`, `DsGeometry`):**
  - Cache MRU de 1 entrada (`read32`/`read16`/`write`) em `Arm9Cache`; execução em fatias
    (`ArmCpu.runSlice`) ativa também com timers ligados e absorvendo stalls de I/D-cache internamente;
    rasterizador 3D `DsGeometry.triangle()` com intervalo horizontal exato por scanline, passo
    incremental `z`/`s`/`t`/`1/w` e `modulate()` sem divisões; acesso direto à página de VRAM em
    `DsVideo.drawText()`/`drawSprites()`/`drawAffine()` e `spriteMask` por prioridade.
  - ***New Super Mario Bros. (USA)* (1.200 quadros):** subiu de **70,48 FPS** (Bloco 10: 43 FPS) para
    **99,49 FPS (+41,2%)**, com os blocos 1–9 entre **72 e 173 FPS** e Bloco 10 em **58,75 FPS**
    (`CPU 7,79 ms/q`, `Vídeo 1,95 ms/q`, `Áudio 0,30 ms/q`).
  - ***Metroid Prime - Hunters (USA, Rev 1)* (1.200 quadros, 3D real):** subiu de **124,37 FPS**
    (pós-fix de vídeo) para **176,20 FPS (+41,7%)**, com todos os 10 blocos entre **114 e 506 FPS**
    (blocos 3D 4–10 entre 148 e 174 FPS; `CPU 5,08 ms/q`, `Vídeo 0,41 ms/q`, `Áudio 0,18 ms/q`).
- **Nintendo 64 — otimizações JFR (`Rsp`, `Rdp`, `N64Video`):**
  - Unificação de `Rsp.runCounted()` com `Rsp.run()` (`runInternal`) e inline dos opcodes escalares
    quentes (`Rsp.step()` caiu de 12,59% para 0,40% no JFR do Zelda); **early Z-test** em
    `Rdp.triangle()`, preenchimento 64 bits em `Rdp.fill()`, desenrolamento RGB + LUT `EXPAND_5` em
    `Rdp.pixel()`/`CombineCycle` e pré-cálculo de colunas `colSx`/`colSub` em `N64Video.copyArgbTo()`.
  - ***Zelda: Ocarina of Time (USA, Rev 2)* (1.200 quadros):** subiu de **50,31 FPS** (Bloco 10: 42
    FPS) para **78,75 FPS (+56,5% / 1,57×)**, com **todos os 10 blocos acima de 65,5 FPS**
    (`289 · 90 · 87 · 72 · 72 · 69 · 71 · 71 · 66 · 66 FPS`), checksum (`0x97b65c00`) e estado da CPU
    (`0x5cf6b5c1afdd81f7`) 100% idênticos bit a bit.

**Verificação e itens não verificados:**

- **Verificado:** `mvn -o -pl ui -am -Djava.awt.headless=true verify` passou em **132 testes** (0
  falhas, 0 erros, 0 ignorados), incluindo 3 novos testes em `DsHardwareTest` cobrindo DMA repetitivo
  de cartucho + IRQ 19, sprites bitmap 2D de 256 px e captura de tela `DISPCAPCNT` no VBlank;
  compilação `--release 17` dos fontes compartilhados com o Android (`core`, `nds`, `n64`, `Preview`,
  `AndroidGamepadMapper`) passou sem erros; benchmarks `--benchmark` de 1.200 quadros e capturas
  visuais de *Metroid Prime Hunters* validados no Linux x86-64 (OpenJDK 27.0.1.0.3) nas três ROMs
  reais do usuário (externas ao repositório).
- **Não verificado:** jogabilidade interativa na janela desktop Swing (incluindo gameplay 3D dentro
  das fases de *Metroid Prime Hunters*), Windows, e build Gradle/APK + execução em aparelho Android
  real (sem Android SDK neste ambiente).

### Como validar esta rodada

1. Abra a janela desktop com o novo JAR e teste *Metroid Prime Hunters* (cutscene, *Touch to Start*,
   menu 3D nas duas telas e entrada em fase), *New Super Mario Bros.* e *Zelda: Ocarina of Time*
   (incluindo menus, áudio, save states `F5`/`F7` e rewind `F9`):
   `java -XX:+UseG1GC -XX:MaxGCPauseMillis=10 -XX:+TieredCompilation -jar ui/target/ui-0.1.0-jar-with-dependencies.jar`

**Commit sugerido:** `fix(nds): corrige DMA de cartucho, bitmap OBJ 2D e DISPCAPCNT, e otimiza DS/N64 com JFR`

## Save states e rebobinagem (rewind) para Nintendo DS e Nintendo 64 · parcial

Nintendo DS e Nintendo 64 agora atingem paridade de **estados salvos** e **rebobinagem (rewind)**
com GBA, GB/GBC e NES na janela desktop:

- **Codec binário esparso com CRC32 (`StateCodec` em `core/`):** serialização determinística em Java
  puro (compatível com desktop e Android), com codificação esparsa em páginas de 4 KiB (omite páginas
  zeradas ou preenchidas com valor padrão, como o depth buffer `Float.POSITIVE_INFINITY` do 3D do DS)
  e validação antecipada de cabeçalho (`magic`, versão) e CRC32 antes de modificar qualquer estado
  ativo do console.
- **Nintendo DS (`NdsConsole`):** captura e restaura ARM9 e ARM7 (registradores, bancos de modo,
  CPSR/SPSR, flags e estado de laço ocioso), caches de instrução e dados (`Arm9Cache`), RAM principal
  (4 MiB), WRAM compartilhada, WRAM ARM7, ITCM, DTCM, registradores de E/S, filas IPC, timers, DMA,
  leitura de cartão, CP15 (recalculando mapa de MPU e TCM ao restaurar), bancos de VRAM (`A`–`I`),
  paleta, OAM, motor 3D (`DsGeometry`: matrizes, pilha, vértices, front/back/depth), 16 canais de
  áudio (`DsAudio`, descartando PCM pendente ao restaurar), SPI/RTC (`DsSerial`), EEPROM/Flash e
  RAM/registradores de rede sem fio local (`DsWireless`).
- **Nintendo 64 (`N64Console`):** captura e restaura VR4300 (`MipsCpu`: 32 registradores, CP0, 32
  entradas da TLB com invalidação do cache de páginas ao restaurar, FPU, HI/LO, PC/delay slot e
  reserva LL/SC), RDRAM (4 MiB), SP DMEM/IMEM (8 KiB), PIF RAM, registradores PI/VI/SI/MI/SP, `Rsp`
  e `RspVectors` (invalidando cache de instruções da IMEM ao restaurar), `Rdp` e `RdpTextures`
  (TMEM, paleta, tiles, combiner e resincronização das amostras de 640 × 480 via `copyFromCpu`),
  fila de DMA de áudio (`N64Audio`, descartando PCM pendente ao restaurar), save de cartucho
  (`CartridgeSave`: SRAM/EEPROM/FlashRAM e estado de comandos) e os 4 Controller Paks + estado de
  vibração em `Pif`/`N64Controller`.
- **Integração na interface e Rewind adaptativo:** `ExperimentalConsole` libera a sobrescrita de
  `supportsSnapshots()`, `captureState()` e `restoreState(byte[])`, habilitando automaticamente no
  desktop os 5 slots persistentes com miniatura (**Emulação → Estados salvos…**), estado rápido em
  memória (**F5/F7**), **Preferências → Estado automático** (`auto.state`) e rebobinagem (**F9**).
  `RewindHistory` usa intervalo de 12 quadros (`LARGE_FRAME_INTERVAL`) para DS e N64 (mantendo 4
  quadros para GBA/GBC/NES) e `EmulationLoop` ajusta o ritmo da rebobinagem pelo intervalo ativo,
  reduzindo em 3× o custo de CPU e triplicando o tempo de histórico no orçamento de 64 MiB.

**Medições locais (ROMs sintéticas de carga contínua, Linux x86-64, OpenJDK 27.0.1.0.3):**

| Console | Tamanho do snapshot | Captura (média) | Restauração (média) |
| --- | ---: | ---: | ---: |
| Nintendo DS (`ds_stress.nds`, 4 MiB RAM + VRAM) | 68,4 KiB | 1,33 ms | 0,58 ms |
| Nintendo 64 (`n64_stress.z64`, 4 MiB RDRAM) | 175,5 KiB | 0,65 ms | 0,42 ms |

*(Jogos comerciais que ocupam mais páginas de RAM/RDRAM gerarão snapshots proporcionalmente maiores,
tipicamente entre ~0,3 MiB e ~3 MiB, bem abaixo do limite de 16 MiB de `GameFiles`.)*

**Verificação e itens não verificados:**

- **Verificado:** `mvn -o -pl ui -am -Djava.awt.headless=true verify` passou em **129 testes** (0
  falhas, 0 erros, 0 ignorados), incluindo novos testes em `RewindTest` que verificam restauração
  visual imediata, descarte de áudio pendente, continuação determinística após restauração,
  persistência em `GameFiles` entre sessões, `RewindHistory` (intervalo de 12 quadros) e rejeição
  de snapshots corrompidos, truncados ou de outro console sem alterar o estado ativo; compilação em
  Java 17 (`--release 17`) dos fontes compartilhados com o Android (`core`, `nds`, `n64`, `Preview`,
  `AndroidGamepadMapper`) passou sem erros.
- **Não verificado:** testes interativos na janela desktop com jogos comerciais de DS e N64 (ex.:
  *New Super Mario Bros.*, *Zelda: Ocarina of Time*), estado automático ao fechar/reabrir jogos reais,
  uso prolongado de rewind em cenas pesadas, build Gradle/APK e execução em aparelho Android (sem
  Android SDK neste ambiente) e Windows.

### Como validar save states e rewind no DS e N64

1. Execute o JAR gerado (`java -XX:+UseG1GC -XX:MaxGCPauseMillis=10 -XX:+TieredCompilation -jar ui/target/ui-0.1.0-jar-with-dependencies.jar`) e abra uma ROM de DS ou N64.
2. Teste **F5** (salvar estado rápido) e **F7** (carregar estado rápido) no meio de uma cena ou menu, conferindo imagem, áudio e controles após carregar.
3. Abra **Emulação → Estados salvos…**, grave em um dos 5 slots (verificando a miniatura), avance no jogo ou feche e reabra a ROM, e carregue o slot salvo.
4. Ative **Preferências → Estado automático**, jogue alguns segundos, feche e reabra o mesmo jogo para confirmar a retomada automática.
5. Segure **F9** (rebobinar) por alguns segundos durante o jogo e solte para confirmar que o vídeo volta de forma fluida e o jogo continua normalmente sem estalos de áudio.

**Commit sugerido:** `feat(ds,n64): adiciona save states e rebobinagem (rewind) com codec esparso`

## Parte 1 (revisão final) e Parte 2 (desempenho de DS e N64) · parcial

**Fechamento da Parte 1 (controles Bluetooth e Android).** Veja os detalhes e a tabela expandida em
[CONTROLES-BLUETOOTH.md](CONTROLES-BLUETOOTH.md):

- **Deduplicação USB/Bluetooth e fantasmas:** `GamepadBackend.deduplicate(...)` passa a unificar o
  mesmo controle físico pelo número de série mesmo quando USB (`0300...`) e Bluetooth (`0500...`)
  geram GUIDs diferentes; sem número de série, preserva dois controles idênticos no mesmo barramento
  (evitando sumir o jogador 2) e descarta a cópia sem fio quando há par com fio de mesmo VID:PID/nome.
  Dispositivos desconectados ou com estado `SDL_JOYSTICK_CONNECTION_INVALID` são encerrados de
  imediato.
- **Entrega antes do quadro:** `EmulationLoop` chama `InputController.deliverBeforeFrame()` (incluindo
  as portas de DS/N64 em `ExperimentalControls`) logo antes de cada quadro, lendo o último estado
  publicado pela thread dedicada de polling de 4 ms sem aguardar o `Timer` de 16 ms do Swing.
- **Android:** a normalização de eixos/gatilhos foi isolada em `AndroidGamepadMapper` (compilada e
  testada na JVM). `MainActivity` normaliza `AXIS_LTRIGGER`/`AXIS_BRAKE` e `AXIS_RTRIGGER`/`AXIS_GAS`
  pelo intervalo do `InputDevice` (repouso em `-1` ou `0`), mapeia o gatilho esquerdo para `Z` no N64
  (alinhado a `KEYCODE_BUTTON_L2`) e para `L` nos demais consoles, e aceita fallback `AXIS_RX`/`AXIS_RY`
  no analógico direito.

**Parte 2 (benchmark por componente, JFR, otimizações e modo desempenho).** Veja a linha de base,
todas as medições passo a passo e os gargalos restantes em [DESEMPENHO.md](DESEMPENHO.md):

- **Benchmark ampliado:** `TouEmu --benchmark` agora imprime **tempo por componente** (`CPU`, `Vídeo`,
  `Áudio` em ms/quadro e %) e **hash do estado da CPU** (além de FPS por bloco, média, CPU do processo,
  heap e CRC32 dos quadros).
- **DS (`ds_stress.nds`):** subiu de **22,19 FPS** (44,98 ms/q) para **43,91 FPS**
  (22,70 ms/q, **+97,9% / 1,98×**) com `VarHandle` little-endian e caminhos rápidos em `DsMemory`
  (leitura, escrita e sinalização `syncEvent` apenas em cache miss real), tabela de despacho ARM de
  4.096 entradas, busca direta `LE_INT`/`LE_SHORT`, `LDR`/`STR` 32 bits direto em RAM principal,
  `aluNoFlags()` separado, execução em fatias (`ArmCpu.runSlice` / `NdsConsole`), tabela
  BGR555→ARGB em `DsVideo` e passo incremental de triângulos 3D em `DsGeometry`. Checksum
  (`0x64b17e76`) e estado da CPU (`0x2b7e91b6c72668f1`) permaneceram idênticos.
- **N64 (`n64_stress.z64`):** subiu de **37,91 FPS** (26,33 ms/q) para **55,50 FPS**
  (17,98 ms/q, **+46,4% / 1,46×**) com `VarHandle` big-endian em `N64Memory`, caminhos rápidos
  `read32`/`write32`, FPU single-precision em `float` puro, checagem preguiçosa de laço ocioso e
  cache direto de 1.024 páginas da TLB em `MipsCpu`, `Rsp.run` com estado em variáveis locais,
  `LQV`/`SQV` em 32 bits e laços vetoriais sem desvios internos em `RspVectors`, escalonamento por
  fatias MIPS/RSP de até 128 ciclos com sincronização exata em acessos SP/DP/MI/DMEM e rasterização
  incremental por span em `Rdp.triangle()`. Checksum (`0x012a5084`) e estado da CPU
  (`0x20df5af61a16be40`) permaneceram idênticos.
- **Buffer duplo sem bloqueio e Modo desempenho:** `EmulationLoop` passa a copiar o quadro em
  buffer duplo `int[2][]` na thread de emulação, retirando o `synchronized` da apresentação Swing
  (`DisplayPanel.showPixels`), com cache do gradiente CRT (zero alocações por quadro); novo submenu
  **Preferências → Desempenho** (modo desempenho, pulo de quadros de vídeo 0/1/2, desativar filtros
  pesados e indicador opcional `FPS · % · ms`), flags `-XX:+UseG1GC -XX:MaxGCPauseMillis=10
  -XX:+TieredCompilation` nos instaladores `jpackage` (`ui/pom.xml`), e perfil padrão mais leve no
  Android (320 × 240 no N64 e pulo adaptativo de no máximo 1 quadro de vídeo quando o aparelho atrasa).

**Verificação e itens não verificados:**

- **Correção RDP para o menu de pausa de Zelda: Ocarina of Time:** `Rdp.setColorImage` passa a
  aceitar buffers de cor de 8 bits `I8` (formato 4, 8 bits — comando `ff88013f 003b5000` usado para
  capturar o fundo do menu de pausa), além de `CI8`, `IA44` e `IA88`, com preenchimento por byte
  (`FillRectangle`), escrita de pixel, blending 8 bits e aceitação dos comandos `SetKeyGB` (`0x2a`),
  `SetKeyR` (`0x2b`) e `SetConvert` (`0x2c`). Coberto por teste unitário em `N64GraphicsTest` e
  **confirmado pelo usuário** ao abrir o menu no Zelda.
- **Verificado:** `mvn -o -pl ui -am -Djava.awt.headless=true verify` passou em **126 testes** (0
  falhas, 0 erros, 0 ignorados), incluindo 14 testes de controles, 3 testes SDL virtuais, 5 de netplay
  e toda a suíte de DS/N64; `AndroidGamepadMapper` e `Preview` compilaram em `--release 17` e passaram
  em verificação JVM; benchmarks e JFR foram executados no Linux x86-64 (OpenJDK 27.0.1.0.3).
- **Não verificado:** ROMs comerciais do usuário (New Super Mario Bros., Zelda: Ocarina of Time),
  GameSir Nova Lite físico (os 4 modos, vibração real e reconexão após hibernação), controles físicos
  Xbox/PS/Switch/8BitDo, execução gráfica da janela desktop, build Gradle/APK e desempenho em aparelho
  Android real (sem Android SDK neste ambiente) e Windows.

### Como validar esta rodada

1. **Controles (Parte 1):** abra o TouEmu com o GameSir Nova Lite (nos modos DS4, receptor/XInput,
   Switch e Android), verifique **Controles → Diagnóstico do controle…**, teste A/B/X/Y, D-pad,
   gatilhos e reconexão após o controle dormir. Se tiver dois controles iguais ou o mesmo ligado por
   USB e Bluetooth ao mesmo tempo, confira se não há duplicados nem sumiço do jogador 2.
2. **Benchmark (Parte 2):** rode o JAR nas suas ROMs de DS e N64 e compare FPS, tempo por componente e
   checksum com a linha de base anterior:
   `java -XX:+UseG1GC -XX:MaxGCPauseMillis=10 -XX:+TieredCompilation -jar ui/target/ui-0.1.0-jar-with-dependencies.jar --benchmark --warmup 120 --frames 1200 --bios-dir BIOS /caminho/para/ROM`
3. **Modo desempenho:** na janela principal, teste **Preferências → Desempenho** (Modo desempenho,
   pulo de quadros, desativar filtros pesados e indicador de `%` e `ms/q`) em um jogo de DS e em um de
   N64.

**Commits sugeridos:**
- Parte 1: `fix(controles): corrige deduplicação USB/BT, entrega pré-quadro e gatilhos no Android`
- Parte 2: `perf(ds,n64): otimiza memória, RSP/TLB, escalonamento por fatias e adiciona modo desempenho`

## Benchmark de linha de comando · parcial

**Novo modo `--benchmark`.** O `Main` passou a aceitar
`TouEmu --benchmark [--frames N] [--warmup N] [--bios-dir DIRETÓRIO] ROM_OU_ZIP`. O modo roda a
emulação sem a janela, reproduzindo o método das rodadas anteriores: 120 quadros de aquecimento
(padrão) e 1.200 quadros medidos em blocos de 120, copiando a imagem e drenando o PCM a cada quadro.
Ao final imprime a cadência nativa, o FPS de cada bloco, o FPS médio, o tempo de CPU do processo, o
heap antes/depois e o checksum CRC32 do quadro amostrado no fim de cada bloco, para detectar
regressão visual. As ROMs e as BIOS continuam externas.

- Aceita uma ROM solta ou um `.zip` com uma única entrada, nos cinco consoles (GBA, GB/GBC, NES, DS e
  N64). O núcleo é aberto pela mesma fábrica da janela (`EmulatorWindow`); a pasta de BIOS pode ser
  indicada por `--bios-dir`.
- Verificado no Linux x86-64 com uma ROM de teste de GB executada pelo mGBA: cadência nativa
  (59,73 Hz), FPS por bloco, média, CPU do processo, memória heap e checksum foram impressos; os
  caminhos de `--help` e de uso incorreto (sem ROM) também foram conferidos. O modo mede o núcleo sem
  a janela Swing.
- Rodadas reais executadas em 17/12/2026, Linux x86-64, Intel Core i3-8100 @ 3,60 GHz, OpenJDK
  21.0.13.1, 120 quadros de aquecimento e 1.200 medidos em blocos de 120, com os `.zip` fornecidos
  pelo usuário e as BIOS lidas da pasta `BIOS/`. ROMs e BIOS permanecem fora do repositório.

| Console e ROM | Média (1.200 quadros) | FPS nos 10 blocos de 120 | Checksum |
| --- | ---: | --- | --- |
| DS, New Super Mario Bros. (USA) | 70,48 FPS | 105 · 106 · 106 · 103 · 79 · 63 · 63 · 58 · 52 · 43 | `0x380ee3cc` |
| N64, Zelda: Ocarina of Time (USA, Rev 2) | 50,31 FPS | 157 · 60 · 56 · 45 · 45 · 43 · 45 · 46 · 44 · 42 | `0x6d376cea` |

- Consumo: o DS usou 105,3% de um núcleo (17,93 s de CPU em 17,03 s) e o N64 101,8% (24,29 s em
  23,85 s); o heap ficou estável (DS ~104 MiB, N64 ~80 MiB). Os blocos finais continuam abaixo da
  cadência nativa (DS 43 FPS, N64 42 FPS) e as médias ficam em linha com as rodadas já registradas
  acima (DS 70–73 FPS; N64 49–51 FPS). Windows, Android e outras cenas permanecem **não
  verificados**.

### Como validar o benchmark

1. Compile o JAR e rode, por exemplo,
   `java -jar ui/target/ui-0.1.0-jar-with-dependencies.jar --benchmark --warmup 120 --frames 1200 --bios-dir BIOS caminho/para/ROM`.
   Use uma ROM de DS (New Super Mario Bros.) e uma de N64 (Zelda, em 320 × 240) para comparar com as
   rodadas registradas aqui.
2. Rode a mesma ROM antes e depois de uma otimização, na mesma máquina, e compare a média, os blocos
   e o checksum. O checksum deve permanecer igual quando a mudança não altera a imagem.

**Commit:** `feat(benchmark): adiciona modo --benchmark sem interface`

## Revisão dos controles Bluetooth · parcial

**Revisão do subsistema de entrada no desktop e ajuste do Android.** O levantamento e os problemas
encontrados estão em [CONTROLES-BLUETOOTH.md](CONTROLES-BLUETOOTH.md). Resumo das correções: a
atribuição de jogador passou a usar a chave estável do dispositivo (GUID + série), então o controle
que dorme e reconecta volta ao mesmo jogador; controles listados ao mesmo tempo por USB e Bluetooth
são unificados; cada controle expõe o tipo detectado (Xbox, PlayStation, Switch ou genérico); o
`poll()` roda em uma thread própria de polling; a vibração ganhou intensidade configurável; o nível
de bateria é lido quando o SDL informa; e o mapeamento de um modelo pode ser sobrescrito por GUID em
`~/.emulador/controles-sdl.txt`. A zona morta agora é configurada separadamente para o analógico
esquerdo e o direito (`deadZoneLeft`/`deadZoneRight`); perfis com a chave antiga `deadZone` continuam
válidos.

**Novas telas.** **Controles → Diagnóstico do controle…** mostra nome, tipo detectado, conexão,
GUID, botões, direcional e eixos em tempo real, com um relatório que pode ser copiado.
**Controles → Mapear controle…** conduz o mapeamento passo a passo e salva um perfil por
dispositivo; um controle genérico sem mapeamento conhecido abre o assistente sozinho.

**Controles conectados com o emulador aberto.** O `poll()` agora chama `SDL_PumpEvents()` antes de
`SDL_UpdateJoysticks()`. Sem essa chamada o SDL só listava os controles presentes na abertura; um
controle conectado com o emulador já aberto não era reconhecido até reiniciar. Era o sintoma relatado
com o receptor USB do GameSir. A correção foi verificada no Linux com um gamepad virtual em
`/dev/uinput` e com a classe real `GamepadBackend`: com o jar antigo a lista ficou vazia durante todo
o teste e, com a correção, o controle apareceu assim que foi criado e permaneceu.

**Android.** Os gatilhos analógicos `AXIS_LTRIGGER`/`AXIS_RTRIGGER` agora viram os ombros L e R em
todos os consoles.

- O build Maven compila todos os módulos e o teste de mapeamento roda com eventos simulados
  (objetos `Gamepad` montados à mão), sem depender de hardware. O controle virtual SDL continua
  exercitado pelos testes automatizados.
- **Controle físico permanece não verificado.** Este ambiente não tem o GameSir Nova Lite, então os
  quatro modos (DS4, receptor/XInput, Switch e Android), a vibração real e a reconexão **não foram
  testados**. O hot-plug foi verificado com um controle virtual, não com o GameSir do usuário.
- O Android **não foi compilado nem executado aqui** por falta do Android SDK; a correção dos
  gatilhos está **não verificada** em aparelho.

### Como validar os controles

1. Ligue o Nova Lite no modo desejado (DS4, receptor/XInput, Switch ou Android) e conecte por USB ou
   Bluetooth. Abra o emulador e vá em **Controles → Diagnóstico do controle…**; confira nome, tipo
   detectado e conexão.
2. Com o emulador já aberto, conecte (ou reconecte) o controle e volte ao **Diagnóstico do
   controle…**: a lista deve atualizar sozinha, sem reiniciar o emulador.
3. Abra uma ROM de GBA/NES e teste A/B/X/Y, o D-pad, os gatilhos e os analógicos. Confirme as
   posições de A e B.
4. Em **Controles → Configurar e testar…**, ajuste a zona morta esquerda e a direita, o limiar de
   gatilho e a intensidade da vibração.
5. Deixe o controle dormir e reconecte para confirmar que ele volta ao mesmo jogador, sem reiniciar
   o emulador.
6. A lista completa de passos e a tabela de compatibilidade por modo estão em
   [CONTROLES-BLUETOOTH.md](CONTROLES-BLUETOOTH.md).

**Commit:** `feat(controles): revisa entrada de gamepads, diagnóstico e mapeamento por GUID`

**Commit do hot-plug:** `fix(controles): reconhece controle conectado com o emulador já aberto`

## Continuação da otimização de DS e N64 · parcial

**Mudanças escolhidas pelo perfil JFR anterior à rodada.** `DsVideo.mapped` consumia 7,20% das amostras. O mapeamento de VRAM agora resolve referências dos bancos uma vez quando os registradores de VRAM mudam; leituras por pixel evitam a consulta da máscara e a conversão dos índices dos bancos. Mapeamentos sobrepostos continuam retornando o OR dos bancos. No RSP, `Rsp.step` representava 9,52%; o cache de instruções substitui o vetor de validade separado por um marcador no próprio vetor de palavras, reduzindo uma leitura no caminho quente. Escritas da CPU e DMA continuam invalidando as palavras de IMEM afetadas.

**Correção do Start curto no N64.** Enter continua vinculado ao Start do jogador 1. Um toque curto agora permanece pressionado por pelo menos 40 ms antes de ser liberado, para que jogos que leem o controle uma vez por quadro não percam o pulso. A duração normal de pressionamento longo não muda.

- Benchmark sem JFR, Linux x86-64, Core i3-8100, JDK 27; 120 quadros de aquecimento e 1.200 quadros medidos em blocos de 120, incluindo cópia de imagem e drenagem do PCM. ROMs externas: New Super Mario Bros. (USA), com BIOS do DS, e Zelda: Ocarina of Time (USA, Rev 2), 320 × 240.

| Console | Antes (uma rodada) | Depois (duas rodadas) | Checksums antes/depois |
| --- | ---: | ---: | --- |
| DS, Mario | 72,25 FPS; último bloco 44 | 72,45 e 73,56 FPS; blocos finais 44 e 45 | `-10791713739` / `-10791713739` |
| N64, Zelda | 49,81 FPS; último bloco 42 | 50,61 e 51,26 FPS; blocos finais 43 e 44 | `-16818279066` / `-16818279066` |

Nesta amostra, a média depois subiu cerca de 1,0% no DS e 2,3% no N64. Como há só uma linha de base e o tempo por bloco varia bastante, trate a diferença como **indício, não confirmação de ganho geral**. Os blocos finais continuam abaixo da cadência nativa; 60 FPS estáveis não foram alcançados.

O perfil guiou os alvos, e as imagens amostradas permaneceram iguais. As técnicas estudadas para DraStic e Project64 foram reimplementadas de forma independente; nenhum código desses projetos foi usado. O RSP continua interpretado e os limites de compatibilidade permanecem. Referências: [apresentação do DraStic por Exophase](https://pyra-handheld.com/boards/threads/drastic-nintendo-ds-emulator-teaser-video.69571/), [análise clean-room de técnicas do DraStic](https://github.com/beebono/DSperate), [entrevista com Zilmar e Jabo](https://www.emulation64.com/pj64interview.php) e [tipos de CPU no Project64](https://github.com/project64/project64/blob/develop/Source/Project64-core/N64System/N64Types.h).

- Testes focados de controles, CPU, hardware DS, gráficos/sessão N64 e cache RSP passaram em **67 casos**, sem falhas, erros ou testes ignorados. O Maven compilou todos os módulos e montou o JAR executável.

### Como validar esta rodada

1. Abra New Super Mario Bros. (USA) com a pasta `BIOS/` configurada. Compare a animação e o FPS em uma cena com bastante movimento.
2. Abra Zelda: Ocarina of Time (USA, Rev 2) em 320 × 240. Na tela de título, toque Enter rapidamente para abrir o menu do jogo e acionar o save; navegue também com as setas e teste uma área com geometria, imagem e áudio.
3. O menu acima é o menu interno do Zelda; o seletor de slots de save state do TouEmu é outro recurso. O benchmark mede o núcleo sem a janela Swing. Desempenho em gameplay pela interface e em Android/Windows permanece **não verificado** nesta rodada.

**Commit:** `perf(emulacao): otimiza VRAM e RSP e corrige Start curto no N64`

## Otimização medida do núcleo DS e N64 · parcial

**Mudanças aplicadas nos caminhos quentes medidos.** No DS, cada página de VRAM com banco único agora guarda a máscara de endereço calculada ao mapear os bancos; o acesso por pixel evita consultar o tamanho do array em toda leitura. No N64, instruções repetidas da IMEM do RSP ficam em cache. Escritas da CPU e DMA para IMEM invalidam as palavras afetadas antes da próxima execução.

- Um perfil JFR combinado confirmou `DsVideo.mapped` (7,0% das amostras), `ArmCpu.executeArm` (6,2%), `Rsp.step` (9,9%), `RspVectors.execute` (7,4%) e o caminho MIPS `execute`/`dispatch` (11,6%). Os percentuais pertencem à gravação com os dois jogos e servem para escolher alvos, não são custo isolado por console.
- Benchmark local sem JFR: Linux x86-64, Core i3-8100, JDK 27, 120 quadros de aquecimento, 1.200 medidos em blocos de 120. O loop inclui emulação, cópia de imagem a cada quadro e drenagem do PCM. Usa New Super Mario Bros. (USA), com as BIOS do RAR carregadas, e Zelda: Ocarina of Time (USA, Rev 2), em 320 × 240.

| Console | Antes, uma rodada (média; último bloco) | Depois, duas rodadas (média; último bloco) |
| --- | ---: | ---: |
| DS, Mario | 69,2 FPS; 43 | 70,6 e 72,9 FPS; 43 e 44 |
| N64, Zelda | 47,3 FPS; 37 | 49,2 e 49,1 FPS; 42 e 42 |

As médias das duas rodadas depois ficaram cerca de 3,8% acima da linha de base nos dois jogos. Os checksums de imagem amostrada coincidiram antes e depois. A melhora é mensurável, com cenas ainda abaixo da cadência nativa: Mario cai para 43–44 FPS e Zelda para 42 FPS nos blocos finais. O benchmark não inclui a janela Swing nem mede Windows, Android, outras cenas ou sincronização de áudio nos alto-falantes; a estabilidade nesses ambientes segue **não verificada**.

**Build e testes focados.** `mvn -o -pl ui -am -DskipTests package` compilou e montou o JAR. Em seguida, `mvn -o -pl ui -am -Dtest=ExperimentalCpuTest,DsHardwareTest,N64SessionTest,ExperimentalConsoleTest,RspInstructionCacheTest -Dsurefire.failIfNoSpecifiedTests=false test` passou em **48 testes**, sem falhas ou testes ignorados. O teste novo altera uma instrução RSP já buscada, invalida a palavra da IMEM e verifica o resultado atualizado.

### Como validar a otimização

1. Abra New Super Mario Bros. (USA) com a pasta `BIOS/` configurada e jogue com as duas telas. Observe o contador de FPS em uma fase com rolagem e movimento.
2. Abra Zelda: Ocarina of Time (USA, Rev 2) em 320 × 240. Compare a navegação no menu e uma área com geometria/texturas; confirme que os saves e o som continuam funcionando.
3. Compare com a versão anterior na mesma máquina, janela, resolução, cena e configuração de áudio. O teste automático mede o núcleo e a cópia de quadro; a janela real pode apresentar números menores.

**Commit:** `perf(emulacao): otimiza VRAM do DS e instruções RSP do N64`

## Correção do build Android · tabela da BIOS ARM7

**Correção aplicada e confirmada no GitHub.** A leitura da tabela KEY1 em `DsSecureArea` separa a criação do `ByteBuffer`, o ajuste da posição e a criação da visão `IntBuffer`. Isso evita depender do tipo de retorno covariante de `position(int)`, que não está presente no stub Android usado pelo compilador do workflow.

- A compilação isolada de todas as fontes do módulo `nds`, com `javac --release 21` e o `core` já compilado, passou.
- O usuário confirmou que o workflow do GitHub passou após o commit. A validação local do APK continua indisponível porque este ambiente não tem Android SDK nem `android.jar` configurado.

## N64: controle e engasgos · parcial

- As setas do teclado e o D-pad de gamepads agora também movimentam o analógico do N64, além de enviar o D-pad digital. Isso permite navegar em jogos que consultam o analógico nos menus. W/A/S/D seguem disponíveis.
- Os perfis novos usam zona morta de 20% e limiar de gatilho de 35%, em vez de 60%. Perfis já salvos mantêm os valores escolhidos anteriormente; revise-os em **Controles → Configurar e testar…** se o analógico ou gatilho ainda parecer insensível.
- Os três testes SDL de controles virtuais passaram, cobrindo detecção, botões, direcional, eixos, vibração e desconexão. Não há `/dev/input` neste ambiente; controle físico continua **não verificado**.
- O perfil combinado de JFR e a comparação antes/depois do cache RSP e da máscara de VRAM estão na seção [Otimização medida do núcleo DS e N64](#otimização-medida-do-núcleo-ds-e-n64--parcial). O gamepad físico continua **não verificado**.

## Desempenho do DS e do N64 · parcial

**Otimizações e temporização aplicadas.** No DS, busca sem laço nas quatro vias do cache ARM9 e acesso mais direto às leituras de VRAM com bancos sobrepostos. A composição dos motores 2D é adiada até a imagem ser exibida ou gravada; em tela única, compõe só o motor visível. A gravação continua copiando cada quadro. No N64, busca de instruções em arrays, conversão direta do framebuffer nativo, tabela de cores RGBA5551 e transferência rápida de vetores RSP alinhados. O relógio do N64 conserva a fração de ciclos entre quadros: 59,94 campos/s em NTSC e 50 em PAL. O DS usa seus 263 × 2.130 ciclos por quadro (aprox. 59,83 Hz). O Android agora executa quadros completos do DS e N64 nessa cadência; antes usava lotes reduzidos a 30 atualizações/s.

**Benchmark de referência anterior à otimização de núcleo, 16/12/2026.** Linux x86-64, Core i3-8100, JDK 27. Cada rodada aqueceu 120 quadros e mediu 1.200. As medições executaram emulação, cópia de imagem e drenagem de PCM; o cenário alternado do DS copiou a imagem a cada dois quadros. O DS usou New Super Mario Bros. (USA), com as BIOS lidas do RAR localizado na pasta `BIOS/`; o N64 usou Zelda: Ocarina of Time (USA, Rev 2), em 320 × 240 e boot HLE. ROMs e BIOS permaneceram fora do repositório. A comparação mais recente aparece acima.

| Console e modo | Média dos 1.200 quadros | FPS nos dez blocos consecutivos de 120 quadros |
| --- | ---: | --- |
| DS, vertical e vídeo em todos os quadros | 70,4 | 76 · 97 · 112 · 109 · 80 · 59 · 67 · 61 · 55 · 44 |
| DS, tela única e vídeo em todos os quadros | 75,9 | 101 · 130 · 129 · 132 · 74 · 69 · 67 · 61 · 51 · 48 |
| DS, vertical e vídeo a cada 2 quadros | 80,7 | 107 · 141 · 139 · 143 · 77 · 75 · 73 · 65 · 54 · 49 |
| N64, 320 × 240 | 46,8 | 156 · 56 · 53 · 42 · 42 · 33 · 42 · 45 · 42 · 40 |

Os números variam conforme a cena. O benchmark roda sem limite de tempo: os FPS altos nos primeiros blocos não se mantêm e não representam a cadência normal da interface. Os três testes do DS ficam acima da taxa nativa na média, mas caem para 44–49 FPS nos blocos finais. A composição alternada melhora a média sem acelerar as CPUs, mas a execução de todos os quadros e o áudio continuam preservados. O N64 ficou abaixo dos 59,94 campos/s esperados para o cartucho NTSC, com 40 FPS no último bloco. O perfil Java atribui a maior parte do custo do N64 à interpretação da CPU/RSP; o perfil do DS destaca a CPU ARM e o acesso à VRAM.

**Resultado parcial.** O objetivo é manter a cadência nativa de cada console — DS em aproximadamente 59,83 Hz, N64 NTSC em 59,94 Hz e N64 PAL em 50 Hz — sem pular instruções nem reduzir a qualidade do áudio. A economia de composição ajuda quando a interface não consegue exibir cada quadro. O N64 continua limitado pelo interpretador de CPU/RSP e, no teste, ficou abaixo da cadência NTSC em cenas posteriores. No Android, a mudança para quadros completos foi compilada apenas na classe independente de entrada; o build Gradle e a execução em aparelhos não foram verificados porque este ambiente não tem Android SDK. Também não foram medidos 640 × 480, Windows ou outros celulares/jogos.

**Build e testes.** `mvn -o -pl ui -am -Djava.awt.headless=true verify`, com JDK 27 e loopback TCP liberado para os testes de netplay, passou nos **110 testes**, sem falhas nem testes ignorados, e montou o JAR.

### Como validar o desempenho

1. Abra New Super Mario Bros. (USA), teste as duas telas e **Tela → Telas do DS → Tela única**. Em velocidade normal, a cadência esperada é próxima de 59,83 quadros/s. Durante a gravação de vídeo, confirme que todos os quadros continuam sendo registrados.
2. Abra Zelda: Ocarina of Time (USA, Rev 2) e confira **Tela → Nintendo 64 → 320 × 240**. A ROM NTSC deve usar aproximadamente 59,94 campos/s; em cenas pesadas, a máquina pode executar menos que isso.
3. No APK, teste o toque do DS e o analógico do N64. A sessão agora executa quadros completos; desempenho, sincronização do áudio e temperatura precisam de validação em um aparelho real.

**Commit:** `fix(emulacao): sincroniza DS e N64 aos relógios nativos`

## Marco 4 · Paridade de recursos de DS e N64

**Parcial e experimental.** A sala TCP agora aceita N64 nos dois computadores. Cada pessoa recebe o controle 1 ou 2; botões, botões C e os dois eixos do analógico são enviados com atraso configurável. Ao entrar, o novo N64 copia os dados de bateria da sessão local e, ao sair, devolve o save atualizado.

- O protocolo versão 2 aceita os 17 botões e os eixos analógicos limitados a −80…80. A cada 60 quadros, a sessão N64 compara um resumo da imagem exibida e dos dados de bateria. O aviso da janela identifica esse modo e informa que não há rollback.
- `mvn -o -pl ui -am -Djava.awt.headless=true verify` passou nos **106 testes**, incluindo cinco testes de netplay, e montou o JAR da interface. A execução usou JDK 27; os sockets locais foram liberados para a suíte TCP.
- Áudio, taxa de amostragem, câmera lenta, avanço rápido, cheats, gravação e capturas usam os menus e serviços comuns já integrados. Biblioteca, ZIP, perfis e temas de DS/N64 permanecem disponíveis.

**Ainda pendente.** DS pela rede, save states, rewind e rollback. O resumo periódico do N64 compara pixels e bateria, não o estado completo da CPU e dos periféricos. Ele pode não detectar divergências antes de elas alterarem a imagem ou o save; determinismo comercial, internet pública, Windows e uso em dois aparelhos reais não foram verificados. Controller Paks simultaneamente editados podem divergir entre os computadores.

### Como validar o Marco 4

1. No GitHub Actions, confira o APK após o último commit. Para o build desktop, execute `mvn clean verify` com o JDK 21 ou mais novo.
2. Abra o mesmo cartucho N64 nos dois computadores e use **Emulação → Netplay experimental → Criar sala…** em um e **Entrar por IP…** no outro. Comece com atraso de 3 quadros e porta 27886.
3. Com uma ROM de teste para dois jogadores, confira Player 1 no anfitrião e Player 2 no convidado. Teste A, C-direita e o analógico. Saia da sala e confirme que o save continua disponível localmente.
4. No DS, confirme que o netplay ainda aparece indisponível. Para rewind e estados, o menu os desativa enquanto o console não fornece captura completa do hardware.

**Commit:** `feat(netplay): adiciona sala experimental para Nintendo 64`

## Marco 3 · Nintendo 64 na janela principal

**Parcial, verificado no Linux em 15/12/2026.** O desktop abre a ROM do N64 na janela principal com o tema Grafite. A execução usa uma thread própria. O avanço manual permanece em **Preferências → Modo desenvolvedor do N64**, desativado por padrão. Naquele marco, o Android ainda usava uma prévia; a atualização de 16/12 passou a executar quadros completos no ritmo nativo, conforme a seção [Desempenho do DS e do N64](#desempenho-do-ds-e-do-n64--parcial). O build Gradle e a execução em aparelho continuam não verificados.

### Verificações do N64

- **Build.** JDK 21 e `mvn -o clean verify` com as dependências nativas locais em uma cópia temporária. Os 105 testes passaram, sem falhas nem testes ignorados. A construção isolada evitou alterar arquivos de `target/` já rastreados pelo Git. O JAR contém o núcleo e o tema do N64. A inspeção não encontrou cartuchos, saves nem arquivos de BIOS.
- **Cartuchos e boot.** Os testes existentes cobrem a normalização de [.z64, .v64, .n64 e .u64](FORMATOS.md#cabeçalhos-de-ds-e-n64), inclusive em ZIP. O boot HLE funciona sem PIF original. A presença de `pif.rom` permite inspecionar o tamanho, mas o código do firmware não é executado.
- **Demos e testes de hardware.** Executei no JAR as duas demos Hello World de 16 bits (CPU e RDP) e os testes CPUADD, CP1ADD, RSPCPUADD, RSPCP2LTV, RSPCP2VADD e RSPCP2VMADN da [coleção de PeterLemon](https://github.com/PeterLemon/N64), de [domínio público](https://github.com/PeterLemon/N64/blob/master/LICENSE). As demos produziram imagem e os testes exibiram PASS. Os arquivos ficaram fora do projeto. O CP1ADD revelou que a FPU precisava estar habilitada no fim do boot. A transposição vetorial corrigiu a parada de Zelda em `EAB05800`.
- **Zelda Ocarina of Time (USA, Rev 2).** O ZIP fornecido foi aberto sem PIF. No núcleo, entradas simuladas de Start e A levaram à seleção de arquivos e à criação de um nome. Uma nova sessão leu os dados de SRAM, mostrou o mesmo nome e os três corações e entrou na introdução. Avancei os diálogos de Navi com A. Depois que os corações e botões apareceram, as mudanças de direção do analógico simulado moveram Link da cama para diferentes lados da casa. A jogabilidade foi verificada nesse trecho. Houve amostras estéreo não nulas no título e na introdução. A tela de nome apresentou caracteres japoneses nessa revisão americana. A aparência e o idioma dessa tela ainda precisam de correção.
- **Janela e controles.** Em tela virtual Xvfb com perfil isolado, testei a abertura do ZIP, P para pausar e retomar, Shift e T para Z e C-cima e a troca de resolução e proporção. Controle simulado nas portas 1 e 4, quatro dispositivos simultâneos, desconexão, reconexão, zona morta e gatilho passaram na verificação local. Os [testes de sessão](../ui/src/test/java/org/example/touemu/n64/N64SessionTest.java) cobrem os tipos de save e a restauração com quatro Paks. A vibração foi verificada pelo sinal do Rumble Pak.

### Desempenho e limites do N64

No Core i3-8100 com Linux e Java 21, medi os primeiros 1.200 campos NTSC do Zelda, sem entrada e sem esperar o relógio real. Um programa temporário drenou o áudio e comparou o hash dos pixels de cada campo com o anterior, fora do Swing. O teste anterior usou diretamente 781.250 ticks de CPU e 800 amostras estéreo por campo. O novo usou `runFrame()` do JAR com áudio a 48 kHz. As 529 mudanças de imagem em cada execução incluem a animação de abertura. Um campo da VI pode repetir a imagem anterior.

| Configuração | Tempo | Campos/s | Mudanças de imagem/s | Mudanças/s nos últimos 600 campos |
| --- | ---: | ---: | ---: | ---: |
| Núcleo anterior, 320 × 240 | 41,870 s | 28,7 | 12,6 | 7,5 |
| JAR atual, 320 × 240 | 24,850 s | 48,3 | 21,3 | 13,5 |
| JAR atual, 640 × 480 | 58,799 s | 20,4 | 9,0 | 5,6 |

Em um teste separado com a SRAM restaurada, o núcleo completou 18.000 campos em 364,23 s sem exceção, incluindo a introdução e o controle na casa. O teste usou entradas programadas e execução sem limite. A velocidade variou durante a partida.

**Parcial.** O contador da janela mede campos executados. A cadência nativa é 59,94 campos/s em NTSC e 50 em PAL; não há meta artificial de 60 para todos os cartuchos. Os resultados variam conforme a cena e a carga do computador. O teste anterior já excluía o limite de 12 ms da prévia. A execução contínua ainda pode ficar abaixo do tempo real, sobretudo em 640 × 480. O áudio ao vivo acompanha quedas de velocidade até o limite de 2× de alongamento, com possível alteração de tom e cortes.

A cobertura de CPU, FPU, TLB, instruções vetoriais, texturas, mistura, profundidade e temporização continua incompleta. A RDRAM é de 4 MiB. O renderizador usa software. A opção OpenGL fica pendente. O tipo de save novo depende da seleção manual e a FlashRAM simula as operações de gravação sem atraso.

**Não verificado.** Partida completa, outros títulos comerciais, jogos PAL, fidelidade do som em alto-falantes, EEPROM e FlashRAM em jogos comerciais, gamepads e vibração físicos, partida de quatro jogadores, Windows e dispositivos Android. Estados completos e rewind continuam pendentes para DS e N64. O netplay do N64 foi adicionado como experimental no Marco 4; DS online segue pendente.

### Como validar o Marco 3

1. Compile com `mvn clean verify` usando JDK 21 e abra `java -jar ui/target/ui-0.1.0-jar-with-dependencies.jar`. Em **Arquivo → Abrir ROM…**, selecione o ZIP do Zelda ou a ROM. Deixe o modo desenvolvedor desmarcado. Para esse jogo, mantenha a memória padrão SRAM.
2. Aguarde a tela de título e pressione **Enter** para Start. Use **Z** para A, **X** para B, **W/A/S/D** para o analógico, **Shift** para o gatilho Z e **T/F/G/H** para os botões C. Teste **P**, o volume e o canal AI. Crie um arquivo em um espaço livre e reabra o jogo para conferir se o nome voltou. Confirme o arquivo, avance os diálogos com **Z** e teste o movimento pela casa assim que aparecerem os corações.
3. Em **Tela → Nintendo 64**, compare 320 × 240 e 640 × 480 na mesma cena. Confira **Tela larga 16:9**. Essa opção alarga a imagem e mantém o campo de visão. Para mais velocidade, use 320 × 240.
4. Em **Emulação → Multiplayer local → Atribuir controles…**, selecione as portas e acessórios. [Controles](ENTRADA.md#controles-de-ds-e-n64) · [Tipos e tamanhos de save](FORMATOS.md#saves-de-ds-e-n64)

## Marco 2 · Nintendo DS na janela principal

**Parcial, com partida verificada no Linux em 14/12/2026.** O DS abre diretamente na janela principal, com duas telas, teclado, perfis de entrada, toque por mouse, áudio e indicador de FPS. A execução contínua usa a thread de emulação e tem meta de 59,83 quadros por segundo. O avanço manual e o segundo DS ficam em **Preferências → Modo desenvolvedor do DS**, desativado por padrão. A escolha vale para a próxima abertura de cartucho na sessão.

**Núcleo.** O ARM9 passou pela leitura de CP15 que interrompia o Marco 1. A implementação amplia ARM e Thumb, inclui caches, TCM, troca de contexto de interrupções, temporizadores, FIFO, DMA, leitura do cartão, SPI e relógio. Os dois motores 2D compõem fundos e sprites. A geometria 3D processa comandos, matrizes e texturas por software. O mixer de 16 canais produz áudio por linha. Consulte a [arquitetura](ARQUITETURA.md#execução-experimental-de-ds-e-n64) e os [tamanhos de EEPROM e Flash](FORMATOS.md#saves-de-ds-e-n64).

### O que foi verificado

- Com JDK 21 no Linux, `mvn clean verify` passou em 94 testes, sem falhas ou testes ignorados. O build foi executado em uma cópia temporária com dependências locais, sem a pasta de BIOS. A inspeção do JAR confirmou que os arquivos de teste, ROMs, BIOS e saves ficaram de fora.
- Os [testes do barramento](../ui/src/test/java/org/example/touemu/nds/DsHardwareTest.java) cobrem caches, TCM, temporizadores em cascata, interrupção de VBlank sem BIOS, FIFO, SPI, relógio e Flash. Os [testes do console](../ui/src/test/java/org/example/touemu/ui/ExperimentalCpuTest.java) incluem um pequeno programa montado durante o teste que altera a imagem ao receber botões, desenha nas duas telas e produz PCM estéreo. Também verificam um quadrilátero texturizado, a inversão do toque e a preservação do save.
- O [homebrew Blimp Chicken DS](https://github.com/My-name-is-TJ/blimp-chicken-ds/releases/tag/NdsFile), cujo autor [publicou o jogo sob CC0](https://github.com/My-name-is-TJ/blimp-chicken-ds#license), executou 560 quadros no JAR com os arquivos externos e outros 560 com a pasta vazia. Nos dois casos houve áudio PCM, introdução e partida. As duas imagens do último quadro coincidiram.
- **New Super Mario Bros. (USA)** abriu pelo ZIP com os três componentes do RAR em `BIOS/`. Em perfil de teste isolado no Xvfb, a janela principal exibiu as duas telas. Clicar em **Mario Game** com a mira abriu **Select a file**. Teclado, pausa e retomada também responderam. Uma execução do núcleo do JAR com entradas programadas chegou ao Mundo 1 e à fase 1-1, com deslocamento, salto, rolagem do cenário, atualização do mapa e PCM com sinal.
- **Desempenho parcial.** Sem limite de velocidade e sem Swing, 3.500 quadros do jogo levaram 57,152 s, média de 61,2 quadros/s. Os sete intervalos de 500 quadros variaram entre 44,1 e 90,8 quadros/s. O teste inclui a cópia da imagem, leitura do PCM e amostras para diagnóstico. A janela com limite de velocidade atingiu 60 FPS nos menus e apresentou quedas. A taxa constante ainda não está garantida.

**Limites.** Há cenas com composição incompleta. O renderizador simplifica iluminação, recorte, transparência e efeitos por linha. A fila 3D e o DMA têm temporização aproximada. A cobertura de instruções, proteção de memória, serviços sem BIOS e dispositivos SPI é parcial. O relógio usa a hora local e não é determinístico. O firmware é lido sem ser modificado. O modo automático de save estima a capacidade pela ROM e respeita um arquivo existente válido.

**Não verificado neste marco.** Qualidade do som nos alto-falantes, gravação e retomada de progresso feita pelo próprio Mario, partida completa, outros jogos comerciais, gamepad físico, Windows e Android. O código Android foi atualizado depois para executar quadros completos; falta validar o APK e o comportamento em aparelho. O N64 ficou fora deste marco.

### Como validar o Marco 2

1. Deixe os arquivos do DS em `BIOS/` como no Marco 1. Com o JDK 21, execute `mvn clean verify` e depois `java -jar ui/target/ui-0.1.0-jar-with-dependencies.jar`.
2. Em **Arquivo → Abrir ROM…**, abra o ZIP ou o arquivo `.nds`. Confira a janela principal e o áudio. O relatório fica em **Arquivo → BIOS → Verificar BIOS do DS…**.
3. Clique em **Mario Game** na tela inferior. Escolha um arquivo, avance com Z e use a seta para a direita no mapa. Entre na fase com Z. Teste salto, movimento, volume e pausa com P. Observe os FPS nas transições.
4. Em **Tela → Telas do DS**, teste a disposição horizontal e a inversão. Para testar a prévia, marque **Preferências → Modo desenvolvedor do DS** e reabra a ROM. Desmarque a opção e reabra para voltar à execução contínua.

## Marco 1 · BIOS do DS e inicialização direta

**Diagnóstico.** Os três arquivos do DS estavam dentro de `Nintendo DS Bios and Firmware.rar`. O carregador procurava arquivos soltos e não lia o RAR. Os nomes e tamanhos estavam corretos. O arquivo `Z64 BIOS.7z` contém versões do firmware do acessório Mr. Backup Z64, sem PIF ROM de 1.984 bytes.

**Implementado.** DS e N64 usam [uma pasta externa por vez](BIOS.md#firmware-experimental-de-nintendo-ds-e-nintendo-64) no desktop. Por padrão, é `BIOS/` na raiz do projeto ou da instalação. Uma escolha explícita substitui esse padrão. A busca automática ignora as cópias anteriores em `~/.emulador/bios/`. O DS aceita arquivos soltos e lê diretamente do RAR os componentes que faltarem, em memória. A BIOS ARM7 permite preparar a área segura do cartucho. O N64 identifica o nome do pacote Z64 no diagnóstico e mantém o boot HLE com PIF opcional.

**Verificado no Linux.** Com JDK 21, `mvn -Pinstaller clean verify` passou em 83 testes, sem falhas nem testes ignorados. Os [testes de inicialização](../ui/src/test/java/org/example/touemu/ui/DsBootTest.java) usam dados sintéticos e cobrem isolamento da pasta, caminhos dos lançadores, leitura de RAR, tamanhos, integridade, decifração e reinício. Os quatro testes Android de `PreviewTest` passaram na JVM.

**Empacotamento.** A cópia de build não tinha a pasta `BIOS/`. A inspeção do `.deb` e dos JARs confirmou a ausência dos pacotes locais e dos três binários do DS. Com a pasta externa ligada à raiz da instalação temporária, o executável extraído do `.deb` abriu os ZIPs de DS e N64 pelo Xvfb a partir de outro diretório. O DS reconheceu os três arquivos e o N64 indicou o acessório Z64 e o boot HLE. No JAR portátil, os dados lidos do RAR coincidiram byte a byte com a leitura independente por `bsdtar`. Os dois pacotes continuam ignorados pelo Git.

**Teste do cartucho informado.** A entrada de New Super Mario Bros. (USA) no ZIP já continha o marcador de área decifrada. Uma verificação independente em memória com a BIOS do usuário reproduziu o CRC16 da área cifrada registrado no cabeçalho. A imagem original e a variante recifrada em memória produziram os mesmos 16 KiB na RAM em dois resets. A ROM e o ZIP foram preservados.

**Histórico do Marco 1.** Nos dois casos o ARM9 executou três passos e parou em `EE110F10` no endereço `02000A5C`. A instrução lê o [registrador de controle do CP15](https://mgba-emu.github.io/gbatek/#armcp15controlregister), implementado no Marco 2. A parada foi superada e os testes atuais estão no início da página. O firmware original não é executado. **Não verificado** com outro cartucho comercial cifrado na origem, Windows, APK ou aparelho real. Desempenho e visual do N64 ficaram fora deste marco.

### Como validar o Marco 1

1. Execute `mvn clean verify` e abra `java -jar ui/target/ui-0.1.0-jar-with-dependencies.jar`.
2. Deixe `Nintendo DS Bios and Firmware.rar` diretamente em `BIOS/` na raiz do projeto. Se já havia uma pasta salva, selecione `BIOS/` em **Arquivo → BIOS**. Abra o ZIP do DS. Em **Arquivo → BIOS → Verificar BIOS do DS…**, confira os três arquivos aceitos, o caminho da pasta e a mensagem de área já decifrada.
3. Feche o diagnóstico. Para a revisão testada, o jogo deve avançar além da leitura do CP15 e chegar ao título.
4. Para repetir os testes sintéticos sem alterar os seus arquivos, execute `mvn -pl ui -am -Dtest=DsBootTest,ExperimentalConsoleTest -Dsurefire.failIfNoSpecifiedTests=false test`. No N64, abra um cartucho sem `pif.rom` e confirme que a indicação de PIF opcional permite o boot HLE.

## Inicialização do N64 e formatos alternativos

**Erro reproduzido e corrigido.** O arquivo `.z64` de Ocarina of Time (USA, Rev 2) já passava pela validação. A terceira instrução do código de inicialização, em `0xA4000048`, lia o endereço em `t3` acrescido de `0x44`. O boot deixava `t3` zerado e a TLB rejeitava o acesso a `0x00000044`. A ausência da PIF opcional não causou a falha. O núcleo agora prepara a entrada na RDRAM para o IPL3 reconhecido e fornece a base correta ao código de inicialização próprio dos demais cartuchos. A verificação de páginas continua ativa.

**Verificado no Linux.** Em uma cópia temporária com JDK 21 e dependências locais, `mvn clean verify` passou nos 74 testes, sem falhas nem testes ignorados. Os testes sintéticos incluem o acesso por `t3`, rejeição de acesso sem mapeamento, reinício, interrupção da VI, cálculos vetoriais, triângulos, texturas e normalização de arquivos. GBA, GB/GBC e NES executaram programas sintéticos com extensões alternativas e produziram áudio. O JAR respondeu a `--help`.

**Teste local do cartucho informado.** Sem PIF, a ROM solta completou 1,5 bilhão de passos no interpretador sem exceção. O ZIP produziu o mesmo SHA-256. No teste do JAR com a entrada do ZIP, a prévia completou 3.000 atualizações, com 434 mudanças no conteúdo da imagem e 731 lotes de áudio com sinal. Os valores dependem da máquina e do tempo disponível por atualização. Os testes leram os arquivos originais fora do repositório e não gravaram saves.

**Parcial e não verificado.** A presença de pixels e amostras não comprova fidelidade gráfica, som sincronizado, velocidade real ou partida completa. O N64 ainda tem limitações de instruções, temporização, efeitos, texturas, memória e saves. Outros títulos e revisões precisam de teste. As classes Android alteradas compilaram com `javac` e a API 37.2, e os quatro testes de `PreviewTest` passaram na JVM. APK, dispositivos Android, Windows, instaladores e interação manual com a janela não foram verificados nesta correção.

### Como conferir a correção

Para reproduzir a prévia histórica, marque **Preferências → Modo desenvolvedor do N64** antes de selecionar o cartucho. O fluxo normal está no [Marco 3](#marco-3--nintendo-64-na-janela-principal).

1. Execute `mvn clean verify` com o JDK 21 e abra `java -jar ui/target/ui-0.1.0-jar-with-dependencies.jar`.
2. Selecione o cartucho em **Arquivo → Abrir ROM…**. Para a revisão testada, o relatório deve indicar entrada direta na RAM. Clique em **Executar** e aguarde a primeira imagem. Confira se o contador avança sem a falha em `00000044`.
3. Teste **P** para pausar, **Avançar 256 instruções** para avançar um lote e **Reiniciar** para repetir o boot. Confira imagem, som e resposta de Start. Repita com a entrada do ZIP e verifique se a biblioteca conserva uma única entrada para o mesmo conteúdo.
4. Experimente os [formatos alternativos](FORMATOS.md#cartuchos-aceitos). Um arquivo `.bin` sem cabeçalho reconhecido deve ser recusado ao abrir e ignorado na seleção do ZIP.

## Como validar a Parte 3, fase 8

O suporte ao Nintendo DS e ao Nintendo 64 é **experimental**. A tabela resume a situação atual. Os registros das fases anteriores descrevem o que existia na data de cada teste. Para começar, veja [como abrir os jogos](../README.md#como-testar-ds-e-n64).

| Recurso | Nintendo DS | Nintendo 64 |
| --- | --- | --- |
| [ROMs e ZIPs](FORMATOS.md#cabeçalhos-de-ds-e-n64) | Cabeçalho, CRC e seções ARM9/ARM7 verificados com cartuchos sintéticos | Quatro ordens de bytes testadas, com cobertura para ROMs soltas e em ZIP |
| [Firmware](BIOS.md#firmware-experimental-de-nintendo-ds-e-nintendo-64) | Busca de BIOS e firmware. Boot direto com preparação da área segura pela BIOS ARM7 quando necessária | Inspeção da PIF opcional e boot HLE. O firmware do acessório Z64 é incompatível |
| [CPU, memória, vídeo e áudio](ARQUITETURA.md#execução-experimental-de-ds-e-n64) | **Parcial.** ARM9 e ARM7, duas telas, sprites, 3D, toque e mixer de 16 canais. Cobertura de instruções, temporização e efeitos incompletos | **Parcial.** VR4300 com ponto flutuante, RSP escalar e vetorial, retângulos, triângulos e texturas no RDP, vídeo VI e áudio AI. Faltam precisão e cobertura de hardware |
| [Saves](FORMATOS.md#saves-de-ds-e-n64) e [códigos](FORMATOS.md#códigos-de-trapaça) | EEPROM e Flash de vários tamanhos. Action Replay parcial no desktop | SRAM, EEPROM ou FlashRAM e quatro Controller Paks por ROM. GameShark parcial no desktop |
| [Entrada](ENTRADA.md#controles-de-ds-e-n64) e [multiplayer local](MULTIPLAYER.md#multiplayer-local-experimental-de-ds-e-n64) | Toque por mouse e transporte de dados entre dois DS no mesmo processo. Pareamento em jogos pendente | Quatro portas Joybus e sinal do Rumble Pak testados. Vibração física não verificada |
| Desktop | Execução na janela principal, biblioteca, tema [DS · Polar](TEMAS.md), layouts e captura da tela composta | Execução na janela principal, biblioteca, tema [N64 · Grafite](TEMAS.md), portas e captura |
| [Android](ANDROID.md#nintendo-ds-e-nintendo-64-no-celular) | Duas telas, rotação e toque verificados em Android 13 virtual | Analógico virtual e botão A verificados em Android 13 virtual |

**Nos dois consoles**, seguem pendentes o boot pelo firmware original, os estados salvos, a rebobinagem e o netplay. Os dois avançam por quadros na janela principal e por lotes na prévia de desenvolvedor.

### Testes automatizados sem ROMs ou BIOS externas

1. Para a verificação completa do desktop, execute `mvn clean verify` com um JDK 21 completo e os [pré-requisitos do build](INSTALADORES.md). O comando abaixo executa apenas os testes de cartuchos, hardware experimental e temas. Elas criam os dados de teste em diretórios temporários.

   ```bash
   mvn -pl ui -am -Dtest=ExperimentalConsoleTest,ExperimentalCpuTest,DsHardwareTest,DsBootTest,ThemeTest -Dsurefire.failIfNoSpecifiedTests=false test
   ```

2. No Android, com o [SDK configurado](ANDROID.md#compilar), execute `./gradlew :app:testDebugUnitTest` em `android/`. O [PreviewTest](../android/app/src/test/java/org/example/touemu/android/PreviewTest.java) testa as áreas de toque, a troca de layout, o analógico e a persistência da bateria em pasta temporária.

### Validação manual e resultados

Para conferir a interface com cartuchos de teste próprios, siga o [roteiro de desktop e Android](#como-validar-a-parte-3-fase-7). Compare os avisos da janela com o [guia de firmware](BIOS.md#firmware-experimental-de-nintendo-ds-e-nintendo-64) e as teclas com a [tabela de controles](ENTRADA.md#controles-de-ds-e-n64).

**Verificado nesta fase.** No Linux x86-64, com JDK 21 e dependências locais em uma cópia temporária, `mvn clean verify` compilou os sete módulos e passou nos 64 testes, sem falhas nem testes ignorados. O JAR respondeu a `--help`. O comando seletivo repetiu 30 desses testes. Os quatro testes de `PreviewTest` passaram na JVM com JUnit 4.13.2, compilados diretamente com `javac`. A revisão dos guias incluiu os links locais, as âncoras e a estrutura das tabelas Markdown.

**Não verificado nesta fase.** A revisão foi documental. O APK, os instaladores e o workflow não foram executados novamente. Os testes de integração anteriores estão na [fase 7](#como-validar-a-parte-3-fase-7). Seguem sem confirmação jogos comerciais, ROMs externas de domínio público, Windows, celulares ARM, controles físicos e desempenho em hardware real.

## Como validar a Parte 3, fase 7

1. No Linux ou Windows, execute `mvn -Pinstaller clean verify` com o JDK 21. Instale o pacote de `ui/target/installers/` e abra um cartucho de teste de DS e um de N64. Inclua um ZIP com vários jogos.
2. Na prévia de cada console, clique em **Executar**, aguarde alguns segundos, pause e feche. Em **Arquivo → Biblioteca…**, busque por `DS` ou `N64`, confira o tempo em execução e marque um favorito. Use **Arquivo → Recentes** para reabrir a mesma entrada do ZIP.
3. Altere a disposição das telas no DS. No N64, abra **Sessão → Atribuir controles…**, conecte a segunda porta e escolha um acessório. Feche e reabra as prévias para conferir as escolhas. A identificação temporária do gamepad não é salva.
4. Em `android/`, execute `./gradlew :app:testDebugUnitTest :app:assembleDebug`. Em um dispositivo de teste com Android 13 ou superior, instale o APK e use **Abrir ROM**. No DS, teste o toque embaixo e, após girar, à direita. No N64, teste analógico, direcional, A, B, Z e botões C. Com um cartucho que grave dados, pause o app, volte e reabra a ROM para conferir o save. [Instalação e limites no Android](ANDROID.md#nintendo-ds-e-nintendo-64-no-celular)

**Verificado no Linux.** O Maven com JDK 21 passou nos 64 testes, sem falhas ou testes ignorados. Os testes cobriram favoritos, identificação da entrada de ZIP e tempo de jogo. O JAR extraído do `.deb` amd64 é idêntico ao entregue ao jpackage e contém os dois módulos e os dois temas. Em Xvfb, as prévias com cartuchos sintéticos apareceram na biblioteca e contabilizaram apenas o tempo em execução. Ao reabrir o N64, a segunda porta continuou conectada com o Controller Pak selecionado.

**Verificado no Android.** Os quatro testes de unidade passaram. O lint registrou quatro avisos e nenhum erro. A compilação com R8 incluiu ambos os núcleos. O APK universal e os três APKs por arquitetura passaram no `apksigner` com chave de teste e no `zipalign` de 16 KiB. Em Android 13 virtual x86-64, o universal instalou e abriu cartuchos sintéticos soltos e em ZIP. O DS respondeu ao toque e à soltura, com as duas telas lado a lado ao girar. O N64 respondeu ao analógico e ao botão A.

**Parcial e não verificado.** Os dois consoles seguem experimentais. Os testes usam programas sintéticos e não demonstram compatibilidade comercial nem velocidade real. Faltam validar o novo workflow no GitHub, o `.exe` em Windows, aparelhos ARM, gamepads físicos, áudio e desempenho no celular. A biblioteca e os temas ficam no desktop. No Android a sessão é individual e o suporte a saves segue os tipos da fase 5.

## Como validar a Parte 3, fase 6

1. Execute `mvn clean verify` com um JDK completo e abra o JAR com dependências em `ui/target`.
2. Em **Preferências → Temas por console…**, aplique **DS · Polar** ao DS e **N64 · Grafite** ao N64. Sem um jogo aberto, confira logo, ícone, menus e moldura. Edite uma cor, salve uma cópia, aplique e reabra o aplicativo. Confira a associação por console e teste exportar e importar o JSON.
3. Abra um cartucho de teste de cada console. Confira as quatro portas coloridas do N64. No DS, alterne vertical, horizontal, tela única e inversão. O toque deve seguir a tela inferior física e ignorar a dobradiça. Se um jogo de NES já estiver em andamento, confira se os menus recuperam as cores anteriores ao fechar a prévia.

**Verificado no Linux.** O Maven com JDK 21 passou em 63 testes, sem falhas ou testes ignorados. Os testes cobriram os temas incluídos no JAR, cópias editadas, exportação e reimportação com imagens, persistência, volta ao retrô, os cinco filtros, os limites do toque e as dimensões do quadro capturado. Em Xvfb, com cartuchos sintéticos, foram conferidos o seletor, a troca automática, as duas telas iniciais, os três layouts do DS e a restauração dos menus ao retornar ao NES.

**Não verificado.** Aparência no Windows e interação com jogos comerciais. Os temas são do desktop. DS e N64 permanecem experimentais, com as limitações das fases anteriores. [Temas por console](TEMAS.md)

## Instalação do APK v0.2.0

- **Verificado em 13/12/2026.** Os quatro APKs da [Release v0.2.0](https://github.com/SilvioSFS/TouEmu-MultiConsoles-emulator/releases/tag/v0.2.0) conferem com `SHA256SUMS.txt`. O `apksigner` validou a assinatura v2 com o mesmo certificado nos quatro. O `zipalign -c -P 16 4` passou em todos. O `aapt2` confirmou versão 0.2.0, código 2001, mínimo 33 (Android 13) e alvo 37. O universal contém as duas bibliotecas nativas para ARM64, ARMv7 e x86-64.
- **Verificado em Android virtual.** Em um dispositivo Android 13 x86-64 limpo, `adb install` do APK universal retornou `Success`. A atividade principal abriu e exibiu a tela inicial. A instalação via ADB não exercita as permissões do navegador para abrir APKs.
- **Não verificado no Motorola.** Foi relatada falha na primeira instalação. Sem o modelo, a versão do Android, o arquivo exato e o erro do instalador, a causa permanece indeterminada. O teste não cobre celulares ARM nem execução de jogos. O APK e o nível mínimo de Android foram mantidos. [Diagnóstico de instalação](ANDROID.md#se-o-apk-não-instalar)

## Release automática a partir de main

- **Verificado localmente.** O script calculou `v0.1.0` para a primeira publicação elegível. A partir de `v0.1.0`, `fix:` calculou `v0.1.1`, `feat:` calculou `v0.2.0`, e um commit com `!` calculou `v1.0.0`. Também foram exercitados `BREAKING CHANGE:`, a combinação de commits, `[skip release]`, commits sem incremento e versões fora do histórico do commit em execução.
- **Verificado localmente.** O Maven com JDK 21 passou em 51 testes e produziu um `.deb` amd64 com versão `2.3.4-1` e metadados da aplicação `2.3.4`. O Gradle compilou o APK universal e os três APKs por ABI com `versionName=2.3.4` e `versionCode=2003005`. O `apksigner` verificou os quatro com chave descartável, e o conteúdo nativo correspondeu a cada ABI.
- **Verificado localmente.** A simulação do job de Release conferiu os seis instaladores e o manifesto, rejeitou checksums divergentes e exercitou a criação, retomada e proteção de Releases já publicadas. O passo Android falhou com os nomes dos Secrets ausentes. O `actionlint` 1.7.12 aprovou o restante do YAML ao ignorar apenas o diagnóstico de `queue: max`, chave presente na documentação oficial do GitHub e ainda ausente do schema dessa versão do linter. [Fila de concorrência do Actions](https://docs.github.com/en/actions/reference/workflows-and-actions/workflow-syntax#example-queueing-multiple-pending-runs)
- **Verificado no GitHub.** Após restaurar o vínculo com o ambiente `TouEmu`, a consulta à última Release retornou `v0.2.0` no commit `0bca20c` com os quatro APKs assinados, o DEB, o EXE e o manifesto de hashes. [Checklist do primeiro push](GITHUB-ACTIONS.md#conferir-o-primeiro-push)

## Como validar a Parte 3, fase 5

| Recurso | DS | N64 |
| --- | --- | --- |
| Controles | **Experimental.** D-pad, A/B/X/Y, L/R, Start/Select e toque por mouse. Leitura de `KEYINPUT` e `EXTKEYIN` verificada com ROM sintética | **Experimental.** Quatro portas Joybus, analógico, gatilho Z, botões C, Controller Pak e Rumble Pak. Os testes cobriram consulta das quatro portas, leitura e escrita por bloco e mudança de estado do motor |
| Saves de bateria | EEPROM de 512 bytes em disco | SRAM de 32 KiB e dados dos quatro Controller Paks em disco. O arquivo é específico da ROM |
| Multiplayer local | Dois DS na mesma janela, com transporte de quadros Wi-Fi sem criptografia entre os buffers dos dois ARM7 | Até quatro jogadores no mesmo computador, com porta, gamepad e acessório configuráveis na prévia |
| Cheats | Action Replay, escritas incondicionais de 8, 16 e 32 bits na RAM principal | GameShark, escritas incondicionais de 8 e 16 bits na RDRAM |
| Captura e velocidade | PNG, vídeo AVI, áudio WAV e lote de instruções 2× enquanto o atalho de avanço está pressionado | As mesmas opções da prévia |

1. Rode `mvn clean verify`, abra o JAR de `ui/target` e use **Controles** para configurar os perfis do console e dos jogadores.
2. Abra uma ROM de teste. Na janela experimental, use **Sessão → Atribuir controles…**. No N64, marque **Conectado** nas portas adicionais e escolha **Controller Pak** ou **Rumble Pak**. No DS, use **Sessão → Conectar segundo DS…** e escolha o segundo `.nds`.
3. Use **Executar**. O save do cartucho principal é carregado ao abrir, gravado ao fechar se mudou e pode ser gerenciado em **Sessão**. O save do segundo DS é volátil. As opções PNG, AVI e WAV ficam no menu **Captura**.

No Linux, o Maven passou com **60 testes**. Os testes confirmaram transferência local entre os buffers Wi‑Fi de dois DS, interrupção do ARM7, quatro portas do N64, saves reabertos em novas instâncias e escritas de cheats nas ordens de bytes corretas. Em Xvfb, a janela abriu e desconectou o segundo DS, exibiu a atribuição das quatro portas do N64 e produziu PNG nos dois consoles, AVI no DS e WAV no N64.

Save states e rebobinagem de DS/N64 estão **pendentes**. O netplay N64 foi adicionado como **experimental** no Marco 4; o resumo de imagem/save não substitui uma comparação do estado completo. O netplay DS segue pendente. A rede local do DS ainda carece de beacons, pareamento, comandos oficiais de multiplayer e temporização do rádio. Tipos de save além dos descritos, compatibilidade dos Controller Paks com jogos reais, gamepads e vibração físicos, ROMs comerciais, Windows e Android estão **não verificados**. [Multiplayer experimental](MULTIPLAYER.md#multiplayer-local-experimental-de-ds-e-n64) · [Manual de dispositivos SI](https://ultra64.ca/files/documentation/online-manuals/man/pro-man/pro26/26-01.html) · [Registradores do DS](https://mgba-emu.github.io/gbatek/)

## Como validar a Parte 3, fase 4

| Console | Áudio experimental | Limitações |
| --- | --- | --- |
| DS | Mixagem estéreo dos 16 canais, PCM8, PCM16, IMA-ADPCM, timbres quadrados e ruído. Volume e pan por voz, temporizador e loop | **Parcial.** As formas PCM8, PCM16, ADPCM e onda quadrada foram verificadas. Ruído, captura do hardware e modos especiais de roteamento do mixer carecem de verificação ou implementação |
| N64 | AI com dois slots de DMA, saída PCM16 estéreo, divisor de frequência NTSC e interrupção de conclusão. Um programa escalar sintético do RSP escreveu PCM em DMEM, e os testes transferiram esse PCM para RDRAM e AI | **Parcial.** Microcódigos comerciais do RSP e operações vetoriais, temporização precisa e frequências PAL/MPAL estão pendentes |

1. Execute `mvn clean verify` e abra o JAR em `ui/target`.
2. Carregue uma ROM de teste que programe os registradores de som. Na janela **Console experimental**, clique em **Executar**. A prévia usa a cadência do desktop para produzir PCM enquanto avança lotes de instruções.
3. Em **Áudio**, teste volume, mudo, 44.100 e 48.000 Hz, e desative um canal que a ROM esteja usando. No N64, **AI** controla a saída estéreo inteira. No DS, os canais individuais aparecem de 0 a 15.

No Linux, o Maven passou com **55 testes**. Em Xvfb, os dois cartuchos sintéticos produziram PCM com sinal em um mixer de captura Java Sound. Audição em hardware, latência, sincronismo com jogos, Windows, Android e ROMs comerciais estão **não verificados**. [Registradores de som do DS](https://mgba-emu.github.io/gbatek/) · [Manual de áudio do N64](https://ultra64.ca/files/documentation/online-manuals/man-v5-1/tutorial/audio/1/1_1.htm)

## Como validar a Parte 3, fase 3

| Console | Vídeo experimental verificado | Limitações |
| --- | --- | --- |
| DS | Duas telas físicas de 256 × 192, VRAM direto no motor A, camadas de tiles 4/8 bpp no modo 0 dos motores A e B, triângulos sem textura e ADC de toque pelo SPI do ARM7 | **Parcial.** Faltam sprites, modos afins, efeitos de composição, parte dos bancos VRAM, comandos 3D por FIFO, transformações, texturas e sincronismo com o vídeo do console |
| N64 | VI com leitura de RDRAM em RGBA5551 ou RGBA8888, saída de 320 × 240 e preenchimento por retângulos via RDP por software | **Parcial.** Faltam triângulos, texturas, combinador do RDP, entrelaçamento e temporização do VI |

1. Rode `mvn clean verify` e abra o JAR de `ui/target`.
2. Abra uma ROM de teste que configure o vídeo do DS ou do N64. Na janela **Console experimental**, use **Avançar 256 instruções** ou **Executar**. A janela reaproveita o filtro, a proporção e as opções de escala do menu **Tela**. **Executar** avança lotes de instruções, com cadência própria da prévia.
3. No DS, alterne **Vertical**, **Horizontal**, **Uma tela** e **Inverter telas**. Clique ou arraste sobre a tela inferior física. Em uma tela, use **Inverter telas** para exibir a tela sensível ao toque.

O build Linux passou com **51 testes**. Em Xvfb, a janela abriu ROMs sintéticas, exibiu as cores esperadas e alternou o layout e a inversão do DS. Os testes Maven também cobriram triângulo do DS, leitura das coordenadas de toque pelo ARM7 e retângulos do N64 nos dois formatos de cor. Jogos comerciais, ROMs externas, Android, Windows e OpenGL estão **não verificados** nesta fase. [Referência de vídeo do DS](https://mgba-emu.github.io/gbatek/) · [Manual de programação do RDP](https://ultra64.ca/files/documentation/nintendo/Nintendo_64_Programming_Manual_NU6-06-0030-001G_HQ.pdf)

O workflow de Releases passou no `actionlint`. Uma simulação local verificou a prévia de `main`, a publicação de uma tag `v*` e a reexecução com os três instaladores já publicados. A execução remota do workflow atualizado estava **não verificada** nesta fase. [Fluxo atual de publicação](GITHUB-ACTIONS.md#conferir-o-primeiro-push)

## Como validar a Parte 3, fase 2

| Console | Implementado e exercitado com cartuchos sintéticos | Limitações |
| --- | --- | --- |
| DS | Boot direto das seções ARM9 e ARM7, subconjunto ARM/Thumb, alternância 2:1, RAM principal espelhada, FIFO, DMA imediato, timers e sinalização de interrupções em IF, leitura do cabeçalho do cartão e EEPROM de 512 bytes em memória | **Parcial.** Faltam instruções, modos privilegiados, entrega de IRQ ao processador, temporização precisa e DMA por evento, boot por BIOS, criptografia do cartão, outros tipos de EEPROM e Flash |
| N64 | Boot HLE mínimo, subconjunto inteiro do VR4300 com delay slot, RDRAM, segmentos diretos, TLB com escrita indexada, DMA em PI, SI e SP, RSP escalar com BREAK, registrador de interrupções MI e SRAM de 32 KiB em memória | **Parcial.** Faltam instruções e exceções completas, FPU, temporização e cache, vetores do RSP, protocolo PIF, EEPROM de 4/16 Kbit, FlashRAM e Controller Pak. VI e AI expõem registradores, com vídeo e áudio pendentes |

Na fase 2, os saves sobreviviam ao reset da mesma instância, e a interface oferecia um diálogo de inspeção. A [fase 5](#como-validar-a-parte-3-fase-5) acrescentou persistência em disco para os tipos de save descritos acima. A identificação automática do tipo de save continua pendente.

No Linux, `mvn clean verify` passou com **47 testes**, incluindo seis cartuchos sintéticos gerados em diretório temporário. A classe `ExperimentalCpuTest` passou a incluir também vídeo, áudio, entrada e multiplayer. [Testes atuais](#como-validar-a-parte-3-fase-8) · [Arquitetura ARM](https://documentation-service.arm.com/static/5f8dacc8f86e16515cdb865a) · [Manual NEC VR4300](https://n64dev.org/p/U10504EJ7V0UMJ1.pdf)

## Downloads e APK universal

O README aponta para os instaladores da última Release. Localmente, `assembleRelease` e `assembleDebug` geraram um APK por variante. O `apksigner` verificou ambos, e o conteúdo de cada APK inclui as bibliotecas para ARM64, ARMv7 e x86-64. O release local usou uma chave de teste. O `actionlint` validou o workflow. A publicação no GitHub e a instalação em aparelho estão **não verificadas**.

## Como validar a Parte 3, fase 1

Na fase 1, os módulos passaram a implementar os contratos do core para inspeção. Hoje o diagnóstico aparece na janela **Console experimental**. [Estado atual da execução](#como-validar-a-parte-3-fase-8)

1. Com um JDK completo, rode `mvn clean verify` e abra a interface pelo JAR em `ui/target`.
2. Em **Arquivo → BIOS**, escolha a pasta de firmware de cada console. Para o DS, extraia os três arquivos do RAR em uma pasta externa ao projeto. Para o N64, use uma pasta vazia para conferir o aviso de PIF ausente, ou uma pasta com `pif.rom` de 1.984 bytes. O arquivo `Z64 BIOS.7z` contém firmware do acessório Mr. Backup Z64. [Nomes e tamanhos](BIOS.md#firmware-experimental-de-nintendo-ds-e-nintendo-64)
3. Abra uma ROM de teste `.nds`, `.z64`, `.n64` ou `.v64`, solta ou em ZIP. Confira o diálogo de inspeção e o diagnóstico do firmware. O carregador exige um cabeçalho válido, com CRC no DS, e conserva os limites de 128 MiB para ROM solta e 64 MiB por ROM dentro de ZIP. Esses limites excluem alguns cartuchos de DS.

O Maven concluiu `clean verify` no Linux com **41 testes aprovados**. Em Xvfb, o diálogo do DS aceitou os três arquivos extraídos do RAR fornecido e o do N64 sinalizou a ausência da PIF. Ambos usaram cartuchos sintéticos. A compilação Java de debug no Android passou. Instaladores, execução em aparelho Android, Windows e jogos comerciais estão **não verificados** nesta fase.

## GBA, GB/GBC e NES

| Recurso | GBA | GB/GBC | NES | Evidência |
| --- | --- | --- | --- | --- |
| Abrir e validar ROM solta | Funcionando | Funcionando | Funcionando | FireRed no GBA e cartuchos sintéticos para GBC e NES em testes Linux. `RomLoader` verifica extensão e cabeçalho |
| Abrir ROM em ZIP | Funcionando | Funcionando | Funcionando | FireRed em ZIP verificado anteriormente no Linux. Na etapa 1, a janela executou o cartucho sintético de NES em um ZIP. GB/GBC usa o fluxo comum de `RomLoader` |
| Lista de escolha para ZIP com várias ROMs | Funcionando | Funcionando | Funcionando | Fluxo comum confirmado por leitura de `EmulatorWindow` e `RomLoader` |
| Configurar e executar a BIOS ou boot ROM | Funcionando | Funcionando | Não se aplica | Reset em `0x00000000` verificado para GBA e GBC. O NES usa `BootRom.notRequired()` |
| Inicializar a CPU pelo cartucho sem BIOS | Funcionando | Funcionando | Funcionando | Inicialização direta exercitada nos três consoles com cartuchos sintéticos. O teste de NES executa instruções 6502 que configuram o vídeo e a APU |
| Executar quadros e desenhar o jogo | Funcionando | Funcionando | Parcial | GBA/GBC foram testados anteriormente com firmware e inicialização direta. Para NES, a CPU, a PPU e a APU rodaram com um cartucho NROM sintético. A cobertura de outros mapeadores ainda precisa de testes |
| Tela retrô, moldura, escala, filtros e scanlines | Funcionando | Funcionando | Funcionando | Validados na janela em testes anteriores. Na etapa 1, o NES forneceu imagem gerada pela PPU ao componente de vídeo |
| Rodapé com console, nome da ROM, avisos de BIOS e FPS | Funcionando | Funcionando | Funcionando | A Parte 1 oculta a linha de confirmação quando o firmware é aceito. O teste anterior da janela observou o indicador de FPS nos três consoles |
| Teclado configurável e integração com o jogo | Funcionando | Funcionando | Funcionando | Entradas entregues ao mGBA e às duas portas do binjnes. Dois conjuntos de teclas foram verificados na janela com NES sintético |
| Gamepads, perfis e teste visual | Parcial | Parcial | Parcial | SDL3 testado com gamepad padronizado e joystick genérico virtuais. Testes cobriram conexão, desconexão, direcional, gatilho, persistência e remapeamento. Xbox, PlayStation, Switch Pro e genéricos físicos **não verificados** |
| Vibração | Parcial | Parcial | Parcial | Pulso confirmado pelo retorno de um controle virtual SDL. Um cartucho sintético MBC5 confirmou o sinal do mGBA em GB/GBC. Motores físicos e sinal de cartuchos de GBA **não verificados** |
| Atalhos configuráveis do aplicativo | Parcial | Parcial | Funcionando | Teste da janela com NES sintético exercitou avanço, rebobinagem, pausa, menu, tela cheia, estado rápido, PNG e remapeamento. A desconexão do controle virtual liberou a rebobinagem. A janela com GBA e GB/GBC nesta etapa e o uso de gamepads físicos estão **não verificados** |
| Perfis de jogador durante a partida | Parcial | Funcionando | Funcionando | Perfis 1 e 2 usados pelo multiplayer local. Atribuição e desconexão verificadas com controle virtual no NES. Tela dividida verificada em GB/GBC. A janela de GBA e os controles físicos estão **não verificados** |
| Multiplayer local de NES | Não se aplica | Não se aplica | Funcionando | As duas portas foram lidas separadamente por cartucho sintético. O binjnes desta versão expõe duas portas e carece de Four Score |
| Cabo link local | Funcionando | Funcionando | Não se aplica | Os cartuchos sintéticos de GBA trocaram palavras no modo multiplayer. Os de GB/GBC trocaram bytes com cada lado fornecendo o clock. Jogos comerciais e outros modos de SIO seguem **não verificados** |
| Netplay experimental | Parcial | Parcial | Parcial | TCP no loopback com atraso negociado e comparação periódica de estados. Duas janelas em JVMs independentes passaram de 180 quadros em cada console. O NES interrompeu uma divergência induzida. Internet, jogos comerciais e Windows **não verificados** |
| PCM e controle por canal | Funcionando | Funcionando | Funcionando | Testes isolaram os seis canais do GBA, os quatro do GBC e os cinco do NES, e mediram a contagem de amostras a 44.100 e 48.000 Hz |
| Menu e saída Java Sound | Parcial | Parcial | Parcial | PCM capturado por uma saída ALSA virtual no Linux. A janela foi testada com volume, mudo, canais, troca de taxa, pausa, retomada e reset |
| Audição em dispositivo físico, estalos e atraso perceptível | Não verificado | Não verificado | Não verificado | O dispositivo virtual comprova a entrega do PCM. A audição, a latência com hardware real e o comportamento no Windows continuam pendentes |
| Velocidade de 0,5×, 2×, 4×, 8× e sem limite | Funcionando | Funcionando | Funcionando | Cadência medida no loop de emulação no Linux com cartuchos sintéticos. O modo sem limite executou mais quadros que 8× nos três consoles |
| Modos segurar e alternar na janela principal | Parcial | Parcial | Parcial | O modo segurar foi exercitado na janela com NES sintético. A alternância tem teste de interface com sinais simulados. A entrada com controles físicos **não verificada** |
| Áudio no avanço rápido | Parcial | Parcial | Parcial | **Acelerado** é o padrão. A saída ALSA virtual do GBA recebeu PCM em 1×, 2×, 4×, 8×, sem limite e de volta a 1× na mesma sessão, com **Mudo** silencioso. Audição em hardware e saída acelerada de GB/GBC e NES **não verificadas** |
| Rebobinagem em memória | Funcionando | Funcionando | Funcionando | Testes restauraram a imagem e confirmaram a retomada a partir do estado anterior nos três núcleos. O histórico descartou estados antigos e respeitou a redução do limite. Jogos comerciais, rebobinagem durante o boot da BIOS e compatibilidade ampla de mapeadores **não verificados** |
| Estados persistentes com miniatura e estado automático opcional | Parcial | Parcial | Funcionando | Cinco slots por ROM e um slot automático. Os três núcleos restauraram o estado de um arquivo em uma nova instância. Os testes de NES também conferiram miniaturas e rejeitaram dados corrompidos. O autosave pela janela em GBA e GB/GBC está **não verificado** |
| Save de bateria `.sav` | Parcial | Parcial | Parcial | O core calcula o caminho do arquivo. A sessão de jogo ainda carece de integração para ler e gravar `.sav` de forma independente |
| Biblioteca, favoritos, recentes e tempo jogado | Parcial | Parcial | Funcionando | Persistência por SHA-256 da ROM, incluindo a origem ZIP. Busca, favoritos e registro de tempo foram exercitados na janela do NES no Linux. Os testes também recuperaram a entrada de um ZIP e preservaram alterações de duas instâncias da biblioteca. A reabertura pela janela de entradas ZIP de GBA e GB/GBC está **não verificada** |
| Códigos de trapaça | Parcial | Parcial | Parcial | Cartuchos sintéticos exercitaram GameShark e CodeBreaker no mGBA e Game Genie com byte de comparação no binjnes. Compatibilidade com outros tipos de código, mapeadores e jogos comerciais **não verificada**. [Decodificação do Game Genie](https://tuxnes.sourceforge.net/gamegenie.html) · [mGBA 0.10.5](https://github.com/mgba-emu/mgba/tree/0.10.5/src) |
| Captura PNG e gravação AVI ou WAV | Parcial | Parcial | Funcionando | PNG verificado na etapa 3. Na etapa 6, os testes de NES geraram WAV PCM e AVI com quadros MJPEG. Os arquivos gravados pela janela foram decodificados no Linux. A gravação com GBA e GB/GBC está **não verificada** |
| Escala inteira, proporção, filtros e paleta GB/GBC | Parcial | Parcial | Parcial | A janela do NES executou as opções CRT e 4:3 e persistiu a seleção. Comparação visual dos filtros e das paletas em hardware e Windows **não verificada** |
| Preferências, idioma e pausa por foco | Parcial | Parcial | Parcial | Configurações desktop persistem em `desktop.properties`. A janela do NES foi exercitada em inglês e pausou ao perder o foco. Alguns diagnósticos de falha continuam em português |
| Temas JSON e contraste dos menus | Funcionando | Funcionando | Funcionando | A janela no Linux trocou as cores e o ícone a cada ROM e manteve a escolha ao reabrir. A importação, edição de cores e exportação foram exercitadas em Xvfb. Os testes renderizaram submenus e opções selecionadas com Metal e Nimbus. A aparência no Windows está **não verificada** |

## Build executado

**`mvn -Pinstaller clean verify` passou nos cinco módulos no Linux x86-64, com 37 testes e zero falhas.** O build da etapa 8 usou JDK 21 completo em cópia temporária, com verificação de SHA-256 dos fontes nativos. O `jdeps` encontrou apenas `java.base` e o próprio `core` como dependências dos módulos compartilhados. A janela desktop já havia sido exercitada na etapa 7 em Xvfb. O build no Windows está **não verificado**.

O erro original de JNI foi reproduzido com o Java 21 de `/usr/lib/jvm/java-21-openjdk-amd64`, usado pelo Maven quando `JAVA_HOME` está vazio nesta máquina. Esse caminho carece de `include/jni.h`. O CMake passou a informar o caminho selecionado e pedir um JDK completo. A versão de Java usada pelo Maven aparece em `mvn -v`.

```bash
mvn -B -ntp clean verify
java -jar ui/target/ui-0.1.0-jar-with-dependencies.jar
```

| Recurso compartilhado | Estado | Evidência |
| --- | --- | --- |
| Build Maven e bibliotecas nativas no Linux x86-64 | Funcionando | `clean verify` gerou as classes, `libtouemu_mgba.so`, `libtouemu_nes.so` e o JAR com dependências |
| Pacote `.deb` | Funcionando | `dpkg-deb` confirmou pacote `touemu`, versão `0.1.0-1` e arquitetura `amd64`. O lançador do pacote extraído respondeu a `--help` |
| Pacote `.exe`, assistente e atalhos | Parcial | A primeira execução do GitHub Actions falhou no `FindJNI` do CMake 4.5 ao ler as barras invertidas do caminho do JDK. A configuração normaliza o caminho e ativa `CMP0219` onde disponível. A geração e a instalação no Windows seguem **não verificadas** |
| APK Android e assinatura | Parcial | O universal da v0.2.0 abriu em Android 13 virtual x86-64. Aparelhos ARM e controles físicos estão **não verificados** |
| Publicação automática pelo GitHub | Verificada na v0.2.0 | A Release pública contém os seis instaladores e o manifesto de hashes |
| Exclusão de arquivos locais e de build no Git | Parcial | O `.gitignore` agora fica na raiz. O levantamento inicial encontrou quatro arquivos de BIOS e 3.065 entradas rastreadas em `target/`, incluindo 157 ROMs de teste dos fontes extraídos do mGBA |

Para validar o áudio em hardware, abra um jogo próprio de cada console com música e efeitos. Alterne volume, mudo, canais e taxa em **Áudio**. Pause, retome e resete durante a reprodução. Observe se o som acompanha as ações e se surgem estalos ou interrupções durante alguns minutos de jogo. Para compilar com os fontes já baixados, use as opções locais descritas em [Instaladores](INSTALADORES.md#build-com-código-fonte-local).

O suporte de NES permanece **parcial**. O binjnes rejeita mapeadores fora da sua cobertura e a ponte rejeita tamanhos NES 2.0 codificados por expoente. Os interruptores de canal do NES cobrem os cinco geradores da APU. **Mudo** também silencia áudio de expansão de cartucho. A compatibilidade de jogos comerciais de NES, a compilação no Windows e o áudio em hardware real permanecem **não verificados** nesta etapa.

## Como validar a etapa 2

1. Compile com `mvn -B -ntp clean verify` e abra o JAR com dependências. Use um jogo próprio de cada console em um trecho com movimento e som.
2. Em **Emulação → Velocidade → Taxa de avanço rápido**, compare **2×**, **4×**, **8×** e **Sem limite**. Segure **F6** ou **R3** para acelerar e solte para voltar. Em **Atalho de avanço rápido → Alternar**, confirme que cada novo toque liga ou desliga o avanço. O item **Avanço rápido (liga/desliga)** também alterna pelo menu.
3. Use **F8** ou **Câmera lenta (0,5×)**. Compare os FPS do rodapé com os de 1×. As taxas são alvos e dependem do custo de emular cada jogo. Em **Áudio no avanço rápido**, compare **Mudo** e **Acelerado**. No modo sem limite, o áudio acompanha a velocidade medida.
4. Jogue por alguns segundos e segure **F9** ou **L3**. Observe o jogo voltar em passos de até quatro quadros e parar ao atingir o estado mais antigo. Solte o atalho e confirme que é possível seguir daquele ponto. Repita após pausar e retomar, após resetar e após trocar de cartucho.
5. Compare **16 MiB** com **64 MiB** em **Memória da rebobinagem**. Selecione **Desligada** e confirme que o atalho fica inativo. O padrão é **64 MiB** e a escolha é persistente. O limite conta os dados dos estados mantidos em RAM.

Os atalhos do gamepad usam os cliques dos analógicos direito e esquerdo. Controles genéricos usam os índices 10 e 9. Se uma tecla ou um botão já estiver mapeado para uma ação do jogo, ela tem prioridade. A rebobinagem suspende o áudio e retoma do ponto escolhido. Resetar ou carregar outro cartucho limpa o histórico.

## Como validar a etapa 3

1. Abra **Controles → Configurar e testar…**, conecte e desconecte um controle. Confira os dispositivos detectados e as entradas na tela. Teste um direcional, um gatilho e a vibração em um controle compatível.
2. Escolha um console, jogador e perfil. Remapeie uma ação e um atalho. Ajuste os limiares, salve e reabra o diálogo. Confira se o perfil reaparece após desconectar e se outro console ou jogador mantém a própria configuração.
3. Abra um jogo e use o perfil do jogador 1. Confira o turbo e teste **F5/F7** para salvar e carregar o estado rápido, **F6/F9** para velocidade e rebobinagem, **P** para pausa, **F10** para o menu, **F11** para tela cheia e **F12** para a captura. Se remapeou algum atalho, use a nova entrada. [Mapeamentos e testes](ENTRADA.md)

## Como validar a etapa 4

1. Abra um jogo com som e segure **F6**. Alterne entre **2×**, **4×**, **8×** e **Sem limite** em **Emulação → Velocidade**. O som deve continuar com **Áudio no avanço rápido → Acelerado**. Alterne para **Mudo**, volte a **Acelerado** e confirme que o áudio também volta ao soltar F6.
2. Abra um cartucho de NES com multiplayer local. Em **Emulação → Multiplayer local → Atribuir controles…**, selecione um controle para cada jogador ou use as duas configurações de teclado. Confira que cada jogador movimenta somente seu personagem. [Teclas do jogador 2](ENTRADA.md)
3. No GBA ou GB/GBC, abra o primeiro cartucho e use **Emulação → Multiplayer local → Abrir segundo cartucho…**. Escolha um cartucho compatível do mesmo console. Os dois jogos começam juntos, em tela dividida. Em cada jogo, entre no modo que usa o cabo. **Resetar** reinicia os dois e **Encerrar cabo link** reabre o primeiro sozinho.

Durante o cabo link, a saída de som e o indicador de BIOS correspondem ao lado esquerdo. A rebobinagem e o estado rápido ficam indisponíveis porque os estados individuais dos núcleos carecem do estado do cabo. A compatibilidade com jogos comerciais, o cabo em Windows e a audição em hardware estão **não verificados**.

## Como validar a etapa 5

1. Abra duas instâncias do TouEmu e carregue a mesma ROM em ambas. No GBA ou GB/GBC, prepare os dois cartuchos pela opção de cabo link local, na mesma ordem.
2. Em uma janela, use **Emulação → Netplay experimental → Criar sala…**. Na outra, use **Entrar por IP…** com `127.0.0.1` e a porta escolhida. Confira o papel de cada jogador e o atraso no rodapé.
3. Teste entradas simultâneas. Para conferir a validação da sala, tente entrar com outra ROM. Use **Sair da sala** para retornar à sessão local. [Guia do multiplayer online](MULTIPLAYER.md)

Rollback fica pendente. Os testes verificaram cartuchos sintéticos em TCP local e interromperam a sessão quando o estado de um lado foi alterado de propósito. Determinismo com outros mapeadores, jogos comerciais, Internet pública e Windows continua **não verificado**.

## Como validar a etapa 6

1. Abra um jogo e use **Emulação → Estados salvos…** para gravar os slots 1 e 2 em momentos distintos. Feche o TouEmu, abra o mesmo jogo e confira as duas miniaturas. Carregue cada slot e compare a posição do jogo. Em **Preferências**, habilite **Estado automático**, jogue, feche a janela e reabra o jogo para conferir a retomada.
2. Em **Emulação → Códigos de trapaça…**, insira um código correspondente à revisão da sua ROM. Use um código por linha. Reabra o jogo e confira que o código permanece salvo. Coloque `#` no início da linha para desativá-lo. [Formatos aceitos](FORMATOS.md#códigos-de-trapaça)
3. Abra **Arquivo → Biblioteca…**, busque pelo nome ou console, marque um favorito e filtre por **Só favoritos**. Reabra o jogo pela biblioteca. Pause e feche a janela, depois confira o tempo registrado e o item em **Arquivo → Recentes**.
4. Em **Tela**, compare **Escala inteira**, **Proporção**, os cinco filtros e a **Paleta GB/GBC** em um jogo compatível. Para experimentar **Esticar**, desmarque **Escala inteira** e redimensione a janela. Entre e saia da tela cheia com **F11** ou seu atalho configurado.
5. Use **Tela → Capturar imagem…**, **Gravar vídeo…** e **Gravar áudio…**. Encerre cada gravação para abrir o arquivo resultante. O vídeo é AVI com quadros MJPEG, e a faixa de áudio fica em uma gravação WAV separada. [Captura e gravação](FORMATOS.md#captura-e-gravação)
6. Em **Preferências**, habilite **Pausar ao perder o foco** e mude para outra janela. Confira a pausa no rodapé ao voltar. Selecione **Idioma → English**, reabra o TouEmu e confira os menus e as opções persistidas.

## Como validar a etapa 7

1. Com a tela inicial aberta, passe o mouse por **Arquivo → BIOS** e **Tela → Filtro**. Confira se os nomes dos submenus, as opções selecionadas e as desativadas são legíveis. Em **Áudio → Volume**, confira também os números do controle.
2. Abra **Preferências → Temas por console…**. Escolha GBA, use **Editar cores…** para criar uma cópia e clique em **Aplicar**. Escolha um tema diferente para GB/GBC ou NES. Abra uma ROM de cada console e confira a troca de moldura e de cores.
3. Use **Exportar JSON…** e depois **Importar JSON…** com o arquivo salvo. Reabra o TouEmu para confirmar as escolhas e selecione **Retrô (padrão)** para voltar à aparência original. [Exemplo de JSON e campos aceitos](TEMAS.md)

## Como validar a etapa 8

1. Gere os instaladores desktop com `mvn -Pinstaller clean verify` em cada sistema e confira a versão exibida nas propriedades do pacote. [Instaladores](INSTALADORES.md)
2. Gere o APK com `./gradlew :app:assembleDebug` em `android/`, instale-o e abra cartuchos próprios dos três consoles. Exercite o seletor de ZIP, o áudio, os controles na tela e o controle físico. [Android](ANDROID.md)
3. Confira os três artefatos na execução de um push ou pull request. Depois, configure os Secrets e use uma tag `v*` para conferir a assinatura do APK e os três assets da Release. [GitHub Actions](GITHUB-ACTIONS.md)

## Como validar a Parte 1 · Rodapé da BIOS

O `mvn clean verify` passou no Linux com 37 testes. Em Xvfb, a janela do GBA exibiu o aviso de tamanho inválido, ocultou a linha e a dica ao aceitar o firmware sintético e voltou a exibir o aviso de inicialização direta quando o arquivo ficou ausente.

1. Em **Arquivo → BIOS**, selecione uma BIOS própria válida e abra uma ROM de GBA ou GB/GBC. Confira se a confirmação e o caminho desapareceram do rodapé.
2. Selecione um arquivo ausente ou inválido e repita. Confira se o aviso correspondente aparece. [Mensagens da BIOS](BIOS.md)

## Como validar a Parte 2 · APK de distribuição

Na verificação local, o Gradle concluiu `assembleRelease` e `assembleDebug`, com R8 e redução de recursos no release. Os quatro APKs release receberam a mesma assinatura de teste e passaram no `apksigner`. Os scripts do CI foram exercitados localmente com tag sem Secrets, push comum sem Secrets e tag com chave de teste. O Maven passou com 37 testes no Linux. A instalação em Android e a execução do workflow no GitHub permanecem **não verificadas** para esta parte.

1. Configure a assinatura local e rode `./gradlew :app:assembleRelease` em `android/`. Confira os três APKs por arquitetura e o universal em `app/build/outputs/apk/release/` e execute `apksigner verify` em cada um. Instale o universal ou a variante do aparelho e abra uma ROM própria para exercitar o JNI após a redução com R8. [Build e assinatura Android](ANDROID.md)
2. No GitHub, confira que um push comum sem Secrets gera somente o APK universal de debug no artefato Android. Em uma tag de distribuição, confira o único APK universal de release assinado junto com o `.deb` e o `.exe`. Uma tag sem os Secrets deve falhar no job Android. [GitHub Actions](GITHUB-ACTIONS.md)

## Inconsistências e pontos a confirmar

- **Histórico e layout Git.** A mensagem de `737ceb9` menciona correção da tela preta, `.gitignore` e workflow. Naquela revisão há `BlankVideo` nos três consoles, e os arquivos de configuração chegaram à raiz do projeto na etapa 8.
- **Arquivos rastreados.** O índice contém `BIOS/gba_bios.bin`, `BIOS/gba_bios.zip`, `BIOS/GBC Bios (gbc_bios.bin).zip` e `BIOS/SNES Bios.zip`. O Maven prepara os pacotes com o JAR da aplicação. A ausência desses arquivos no instalador é independente da presença deles no Git.

### Perguntas a confirmar

- **O GitHub remoto tem Actions habilitado, permissões de release e tags publicadas?** A validação local não consultou as configurações da conta ou do repositório remoto.
- **O build com Temurin 21 e a instalação do `.exe` passam em Windows?** Falta executar o fluxo do WiX e verificar os atalhos e o núcleo nativo no sistema de destino.
- **Quais dispositivos e títulos são compatíveis?** Falta testar gamepads físicos, áudio com dispositivos reais, outros títulos dos três consoles e as arquiteturas além do Linux x86-64.
