# Histórico do projeto

## Marco 6 (Plano de Jogabilidade) — Metas por console, tela expandida, correção Flash DS e GameCube/3DS na janela principal

- **Preenchimento de tela nos 7 consoles (`DisplayPanel`, `EmulatorWindow`):** remove a trava fixa em `2×` no `DisplayPanel.fittedFrame()`, faz `GameViewport` acompanhar a área visível para todos os consoles carregados, reduz margens externas (`8×10 px`) e ajusta o padrão de `display.integer` para `false` (mantendo a opção **Escala inteira** funcional para 2D em NES/GBC/GBA), eliminando espaço vago em N64 e demais consoles.
- **Correção de *Metroid Prime Hunters* e cache 3D DS (`Eeprom`, `NdsConsole`, `DsGeometry`, `RewindHistory`):** implementa `0xDB` (Page Erase 256 B), corrige `0x0A` (Page Write sem apagar bytes adjacentes), suporta `0xAB`/`0xB9` e impede que saves antigos de 64 KiB encolham chips Flash de 256+ KiB definidos no `GameDatabase` (corrigindo `"THE DATA COULD NOT BE READ"`). Adiciona cache de hash de textura por quadro em `DsGeometry` e ajusta o intervalo de rewind para consoles 3D.
- **GameCube e 3DS na janela principal + avanços de emulação (`EmulatorWindow`, `GameCubeMemory`, `Pica200Gpu`, `PicaShaderGen`, `N3dsGlBackend`):** promove GameCube e 3DS diretamente para a janela principal do TouEmu (com `EmulationLoop`, áudio, controles, toque 3DS, 3D estereoscópico, save states, rewind, temas e auto-save, mantendo o painel de diagnóstico opcional em Preferências); melhora o polling SI (`RDSTINT`/`NOREP`/`SI_SR`) no GameCube e adiciona propagação OpenGL de `SetTextureCopy`/`RequestDma` + todas as 10 operações combinadoras e modificadores de operandos TEV no 3DS.
- **Metas por console e validação (`docs/DESEMPENHO.md`, `docs/ESTADO-DO-PROJETO.md`, `Marco6GoalsTest`, `DsHardwareTest`):** `mvn -o -pl ui -am -Djava.awt.headless=true verify` passou em **198 testes** (0 falhas, +5 novos testes); benchmarks de 600 quadros medidos nos **7 consoles** na RX 580 (`NES 719,8 FPS`, `GBC 2794,2 FPS`, `GBA 1117,1 FPS`, `DS NSMB 127,3 / Metroid 181,4 FPS`, `N64 Zelda OoT 73,5 FPS`, `GameCube Luigi's Mansion 76,6 FPS`, `3DS Pokémon X 151,1 FPS`); Android `--release 17` com **9/9** em `PreviewTest`; 0 ROMs/BIOS/chaves no fat JAR. Sessão interativa manual na janela Swing, Windows, instaladores `.deb`/`.exe` e APK real permanecem **não verificados**.

## Marco 5 (Plano de Jogabilidade) — Áudio (DSP HLE, Cubic Hermite, DRC) e correção do travamento GUI OpenGL

- **Correção definitiva de deadlock e crash nativo OpenGL na GUI Linux (`GlContext`, `GameCubeGlBackend`, `N3dsGlBackend`, `N64GlBackend`, `NdsGlBackend`):** substitui a migração de contexto entre threads por uma **thread dedicada exclusiva por contexto (`TouEmu-GL-N`)** com Mesa EGL DRM no Linux (sem `SDL_INIT_VIDEO`) e despacho síncrono zero-alocação (`runSync`/`callSyncBoolean`), eliminando o abort nativo `FATAL ERROR: [LWJGL] Thread[AWT-EventQueue-0]: No context is current` sob `sun.java2d.opengl=true` em GameCube, DS, N64 e 3DS, além de adicionar *batching* de até 512 triângulos e cache de `uniforms` em `NdsGlBackend`. Validado ao vivo na RX 580 com `-Dsun.java2d.opengl=true` em *Luigi's Mansion*, *Zelda OoT*, *Metroid Prime Hunters* e *Pokémon X*.
- **Reamostrador e Controle Dinâmico da Taxa (`AudioResampler`, `DynamicRateControl`, `AudioOutput`, `PcmRingBuffer`, Android `GameSession`, `Benchmark`):** implementa interpolador **Cubic Hermite (Catmull-Rom) de 4 pontos** com histórico contínuo entre blocos + filtro DC suave (zero alocações no laço de áudio) e controle dinâmico proporcional suavizado (±0,5%) no desktop e no Android.
- **DSP HLE e precisão de cadência em GameCube, 3DS e DS (`GameCubeAudio`, `GameCubeDsp`, `N3dsDspAudio`, `DsAudio`):**
  - **GameCube:** acumulador fracionário exato em `tickSlice`/`tickFrame` (eliminando o déficit `1590,0` → **`1601,6` amostras/q** e derrubando underruns em *Luigi's Mansion* de `175` → **`0`**, **`95,04 FPS`**), Cubic Hermite para `32 kHz`/`48 kHz`, mixer HLE de **64 vozes** e parser de listas **AX** (`0xBABE_xxxx` + `PB_LIST`).
  - **3DS:** parser da memória compartilhada dupla DSP (`Region 0/1`) para as 24 fontes com atualização de `SourceStatus`/`DSPStatus`, interpolação Cubic Hermite e acumulador fracionário exato (*Pokémon X*: **`132,49 FPS`**, **`0` underruns**, `0 GC`).
  - **DS:** interpolação linear contínua por canal em PCM8/PCM16/IMA-ADPCM preservando compatibilidade de save states (*Metroid Prime Hunters*: **`194,14 FPS`**, **`0` underruns**, `0 GC`; *NSMB*: `35` → `20` underruns, CRC32 idêntico `0x318be268`).
- **Validação:** `mvn -o -pl ui -am -Djava.awt.headless=true verify` passou em **193 testes** (0 falhas, 5 novos testes em `Marco5AudioTest` + regressão multi-thread em `Marco4OpenGlTest`, **6/6 PASS** ao vivo na RX 580), teste GUI com `-Dsun.java2d.opengl=true` confirmou abertura/reset no `AWT-EventQueue-0`/execução/fechamento sem crashes em GameCube, DS, N64 e 3DS na RX 580, 19 classes Android compilaram em `--release 17` com **9/9** em `PreviewTest`, e 0 ROMs/BIOS/chaves no fat JAR. Sessão interativa manual na janela Swing, Windows, instaladores `.deb`/`.exe` e APK real permanecem **não verificados**.

## Marco 4 (Plano de Jogabilidade) — Vídeo por GPU (OpenGL 3.3 Core) e otimização 2D do DS

- **Motor OpenGL 3.3 Core e cache de shaders em disco (`ui/pom.xml`, `GpuRendererConfig`, `ShaderDiskCache`, `GlContext`, `GlShaderLibrary`, `GlFramebuffer`, `GlTextureCache`, `OpenGlBackendFactory`):** adiciona `lwjgl-opengl` e `lwjgl-egl` apenas ao módulo `ui` (mantendo `core/`, `nds/`, `n64/`, `3ds/` e `gamecube/` 100% compatíveis com Android), com contexto offscreen via SDL3 (desktop) e Mesa EGL DRM (CLI/headless), cache persistente de binários GL (`glGetProgramBinary`) e fontes GLSL em `~/.emulador/shader-cache/`, compilação assíncrona pareada a uber-shader imediato, FBO com escala `1×`/`2×` + 4× MSAA e cache LRU de 512 texturas.
- **GameCube em OpenGL (`FlipperGlBackend`, `FlipperShaderGen`, `FlipperGpu`, `GameCubeGlBackend`):** traduz os 16 estágios TEV do Flipper para uber-shader + shaders especializados assíncronos em disco e texturas em cache, elevando *Luigi's Mansion* na RX 580 de `12,83 FPS` para **`93,35 FPS` (7,28× mais rápido; `Vídeo` `72,55` → `5,19 ms/q`)**.
- **3DS em OpenGL + 3D Estereoscópico (`Pica200GlBackend`, `PicaShaderGen`, `Pica200Gpu`, `N3dsGlBackend`):** traduz os 6 estágios TEV do PICA200, texturas 8×8 Morton, FBOs por endereço, `DisplayTransfer` GPU→GPU e 3D estereoscópico (Anaglifo/SBS) para GLSL, elevando *Pokémon X* na RX 580 de `36,79 FPS` para **`127,05 FPS` (3,45× mais rápido; `Vídeo` `24,80` → `5,22 ms/q`, `0 GC`)**.
- **N64 RDP/VI em OpenGL (`RdpGlBackend`, `RdpShaderGen`, `Rdp`, `RdpTextures`, `N64Video`, `N64GlBackend`):** traduz Color Combiner de 1/2 ciclos, TMEM, neblina, alfa, scissor e `VI_ORIGIN` (com suporte a overscan e fallback software para precisão/efeitos offscreen), atingindo **`85,20 FPS`** em *Zelda: Ocarina of Time* (todos os 5 blocos > 61 FPS, `1% mais lento` `18,98` → `22,53 FPS`, `p99` `48,0` → `31,0 ms`).
- **DS 3D em OpenGL + 2D com cache de paleta (`DsGlBackend`, `DsShaderGen`, `DsGeometry`, `DsVideo`, `NdsGlBackend`):** adiciona backend 3D opcional em OpenGL 3.3+ e cache de paleta pré-convertida `paletteArgb[1024]` + loop 4bpp acelerado no 2D (`DsVideo`), elevando *Metroid Prime Hunters* de `158,37` → **`192,87 FPS`** (`0 GC`) e reduzindo o tempo 2D de *New Super Mario Bros.* de `2,10` → **`1,88 ms/q`** com CRC32 bit a bit idêntico (`0x318be268`).
- **Interface e Qualidade gráfica (`EmulatorWindow`, `Benchmark`):** adiciona seletor **Emulação → Desempenho → Renderizador 3D** (`Automático` / `OpenGL 3.3+` / `Software`) e conecta **Tela → Qualidade gráfica** aos 4 backends OpenGL preservando a trava de `console-quality.properties` para consoles experimentais.
- **Validação:** `mvn -o -pl ui -am -Djava.awt.headless=true verify` passou em **187 testes** (0 falhas, 5 novos testes em `Marco4OpenGlTest` também verificados ao vivo na RX 580); `--accuracy` confirmou **26/26 PASS** no N64 e 0 regressões em DS/GameCube/3DS; 19 classes Android compilaram em `--release 17` com **9/9** em `PreviewTest`; 0 ROMs/BIOS/chaves no fat JAR. GUI Swing interativa, Windows, instaladores `.deb`/`.exe` e APK real permanecem **não verificados**.

## Marco 3 (Plano de Jogabilidade) — CPUs: blocos em cache, recompilador dinâmico (JIT) e correções de precisão

- **Correção definitiva do Modo Aventura em *Metroid Prime Hunters* (`DsMemory`):** corrige o disparo de DMA do DS para atuar apenas na borda de subida `0 → 1` do bit 31 (Enable), impedindo que o `MI_StopDma` da NitroSDK (`0xAF00 → 0x8500 → 0x0500`) dispare um DMA imediato espúrio que sobrescrevia o heap e corrompia `ITCM[0]` (`ARM9: instrução ffffffd7 em 04000668`), e adiciona `CP15 c7, c7, 0` (invalidação conjunta de ICache/DCache).
- **Precisão VR4300 (`MipsCpu`):** corrige `SRA` e `SRAV` para deslocar os 64 bits de `rt` antes de truncar/estender o sinal de 32 bits, elevando `Dillonb/n64-tests` de `24/26` para **`26/26 PASS (100%)`**.
- **Infraestrutura JIT limpa e SMC (`JvmBytecodeEmitter`, `CodePageInvalidator`):** cria do zero (MIT, sem dependências externas) um emissor `.class` Java 17 (v61 com `StackMapTable` `FULL_FRAME`) carregado via `MethodHandles.Lookup.defineHiddenClass` com fallback automático no Android (`Dalvik`/ART ou `-Dtouemu.jit=false`), além de rastreamento de páginas de 4 KiB para invalidação imediata de código automodificável (SMC) e DMAs.
- **Blocos em cache e recompilador dinâmico nos 4 núcleos prioritários (`GekkoJit`, `Arm11Jit`, `MipsJit`, `ArmJit`):** implementa compilação dinâmica em bytecode JVM com profiling quente (`COMPILE_THRESHOLD = 256`), cache negativa e fallback para interpretador em PowerPC Gekko (**CPU de *Luigi's Mansion* -34,3%**, `8,16` → `5,36 ms/q`), ARM11 (**1% mais lento de *Pokémon X* +49%**, `0 GC`), MIPS R4300i (**1% mais lento de *Zelda OoT* +15,5%**, `0 GC`) e DS ARM9/ARM7 (**1% mais lento de *NSMB* +23,9%**, `131,04 FPS`, `0 GC`; *Metroid Prime Hunters* `158,37 FPS`, `0 GC`).
- **Validação:** `mvn -o -pl ui -am -Djava.awt.headless=true verify` passou em **182 testes** (0 falhas, 6 novos testes diferenciais JIT+SMC e regressão `MI_StopDma` em `Marco3CpuJitTest`), `--accuracy` confirmou **26/26 PASS** no N64 e 0 regressões em DS/GameCube/3DS, 19 classes Android compilaram em `--release 17` com **9/9** testes em `PreviewTest` sob `-Dtouemu.jit=false`, e 0 ROMs/BIOS entraram no JAR. Renderização OpenGL dedicada (Marco 4), GUI Swing interativa, Windows e APK real permanecem **não verificados**.

## Marco 2 (Plano de Jogabilidade) — Arquitetura de desempenho comum e correção DS

- **Correção Nintendo DS (`DsMemory`, `NdsConsole`, `game-database.json`):** trata acessos ao Slot-2 GBA (`0x08000000..0x0AFFFFFF`) e endereços não mapeados do barramento DS conforme GBATEK (eliminando a falha `a0022c78` ao entrar no Modo Aventura de *Metroid Prime Hunters*) e atribui FLASH de 256 KiB automaticamente via `GameDatabase`.
- **Pipeline de quadros, áudio e escalonador (`FrameTripleBuffer`, `EventScheduler`, `EmulationLoop`, `AudioOutput`, `GameCubeConsole`):** implementa triple buffering sem bloqueio, thread dedicada com pacing híbrido de alta resolução (`LockSupport.parkNanos` + `onSpinWait`), buffer de áudio mais baixo (~20 ms) com correção de relógio, opção de VSync, pulo adaptativo e escalonador por eventos com marcação de tempo zero-alocação.
- **Memória e zero alocações (`N3dsMemory`, `Pica200Gpu`, `N3dsKernelHle`):** substitui `HashMap<Integer, byte[]>` por tabela de páginas primitiva de 2 níveis (`byte[][][]`) no 3DS e reutiliza buffers scratch em DMA/RomFS, elevando *Pokémon X* de `30,97` para **`37,54 FPS` (+21,2%, CPU -37,6%)** com checksum e hash CPU idênticos e comprovando zero alocações no laço principal via JFR.
- **Perfil de hardware, banco de jogos, flags JVM e avaliações (`HardwareProfile`, `GameDatabase`, `EmulatorWindow`, `Main`, `ui/pom.xml`, `docs/DESEMPENHO.md`):** adiciona detecção de hardware na primeira execução, banco JSON por jogo em `core/`, flags OpenGL/Direct3D por plataforma nos launchers `jpackage`, e registra medições empíricas de `MemorySegment` (7,3× mais lento que `byte[] + VarHandle`) e AppCDS (-6,2%, não ativado).
- **Validação:** `mvn -o -pl ui -am -Djava.awt.headless=true verify` passou em **176 testes** (0 falhas, 5 novos testes em `Marco2ArchitectureTest`), 19 classes Android compilaram em `--release 17` com **9/9** testes em `PreviewTest`, e *Metroid Prime Hunters* completou 1.000 quadros atravessando o ponto de falha sem exceções. Backend LWJGL OpenGL 3.3+ (Marco 4), GUI Swing interativa, Windows e APK real permanecem **não verificados**.

## Marco 1 (Plano de Jogabilidade) — Medição e precisão nos 7 consoles

- **Benchmark completo CLI ([Benchmark.java](../ui/src/main/java/org/example/touemu/ui/Benchmark.java), `GameCubeConsole`, `FlipperGpu`, `N3dsConsole`, `Pica200Gpu`):** adiciona medição de 1% mais lento (`p99`/`máx`), tempo por componente (CPU, vídeo e áudio) para todos os 7 consoles, simulação de underruns de áudio em 1×, latência de entrada (processamento e pipeline 1×), pico de heap + coletas/tempo de GC, hash de estado da CPU (`DS`, `N64`, `GameCube`, `3DS`) e detecção automática de CPU, GPU, RAM, SO e Java.
- **Suíte automática de precisão ([AccuracySuite.java](../ui/src/main/java/org/example/touemu/ui/AccuracySuite.java), [Main.java](../ui/src/main/java/org/example/touemu/ui/Main.java), `nes_bridge.c`, `mgba_bridge.c`, `N64Console`):** adiciona `--accuracy` na linha de comando com hooks somente leitura (`NesConsole.peekByte`, `MgbaConsole.readMemory8`/`readRegister`, `N64Console.register`/`pc`) suportando `nestest`, Blargg (NES/GB), Mooneye, `dmg-acid2`/`cgb-acid2`, `jsmolka/gba-tests`, `armwrestler`, `Dillonb/n64-tests`, `PeterLemon/N64` e homebrews de DS/GameCube/3DS.
- **Documentação e linha de base ([COMPATIBILIDADE.md](COMPATIBILIDADE.md), [DESEMPENHO.md](DESEMPENHO.md), [ESTADO-DO-PROJETO.md](ESTADO-DO-PROJETO.md), [FONTES-E-INSPIRACOES.md](FONTES-E-INSPIRACOES.md)):** registra a linha de base real dos 7 consoles (incluindo os 5 jogos de `Jogos Testes`), cria a tabela de compatibilidade condicionada à confirmação do usuário e identifica os gargalos prioritários (`FlipperGpu` 90,3% no GC, `Pica200Gpu` 88,7% + 4 GCs no 3DS, `SRA`/`SRAV` e picos de 1% low no N64, picos de 1% low no DS).
- **Validação:** `mvn -o -pl ui -am -Djava.awt.headless=true verify` passou em **171 testes** (0 falhas, 2 novos testes em `BenchmarkAndAccuracyTest`), 19 classes Android compilaram em `--release 17` com **9/9** testes em `PreviewTest` e 0 ROMs/BIOS foram incluídas no repositório ou no JAR. GUI Swing interativa, Windows e APK real permanecem **não verificados**.

## Evolução para emulação real — Nintendo GameCube e Nintendo 3DS (experimental)

- **Nintendo GameCube (`GekkoCpu`, `GameCubeMemory`, `GameCubeDsp`, `GameCubeAudio`, `GameCubeDvd`, `FlipperGpu`, `GameCubeConsole`):** implementa `DEC`/`PI_INTSR` sensíveis a nível, `VI` em meias-linhas (`1..525`/`625`) com cruzamento exato de `VI_DI0..DI3`, `PE_SR` (`PE_FINISH`/`PE_TOKEN`), protocolo DSP IROM (`0x8071FEED`/`0x80F3` → `0xDCD10000`), AI DMA contínuo com fatiamento por quadro para `AIDINT`, `EXI0` IPL/RTC/SRAM, Write Gather Pipe 64 bits (`0xCC008000`), `GX_CALL_DISPLAY_LIST`/`GX_LOAD_INDX_*`, `VCD` completo com índices de matriz, remoção do offset `+342,0` de viewport e decodificadores `I4`/`IA4`/`IA8`/`CMPR` (DXT1). Em *Luigi's Mansion (USA).nkit.iso* (fora do Git), o núcleo passa a renderizar a cena 3D noturna completa em `640×480` (**13,4 FPS** headless).
- **Nintendo 3DS (`N3dsCroLoader`, `Pica200VertexShader`, `Pica200Gpu`, `N3dsKernelHle`, `Arm11Cpu`, `N3dsConsole`):** implementa do zero o carregador dinâmico `ldr:ro` (`CRO0` + ligação reversa em `static.crs`), interpretador de Vertex Shader PICA200 (`DVLE`), pacotes PICA200 de 11 bits (`& 0x7FF`), `CMDBUF_JUMP0/1`, atributos multi-buffer + `VSH_NUM_ATTR`, fila de interrupções GSP e troca de framebuffers duplos no VBlank, correção de `SetMemoryFill` e ordem **RGBA8** (`0xRRGGBBAA` LE), decodificadores Morton adicionais, `UQSUB8` (ARMv6K), threads cooperativas com bloqueio real em `SVC 0x24`/`0x25`, RomFS nível 3 *streamed* e `dsp::DSP` (`RegisterInterruptEvents`, `ReadPipeIfPossible` via buffer estático TLS e Região 1). Em *Pokémon X (USA).3ds* (fora do Git), carrega 4 `.cro`, executa 6 threads cooperativas e renderiza o gradiente PICA200 VSH na tela inferior (**31,1 FPS** headless).
- **Validação:** `mvn -o -pl ui -am -Djava.awt.headless=true verify` passou em **169 testes** (0 falhas, 6 novos testes em `NextGenRealEmulationTest`); 19 classes Android compilaram em `--release 17` com **9/9** testes em `PreviewTest`; auditoria do fat JAR confirmou 0 vazamentos de BIOS/chaves/ROMs. Jogabilidade comercial completa (DSP nativo/MusyX e desempenho no GameCube; Geometry Shader, ETC1/textos de UI e áudio DSP no 3DS), OpenGL dedicado, GUI Swing interativa, controle Bluetooth físico, Windows e APK real permanecem **parciais / não verificados**.

## Parte 4 · Marco 6 — Paridade de funcionalidades de Nintendo 3DS e GameCube (experimental)

- **Save states e Rewind (`N3dsConsole`, `Arm11Cpu`, `Arm9Cpu`, `N3dsMemory`, `N3dsKernelHle`, `Pica200Gpu`, `GameCubeConsole`, `GekkoCpu`, `GameCubeMemory`, `GameCubeDsp`, `GameFiles`, `AndroidStateStore`):** implementa `captureState()` / `restoreState(byte[])` com `StateCodec` esparso e verificação CRC32 (`T3DS` e `TGCS` v1), habilitando os 5 slots com miniatura, F5/F7, `auto.state` e rebobinagem (`F9`) no desktop e no Android, e amplia o limite de estado salvo para 64 MiB.
- **Trapaças (`ExperimentalCheats`, `AndroidCheats`, `AndroidDialogs`):** adiciona suporte a escritas de RAM Gecko/AR big-endian no GameCube (`00`/`02`/`04`) e Gateway/AR little-endian no 3DS (`0`/`1`/`2`).
- **Controles e Netplay (`InputBindings`, `InputController`, `NetplayConsole`, `EmulatorWindow`, `AndroidGamepadRegistry`, `AndroidNetplay`, `GameSession`):** adiciona perfis padrão de teclado/gamepad (4 portas no GameCube; X/Y/ZL/C-stick no 3DS), suporte completo a botões X/Y/Z e assistente no Android, encaminhamento de toque/analógicos no Android `GameSession` e **Netplay TCP experimental de 2 jogadores para GameCube**.
- **Instaladores e documentação (`.github/workflows/release.yml`, `README.md`, `docs/ARQUITETURA.md`, `docs/ENTRADA.md`, `docs/ESTADO-DO-PROJETO.md`):** amplia a verificação do workflow de Release para exigir `N3dsConsole` e `GameCubeConsole` no JAR e bloquear qualquer vazamento de `BIOS/` ou chaves; atualiza toda a documentação do projeto.
- **Validação:** `mvn -o -pl ui -am -Djava.awt.headless=true verify` passou em **163 testes** (0 falhas, 5 novos testes em `NextGenParityTest`, incluindo Netplay TCP loopback de GameCube); auditoria do fat JAR confirmou os novos módulos e zero BIOS/chaves; 19 classes Android compilaram em `--release 17` com **9/9** testes em `PreviewTest`. Execução comercial completa, multiplayer sem fio 3DS (UDS), OpenGL dedicado, GUI Swing interativa, instaladores `.deb`/`.exe` reais e APK em aparelho Android permanecem **parciais / não verificados**.

## Parte 4 · Marco 5 — Entrada, saves e testes reais em *Luigi's Mansion* e *Pokémon X* (experimental)

- **Nintendo 3DS (`N3dsInput`, `N3dsKernelHle`, `N3dsFileSystem`, `N3dsConsole`, `DsTouch`, `InputController`, Android `Preview`):** adiciona entrada completa na memória compartilhada HID (`Circle Pad`, `C-stick`, `ZL/ZR`, toque na tela inferior `320×240` no mouse e Android, acelerômetro e giroscópio opcionais via `hid:USER`), persistência de `SaveData` (`"3DSV"`) via `batteryData()`/`restoreBatteryData()`, e corrige a máscara de `LDREX`/`STREX` em `Arm11Cpu` (`0x0F80_00F0`).
- **Nintendo GameCube (`GameCubeController`, `GameCubeMemory`, `GameCubeConsole`, `GameCubeDsp`, `InputController`, Android `Preview`):** adiciona 4 portas independentes (`port(1)..port(4)`) com analógico principal, C-stick, gatilhos analógicos L/R, botão Z e rumble, implementa o barramento SI/Joybus (`0xCC006400..0xCC0064FF`: `SIC0..3`, `SI_POLL`, `SICOMCSR`, `SISR`, `Probe`/`Poll`/`Origins` + `PI_IRQ_SI`), e corrige `DSP_CSR` (`0xCC00500A`) para limpar `RESET` automaticamente e sinalizar boot `0xDCD10000` ao desabilitar `HALT`.
- **Validação e sondagem em jogos reais:** `mvn -o -pl ui -am -Djava.awt.headless=true verify` passou em **158 testes** (0 falhas, 2 novos testes em `NextGenInputSaveTest`); 19 classes Android compilaram em `--release 17` com **9/9** testes em `PreviewTest`. Na pasta externa de testes do usuário, *Luigi's Mansion (USA).nkit.iso* carregou o DOL de 3,8 MiB e executou 4,5M instruções + 2 DMAs de ARAM (**159,1 FPS**), e *Pokémon X (USA).3ds* carregou `.code` de 5,15 MiB (BLZ) e executou 3,6M instruções + 19.565 IPCs (**71,9 FPS**); ambos seguem em **boot parcial (ainda sem vídeo)**. Marco 6, controles físicos, GUI Swing interativa, Windows e APK real permanecem **não verificados**.

## Parte 4 · Marco 4 — Áudio de Nintendo 3DS (DSP) e GameCube (DSP + AI) e ajuste de tela do DS (experimental)

- **Nintendo 3DS (`N3dsDspAudio`, `N3dsKernelHle`, `N3dsConsole`, `Audio.Track.N3DS_DSP`):** implementa do zero o mixer DSP HLE de 24 vozes (`32.728 Hz` reamostrado para `44.100`/`48.000 Hz`) com PCM8, PCM16, Nintendo DSP-ADPCM de 4 bits, loop/ganho L/R e comandos IPC `dsp::DSP` (incluindo tabela de offsets do Pipe 2).
- **Nintendo GameCube (`GameCubeAudio`, `GameCubeDsp`, `GameCubeMemory`, `GameCubeConsole`, `Audio.Track.GC_DSP_AI`):** implementa do zero o motor de áudio AI DMA (PCM16 estéreo big-endian direto da MEM1 em `48 kHz`/`32 kHz`, volume de hardware L/R, contador de amostras e interrupção `AIDINT` + `PI_IRQ_DSP`) e decodificador DSP-ADPCM de 4 bits sobre a ARAM de 16 MiB.
- **Tela do DS/3DS (`DisplayPanel`):** ajusta `fittedFrame()` em consoles de tela dupla para preencher proporcionalmente o espaço útil da janela (sem cair para `1×` em janelas menores que `2×` nem deixar espaço vago em janelas maximizadas), preservando dobradiça e coordenadas da stylus.
- **Validação:** `mvn -o -pl ui -am -Djava.awt.headless=true verify` passou em **156 testes** (0 falhas, 3 novos testes em `NextGenAudioTest` + 8 em `ThemeTest`); 19 classes Android compilaram em `--release 17` com **9/9** testes em `PreviewTest`. Marcos 5–6, microcódigo DSP nativo, jogos comerciais reais, inspeção visual interativa desktop, Windows e APK real permanecem **não verificados**.

## Parte 4 · Marco 3 — Vídeo de Nintendo 3DS (PICA200) e GameCube (Flipper) (experimental)

- **Nintendo 3DS (`Pica200Gpu`, `N3dsKernelHle`, `N3dsConsole`, `EmulatorWindow`, Android):** implementa do zero a GPU **PICA200** por software com processamento da fila GSP (`RequestDma`, `SubmitCmdList`, `SetMemoryFill`, `SetDisplayTransfer`, `SetTextureCopy`), listas de comandos PICA200, atributos de vértice (`DRAW_ARRAYS`/`DRAW_ELEMENTS`), texturas 8×8 Morton Z-order, 6 estágios TEV, Z-buffer 24 bits, mistura alfa, apresentação das duas telas e **3D estereoscópico opcional** (**Desligado**, **Anaglifo** e **Lado a lado**) integrado ao menu **Tela** do desktop e do Android.
- **Nintendo GameCube (`FlipperGpu`, `GameCubeMemory`, `GameCubeConsole`):** implementa do zero a GPU **Flipper** por software conectada ao GX FIFO (`0xCC008000`), com registradores CP/XF/BP, primitivas `QUADS`/`TRIANGLES`/`STRIP`/`FAN`, transformação ModelView+Projeção+Viewport, texturas em blocos (`I8`, `RGB565`, `RGB5A3`, `RGBA8`), combinador **TEV de 16 estágios**, **EFB 640×528** com Z-buffer 24 bits e cópia **EFB → XFB** (`BP 0x52`) em YUY2 para exibição via `VI_TFBL`. Mantém **Qualidade gráfica (Parte 2)** desativada enquanto os consoles são experimentais.
- **Validação e benchmark sintético:** `mvn -o -pl ui -am -Djava.awt.headless=true verify` passou em **153 testes** (0 falhas, 2 novos testes ponta a ponta de PICA200/3D e Flipper em `NextGenVideoTest`); 19 classes Android compilaram em `--release 17` com **9/9** testes em `PreviewTest`; benchmarks sintéticos leves (Linux x86-64) registraram **153,50 FPS** (3DS PICA200) e **189,24 FPS** (GameCube Flipper), registrados em [DESEMPENHO.md](DESEMPENHO.md). Caminho OpenGL dedicado, Marcos 4–6, homebrews externos, jogos comerciais reais, GUI Swing interativa, Windows e APK real permanecem **não verificados**.

## Parte 4 · Marco 2 — CPUs e memória de Nintendo 3DS e GameCube (experimental)

- **Nintendo 3DS (`Arm11Cpu`, `Arm9Cpu`, `N3dsMemory`, `N3dsFileSystem`, `N3dsLoader`, `N3dsKernelHle`, `N3dsConsole`):** implementa do zero a CPU **ARM11 MPCore** (ARMv6K + Thumb-1 + **VFPv2** + CP15 TLS/MPIDR + exclusivas `LDREX/STREX`), a CPU **ARM946E-S** com FIFOs PXI (`0x10008000`) e mapeamento de `boot9.bin`, gerenciamento de memória virtual em páginas sob demanda de 4 KiB, carregador de `.3dsx` (com relocações e RomFS embutido) e NCCH ExeFS `.code` (com descompressor BLZ), sistema de arquivos virtual (RomFS/SDMC/SaveData) e Kernel/Serviços HLE (`srv:`, `apt:u`, `gsp::Gpu` com apresentação direta do framebuffer 400×480, `hid:USER`, `fs:USER`, `dsp::DSP`, `cfg:u`).
- **Nintendo GameCube (`GekkoCpu`, `GameCubeMemory`, `GameCubeDsp`, `GameCubeDvd`, `GameCubeMemoryCard`, `GameCubeConsole`, `RomLoader`):** implementa do zero a CPU **PowerPC Gekko** (inteiros 32 bits, **FPU IEEE 754** simples/dupla, **Paired Singles** `psq_l`/`psq_st`/`ps_*` com quantização `GQR`, SPRs/BATs/TimeBase/Decrementer/exceções), memória **MEM1 24 MiB** + **Locked L1 Cache 16 KiB** + MMIO (`VI` com apresentação YUY2→ARGB do XFB, `PI`, `DSP`, `DI`, `EXI`, `AI`, `GX FIFO`), **DSP + ARAM 16 MiB** com DMA, **DVD** (leitura de `ISO/GCM`/`CISO`/`GCZ`, DI DMA `0xA8`, carregador `.dol` inclusive arquivos `.dol` homebrew soltos) e **Cartão de Memória EXI Slot A** (512 KiB / 59 blocos com persistência via bateria).
- **Validação:** `mvn -o -pl ui -am -Djava.awt.headless=true verify` passou em **151 testes** (0 falhas, 4 novos testes de execução real ARM11/VFP/GSP/ARM9/PXI e Gekko/FPU/Paired Singles/DVD DMA/ARAM DMA/EXI MemCard em `NextGenCpuMemoryTest`); 19 classes Android compilaram em `--release 17` com **9/9** testes em `PreviewTest`. Marcos 3–6 (GPUs PICA200/Flipper, áudio real DSP/AI, controles completos e paridade), homebrews externos, jogos comerciais reais, GUI Swing interativa, Windows e APK real permanecem **não verificados**.

## Parte 4 · Marco 1 — Infraestrutura de Nintendo 3DS e GameCube (experimental)

- **Inventário de BIOS, fontes e proteção Git (`.gitignore`, `.gitattributes`, `docs/BIOS.md`, `docs/FONTES-E-INSPIRACOES.md`):** registra documentação pública e referências de estudo para 3DS e GameCube (implementação limpa MIT), bloqueia `/BIOS/`, `BIOS/**`, chaves/BootROMs (`aes_keys.txt`, `boot9.bin`, `boot11.bin`, `seeddb.bin`) e todas as extensões 3DS/GameCube no Git e nos arquivos exportados, e documenta o conteúdo real da pasta `BIOS/` (GameCube `GCN_BIOS.zip` válido com `USA/EUR/JAP IPL.bin` de 2 MiB e `3ds.zip` válido com `boot9.bin` + `boot11.bin` retail verificados).
- **Novos módulos `3ds/` e `gamecube/` (`pom.xml`, `ui/pom.xml`, `android/app/build.gradle`, `core/`):** adiciona `ConsoleType.GAMECUBE` e `ConsoleType.N3DS` (`experimental`), suporte em `RomImage`/`RomLoader` para `.3ds`, `.cci`, `.cia`, `.cxi`, `.3dsx`, `.iso`, `.gcm`, `.ciso`, `.gcz`, `.rvz` e `.zip` com leitura *streamed* via `FileChannel` para imagens grandes (até 4 GiB).
- **Leitores, criptografia 3DS e núcleos de diagnóstico (`N3dsCartridge`, `N3dsKeys`, `N3dsFirmware`, `N3dsConsole`, `GameCubeDisc`, `GameCubeFirmware`, `GameCubeConsole`):** implementa parser de `.3dsx`/NCSD/NCCH/CIA, leitura direta de `3ds.zip` (e `.zip`s de BIOS 3DS) com verificação SHA-256 retail e extração automática em memória dos 20 slots KeyX `0x2C..0x3F` de `boot9.bin`, leitor `aes_keys.txt` com mesclagem + KeyScrambler 128 bits + `AES/CTR/NoPadding` do ExHeader, parser de ISO/GCM/CISO/GCZ (zlib)/RVZ (WIA) e validação de `IPL.bin` solto ou dentro de `GCN_BIOS.zip`.
- **Assistente de BIOS, temas e política de qualidade (`BiosAssistantDialog`, `BiosSettings`, `gamecube.json`, `n3ds.json`, `console-quality.properties`, Android):** adiciona **Arquivo → BIOS → Assistente de BIOS e chaves…** com relatório copiável em português para todos os 7 consoles, integra os temas **GameCube · Índigo** (geração 4) e **3DS · Aqua** (geração 6), mantém **Qualidade gráfica** desativada para ambos por configuração e atualiza o aplicativo Android (incluindo importação de `3ds.zip`).
- **Validação:** `mvn -o -pl ui -am -Djava.awt.headless=true verify` passou em **147 testes** (0 falhas, incluindo `NextGenInfrastructureTest` com `3ds.zip` + extração de `boot9.bin`); inspeção real de `BIOS/` validou `GCN_BIOS.zip` (USA/EUR/JAP, 2 MiB) e `3ds.zip` (`boot9.bin` + `boot11.bin` retail verificados, 20 slots KeyX extraídos); 19 classes Android compilaram em `--release 17` com **9/9** testes em `PreviewTest`. Marcos 2–6 (CPUs, vídeo, áudio, controles/saves e paridade), ROMs comerciais reais, GUI desktop interativa, Windows e APK real permanecem **não verificados**.

## Evolução visual por geração (do pixel ao 3D)

- **Níveis de geração visual (`core/VisualGeneration.java`):** adiciona 6 gerações (`NES` pixel puro, `GBC/GBA` pixel com sombra e bisel leve, `N64` 3D low-poly com facetas/bisel marcante, `GameCube` volumes arredondados/brilho, `DS` camadas de vidro e `3DS` profundidade com paralaxe e fonte vetorial suave) e interpolação cúbica suave entre gerações.
- **Temas JSON e Alto contraste (`ThemeFiles`, `ThemeDialog`, `high-contrast.json`, `n64.json`, `nds.json`, `docs/TEMAS.md`):** adiciona bloco opcional `"visual"` validado na importação/exportação/edição de temas JSON e inclui o tema embutido **Alto contraste** no desktop e no Android preservando contraste ≥ 4,5:1.
- **Interface, transição animada e acessibilidade (`RetroTheme`, `DisplayPanel`, `EmulatorWindow`, `AndroidTheme`, `GameSurface`, `AndroidDialogs`):** aplica os parâmetros à moldura, tela inicial, botões, menus e indicador de FPS; adiciona transição animada leve na troca de console sem travar menus e as opções **Preferências → Evolução visual** e **Preferências → Reduzir movimento** no desktop e no Android.
- **Validação:** `mvn -o -pl ui -am -Djava.awt.headless=true verify` passou em **145 testes** (2 novos testes em `ThemeTest`); todas as 19 classes Android compilaram em `--release 17` com **9/9** testes em `PreviewTest`. Inspeção visual interativa desktop, Windows e APK em aparelho Android permanecem **não verificados**.

## Qualidade gráfica por console e por jogo (`Tela > Qualidade gráfica`)

- **Política declarativa por console (`core/.../console-quality.properties`, `GraphicsQuality`):** habilita **Tela → Qualidade gráfica** apenas para consoles estáveis (**GBA**, **GB/GBC**, **NES**) e mantém desativada com explicação para consoles experimentais (**DS**, **N64**), permitindo habilitar qualquer console apenas por configuração quando estabilizar.
- **Algoritmos 2D e 3D do zero (`PixelScaler`):** implementa **Scale2x / EPX**, **Ampliação suavizada de bordas 2×** (`edgeSmooth2x`) e **anti-aliasing 1× sensível a bordas** (`antiAlias`) sem alocações por quadro, além de ganchos de filtragem de texturas 3D em `DsGeometry` e `Rdp` (desligados no modo `Original`, que mantém saída bit a bit idêntica).
- **Desktop e Android (`DisplayPanel`, `QualityDialog`, `EmulatorWindow`, `GameSurface`, `GameSession`, `AndroidDialogs`):** adiciona presets **Original**, **Melhorada** e **Alta** (mais leves no Android), **Ajustes avançados…** com persistência por console e por jogo, aviso de impacto no desempenho e redução automática configurável por queda sustentada de FPS (`GraphicsQuality.Governor`). Caminho dedicado por OpenGL permanece pendente (sem `lwjgl-opengl` no cache offline).
- **Validação:** `mvn -o -pl ui -am -Djava.awt.headless=true verify` passou em **143 testes** (5 novos testes em `GraphicsQualityTest`); todas as 19 classes Android compilaram em `--release 17` com **9/9** testes em `PreviewTest`. Janela gráfica desktop, OpenGL dedicado, Windows e APK em aparelho Android permanecem **não verificados**.

## Novo slogan ("TouEmu, o emulador da nostalgia")

- **Identidade unificada (`AppInfo`):** centraliza `AppInfo.NAME` (`TouEmu`) e `AppInfo.SLOGAN` (`TouEmu, o emulador da nostalgia`) em `core/`, sem alterar nome do aplicativo, logo ou ícones.
- **Desktop e Android:** adiciona o slogan à tela inicial (`DisplayPanel` no desktop; `GameSurface.drawWelcome()` e barra inicial no Android), cria **Ajuda → Sobre o TouEmu…** no desktop (`EmulatorWindow`/`UiText`) e atualiza **Sobre** no Android (`AndroidDialogs`), além dos metadados `android:description` no `AndroidManifest.xml` / `strings.xml`.
- **Documentação, instaladores e Releases:** atualiza `README.md`, `pom.xml`, `docs/INSTALADORES.md`, `docs/ANDROID.md`, `--description` do `jpackage` em `ui/pom.xml` (substituindo `TouEmu multiconsole emulator`) e as notas automáticas em `.github/scripts/prepare-release.py`.
- **Validação:** `mvn -o -pl ui -am -Djava.awt.headless=true verify` passou em **138 testes** (0 falhas); `prepare-release.py` validado em Python; Android compilado em `--release 17` com **9/9** testes em `PreviewTest`. Janela gráfica desktop, instaladores `.deb`/`.exe`, APK real e publicação no GitHub Actions permanecem **não verificados**.

## Compatibilidade avançada de DS (3D) e N64 (saves automáticos, RDP e áudio)

- **Nintendo DS 3D (`DsGeometry`, `DsVideo`, `DsMemory`, `NdsConsole` `STATE_VERSION = 3`):** implementa pilha de matrizes de Vetores (32 entradas), 4 luzes direcionais (`NORMAL`, `DIF_AMB`, `SPE_EMI`, `LIGHT_VECTOR`, `LIGHT_COLOR`, `SHININESS`), modos de transformação de UV 2 (Normal) e 3 (Vértice), testes de hardware `BOX_TEST` (`GXSTAT` bit 1), `POS_TEST` (`0x620..0x62c`) e `VEC_TEST` (`0x630..0x634`), recorte em clip-space no plano próximo sem alocações, culling frontal/traseiro (`POLYGON_ATTR` bits 6–7 + strips), transparência alfa (`DISP3DCNT` bit 3, `ALPHA_TEST_REF`, texturas `A3I5`/`A5I3`), `CLEAR_COLOR`/`CLEAR_DEPTH` (limpeza preguiçosa) e neblina 3D. Capturas visuais em *Metroid Prime Hunters* passaram a exibir o cenário 3D completo do título, logotipo e halos translúcidos dos botões do menu nas duas telas.
- **Nintendo 64 (`N64SaveDetector`, `N64Console`, `N64Memory`, `Rdp`, `N64Audio`, desktop e Android):** adiciona detecção automática de save (`SaveType.AUTO` como padrão via cabeçalho avançado `ED` do n64brew e IDs comerciais de 2 letras para EEPROM 4K/16K, SRAM 32 KiB e FlashRAM 128 KiB, mantendo override manual no desktop e Android), mistura alfa `RGBA32`/`IA88` e `PRIM_LOD_FRAC` (`0x3a` → `colors[14]`) no RDP, além dos bits `AI_STATUS` de espelho FULL (bit 0) e `DMA_ENABLE` (bit 25) no áudio.
- **Validação e benchmarks:** `mvn -o -pl ui -am -Djava.awt.headless=true verify` passou em **137 testes** (0 falhas, 5 novos testes de DS 3D e N64); todas as 19 classes Android compilaram em `--release 17` com **9/9** testes em `PreviewTest`; benchmarks isolados (1.200 quadros, Linux x86-64) registraram **144,82 FPS** em *Metroid Prime Hunters*, **99,60 FPS** em *New Super Mario Bros.* e **73,76 FPS** (todos os 10 blocos > 62 FPS, estado CPU idêntico) em *Zelda: Ocarina of Time*. Jogabilidade interativa desktop, Windows e Gradle/APK em aparelho Android permanecem **não verificados**.

## Paridade completa do aplicativo Android com desktop (Windows e Linux)

- **Arquivo, Biblioteca e BIOS (`AndroidLibrary`, `AndroidBiosManager`):** adiciona biblioteca de jogos com busca, filtro por console, favoritos, tempo jogado e recentes; adiciona importação e validação de BIOS/firmware para GBA, GBC, DS (`.bin` ou `.zip`) e N64 com relatório de status.
- **Emulação, Save States, Rewind, Velocidade, Turbo e Trapaças (`AndroidStateStore`, `AndroidRewind`, `AndroidSpeed`, `AndroidCheats`):** adiciona estado rápido, 5 slots persistentes com miniatura 120×80 e SHA-256, estado automático (`auto.state`), rebobinagem adaptativa (0–64 MiB), velocidades (`0,5×`–`Sem limite`), Turbo A/B (12 Hz) e editor de trapaças (`cheats.txt`) para todos os 5 consoles.
- **Controles Bluetooth, GameSir Nova Lite e Multiplayer (`AndroidGamepadRegistry`, `AndroidGamepadMapper`):** adiciona classificação por modelo (Xbox, PlayStation, Switch com troca A↔B/X↔Y, 8BitDo, GameSir Nova Lite e genéricos), reconexão estável por `descriptor` no mesmo jogador (1–4), perfis customizados, assistente passo a passo **Mapear controle** (automático para genéricos desconhecidos), **Diagnóstico em tempo real** com bateria % e cópia de relatório, zonas mortas separadas, vibração (`VibratorManager`, 0–100%) e opacidade/ocultação de controles virtuais.
- **Tela, Áudio, Captura, Desempenho, Temas, Idioma, Link e Netplay (`GameSurface`, `GameSession`, `AndroidDialogs`, `MainActivity`, `AndroidMediaCapture`, `AndroidTheme`, `AndroidText`, `AndroidNetplay`):** adiciona volume/mudo/taxa/canais de áudio, filtros Pixel/Suavizado/Scanlines/LCD/CRT, proporção Original/4:3/Esticar, escala inteira, paletas GB/GBC, layouts DS (Auto/Vertical/Horizontal/Uma tela/Inverter), N64 640×480 + 16:9 + acessórios portas 1–4, captura PNG e gravação WAV/AVI, Modo desempenho + HUD `FPS · % · ms`, temas por console, idioma PT/EN, Cabo Link GBA/GBC, 2º DS sem fio local e Netplay TCP (`TOUN` rev 2).
- **Validação:** todos os 14 módulos Java 17 puros compilaram com `--release 17`, os 9 testes unitários de `PreviewTest` passaram na JVM, as 5 classes de UI/plataforma Android compilaram contra stubs da API 33+, e `mvn verify` passou nos 132 testes do desktop. Build Gradle/APK e execução em aparelho Android real permanecem **não verificados** (sem Android SDK neste ambiente).

## Correção de vídeo do DS (*Metroid Prime Hunters*) e otimizações JFR em DS e N64 (2ª rodada)

- **Avaliação A/B em jogos reais:** após constatar por perfil JFR em *New Super Mario Bros.* e *Zelda: Ocarina of Time* que um protótipo de JIT por classes ocultas (`defineHiddenClass`) piorava o FPS real (verificação de classes, despacho megamórfico e barreiras de escrita), o protótipo foi removido e os gargalos reais do JFR foram atacados diretamente (beneficiando também o Android).
- **DS — correções de hardware que restauraram *Metroid Prime Hunters*:** implementa drenagem completa de DMA repetitivo do slot de cartucho + IRQ 19 (`DsMemory.drainCardDma`), mapeamento 2D de sprites bitmap (`DISPCNT` bit 6 = 0 em `DsVideo.drawSprites`) e renderização sincronizada no VBlank (linha 192) com captura de tela (`DISPCAPCNT` / `0x04000064`) e `SWAP_BUFFERS` (`0x50`) adiado (`DsVideo`/`DsGeometry`, snapshot DS `STATE_VERSION = 2`). Validado visualmente na cutscene Actimagine, tela *Touch to Start* e menu *Select a Game Mode* em 3D nas duas telas.
- **DS — otimizações JFR (`Arm9Cache`, `ArmCpu`, `NdsConsole`, `DsVideo`, `DsGeometry`):** cache MRU de 1 entrada com `VarHandle` em `Arm9Cache`; execução em fatias `ArmCpu.runSlice` ativa também com timers ligados e absorvendo stalls de I/D-cache internamente; rasterizador 3D `DsGeometry.triangle()` com span horizontal exato por scanline, interpolação incremental e `modulate()` sem divisões; acesso direto por página de VRAM em `drawText`/`drawSprites`/`drawAffine` e máscara de prioridade de sprites. *New Super Mario Bros.* subiu de **70,48 FPS** para **99,49 FPS** (+41,2%, blocos 1–9 entre 72 e 173 FPS e bloco 10 em 58,75 FPS); *Metroid Prime Hunters* (com vídeo 3D real nas duas telas) subiu de **124,37 FPS** (pós-fix) para **176,20 FPS** (+41,7%, blocos 3D entre 148 e 174 FPS).
- **N64 — otimizações JFR (`Rsp`, `Rdp`, `N64Video`):** unifica `Rsp.runCounted()` com `Rsp.run()` (`runInternal`) com opcodes escalares quentes inline (cortando `Rsp.step()` de 12,59% para 0,40%), adiciona early Z-test em `Rdp.triangle()` antes da divisão de perspectiva/textura, preenchimento 64 bits em `Rdp.fill()`, desenrolamento RGB + LUT `EXPAND_5` em `Rdp.pixel()`/`CombineCycle`, e pré-cálculo de colunas em `N64Video.copyArgbTo()`. *Zelda: Ocarina of Time* subiu de **50,31 FPS** para **78,75 FPS** (+56,5% / 1,57×, **todos os 10 blocos acima de 65,5 FPS**, checksum `0x97b65c00` idêntico).
- **Validação:** `mvn -o -pl ui -am -Djava.awt.headless=true verify` passou em **132 testes** (0 falhas, incluindo 3 novos testes em `DsHardwareTest`); fontes compartilhados com Android compilaram em `--release 17`; benchmarks de 1.200 quadros e capturas visuais do Metroid validados no Linux x86-64 nas três ROMs de teste externas. Jogabilidade interativa na janela desktop, Windows e aparelho Android permanecem **não verificados**.

## Save states e rebobinagem (rewind) para Nintendo DS e Nintendo 64

- **Codec esparso com integridade (`StateCodec` em `core/`):** adiciona serialização binária determinística em Java puro com codificação esparsa em páginas de 4 KiB (omitindo páginas zeradas ou com valor padrão) e verificação de cabeçalho (`magic`/versão) + CRC32 antes de alterar o estado ativo.
- **Nintendo DS (`NdsConsole`):** implementa `captureState()` e `restoreState(byte[])` cobrindo ARM9/ARM7, caches `Arm9Cache`, RAM principal, WRAMs, ITCM/DTCM, E/S, IPC, timers, CP15 (MPU/TCM), VRAM, paleta, OAM, motor 3D (`DsGeometry`), 16 canais de áudio (`DsAudio`, descartando PCM pendente), SPI/RTC, EEPROM/Flash e `DsWireless`.
- **Nintendo 64 (`N64Console`):** implementa `captureState()` e `restoreState(byte[])` cobrindo VR4300 (`MipsCpu`, CP0, TLB com invalidação de cache, FPU), RDRAM, SP DMEM/IMEM, PIF RAM, PI/VI/SI/MI/SP, `Rsp`/`RspVectors` (invalidando cache de IMEM), `Rdp`/`RdpTextures` (com resincronização de 640 × 480), `N64Audio` (descartando PCM pendente), `CartridgeSave` e Controller Paks/Rumble em `Pif`/`N64Controller`.
- **Desktop e rewind adaptativo:** libera `supportsSnapshots()` em DS e N64, habilitando os 5 slots com miniatura (**Emulação → Estados salvos…**), estado rápido (**F5/F7**), **Estado automático** (`auto.state`) e rebobinagem (**F9**). `RewindHistory` adota intervalo de 12 quadros para DS/N64 (mantendo 4 quadros em GBA/GBC/NES) com ajuste de cadência em `EmulationLoop`.
- **Validação:** `mvn -o -pl ui -am -Djava.awt.headless=true verify` passou em **129 testes** (0 falhas), incluindo testes completos de save state, `GameFiles`, `RewindHistory` e rejeição de corrupção para DS e N64; compilação `--release 17` dos fontes compartilhados com o Android passou. Testes interativos com ROMs comerciais na interface desktop, Android SDK/aparelho e Windows permanecem **não verificados**.

## Desempenho de DS e N64 e revisão final dos controles Bluetooth

- **Controles (Parte 1):** corrige a deduplicação USB/Bluetooth em `GamepadBackend` (unificando por número de série mesmo com GUIDs de barramentos diferentes e preservando dois controles idênticos sem série), remove fantasmas em `SDL_JOYSTICK_CONNECTION_INVALID`, entrega o último estado polled logo antes de cada quadro em `EmulationLoop` (`InputController.deliverBeforeFrame()`), e corrige no Android (`AndroidGamepadMapper` + `MainActivity`) a normalização de gatilhos em repouso em `-1`/`0`, `AXIS_LTRIGGER`/`AXIS_BRAKE` como `Z` no N64 e fallback `AXIS_RX`/`AXIS_RY`. Expande a tabela de compatibilidade em [CONTROLES-BLUETOOTH.md](CONTROLES-BLUETOOTH.md).
- **Benchmark e JFR (Parte 2):** amplia `--benchmark` para reportar tempo por componente (`CPU`, `Vídeo`, `Áudio`) e hash do estado da CPU; documenta linha de base JFR, ganhos medidos e gargalos restantes em [DESEMPENHO.md](DESEMPENHO.md).
- **Otimizações DS:** acessos `VarHandle` little-endian e caminhos rápidos em `DsMemory` (sinalizando `syncEvent` só em cache miss real), tabela de despacho ARM de 4.096 entradas, busca direta `LE_INT`/`LE_SHORT`, `LDR`/`STR` 32 bits direto em RAM principal, `aluNoFlags()` separado, fatiamento `ArmCpu.runSlice` em `NdsConsole`, tabela BGR555→ARGB em `DsVideo` e passo incremental 3D em `DsGeometry` (+97,9% FPS na ROM sintética de carga contínua, de 22,19 para 43,91 FPS, com hashes idênticos).
- **Otimizações N64:** acessos `VarHandle` big-endian em `N64Memory`, caminhos rápidos `read32`/`write32`, FPU single-precision em `float` puro e cache direto de 1.024 páginas da TLB em `MipsCpu`, `Rsp.run` com estado em variáveis locais, `LQV`/`SQV` em 32 bits e laços vetoriais sem desvios internos em `RspVectors`, escalonamento por fatias MIPS/RSP de até 128 ciclos com sincronização exata e passo incremental por span em `Rdp.triangle()` (+46,4% FPS na ROM sintética de carga contínua, de 37,91 para 55,50 FPS, com hashes idênticos).
- **Buffer duplo, Modo desempenho, launchers e Android:** adiciona buffer duplo sem bloqueio em `EmulationLoop`/`DisplayPanel` (retirando `synchronized` da apresentação Swing e colocando o gradiente CRT em cache), **Preferências → Desempenho** (modo desempenho, pulo de quadros de vídeo, desativar filtros pesados e indicador opcional `FPS · % · ms`), flags G1GC/TieredCompilation nos instaladores `jpackage` e perfil padrão mais leve no Android (320 × 240 no N64 e pulo adaptativo de exibição quando atrasado).
- **RDP N64 (menu de pausa do Zelda):** adiciona suporte em `Rdp` aos formatos de buffer de cor `I8` (formato 4, 8 bits — comando `ff88013f 003b5000`), `CI8`, `IA44` e `IA88` (fill, escrita de pixel e blending) e aceita `SetKeyGB`/`SetKeyR`/`SetConvert` sem interromper a emulação. Validado por teste unitário em `N64GraphicsTest` e **confirmado pelo usuário** no menu de pausa do Zelda.
- **Validação:** `mvn -o -pl ui -am -Djava.awt.headless=true verify` passou em 126 testes e montou o JAR desktop. ROMs comerciais do usuário, GameSir Nova Lite físico, controles Bluetooth físicos, janela desktop e aparelho Android permanecem **não verificados**.

## Benchmark de linha de comando

- Adiciona `TouEmu --benchmark [--frames N] [--warmup N] [--bios-dir DIRETÓRIO] ROM_OU_ZIP`, que roda a emulação sem a janela e imprime FPS por bloco, FPS médio, CPU do processo, memória heap e o checksum CRC32 do quadro amostrado. Reproduz o método das rodadas anteriores: 120 quadros de aquecimento e 1.200 medidos em blocos de 120, copiando a imagem e drenando o PCM a cada quadro.
- Aceita ROM solta ou `.zip` com uma única entrada nos cinco consoles; abre o núcleo pela mesma fábrica da janela, com a pasta de BIOS indicada por `--bios-dir`.
- Verificado no Linux x86-64 com uma ROM de teste de GB pelo mGBA e com New Super Mario Bros. (DS) e Zelda: Ocarina of Time (N64): cadência nativa, FPS por bloco, média, CPU, heap e checksum impressos; `--help` e o uso incorreto também foram conferidos. Nas 1.200 medições, o DS marcou 70,48 FPS e o N64 50,31 FPS, com os blocos finais abaixo da cadência nativa.

## Correção do hot-plug dos controles

- O `poll()` do backend de gamepads passa a chamar `SDL_PumpEvents()` antes de `SDL_UpdateJoysticks()`. Sem essa chamada o SDL só listava os controles presentes quando o emulador abriu; um controle conectado com o emulador já aberto não era reconhecido até reiniciar. Era o sintoma relatado com o receptor USB do GameSir.
- Validado no Linux com um gamepad virtual em `/dev/uinput` e com a classe real `GamepadBackend`: com o jar antigo a lista ficou vazia durante todo o teste e, com a correção, o controle apareceu assim que foi criado e permaneceu. Suíte Maven passou em 121 testes, sem falhas.
- O GameSir físico do usuário permanece **não verificado** neste ambiente; o hot-plug foi exercitado com um controle virtual.

## Correção do build dos instaladores

- Corrige a palavra de comando de Set Color Image no teste do RDP: o teste usava `0xfc` (opcode de Set Combine Mode) onde o correto é `0xff` (opcode `0x3f`, Set Color Image). Era um erro no próprio teste, que derrubava o `mvn verify` dos jobs de instalador de Linux e Windows. Nenhuma linha do emulador mudou. A suíte volta a passar em 121 testes.

## Revisão dos controles Bluetooth

- Unifica controles listados ao mesmo tempo por USB e Bluetooth, usa a chave estável do dispositivo (GUID + série) para a atribuição de jogador e move o `poll()` para uma thread própria de polling.
- Adiciona o tipo detectado (Xbox, PlayStation, Switch ou genérico) na lista e a tela **Controles → Diagnóstico do controle…**, com nome, GUID, conexão, botões, direcional e eixos em tempo real e um relatório que pode ser copiado.
- Adiciona **Controles → Mapear controle…**, que abre sozinho para um controle genérico sem mapeamento conhecido, e a sobrescrita de mapeamento por GUID em `~/.emulador/controles-sdl.txt`.
- Configura a intensidade da vibração (0–100%) e lê o nível de bateria quando o SDL informa. No Android, os gatilhos analógicos L2/R2 viram os ombros L e R.
- Separa a zona morta do analógico esquerdo e do direito (`deadZoneLeft`/`deadZoneRight`), com a chave antiga `deadZone` ainda aceita nos perfis salvos.
- O Maven compila todos os módulos e os testes de mapeamento passam com eventos simulados. Controle físico, reconexão e Android permanecem **não verificados**. [Levantamento, tabela e como testar](CONTROLES-BLUETOOTH.md)

## Otimização incremental de DS e N64 · parcial

- DS: após o perfil destacar `DsVideo.mapped`, o mapeamento por página guarda referências aos bancos de VRAM para reduzir a resolução por pixel. N64: o cache de instruções RSP remove a consulta de um vetor booleano no caminho quente; invalidações de IMEM continuam ativas.
- O perfil também apontou `Rsp.step` como gargalo. Toques curtos em Enter agora mantêm Start pressionado por no mínimo 40 ms no N64, para evitar que jogos com polling por quadro percam a entrada.
- Com New Super Mario Bros. (USA), o DS marcou 72,25 FPS antes e 72,45/73,56 depois. Zelda: Ocarina of Time (USA, Rev 2) marcou 49,81 FPS antes e 50,61/51,26 depois. Checksums de imagem amostrada coincidiram; uma linha de base e blocos variáveis não confirmam ganho geral. Os blocos finais continuam abaixo da cadência nativa.
- Maven montou o JAR e 67 testes focados passaram. A interação visual do Zelda e o desempenho na interface permanecem **não verificados** nesta rodada. [Benchmark e limitações](ESTADO-DO-PROJETO.md#continuação-da-otimização-de-ds-e-n64--parcial)

## Otimização medida do núcleo DS e N64 · parcial

- DS: pré-calcula a máscara de endereçamento por página de VRAM mapeada em um banco. N64: mantém instruções repetidas da IMEM do RSP em cache e invalida as palavras afetadas em escritas da CPU ou DMA.
- Em duas rodadas depois da mudança, Mario mediu 70,6 e 72,9 FPS; Zelda mediu 49,2 e 49,1 FPS. A linha de base foi 69,2 e 47,3 FPS, respectivamente. Checksums de imagem amostrada coincidiram; os blocos finais ainda caem para 43–44 FPS no DS e 42 no N64.
- Build Maven passou. Os testes focados de CPU, memória, vídeo, áudio, sessão e invalidação da IMEM passaram em 48 casos. [Medições e roteiro para validar](ESTADO-DO-PROJETO.md#otimização-medida-do-núcleo-ds-e-n64--parcial)

## Controles e estabilidade de gameplay do N64 · parcial

- As setas do teclado e o D-pad do gamepad também movimentam o analógico do N64. Perfis novos começam com zona morta de 20% e gatilhos em 35%; perfis existentes preservam seus valores. A tela de controles informa quando nenhum dispositivo foi detectado.
- Perfil do Zelda indica que CPU MIPS e RSP dominam o custo; a cópia final do quadro representou 2,9% das amostras em uma rodada anterior. Vulkan exigiria integrar a superfície de apresentação à janela Swing; veja a avaliação e a medição mais recente na seção acima. SDL virtual passou. Gamepad físico permanece **não verificado**.
- `mvn -o -pl ui -am -Djava.awt.headless=true verify` passou nos 110 testes com loopback TCP liberado.

## Desempenho do DS e do N64 · parcial

- Adia a composição do DS até a imagem ser exibida ou gravada; tela única compõe só o motor visível. A gravação mantém todos os quadros.
- Executa quadros completos do DS e N64 também no Android e agenda pelo relógio de cada console. O N64 preserva ciclos fracionários entre quadros para 59,94 Hz NTSC ou 50 Hz PAL; o DS mantém a cadência aproximada de 59,83 Hz.
- No Core i3-8100, os testes sem limite mediram 75,1 FPS no DS com composição em todos os quadros, 79,8 com composição alternada e 50,4 no N64 Zelda em 320 × 240. O número-alvo é a cadência nativa de cada região; o N64 ainda fica abaixo dela em cenas posteriores. [Método e medições](ESTADO-DO-PROJETO.md#desempenho-do-ds-e-do-n64--parcial)
- `mvn -o -pl ui -am -Djava.awt.headless=true verify` passou nos 108 testes. A classe Java de entrada Android compilou isoladamente; Gradle e aparelho real não foram verificados por falta de Android SDK.

## Marco 4 · Paridade de recursos de DS e N64 · parcial

- Habilita salas TCP experimentais para dois jogadores de N64, com remapeamento local, botões C e analógico transmitidos por quadro. Os dados de bateria são copiados ao entrar e retornam à sessão local ao sair.
- Atualiza o protocolo para transportar todos os 17 botões e os eixos analógicos. A cada 60 quadros, o N64 compara a imagem e os dados de bateria; o indicador informa que não há rollback.
- `mvn -o -pl ui -am -Djava.awt.headless=true verify` passou em 106 testes e montou o JAR, incluindo cinco testes TCP de loopback. Save states, rewind, netplay DS e verificação do estado interno completo continuam pendentes.

## Correção do build Android

- Corrige a leitura da tabela da BIOS ARM7: usa uma referência tipada de `ByteBuffer` antes de criar o `IntBuffer`, compatível com os stubs Android do compilador.
- As fontes do módulo `nds` passaram em compilação Java isolada. O usuário confirmou que o workflow Android passou; o APK não foi construído localmente porque o ambiente não tem Android SDK.

## Marco 3 · Nintendo 64 na janela principal

- Abre o N64 diretamente na janela principal do desktop e mantém a prévia em modo desenvolvedor. Integra a pausa, o áudio, as capturas, o GameShark e os perfis das quatro portas.
- Amplia as instruções do VR4300, o tratamento de exceções da TLB e as operações vetoriais do RSP. Corrige a inicialização da FPU e a parada em STV ao abrir uma partida no Zelda.
- Combina duas camadas de textura, aceita comandos do RDP na DMEM e oferece 320 × 240, 640 × 480 com amostras adicionais e exibição em 16:9.
- Sincroniza o áudio AI com a emulação. Na reprodução ao vivo, interpola amostras quando o computador atrasa.
- Adiciona EEPROM 4/16 Kbit e FlashRAM ao suporte de SRAM e Controller Pak. O tamanho de saves existentes tem prioridade sobre a preferência para novos cartuchos.
- Valida o JAR no Linux, 105 testes Maven, duas demos, seis testes públicos de hardware e o ZIP do Zelda fornecido até a movimentação de Link dentro da casa após reabrir o save. A compatibilidade permanece **parcial**. [Resultados, limitações e roteiro](ESTADO-DO-PROJETO.md#marco-3--nintendo-64-na-janela-principal)

## Marco 2 · Nintendo DS na janela principal

- Abre jogos de DS em execução contínua no desktop. Move o avanço manual e o segundo DS para o modo desenvolvedor, desativado por padrão.
- Amplia ARM9, ARM7, CP15, caches, TCM, interrupções, temporizadores, DMA, comunicação entre CPUs, cartão e periféricos seriais. Corrige a parada em `EE110F10`.
- Integra os dois motores 2D, sprites, geometria 3D com matrizes e texturas, áudio de 16 canais, controles e toque calibrado por mouse. A mira acompanha a tela sensível ao toque ao mudar a disposição.
- Carrega e grava EEPROM e Flash com capacidade configurável. Preserva o tamanho de saves existentes válidos.
- Valida a fase 1-1 de New Super Mario Bros. (USA), o homebrew Blimp Chicken DS e 94 testes Maven. O desempenho, os efeitos gráficos e a compatibilidade permanecem parciais. [Resultados e roteiro de teste](ESTADO-DO-PROJETO.md#marco-2--nintendo-ds-na-janela-principal)

## Marco 1 · BIOS do DS e inicialização direta

- Usa uma única pasta externa `BIOS/` para DS e N64 no desktop, relativa ao projeto, JAR portátil ou instalação. Mantém a seleção manual e evita misturar arquivos de pastas diferentes.
- Lê `Nintendo DS Bios and Firmware.rar` em memória, aceita variações de nome nos arquivos soltos e informa tamanhos incorretos. Identifica o pacote do acessório Z64 quando falta a PIF opcional.
- Prepara a área segura do DS em memória com os dados da BIOS ARM7 fornecida pelo usuário. Preserva a ROM, o hash dos saves e as imagens já decifradas.
- Valida o JAR e o executável extraído do `.deb` com BIOS externas. Passaram 83 testes Maven e quatro testes Android na JVM. O jogo de DS testado ainda para em uma instrução do CP15. [Diagnóstico e validação](ESTADO-DO-PROJETO.md#marco-1--bios-do-ds-e-inicialização-direta)

## Correção de inicialização do Nintendo 64 e leitura de cartuchos

- Corrige a falha de tradução no TLB para `00000044` durante o boot do N64. A inicialização reconhece variantes do IPL3, prepara a RDRAM e preserva a execução de código de boot próprio.
- Amplia o suporte a interrupções, ponto flutuante, instruções vetoriais e desenho por software de triângulos e texturas. O N64 continua experimental. No desktop e no Android, a prévia usa lotes maiores para cartuchos com entrada direta.
- Aceita `.agb`, `.dmg`, `.cgb`, `.sgb`, `.ines`, `.srl`, `.u64` e arquivos `.bin` e `.rom` com cabeçalho reconhecido. Normaliza uma quarta ordem de bytes do N64 e prefixos de copiador de 512 bytes, inclusive em ZIP.
- Passaram 74 testes do Maven e quatro da prévia Android na JVM. [Diagnóstico, teste com a ROM informada e limitações](ESTADO-DO-PROJETO.md#inicialização-do-n64-e-formatos-alternativos)

## Parte 3 · Fase 8 · Documentação de DS e N64

- Adiciona um [roteiro de uso](../README.md#como-testar-ds-e-n64) e descreve a execução das prévias em Java, o diagnóstico de firmware e a leitura de ROMs soltas ou em ZIP.
- Documenta os saves por cartucho, os formatos de código aceitos, os atalhos, o toque do DS, os acessórios do N64 e as limitações do multiplayer local e do Android.
- Reúne os resultados e as pendências dos dois consoles. A verificação passou em 64 testes do Maven e quatro testes do Android na JVM. [Como validar a fase 8](ESTADO-DO-PROJETO.md#como-validar-a-parte-3-fase-8)

## Parte 3 · Fase 7 · Biblioteca, instaladores e Android para DS e N64

- Inclui as prévias de DS e N64 na busca, nos favoritos e nos recentes do desktop. Reabre a entrada escolhida no ZIP e registra o tempo em execução ao fechar a prévia. Guarda a conexão e o acessório de cada porta do N64.
- Integra os dois núcleos Java ao Android. O DS acompanha a rotação e recebe toque na tela inferior. O N64 ganha analógico virtual, botões C e Z. O app salva os dados de bateria por cartucho na pasta privada.
- Confere a presença dos dois módulos no JAR destinado ao DEB e ao EXE e inclui os testes do Android no workflow. Passaram 64 testes Maven e quatro testes Android. A validação local usou o DEB e o APK universal em Android 13 virtual. [Como testar e o que falta validar](ESTADO-DO-PROJETO.md#como-validar-a-parte-3-fase-7)

## Parte 3 · Fase 6 · Temas de DS e N64

- Adiciona **DS · Polar** e **N64 · Grafite** em JSON, com paletas, logos e ícones próprios. O seletor permite editar cores, importar, exportar e associar temas aos cinco consoles.
- Aplica o tema às prévias experimentais e restaura os menus do jogo anterior. O DS ganha uma moldura de portátil com dobradiça fora da área de toque, e o N64 ganha uma moldura cinza com quatro portas coloridas.
- Destaca o APK universal e documenta o diagnóstico de instalação. As assinaturas dos quatro APKs da v0.2.0 foram verificadas. A instalação limpa do universal passou no Android 13 virtual x86-64. A falha relatada no Motorola segue **não verificada**. [Resultado dos testes](ESTADO-DO-PROJETO.md#instalação-do-apk-v020)
- O build Linux passou com 63 testes. [Como validar a fase 6](ESTADO-DO-PROJETO.md#como-validar-a-parte-3-fase-6)

## Parte 3 · Fase 5 · Controles, saves e multiplayer de DS e N64

- Liga D-pad, botões e toque do DS aos registradores do cartucho. Adiciona quatro portas Joybus ao N64 com analógico, botões C, Z, Controller Pak e Rumble Pak experimentais.
- Persiste a EEPROM do DS, a SRAM do N64 e os dados dos Controller Paks por hash da ROM. Adiciona escritas simples de Action Replay e GameShark.
- Adiciona dois DS na mesma janela com transporte Wi-Fi local experimental e atribuição de até quatro controles no N64. A janela também oferece PNG, AVI, WAV e avanço por lotes de instruções.
- Valida 60 testes no Linux, com capturas e controles da janela exercitados em Xvfb. [Validação e pendências](ESTADO-DO-PROJETO.md#como-validar-a-parte-3-fase-5)

## Parte 3 · Fase 4 · Áudio de DS e N64

- Adiciona o mixer estéreo experimental de 16 canais do DS, com PCM8, PCM16, IMA-ADPCM e geração de onda quadrada e ruído.
- Conecta a AI do N64 à RDRAM com dois slots de DMA, saída PCM16 estéreo e sinal de conclusão, exercitados também com áudio sintetizado por um programa escalar de teste do RSP.
- Reaproveita o menu **Áudio** e a saída Java Sound na janela experimental. O build Linux passou com 55 testes, e um mixer de captura recebeu PCM dos dois consoles. [Validação e pendências](ESTADO-DO-PROJETO.md#como-validar-a-parte-3-fase-4)

## Parte 3 · Fase 3 · Vídeo de DS e N64

- Adiciona prévia de vídeo do Nintendo DS com duas telas, layouts persistentes, toque por mouse, tilemaps e triângulos simples por software.
- Adiciona prévia de vídeo do Nintendo 64 com VI em dois formatos RGBA e retângulos preenchidos pelo RDP por software.
- Reaproveita a apresentação e os filtros do desktop. O build Linux passou com 51 testes e a janela foi exercitada com ROMs sintéticas em Xvfb. [Validação e pendências](ESTADO-DO-PROJETO.md#como-validar-a-parte-3-fase-3)
- Publica uma prévia em Releases após cada build bem-sucedido de `main` com APK assinado. Tags `v*` geram versões estáveis. [Fluxo atual de publicação](GITHUB-ACTIONS.md#conferir-o-primeiro-push)

## Parte 3 · Fase 2 · CPU e memória de DS e N64

- Adiciona interpretadores experimentais para ARM9 e ARM7, com boot direto, memória compartilhada, FIFO, DMA imediato, timers, leitura básica de cartão e EEPROM em memória.
- Adiciona interpretador experimental para VR4300, com boot HLE mínimo, delay slots, TLB, DMA de PI, SI e SP, RSP escalar e SRAM em memória.
- Verifica seis cartuchos sintéticos nos 47 testes do build Linux e documenta as limitações dos dois núcleos. [Validação e pendências](ESTADO-DO-PROJETO.md#como-validar-a-parte-3-fase-2)
- Vincula o README aos artefatos do Actions e documenta a criação da primeira tag de distribuição. [Publicação](GITHUB-ACTIONS.md#conferir-o-primeiro-push)

## Downloads e APK universal

- Destaca os instaladores da última versão no início do README. O Gradle e o GitHub Actions geram um APK universal por build, com ARM64, ARMv7 e x86-64. [Instaladores](INSTALADORES.md)

## Parte 3 · Fase 1 · Infraestrutura de DS e N64

- Adiciona os módulos experimentais `nds` e `n64`. O desktop inspeciona ROMs soltas ou em ZIP e aceita pastas independentes de firmware. O carregador valida o cabeçalho do DS e normaliza as três ordens de bytes do N64.
- Build Maven com 41 testes aprovados. A janela de inspeção foi testada no Linux com cartuchos sintéticos e os arquivos de firmware do DS fornecidos pelo usuário. [Validação e pendências](ESTADO-DO-PROJETO.md#como-validar-a-parte-3-fase-1)

## Parte 2 · APK de distribuição

- Atualiza o Android para `targetSdk` 37, com SDK 37.2, ícone adaptativo e R8 com regras de preservação do JNI e redução de recursos no release.
- Gera APKs assinados para ARM64, ARMv7 e x86-64, além do universal. O POM define a versão e o cálculo incremental do `versionCode`.
- Exige os quatro Secrets de assinatura em tags `v*`. Pushes comuns sem Secrets e pull requests geram um APK universal identificado como debug. [Assinatura e distribuição](ANDROID.md)

## Parte 1 · Rodapé da BIOS

- Oculta a confirmação de BIOS carregada e seu caminho no rodapé. Os avisos de ausência, invalidez e inicialização direta continuam visíveis. [Mensagens da BIOS](BIOS.md)

## Etapa 8 · Instaladores e Android

- Corrige as falhas da primeira execução no GitHub Actions. O job Android procura o `sdkmanager` dentro do SDK, e o CMake normaliza o caminho do JDK no Windows antes de localizar o JNI.
- Aplicativo Android com `SurfaceView`, `AudioTrack`, seletor de ROMs e ZIPs, controles na tela e entrada do gamepad pelo sistema.
- Gradle, Maven e CMake compartilham os fontes dos três consoles e as pontes nativas. A versão dos três instaladores vem do POM raiz.
- Workflow na raiz gera `.deb`, `.exe` e `.apk` em pushes de `main` e em pull requests. Tags `v*` publicam uma Release com os três arquivos.
- APK com assinatura de distribuição quando os Secrets estão disponíveis e assinatura de debug no fluxo de teste. [Assinatura e publicação](GITHUB-ACTIONS.md)
- Build Linux com 37 testes aprovados e geração do `.deb`. Build Android gerou APKs de debug e release. [Validação e pendências](ESTADO-DO-PROJETO.md#como-validar-a-etapa-8)

## Etapa 7 · Temas por console e contraste dos menus

- Corrige o fundo claro dos submenus que dificultava ler os rótulos. Os menus usam as cores do tema ativo, com contraste nos estados normal, selecionado e desativado.
- Seleção persistente de tema para GBA, GB/GBC e NES, com troca automática ao abrir uma ROM. O tema retrô continua como padrão.
- Editor de cores, importação e exportação de JSON com moldura, fonte, logo da tela inicial e ícone da janela. [Como personalizar o tema](TEMAS.md)
- Build Linux x86-64 com 37 testes aprovados. A janela em Xvfb confirmou a troca entre os três consoles, edição de cores, importação, exportação e restauração da seleção após reabrir. [Como validar](ESTADO-DO-PROJETO.md#como-validar-a-etapa-7)

## Etapa 6 · Recursos de desktop

- Cinco slots de estado por ROM, com miniatura e data, mais um slot de estado automático opcional. A biblioteca registra jogos recentes, favoritos e tempo jogado, com busca por nome ou console.
- Lista editável de códigos por jogo, com Game Genie no NES e GameShark e CodeBreaker no GBA e GB/GBC.
- Captura PNG, vídeo AVI com quadros MJPEG e áudio WAV PCM. O menu **Tela** oferece escala inteira, proporção, filtros e paletas de apresentação para GB/GBC.
- Preferências persistentes para vídeo, áudio, velocidade, estado automático, pausa por foco e idioma português ou inglês. As gravações da biblioteca e das preferências preservam alterações feitas em outras instâncias.
- Build Linux x86-64 com 34 testes aprovados. A janela do NES foi exercitada em Xvfb e os arquivos de gravação foram decodificados no Linux. Alguns diagnósticos continuam em português. [Validação e itens pendentes](ESTADO-DO-PROJETO.md#como-validar-a-etapa-6)

## Etapa 5 · Multiplayer online experimental

- Salas para dois jogadores por IP e porta, com atraso configurável e verificação da versão, SHA-256 das ROMs e estado inicial.
- Sincronização das entradas no NES e replicação do cabo link entre as duas instâncias do mGBA em cada computador. Sessões de GBA e GB/GBC usam boot direto e relógio fixo.
- Verificação de estado a cada 60 quadros e interrupção com mensagem quando a emulação diverge.
- Testes TCP no loopback para NES, GBA e GB/GBC, incluindo divergência induzida e cancelamento da sala. [Netplay e limitações](MULTIPLAYER.md)

## Etapa 4 · Multiplayer local e áudio no avanço rápido

- Avanço rápido inicia com áudio acelerado. A troca entre velocidades audíveis mantém a linha Java Sound aberta e descarta o PCM pendente da velocidade anterior. **Mudo** continua disponível no menu.
- As duas portas do NES recebem entradas independentes. O menu **Emulação → Multiplayer local** associa controles aos jogadores e preserva os perfis de teclado.
- Dois cartuchos do mesmo console podem jogar em tela dividida no GBA e GB/GBC. O cabo usa a sincronização serial do mGBA e o reset reinicia as duas instâncias.
- Build Linux x86-64 com 24 testes aprovados. Cartuchos sintéticos trocaram dados seriais nos dois tipos de núcleo mGBA. Atribuição de controle e tela dividida foram exercitadas em Xvfb. PCM em todas as velocidades foi capturado por ALSA virtual. [Estado do projeto](ESTADO-DO-PROJETO.md)

## Etapa 3 · Controles e atalhos

- SDL3 com banco de mapeamentos, conexão e desconexão durante a sessão, leitura de controles genéricos e vibração para dispositivos compatíveis.
- Perfis por console, jogador e dispositivo, ajuste de zona morta e de gatilhos, turbo, remapeamento e teste visual. A configuração do jogador 1 é aplicada à partida atual.
- Atalhos configuráveis para avanço, rebobinagem, pausa, menu, tela cheia, captura em PNG e um estado rápido em memória.
- Diagnóstico do CMake para ausência de cabeçalhos JNI no Java selecionado pelo Maven. A compilação exige um JDK completo.
- Verificação no Linux com controle virtual SDL, cartucho sintético de GB/GBC com sinal de vibração e teste da janela via Xvfb. Controles físicos e Windows seguem pendentes. [Estado do projeto](ESTADO-DO-PROJETO.md)

## Etapa 2 · Velocidade e rebobinagem

- Avanço rápido em 2×, 4×, 8× ou sem limite, com atalho de teclado e gamepad nos modos segurar e alternar. A câmera lenta roda a 0,5×.
- Opções de áudio mudo ou acelerado durante o avanço rápido. O modo sem limite adapta a conversão do PCM à velocidade medida.
- Rebobinagem de GBA, GB/GBC e NES com estados em memória, restauração do quadro e continuação do jogo a partir do ponto escolhido. O limite do histórico é ajustável entre 16 e 128 MiB, com 64 MiB por padrão e opção de desligar.
- Build Linux x86-64 com 14 testes aprovados, medição da cadência nos três núcleos e captura do áudio de GBA em ALSA virtual. Validação da janela com foco, controles físicos, audição em hardware e Windows seguem pendentes. [Estado do projeto](ESTADO-DO-PROJETO.md)

## Etapa 1 · Áudio e execução de NES

- Áudio de GBA e GB/GBC via mGBA, com controle dos quatro canais PSG e Direct Sound A/B no GBA e dos quatro canais no GB/GBC.
- CPU, PPU e APU de NES via binjnes, com controle dos dois pulsos, triângulo, ruído e DMC. O build busca apenas fontes do núcleo e licença na revisão fixada.
- Buffer circular PCM16, saída Java Sound em thread dedicada, ajustes graduais de ganho e sincronização pela cadência de quadros. O menu **Áudio** oferece volume, mudo, canais e 44.100 ou 48.000 Hz.
- Compilação Linux x86-64, sete testes automatizados e teste da janela com saída ALSA virtual. Audição em hardware, Windows e compatibilidade ampla de NES continuam pendentes. [Estado do projeto](ESTADO-DO-PROJETO.md)

## Histórico anterior à etapa 1

O levantamento original comparou `737ceb9` com a árvore de trabalho disponível na época. A ordem das mudanças dessa comparação não pode ser reconstruída pelo Git.

- **9 de dezembro de 2026 · `9bcd30c` · Initial commit.** Adiciona `.gitattributes`.
- **9 de dezembro de 2026 · `737ceb9` · feat: corrige BIOS, visual retrô, suporte a .zip e instaladores.** Introduz os cinco módulos, a interface, os carregadores, a configuração de empacotamento, o README, a licença e as capturas de tela. O título e o corpo do commit incluem itens que o conteúdo versionado não comprova. As diferenças estão descritas abaixo.
- **9 de dezembro de 2026 · `0e3199b` · docs: documenta arquitetura, BIOS, instaladores e histórico do projeto.** Registra o levantamento anterior à etapa de áudio.

## BIOS e boot ROM

- **Em `737ceb9`.** `BiosSettings` grava caminhos separados, e `BootRom` valida binários e ZIPs de firmware. A interface informa o resultado no rodapé. As classes GBA e GBC armazenam a BIOS e fornecem um framebuffer provisório.
- **Na árvore de trabalho.** A ponte do mGBA recebe os bytes da BIOS, executa o reset e oferece inicialização direta quando o firmware está ausente ou inválido. A janela distingue BIOS ausente, tamanho incorreto, ZIP inválido e conteúdo rejeitado.

## Tela preta e execução

- **Em `737ceb9`.** As classes de console retornam `BlankVideo`. O código do commit abre os cartuchos, mas a alegação de correção da tela preta na mensagem do commit não corresponde a um loop de CPU e vídeo nessa revisão.
- **Antes da etapa 1.** `MgbaConsole` e `mgba_bridge.c` ligaram GBA e GB/GBC ao loop de quadros. A janela passou a desenhar a imagem e medir FPS. O NES ainda entregava um framebuffer preto provisório, com taxa de quadros zero.

## Visual retrô e controles

- **Em `737ceb9`.** O projeto inclui tema, fonte Pixelify Sans, logo, molduras, menu de vídeo, ícones PNG e ICO e capturas de tela.
- **Na árvore de trabalho.** O nome do cartucho tem área própria no rodapé. O código de teclado e gamepad inclui mapeamento, configuração persistente, detecção por GLFW e diálogo de testes.

## ROMs em ZIP

- **Em `737ceb9`.** `RomLoader` e a janela listam entradas compatíveis, oferecem seleção quando há várias e leem a entrada escolhida em memória, com limite de 64 MiB. `RomImage` identifica o arquivo externo e a entrada. `SaveStorage` calcula nomes de arquivos.
- **Antes da etapa 1.** Os núcleos GBA/GB/GBC já consumiam os mesmos bytes de uma ROM solta ou em ZIP. Os estados persistentes e o histórico ganharam integração com a janela na etapa 6.

## Instaladores

- **Em `737ceb9`.** O POM e os arquivos de argumentos incluem o perfil `installer` para `.deb` e `.exe`, com ícones e runtime Java.
- **Na árvore de trabalho.** O build inclui a biblioteca nativa do mGBA. O `.deb` foi gerado e o lançador extraído testado no Linux. O `.exe` permanece a confirmar. Consulte [Estado do projeto](ESTADO-DO-PROJETO.md).

## Preparação para o GitHub

- **Em `737ceb9`.** A revisão inclui README, licença MIT e imagens em `docs/`. Inclui também quatro arquivos em `BIOS/` e 57 entradas em diretórios `target/`. A mensagem menciona `.gitignore` e workflow, mas a árvore Git do commit não contém esses arquivos.
- **No levantamento inicial.** O `.gitignore` e o `release.yml` de referência ficavam na pasta pai da raiz Maven. Um repositório separado em `TouEmu/` continha um commit inicial próprio (`8d8a5ca`) com `.gitattributes`. A etapa 8 adicionou o arquivo de exclusões e o workflow na própria raiz Maven. [GitHub Actions](GITHUB-ACTIONS.md)
