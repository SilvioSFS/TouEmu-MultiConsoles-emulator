# Desempenho do TouEmu (linha de base dos 7 consoles, perfis e otimizações)

Este documento registra o método de medição, a linha de base oficial dos **7 consoles** (Marco 1),
perfis com JFR (Java Flight Recorder), otimizações aplicadas gargalo por gargalo, ganhos medidos,
opções de modo desempenho, limites no Android e fontes técnicas consultadas.

> **Regra de licença:** todas as otimizações foram escritas do zero em Java para o TouEmu (MIT),
> usando apenas especificações públicas e técnicas arquiteturais descritas publicamente. Nenhum
> código foi copiado ou traduzido de projetos terceiros.

## 0. Linha de base oficial — Marco 1 (todos os 7 consoles)

Medida em **21 de dezembro de 2026** com o benchmark CLI atualizado (`TouEmu --benchmark`), que registra FPS médio, 1% mais lento, tempo por componente (CPU, vídeo, áudio), underruns de áudio simulados em 1×, latência de entrada, heap/GC, checksum visual e hash da CPU.

- **Hardware e ambiente medidos:**
  - **CPU:** `Intel(R) Core(TM) i3-8100 CPU @ 3.60GHz` (4 núcleos / 4 threads)
  - **GPU:** `AMD/ATI Polaris 20 XL [Radeon RX 580 2048SP]` (rev ef)
  - **RAM:** `15,6 GiB`
  - **Sistema:** `Linux Mint 22.3 (Zena)` · kernel `7.0.0-44-generic` (`amd64`)
  - **Java:** `OpenJDK 27.0.1.0.3` (`OpenJDK 64-Bit Server VM`, `-Xmx2g`)

### Tabela de linha de base (7 consoles + jogos da pasta `Jogos Testes`)

> ROMs públicas de referência foram usadas para NES, GBC e GBA; os 5 jogos comerciais da pasta local `Jogos Testes` (fora do Git) foram medidos para DS, N64, GameCube e 3DS.

| Console | ROM medida (externa ao Git) | Quadros (aq.+med.) | FPS médio (% nativo) | 1% mais lento (p99 / máx) | CPU / Vídeo / Áudio (`ms/q`) | Underruns 1× | Latência entrada (proc / 1×) | Heap pico / GC | Hash CPU |
| --- | --- | --- | ---: | ---: | --- | ---: | ---: | --- | --- |
| **NES** | `nestest.nes` (pública) | 120+1200 | **604,69** (1006,2%) | **161,43** (5,14 / 7,99 ms) | 1,60* / 0,03 / 0,00 | **0** | 1,64 / 18,28 ms | 4,0 MiB / 0 GC | n/a |
| **GB/GBC** | `cgb-acid2.gbc` (pública) | 120+1200 | **2.837,80** (4751,3%) | **319,85** (2,30 / 4,44 ms) | 0,32* / 0,01 / 0,01 | **0** | 0,34 / 17,08 ms | 3,1 MiB / 0 GC | n/a |
| **GBA** | `arm.gba` (pública) | 120+1200 | **3.202,87** (5362,5%) | **369,41** (1,24 / 6,97 ms) | 0,29* / 0,01 / 0,00 | **0** | 0,30 / 17,05 ms | 3,4 MiB / 0 GC | n/a |
| **NDS** | *New Super Mario Bros.* | 120+600 | **123,56** (206,5%) | **23,14** (34,41 / 59,00 ms) | 5,44 (67,4%) / 2,33 (28,9%) / 0,30 (3,7%) | **57** | 8,07 / 24,79 ms | 86,3 MiB / 0 GC | `0x9565f9013f0bac49` |
| **NDS** | *Metroid Prime Hunters* | 120+600 | **142,40** (238,0%) | **33,60** (22,68 / 34,90 ms) | 6,28 (89,8%) / 0,55 (7,9%) / 0,16 (2,3%) | **60** | 7,00 / 23,72 ms | 150,2 MiB / 0 GC | `0x0ff096d05b77b6bf` |
| **N64** | *Zelda: Ocarina of Time* | 120+600 | **83,01** (138,5%) | **16,43** (34,38 / 75,94 ms) | 11,70 (97,4%) / 0,28 (2,4%) / 0,03 (0,2%) | **205** | 12,03 / 28,71 ms | 76,9 MiB / 0 GC | `0x705fb7a669d77a8d` |
| **GameCube** | *Luigi's Mansion* | 60+240 | **11,86** (19,8%) | **5,25** (180,24 / 197,97 ms) | 8,16 (9,7%) / **76,10 (90,3%)** / 0,03 (0,0%) | **179** | 84,29 / 100,97 ms | 90,6 MiB / 0 GC | `0xec852a1cef62dd00` |
| **3DS** | *Pokémon X* | 30+180 | **30,97** (51,6%) | **6,78** (110,39 / 147,58 ms) | 3,59 (11,1%) / **28,58 (88,7%)** / 0,07 (0,2%) | **93** | 32,25 / 48,92 ms | 149,9 MiB / **4 GC (22 ms)** | `0x022fd9e61d615202` |

\* Nos núcleos nativos em C (`binjnes` e `mGBA`), o passo interno executa CPU + PPU + APU juntos dentro da chamada JNI, sendo reportado sob CPU; Vídeo e Áudio medem a cópia ARGB e drenagem PCM na camada Java.

### Diagnóstico de gargalos e janela de melhoria (base para os Marcos 2–5)

1. **Consoles já prontos (NES, GB/GBC, GBA) — janela de melhoria identificada:**
   - **Desempenho:** já operam de **10× a 53×** acima da cadência nativa (superando com folga a meta de 60 FPS e avanço rápido ≥ 4×), com **0 underruns** e **0 coletas de GC**.
   - **Precisão e apresentação:** a suíte do Marco 1 identificou janelas reais: (a) envio do quadro via OpenGL + sincronização precisa por áudio no Marco 2 para reduzir jitter/latência na interface Swing; (b) casos de borda no `mGBA 0.10.5` em `Mooneye` (`unused_hwio-GS`, `rapid_toggle`) e `jsmolka/gba-tests` (`arm` #235, `thumb` #230, `save` #6, `unsafe` #2); (c) cobertura de mapeadores adicionais no `binjnes`.
2. **Nintendo DS:** média acima de 120 FPS, mas **1% mais lento cai para 23–33 FPS** devido a picos de CPU (`67–90%`) e 2D/3D por software, gerando 57–60 underruns em 1× → alvo para pipeline assíncrono/triple buffer (Marco 2), cache de blocos/JIT ARM9 (Marco 3) e 3D OpenGL (Marco 4).
3. **Nintendo 64:** média de 83 FPS em *Ocarina of Time*, mas **1% mais lento cai para 16,43 FPS** (máx `75,94 ms`, 205 underruns) com **97,4% em CPU/RSP/RDP** + **2 bugs reais de precisão em `SRA`/`SRAV`** (`Dillonb` 24/26) e 3 falhas em `PeterLemon` (`CPUADD`/`CPUMULT`/`CP1ADD`) → corrigir precisão + JIT R4300i (Marco 3) + RDP em OpenGL (Marco 4).
4. **Nintendo GameCube:** **90,3% do tempo (`76,10 ms/q`) está em `FlipperGpu` por software** (enquanto a CPU Gekko consome apenas `8,16 ms/q`), além de leve subprodução de amostras AI (`1590,0` vs `1601,6` por divisão inteira nas 15 fatias) → prioridade absoluta em shaders TEV/OpenGL (Marco 4), otimização de laço/bufferização (Marco 2), JIT Gekko (Marco 3) e áudio AI/DSP HLE com taxa dinâmica (Marco 5).
5. **Nintendo 3DS:** **88,7% do tempo (`28,58 ms/q`) está em `Pica200Gpu` por software** (CPU ARM11 em `3,59 ms/q`), com **4 coletas de GC (`22 ms`)** causadas por alocações temporárias (`new byte[size]`) em `RequestDma`/`SetTextureCopy` → zerar alocações (Marco 2), mover PICA200 para shaders GLSL/OpenGL + ETC1 (Marco 4) e ampliar HLE de DSP/serviços (Marco 5).

## 0.1. Resultados medidos — Marco 2 (Arquitetura de desempenho comum)

Medidos no mesmo ambiente (`Intel Core i3-8100`, `RX 580`, `15,6 GiB RAM`, `OpenJDK 27.0.1.0.3`, flags `-XX:+UseG1GC -XX:MaxGCPauseMillis=10 -XX:+TieredCompilation`), comprovando **checksums visuais e hashes de CPU 100% idênticos** ao Marco 1:

| Jogo real (externo ao Git) | Marco 1 → Marco 2 (FPS médio) | 1% mais lento / p99 | CPU (`ms/q`) | Heap pico / GC | Regressão CPU/Vídeo |
| --- | --- | --- | --- | --- | --- |
| **3DS** — *Pokémon X* | `30,97` → **`37,54 FPS` (+21,2%)** | `6,78` → **`7,76 FPS`** (`p99` `110,4` → **`66,5 ms`**) | `3,59` → **`2,24 ms/q` (-37,6%)** | `149,9 MiB / 4 GC` → **`94,6 MiB / 1 GC`** | Idêntico (`0x2698bc5d` / `0x022fd9e61d615202`) |
| **GameCube** — *Luigi's Mansion* | `11,86` → **`11,84 FPS`** (`FlipperGpu` segue 91,1%) | `5,25` → `4,09 FPS` (com JFR ativo) | `8,16` → **`7,48 ms/q` (-8,3%)** | `90,6` → **`75,8 MiB`** | Idêntico (`0x10d4bda5` / `0xec852a1cef62dd00`) |
| **DS** — *Metroid Prime Hunters* | `142,40` → **`163,52 FPS` (+14,8%)** | `33,60` → **`38,49 FPS`** (`p99` `22,7` → **`21,3 ms`**) | `6,28` → **`5,53 ms/q` (-11,9%)** | `150,2` → **`150,1 MiB / 0 GC`** | Idêntico (`0xdfde969d` / `0x0ff096d05b77b6bf`) |

### Avaliações empíricas do Marco 2 (JFR, `MemorySegment`, AppCDS e OpenGL)

- **JFR (zero alocações no laço principal):** gravações `-XX:StartFlightRecording=settings=profile` comprovaram **0%** de alocações no laço principal de `Arm11Cpu`, `Pica200Gpu` (após substituir `new byte[size]` por `dmaScratch` reutilizável e trocar `HashMap<Integer, byte[]>` por tabela de páginas primitiva de 2 níveis em `N3dsMemory`), `GekkoCpu`, `FlipperGpu`, `EventScheduler` e `EmulationLoop` (`FrameTripleBuffer` + thread de pacing sem alocação de lambdas/`ScheduledFuture`). O último alocador de carga (`N3dsKernelHle.handleFsFileIpc`, 63,9% no boot de *Pokémon X*) também passou a usar `romFsScratch` fixo de 64 KiB.
- **Avaliação de `java.lang.foreign.MemorySegment` vs `byte[] + VarHandle`:** microbenchmark em 100 milhões de leituras `int` big-endian sobre 24 MiB (`OpenJDK 27`):
  - `byte[] + VarHandle`: **`120,9 ms` (`827,3 Mops/s`)**
  - `MemorySegment` (`Arena.ofConfined`, `JAVA_INT_UNALIGNED`): **`887,3 ms` (`112,7 Mops/s`)** — **7,3× mais lento** (além de exigir JDK 22+, incompatível com `--release 17` e Android). **Decisão:** manter `byte[] + VarHandle` e tabelas de páginas primitivas.
- **Avaliação de AppCDS (`-XX:ArchiveClassesAtExit` / `-XX:SharedArchiveFile`):** média de 5 execuções de inicialização (`--help`, `OpenJDK 27`):
  - Sem AppCDS: `min 47,5 ms` · **`média 51,4 ms`**
  - Com AppCDS: `min 50,3 ms` · **`média 54,6 ms`** (`+3,2 ms` / `-6,2%`). **Decisão:** não ativado nos launchers, pois o CDS padrão do JDK já cobre as classes da plataforma e o arquivo extra piorou a inicialização.
- **Flags de JVM por plataforma nos launchers (`jpackage` em [ui/pom.xml](../ui/pom.xml)):** `-XX:+UseG1GC`, `-XX:MaxGCPauseMillis=10`, `-XX:+TieredCompilation` em ambas as plataformas, somadas a `-Dsun.java2d.opengl=true` no Linux (`jpackage-linux`) e `-Dsun.java2d.d3d=true` no Windows (`jpackage-windows`).
- **Nota honesta sobre OpenGL:** o pipeline OpenGL do Java2D (`-Dsun.java2d.opengl=true`) foi ativado por padrão no Linux (e Direct3D no Windows) para acelerar a apresentação dos quadros sem redesenho por software no compositor. O cache offline do Maven ainda contém apenas `lwjgl`, `lwjgl-glfw` e `lwjgl-sdl` (sem `lwjgl-opengl`); um backend OpenGL 3.3+ dedicado com texturas e shaders GLSL (essencial para tirar os **91,1%** de `FlipperGpu` e **91,5%** de `Pica200Gpu` da CPU) fica planejado para o **Marco 4**, mediante aprovação para adicionar `lwjgl-opengl`.

## 0.2. Resultados medidos — Marco 3 (CPUs: interpretador em blocos + recompilador dinâmico JVM)

Medidos em **21 de dezembro de 2026** no mesmo ambiente (`Intel Core i3-8100`, `RX 580`, `15,6 GiB RAM`, `Linux Mint 22.3`, `OpenJDK 27.0.1.0.3`, flags `-Xmx2g -XX:+UseG1GC -XX:MaxGCPauseMillis=10 -XX:+TieredCompilation`), isolados e com exatamente os mesmos parâmetros de aquecimento e medição dos Marcos 1 e 2:

| Jogo real (externo ao Git) | Quadros | Marco 1 → Marco 3 (FPS médio) | 1% mais lento (`p99` / `máx`) | CPU (`ms/q`) | Vídeo / Áudio (`ms/q`) | Heap pico / GC | Precisão (Checksum / CPU) |
| --- | --- | --- | --- | ---: | --- | --- | --- |
| **GameCube** · *Luigi's Mansion* | 60+240 | `11,86` → **`12,83 FPS` (+8,2%)** | `5,25` → **`5,67 FPS`** (`158,5` / `191,9 ms`) | `8,16` → **`5,36 ms/q` (-34,3% / 1,52×)** | **72,55 (93,1%)** / 0,03 | `77,0 MiB` / 4 GC (5 ms) | Vídeo `0x10d4bda5` idêntico; CPU `0xdde4b90bac0d7dfc` |
| **DS** · *New Super Mario Bros.* | 120+600 | `123,56` → **`131,04 FPS` (+6,1%)** | `23,14` → **`28,67 FPS` (+23,9%!)** (`32,1` / `39,6 ms`) | `5,44` → **`5,25 ms/q`** | 2,10 / 0,26 | `89,7 MiB` / **0 GC (0 ms)** | `0x318be268` / `0x9565f9013f0bac49` (**idêntico**) |
| **DS** · *Metroid Prime Hunters* | 120+600 | `142,40` → **`158,37 FPS` (+11,2%)** | `33,60` → **`37,32 FPS` (+11,1%)** (`22,3` / `37,0 ms`) | `6,28` → **`5,75 ms/q`** | 0,40 / 0,14 | `153,7 MiB` / **0 GC (0 ms)** | `0xdfde969d` / `0x0ff096d05b77b6bf` (**idêntico**) |
| **N64** · *Zelda: Ocarina of Time* | 120+600 | `83,01` → **`82,74 FPS`** (blocos 4–5 > 63 FPS) | `16,43` → **`18,98 FPS` (+15,5%!)** (`36,7` / `73,1 ms`) | `11,70` → `11,78 ms/q` | 0,26 / 0,02 | `76,9 MiB` / **0 GC (0 ms)** | `0xa8866b4c` / `0x705fb7a669d77a8d` (**idêntico**) |
| **3DS** · *Pokémon X* | 30+180 | `30,97` → **`36,79 FPS` (+18,8%)** | `6,78` → **`10,10 FPS` (+49,0%!)** (`57,5` / `99,1 ms`) | `3,59` → **`2,32 ms/q` (-35,4%)** | **24,80 (91,3%)** / 0,03 | `95,1 MiB` / **0 GC (0 ms)** | `0x2698bc5d` / `0x022fd9e61d615202` (**idêntico**) |

### Achados empíricos A/B do Marco 3 (JIT JVM, profiling quente e Android)

- **Teste A/B em *Luigi's Mansion* (`GekkoCpu`):** com o JIT desligado (`-Dtouemu.jit=false`, apenas blocos em cache Tier 1), a CPU Gekko marcou `8,53 ms/q` (`11,38 FPS`, `1% low 3,62 FPS`); com `GekkoJit` ativo (Tier 2 bytecode JVM), caiu para **`5,36 ms/q` (-37,2% no tempo de CPU, 1,59× mais rápido)**, levando o FPS para `12,83` e o `1% mais lento` para `5,67 FPS`. O único gargalo restante para atingir 30–60 FPS no GameCube é **`FlipperGpu` por software (`72,55 ms/q`, 93,1%)**, alvo direto do **Marco 4**.
- **Profiling quente + cache negativa (`MipsJit` e `ArmJit`):** a primeira versão sem cache negativa re-decodificava instruções FPU/CP0/curtas a cada passagem (`Zelda` caía para `73,44 FPS` e `NSMB` para `126,99 FPS`). Com profiling por contador (`COMPILE_THRESHOLD = 256`), teto de `128` blocos compilados por núcleo e cache negativa (`rejectedPc[]`), **DS, N64 e 3DS passaram a registrar 0 coletas de GC durante toda a medição**, com ganhos consistentes no **1% mais lento**: **+23,9%** em *NSMB* (`28,67 FPS`, `máx 39,55 ms`, underruns de 57 → 32), **+15,5%** em *Zelda OoT* (`18,98 FPS`) e **+49,0%** em *Pokémon X* (`10,10 FPS` vs Marco 1).
- **Por que o FPS médio de *Zelda OoT* ficou estável (~83 FPS) mesmo com `MipsJit`:** ~79% do tempo de quadro no N64 está concentrado em `RspVectors` + `Rdp` por software, enquanto `MipsCpu` responde por ~21% e já possui interpretador monomórfico fortemente inlinado pelo HotSpot C2. O salto grande no N64 virá da migração do RDP para OpenGL no **Marco 4**.
- **Precisão primeiro (comprovada):**
  - `Dillonb/n64-tests`: corrigido o deslocamento aritmético de 64 bits em `SRA`/`SRAV` no `MipsCpu` e no `MipsJit`, subindo de `24/26` para **`26/26 PASS (100%)`** com o JIT ativo.
  - Nintendo DS (*Metroid Prime Hunters* — Modo Aventura): corrigido o disparo de DMA em `DsMemory` apenas na borda de subida `0 → 1` de Enable (bit 31), eliminando o DMA espúrio disparado pelo `MI_StopDma` da NitroSDK que sobrescrevia o cabeçalho do heap e corrompia `ITCM[0]` (`ARM9: instrução ffffffd7 em 04000668`), validado em **1.500 quadros** sem erro.
  - Testes diferenciais (`Marco3CpuJitTest`): os 4 JITs (`GekkoJit`, `Arm11Jit`, `MipsJit`, `ArmJit`) comprovam equivalência bit a bit contra os interpretadores puros, inclusive sob **código automodificável (SMC)**.
- **Android (ART/Dalvik):** `MethodHandles.Lookup.defineHiddenClass` com `.class` JVM não é suportado pelo runtime ART/Dalvik; `JvmBytecodeEmitter.isJitSupported()` detecta Android automaticamente e faz fallback limpo para o interpretador otimizado / blocos em cache Tier 1 (validado com `-Dtouemu.jit=false` em `RunPreviewTest`, 9/9 aprovados).

## 0.3. Resultados medidos — Marco 4 (Vídeo por GPU OpenGL 3.3 Core + cache 2D do DS)

Medidos em **22 de dezembro de 2026** no mesmo hardware (`Intel Core i3-8100`, **`AMD Radeon RX 580 2048SP` / Mesa 25.2.8 OpenGL 4.6 Core**, `15,6 GiB RAM`, `Linux Mint 22.3`, `OpenJDK 27.0.1.0.3`), isolados (sem processos concorrentes) e com os mesmos parâmetros de aquecimento e medição dos Marcos 1–3:

| Jogo real (externo ao Git) | Modo | Marco 3 (Software) | Marco 4 (Medido) | Ganho FPS | Vídeo (`ms/q`) | 1% mais lento (`p99` / `máx`) | Heap pico / GC | Precisão / Cache |
| --- | --- | ---: | ---: | ---: | ---: | --- | --- | --- |
| **GameCube** · *Luigi's Mansion* (`60+240`) | OpenGL 3.3+ Flipper TEV | `12,83 FPS` | **`93,35 FPS` (155,7%)** | **+627% (7,28×)** | `72,55` → **`5,19 ms/q` (14,0×)** | `5,67` → **`28,96 FPS`** (`24,4` / `42,1 ms`) | `84,6 MiB` / 1 GC (2 ms) | CPU `0xdde4b90bac0d7dfc` idêntico; `cacheHits=1` |
| **3DS** · *Pokémon X* (`30+180`) | OpenGL 3.3+ PICA200 | `36,79 FPS` | **`127,05 FPS` (211,8%)** | **+245% (3,45×)** | `24,80` → **`5,22 ms/q` (4,75×)** | `10,10` → **`29,45 FPS`** (`28,7` / `34,0 ms`) | `102,9 MiB` / **0 GC (0 ms)** | CPU `0x022fd9e61d615202` idêntico; `cacheHits=3` |
| **N64** · *Zelda: Ocarina of Time* (`120+600`) | OpenGL 3.3+ RDP/VI | `82,74 FPS` (SW: `77,00`) | **`85,20 FPS` (142,1%)** | **+3,0%** (**+18,7%** no 1% low) | `0,57 ms/q` (RDP na GPU) | `18,98` → **`22,53 FPS`** (`31,0` / `61,5 ms`) | `95,3 MiB` / 3 GC (6 ms) | CPU `0x705fb7a669d77a8d` idêntico; 99,95% px logo N64; `cacheHits=11` |
| **DS** · *Metroid Prime Hunters* (`120+600`) | OpenGL 3.3+ DS 3D + 2D | `158,37 FPS` | **`192,87 FPS` (322,4%)** | **+21,8%** | **`0,88 ms/q`** | `37,32` → **`38,25 FPS`** (`21,8` / `37,8 ms`) | `184,0 MiB` / **0 GC (0 ms)** | CPU `0x0ff096d05b77b6bf` idêntico |
| **DS** · *New Super Mario Bros.* (`120+600`) | Software + Cache Paleta 2D | `131,04 FPS` | **`132,71 FPS` (221,8%)** | **+1,3%** (**-10,5%** vídeo 2D) | `2,10` → **`1,88 ms/q`** | **`29,10 FPS`** (`32,3` / `39,2 ms`) | `94,8 MiB` / **0 GC (0 ms)** | Vídeo **`0x318be268` bit a bit idêntico!** |
| **DS** · *New Super Mario Bros.* (`120+600`) | OpenGL 3.3+ DS 3D + 2D | `131,04 FPS` | **`128,49 FPS` (214,8%)** | `-1,9%` em 1× (habilita 2×/MSAA) | `2,24 ms/q` | `27,49 FPS` (`32,1` / `51,6 ms`) | `114,8 MiB` / **0 GC (0 ms)** | Vídeo **`0x318be268` bit a bit idêntico!** |

### Análise técnica do Marco 4 e próximos gargalos (Marco 5)

- **GameCube e 3DS romperam a barreira dos 60 FPS:** transferir a rasterização TEV do `FlipperGpu` (`72,55` → `5,19 ms/q`) e do `Pica200Gpu` (`24,80` → `5,22 ms/q`) para a RX 580 via OpenGL 3.3 Core multiplicou o desempenho por **7,28× no GameCube** (`93,35 FPS`) e **3,45× no 3DS** (`127,05 FPS`), com cache binário em disco (`~/.emulador/shader-cache/`) eliminando recompilações nas execuções seguintes (`shaders=0, cacheHits=1..11`).
- **Nintendo 64:** todos os 5 blocos de *Zelda: Ocarina of Time* (incluindo os blocos 4 e 5 mais pesados) operam acima de **61 FPS** (`63,62` e `61,14 FPS`, média `85,20 FPS`), com o `p99` caindo de `48,00 ms` (software) para **`31,01 ms`** (OpenGL). O tempo restante (`11,13 ms/q`, 95,0%) está majoritariamente na execução do microcódigo **RSP** (`RspVectors`) + CPU VR4300.
- **Nintendo DS:** em jogos predominantemente 2D (*NSMB*), o novo cache de paleta 2D (`paletteArgb[1024]`) reduziu o vídeo de `2,10` para `1,88 ms/q` preservando o CRC32 bit a bit (`0x318be268`); em jogos 3D intensivos (*Metroid Prime Hunters*), OpenGL 3D elevou a média para **`192,87 FPS`** com **0 GC**.
- **Áudio (foco do Marco 5):** os underruns simulados em 1× (especialmente no GameCube `175`, onde a divisão inteira das 15 fatias gera `1590,0` vs `1601,6` amostras/q, e nos picos de 1% low de N64/DS) serão tratados no **Marco 5** com HLE de DSP, reamostragem de qualidade e controle dinâmico de taxa.

## 0.4. Resultados medidos — Marco 5 (Áudio: DSP HLE, reamostragem Cubic Hermite e DRC)

Medidos em **22 de dezembro de 2026** no mesmo hardware (`Intel Core i3-8100`, `AMD Radeon RX 580 2048SP` via Mesa EGL DRM 4.6 Core, `15,6 GiB RAM`, `Linux Mint 22.3`, `OpenJDK 27.0.1.0.3`), isolados, com o modelo de relógio real de `Benchmark` alinhado ao `EmulationLoop` + `DynamicRateControl` (±0,5%, colchão ~50 ms):

| Jogo real (externo ao Git) | FPS médio (% nativo) | 1% mais lento (`p99` / `máx`) | Áudio (`ms/q`) | Amostras/q (prod. vs esp.) | Underruns 1× (M1 → M4 → M5) | GC |
| --- | ---: | --- | ---: | --- | --- | --- |
| **GameCube** · *Luigi's Mansion* (`60+240`) | **`95,04 FPS` (158,6%)** | `24,14 FPS` (`35,3` / `41,9 ms`) | `0,05` | **`1601,6` vs `1601,6`** | `179` → `175` → **`0` (-100%)** | 2 (7 ms) |
| **3DS** · *Pokémon X* (`30+180`) | **`132,49 FPS` (220,8%)** | **`30,78 FPS`** (`25,7` / `32,5 ms`) | `0,04` | **`1600,0` vs `1600,0`** | `93` → `3` → **`0` (-100%)** | **0 (0 ms)** |
| **DS** · *Metroid Prime Hunters* (`120+600`) | **`194,14 FPS` (324,5%)** | **`37,60 FPS`** (`21,9` / `36,9 ms`) | `0,15` | **`1604,7` vs `1604,7`** | `60` → `49` → **`0` (-100%)** | **0 (0 ms)** |
| **N64** · *Zelda: Ocarina of Time* (`120+600`) | **`85,78 FPS` (143,1%)** | **`25,05 FPS`** (`31,8` / `53,6 ms`) | `0,02` | **`1601,6` vs `1601,6`** | `205` → `216` → **`1` (-99,5%)** | 4 (15 ms) |
| **DS** · *New Super Mario Bros.* (`120+600`) | **`123,21 FPS` (205,9%)** | `28,48 FPS` (`32,6` / `43,9 ms`) | `0,32` | **`1604,7` vs `1604,7`** | `57` → `35` → **`20` (-43%)** | **0 (0 ms)** |

- **Causa dos underruns residuais (registro honesto):** em *Zelda OoT* (1 underrun isolado em 600 quadros) ocorreu 1 pico único de `53,56 ms` acima do colchão de 50 ms; em *New Super Mario Bros.* (20 underruns), o bloco 5 tem rajadas consecutivas de quadros de 32–43 ms durante transições de carga da abertura. Em *Luigi's Mansion*, *Pokémon X* e *Metroid Prime Hunters* (além de NES, GB/GBC e GBA), a meta de **0 underruns** foi atingida.

## 0.5. Resultados medidos — Marco 6 (Metas por console nos 7 sistemas)

Medidos em **22 de dezembro de 2026** no hardware de referência (`Intel Core i3-8100 3.60 GHz`, `AMD Radeon RX 580 2048SP` via Mesa EGL DRM 4.6 Core na thread dedicada `TouEmu-GL`, `15,6 GiB RAM`, `Linux Mint 22.3`, `OpenJDK 27.0.1.0.3`, `-Xmx2g`, 120 quadros de aquecimento + 600 quadros medidos):

| Console | ROM medida (externa ao Git) | Meta Marco 6 | FPS médio (% nativo) | 1% mais lento (`p99` / `máx`) | CPU / Vídeo / Áudio (`ms/q`) | Underruns 1× | GC | Avaliação honesta Marco 6 |
| --- | --- | --- | ---: | --- | --- | ---: | --- | --- |
| **NES** | `bench_nes.nes` (NROM-128) | 60 FPS estáveis + ≥4× | **`719,79 FPS`** (`1197,7%`, ~12×) | **`453,87 FPS`** (`1,90` / `2,66 ms`) | 1,36* / 0,02 / 0,00 | **0** | 0 | **Meta atingida** (jogável) |
| **GB/GBC** | *Pokémon Crystal* | 60 FPS estáveis + ≥4× | **`2794,15 FPS`** (`4678,2%`, ~46×) | **`1747,54 FPS`** (`0,44` / `1,04 ms`) | 0,34* / 0,00 / 0,00 | **0** | 0 | **Meta atingida** (jogável) |
| **GBA** | *Pokémon FireRed* | 60 FPS estáveis + ≥4× | **`1117,11 FPS`** (`1870,3%`, ~18×) | **`192,27 FPS`** (`1,63` / `20,87 ms`) | 0,87* / 0,01 / 0,00 | **0** | 0 | **Meta atingida** (jogável) |
| **DS** | *New Super Mario Bros.* | 60 FPS (2D e 3D leves) | **`127,26 FPS`** (`212,7%`) | `28,20 FPS` (`31,72` / `47,31 ms`) | 5,26 / 2,29 / 0,29 | 21 | 0 | **Média > 60 FPS; 1% low < 80%** (gargalo: picos ARM9/2D no Bloco 5) |
| **DS** | *Metroid Prime Hunters* | 60 FPS (2D e 3D leves) | **`181,42 FPS`** (`303,2%`) | `28,12 FPS` (`25,59` / `55,04 ms`) | 4,36 / 0,97 / 0,15 | 20 | 0 | **Média > 60 FPS; 1% low < 80%** (save Flash 256 KiB corrigido; picos CPU ARM9) |
| **N64** | *Zelda: Ocarina of Time* | Vel. total em jogos de 30 FPS | **`73,51 FPS`** (`122,6%`) | `18,68 FPS` (`47,76` / `62,17 ms`) | **13,03 (95,9%)** / 0,53 / 0,02 | 113 | 1 (3 ms) | **Média > 100%; 1% low < 80%** (gargalo medido: interpretador RSP/VR4300 nos Blocos 4–5) |
| **GameCube** | *Luigi's Mansion* | 30 FPS estáveis (30 FPS) / máx. (60 FPS) | **`76,58 FPS`** (`127,8%` de 60; `255%` de 30) | `22,66 FPS` (`36,96` / `53,91 ms`) | 5,20 / **7,78 (59,7%)** / 0,05 | 11 | 0 | **Média > 60 FPS na janela principal**; `1% low` próximo a 80% de 30 FPS (`24 FPS`) e transição pós-`PRESS START!` pendente |
| **3DS** | *Pokémon X* | 30 FPS em jogos comuns | **`151,08 FPS`** (`251,8%` de 60; `503%` de 30) | **`61,05 FPS`** (`13,01` / `21,08 ms`) | 1,21 / 5,37 / 0,02 | **0** | 3 (4 ms) | **Média e 1% low acima da meta (0 underruns)** na janela principal; compatibilidade comercial ainda parcial (alinhamento de cópia VRAM em OpenGL e serviços HLE pendentes) |

- **Critério "jogável" (registro honesto):** **NES, GB/GBC e GBA** cumprem integralmente todos os critérios (FPS ≥ 90% do original, 1% mais lento > 80%, 0 underruns, avanço rápido de 12× a 46×). **DS, N64, GameCube e 3DS** já superam com folga a meta de **FPS médio** (73 a 181 FPS), mas **DS e N64** ainda têm picos pontuais de CPU/RSP que reduzem o `1% mais lento` abaixo de 80% em cenas de carga pesada, enquanto **GameCube e 3DS** (agora executando diretamente na janela principal do TouEmu com áudio, controles e OpenGL 3.3+) ainda têm pendências de compatibilidade comercial (transição após `PRESS START!` em *Luigi's Mansion* e alinhamento de superfície VRAM/serviços HLE em *Pokémon X*).

## 1. Benchmark sem interface (`--benchmark`)

O executável desktop aceita o modo sem interface em [Benchmark.java](../ui/src/main/java/org/example/touemu/ui/Benchmark.java):

```bash
java -jar ui/target/ui-0.1.0-jar-with-dependencies.jar \
  --benchmark --warmup 120 --frames 1200 --bios-dir BIOS /caminho/para/ROM_ou_ZIP
```

O comando executa os quadros de aquecimento e os quadros medidos em blocos de 120, imprimindo:

- cadência nativa do console (Hz);
- FPS por bloco e FPS médio;
- **tempo por componente** (`CPU`, `Vídeo` e `Áudio`, em ms/quadro e % do tempo total);
- tempo de CPU do processo e uso de memória heap (antes/depois);
- **checksum CRC32 dos quadros amostrados** e **hash do estado da CPU** (ARM9+ARM7 no DS; VR4300 no
  N64), para comprovar que as otimizações não alteraram a precisão.

Nenhuma ROM, BIOS ou save é incluído no repositório.

## 2. Linha de base e perfil JFR

### 2.1 Linha de base histórica em ROMs comerciais (Core i3-8100, Linux Mint, 17/12/2026)

Registrada anteriormente em [ESTADO-DO-PROJETO.md](ESTADO-DO-PROJETO.md#benchmark-de-linha-de-comando--parcial)
(120 quadros de aquecimento, 1.200 medidos, ROMs externas do usuário):

| Console e ROM | Média (1.200 quadros) | Blocos finais | Estado após esta rodada |
| --- | ---: | ---: | --- |
| DS — New Super Mario Bros. (USA) | 70,48 FPS | 43 FPS | **não verificado** (aguarda reteste com a ROM do usuário) |
| N64 — Zelda: Ocarina of Time (USA, Rev 2), 320 × 240 | 50,31 FPS | 42 FPS | **não verificado** (aguarda reteste com a ROM do usuário) |

### 2.2 Linha de base controlada com JFR nesta rodada (19/12/2026)

Ambiente: Linux x86-64, OpenJDK `27.0.1.0.3`, JFR `settings=profile`, 60 quadros de aquecimento +
240 quadros medidos. Foram usadas duas ROMs sintéticas de carga contínua geradas fora do repositório
(sem halt ocioso):

- **`ds_stress.nds`**: ARM9 e ARM7 ativos em laços de ALU + RAM + scroll de BG0 nos motores 2D A e B
  com VRAM mapeada e áudio habilitado.
- **`n64_stress.z64`**: VR4300 ativo em KSEG0 RDRAM + RSP ativo em laço escalar/vetorial (`LQV`,
  `VADD`, `VMULF`, `SQV`) + RDP (`FillRectangle`) + VI 320 × 240.

| Cenário (linha de base com JFR) | Média FPS | CPU (ms/q) | Vídeo (ms/q) | Áudio (ms/q) | Checksum quadro | Estado CPU |
| --- | ---: | ---: | ---: | ---: | --- | --- |
| `ds_stress.nds` | 22,19 FPS | 44,98 (99,8%) | 0,06 (0,1%) | 0,02 (0,0%) | `0x64b17e76` | `0x2b7e91b6c72668f1` |
| `n64_stress.z64` | 37,91 FPS | 26,33 (99,9%) | 0,02 (0,1%) | 0,01 (0,1%) | `0x012a5084` | `0x20df5af61a16be40` |

**Principais gargalos no JFR de linha de base:**

- **DS:** `ArmCpu.executeArm` (23,49%), `NdsConsole.runFrame` (15,33%), `ArmCpu.step` (13,61%),
  `DsMemory.fetch` (10,99%), `DsMemory.local` (8,90%), `ArmCpu.register` (5,68%),
  `DsMemory.advance` (4,94%), `ArmCpu.alu` (4,26%) e `DsMemory.put` (4,04%).
- **N64:** `Rsp.step` (20,30%), `RspVectors.transfer` (15,74%), `MipsCpu.dispatch` (14,97%),
  `RspVectors.execute` (14,21%), `N64Memory.write` (12,06%), `RspVectors.products` (7,11%),
  `java.nio.Buffer.checkIndex` (4,82%) e `N64Memory.tick` (4,82%).

## 3. Otimizações aplicadas e ganhos medidos (um gargalo por vez)

### Nintendo DS

| Etapa | Gargalo atacado e técnica aplicada | Média FPS | CPU (ms/q) | Ganho vs. base | Checksum / Estado CPU |
| --- | --- | ---: | ---: | ---: | --- |
| Base | Linha de base (JFR) | 22,19 FPS | 44,98 | — | `0x64b17e76` / `0x2b7e91b6c72668f1` |
| Opt 1 | `DsMemory`: `VarHandle` little-endian em `get`/`put`, caminhos rápidos de `fetch`/`read` (Main RAM, ARM7 WRAM, ITCM/DTCM) e flag `keypadIrq0/1`; `ArmCpu`: inline de `register()` e separação de caminhos frios (SWI, CP15, mul64/DSP) de `executeArm` | 32,00 FPS | 31,15 | **+44,2%** | Idênticos (`0x64b17e76` / `0x2b7e91b6c72668f1`) |
| Opt 2 | `NdsConsole`: escalonamento por fatia até o próximo evento (`HBlank`/`VBlank`/timer) sem chamar `advance(1)` a cada ciclo quando não há timers ativos; `ArmCpu`: busca direta de instruções em RAM principal e WRAM do ARM7; `DsVideo`: tabela pré-calculada BGR555→ARGB (`COLOR_LUT` de 32.768 entradas) | 32,70 FPS | 30,49 | **+47,4%** | Idênticos (`0x64b17e76` / `0x2b7e91b6c72668f1`) |
| Final (+JVM +JFR) | Mesmas otimizações com opções de JVM dos launchers (`-XX:+UseG1GC -XX:MaxGCPauseMillis=10 -XX:+TieredCompilation`) e JFR ativo | 34,05 FPS | 29,29 | +53,4% | Idênticos (`0x64b17e76` / `0x2b7e91b6c72668f1`) |
| Opt 3 | `ArmCpu`: tabela pré-decodificada de 4.096 entradas (`ARM_TABLE`) + execução em fatia (`runSlice`); `NdsConsole`: fatiamento ARM9/ARM7 de até 32 ciclos com quebra imediata em IPC/timers/stalls; `DsMemory`: caminho rápido de RAM principal em `write()`; `DsGeometry`: passo incremental de bordas e `1/w` pré-calculado em `triangle()` para 3D | 34,34 FPS | 29,04 | +54,8% | Idênticos (`0x64b17e76` / `0x2b7e91b6c72668f1`) |
| Opt 4 | `DsMemory`: sinaliza `syncEvent` somente quando há miss real de cache (elimina `hasCacheStalls()` que consumia 10,58% no JFR); `ArmCpu`: busca direta `LE_INT`/`LE_SHORT` sem `DsMemory.get`, `LDR`/`STR` 32 bits direto em RAM principal e `aluNoFlags()` separado de `alu()` com flags | **43,91 FPS** | **22,70** | **+97,9% (1,98×)** | Idênticos (`0x64b17e76` / `0x2b7e91b6c72668f1`) |

### Nintendo 64

| Etapa | Gargalo atacado e técnica aplicada | Média FPS | CPU (ms/q) | Ganho vs. base | Checksum / Estado CPU |
| --- | --- | ---: | ---: | ---: | --- |
| Base | Linha de base (JFR) | 37,91 FPS | 26,33 | — | `0x012a5084` / `0x20df5af61a16be40` |
| Opt 1 | `N64Memory`: troca de `ByteBuffer` por `VarHandle` big-endian e flag `doubleResolution` no `Rdp`; `MipsCpu`: cache direto de 1.024 páginas da TLB (invalidado em `TLBWI`/`TLBWR`/ASID) e busca direta em RDRAM KSEG0/1 | 37,61 FPS* | 26,54 | ~0% no stress KSEG0 (*beneficia jogos com TLB como Zelda OoT; sem regressão) | Idênticos (`0x012a5084` / `0x20df5af61a16be40`) |
| Opt 2 | `RspVectors`: `LQV`/`SQV` e transferências pares alinhadas via `VarHandle`, escrita direta em `vd` sem `System.arraycopy` quando não há aliasing, e laços especializados para `mask == 0` e broadcast em `products`/`VADD`/`VSUB`; `Rsp`: `load`/`store` via `VarHandle` | 42,23 FPS | 23,63 | **+11,4%** | Idênticos (`0x012a5084` / `0x20df5af61a16be40`) |
| Opt 3 | `MipsCpu` + `N64Memory` + `Rsp`: escalonamento por fatias até o próximo evento (`VI`, `CP0 Compare`, limite de 64 ciclos quando RSP está ativo), execução em lote `Rsp.run(ticks)` e sincronização exata do RSP no meio da fatia ao tocar registradores SP/DP/MI ou DMEM/IMEM | 45,72 FPS | 21,82 | **+20,6%** | Idênticos (`0x012a5084` / `0x20df5af61a16be40`) |
| Final (+JVM +JFR) | Mesmas otimizações com opções de JVM dos launchers (`-XX:+UseG1GC -XX:MaxGCPauseMillis=10 -XX:+TieredCompilation`) e JFR ativo | 48,39 FPS | 20,63 | +27,6% | Idênticos (`0x012a5084` / `0x20df5af61a16be40`) |
| Opt 4 | `MipsCpu`: caminhos rápidos monomórficos `read32`/`write32` para RDRAM KSEG0/1; `RspVectors`: `LQV`/`SQV` em palavras de 32 bits (`BE_INT`) e separação de caminhos frios (`executeRare`) para inlining do JIT; `N64Memory`: caminho rápido em `advanceVi`; `Rdp`/`RdpTextures`: passo incremental por span em `triangle()`, `BE_INT` em `word()` e deslocamento de bits em vez de divisão em `texel()` | 49,04 FPS | 20,35 | +29,4% | Idênticos (`0x012a5084` / `0x20df5af61a16be40`) |
| Opt 5 | `Rsp.run`: laço principal com `pc`/`nextPc`/`r`/`instructionCache`/`vectors` em variáveis locais para opcodes quentes (vetores, `LQV`/`SQV`, `BEQ`/`BNE`, `NOP`, `ADDI`/`ADDIU`); `RspVectors`: laços sem desvios internos para `VADD`/`VSUB` com `carry == 0` e `VMULF`/`VMACF` sem ramificações; `MipsCpu`: checagem de laço ocioso só após desvio `-1`, checagem CU1 movida para opcodes FPU, caminho `float` puro para FPU single-precision (`format 16`) e fatias RSP de até 128 ciclos | **55,50 FPS** | **17,98** | **+46,4% (1,46×)** | Idênticos (`0x012a5084` / `0x20df5af61a16be40`) |

## 4. Rodada 2 — Avaliação de JIT em bytecode JVM e otimizações guiadas por JFR em jogos reais

### Experimento e descarte honesto do JIT de classes ocultas (`defineHiddenClass`)

Antes de otimizar sobre jogos reais, avaliamos um recompilador dinâmico experimental em bytecode JVM
(`MethodHandles.Lookup.defineHiddenClass`) para ARM/Thumb, VR4300 e RSP. Em ROMs sintéticas com
apenas 4–8 blocos básicos, o protótipo atingiu 143–175 FPS; porém, ao perfilar em **jogos comerciais
reais** (`New Super Mario Bros.` e `Zelda: Ocarina of Time`), o teste A/B provou que o JIT de classes
ocultas **reduzia o desempenho real** (NSMB caiu para 60,57–73,30 FPS e Zelda para 56,45–65,39 FPS):

1. Em jogos reais com milhares de blocos básicos, a carga de verificação/compilação de classes
   ocultas, o despacho megamórfico de interface e a barreira de escrita em RAM/RDRAM custavam mais do
   que economizavam frente ao interpretador já compilado em código nativo x86-64 pelo HotSpot C2.
2. No DS, `ArmCpu.runSlice` era contornado quando timers estavam ativos; no N64, `Rsp.runCounted`
   (usado durante laços ociosos da CPU) caía direto em `Rsp.step()`.

Seguindo a regra de manter apenas otimizações justificadas por medição real, **removemos o protótipo
de JIT de classes ocultas e suas barreiras de escrita**, e atacamos diretamente os gargalos apontados
pelos perfis JFR dos jogos reais:

- **DS (`Arm9Cache`, `ArmCpu`, `DsMemory`, `NdsConsole`, `DsVideo`, `DsGeometry`):**
  - **Correções de hardware DS (que destravaram o vídeo completo em *Metroid Prime Hunters*):**
    - Drenagem completa do DMA repetitivo do slot de cartucho (`drainCardDma` em `DsMemory`, modo 5 no ARM9 / modo 2 no ARM7 com `Repeat=1` e 1 palavra por disparo), disparando a IRQ 19 ao final do bloco de 512 bytes (e também em comandos de 0 bytes com `AUXSPICNT` bit 14 ativo). Sem isso, *Metroid Prime Hunters* travava em tela preta logo após o aviso da ESRB (`cardRemaining = 508` infinito, dando falso 419/1040 FPS ocioso).
    - Mapeamento 2D de sprites bitmap (`DISPCNT` bit 6 = 0, largura 128 px ou 256 px conforme bit 5) em `DsVideo.drawSprites()`, eliminando faixas horizontais na tela inferior durante a cutscene Actimagine.
    - Renderização sincronizada no início do VBlank (linha 192), captura de exibição (`DISPCAPCNT` / `0x04000064`) para VRAM LCDC e troca adiada de buffers 3D (`SWAP_BUFFERS` / `0x50`) em `DsVideo`/`DsGeometry`, corrigindo a alternância de 3D em duas telas (tela de título *Touch to Start* e menu *Select a Game Mode* verificados visualmente).
  - **Otimizações guiadas por JFR:**
    - Cache MRU de 1 entrada (`lastBase`/`lastLineOffset`) com leituras/escritas diretas via `VarHandle` (`read32`/`read16`/`write`) em `Arm9Cache` e busca direta em `ArmCpu.step()`/`runSlice()`.
    - Execução em fatias (`ArmCpu.runSlice`) ativa **também com timers ligados** (até o próximo evento `clocksUntilEvent`), contabilizando stalls de I-cache e D-cache dentro da fatia em vez de quebrar para `step()` a cada miss — reduzindo `NdsConsole.runFrame()` de **10,31% para 1,84%** e `ArmCpu.step()` de **7,87% para 1,44%** no JFR do NSMB.
    - Rasterizador 3D `DsGeometry.triangle()` com cálculo exato do intervalo horizontal `[dxMin, dxMax]` por scanline, passo incremental de `z`/`s`/`t`/`1/w`, hoisting de parâmetros de textura fora do laço e `modulate()` desenrolado sem divisões (`(n + (n >>> 8) + 1) >>> 8`), acelerando os blocos 3D do Metroid em **+40%**.
    - Resolução direta de banco de VRAM por linha de tile em `DsVideo.drawText()`, caminho rápido em `drawSprites()`/`drawAffine()`, saída imediata em páginas VRAM vazias e máscara de prioridades de sprites (`spriteMask`).
- **N64 (`Rsp`, `Rdp`, `N64Video`):**
  - Unificação de `Rsp.runCounted()` com `Rsp.run()` (`runInternal`) e inline dos opcodes escalares
    quentes de microcódigos F3DZEX/áudio (`LW`/`SW`/`LH`/`LHU`/`SH`/`LUI`/`ANDI`/`ORI`/`XORI`/`J`/
    `JAL`/`JR`/`BLEZ`/`BGTZ`/R-type), reduzindo `Rsp.step()` de **12,59% para 0,40%** no Zelda.
  - **Early Z-test** em `Rdp.triangle()` antes da divisão de perspectiva (`1024.0 / cw`), amostragem
    de textura e clamp de sombreamento (100% equivalente bit a bit ao Z-test de `Rdp.pixel()`).
  - Preenchimento rápido de 64 bits (`BE_LONG`) em `Rdp.fill()` para clears 16 bits (Z-buffer e
    color buffer), eliminando os 3,33% de `Rdp.fill()` no Zelda.
  - Desenrolamento RGB em `CombineCycle.apply()` e alpha blending 16 bits com LUT `EXPAND_5` +
    `BE_SHORT`/`BE_INT` em `Rdp.pixel()`.
  - Pré-cálculo das colunas `colSx`/`colSub` por quadro em `N64Video.copyArgbTo()` (sem alocações por
    quadro), eliminando 76.800 divisões inteiras por quadro e cortando o tempo de vídeo no Zelda de
    **0,60 ms/q para 0,25 ms/q** (2,4× mais rápido).

### Medições em jogos reais (Linux x86-64, OpenJDK 27.0.1.0.3, `--warmup 120 --frames 1200 --bios-dir BIOS`, isolados)

*(ROMs e BIOS externos ao repositório, executados da pasta de testes do usuário.)*

| Console e ROM | Linha de base anterior (17/12) | Pós-fix / Rodada 2 final (20/12) | Ganho | Blocos de 120 quadros (final) | Tempo CPU / Vídeo / Áudio |
| --- | ---: | ---: | ---: | --- | --- |
| **DS · New Super Mario Bros. (USA)** | 70,48 FPS (Bloco 10: 43) | **99,49 FPS** (Bloco 10: **58,75**) | **+41,2%** | `151 · 134 · 173 · 170 · 117 · 85 · 88 · 82 · 72 · 59` | 7,79 / 1,95 / 0,30 ms/q |
| **DS · Metroid Prime - Hunters (USA, Rev 1)** | 124,37 FPS* (pós-fix de vídeo) | **176,20 FPS** (3D real nas duas telas) | **+41,7%** | `114 · 422 · 506 · 163 · 174 · 157 · 167 · 166 · 152 · 148` | 5,08 / 0,41 / 0,18 ms/q |
| **N64 · Zelda: Ocarina of Time (USA, Rev 2)** | 50,31 FPS (Bloco 10: 42) | **78,75 FPS** (Bloco 10: **65,50**) | **+56,5% (1,57×)** | `289 · 90 · 87 · 72 · 72 · 69 · 71 · 71 · 66 · 66` | 12,38 / 0,29 / 0,02 ms/q |

*\*Antes da correção do DMA repetitivo de cartucho, Metroid travava em tela preta ociosa (falso 419 FPS). Com o vídeo real restaurado (logos 3D, cutscene Actimagine e menu 3D em duas telas), a linha de base pós-fix era 124,37 FPS e subiu para **176,20 FPS** com todos os blocos 3D entre 148 e 174 FPS.*

- **Precisão verificada:** no Zelda, checksum dos quadros (`0x97b65c00`) e estado final da CPU
  (`0x5cf6b5c1afdd81f7`) permaneceram **100% idênticos bit a bit**, com **todos os 10 blocos acima
  de 65,5 FPS** (acima da cadência nativa de 59,94 Hz). No Metroid, o estado final da CPU
  (`0x404c37136cf247df`) e a saída visual até o quadro 3000 (cutscene FMV, *Touch to Start* e menu
  *Select a Game Mode* em 3D nas duas telas) foram verificados quadro a quadro.

### Gargalos restantes após a Rodada 2

- **DS:** em *Metroid Prime Hunters* (3D), todos os blocos já ficam entre **114 e 506 FPS** (média
  **176,20 FPS**). Em *New Super Mario Bros.*, os blocos 1–9 ficam entre **72 e 173 FPS** (média
  **99,49 FPS**) e o bloco 10 (mais pesado) chegou a **58,75 FPS** (`CPU 7,79 ms/q`, `Vídeo 1,95
  ms/q`). Os maiores custos restantes são `ArmCpu.runSlice`/`executeArm`/`transfer` (~39,5%) e
  `DsVideo` 2D (~17%); paralelizar os motores 2D A/B ou renderizar 2D por faixas fica como próxima
  frente se necessário.
- **N64:** em *Zelda: Ocarina of Time*, todos os 10 blocos do trecho medido já superam 60 FPS
  (65,5–289,1 FPS, média **78,75 FPS**). Os maiores custos restantes ficam em `MipsCpu` (~21%),
  aritmética vetorial 8 pistas em `RspVectors` (~18%) e rasterização RDP em `Rdp.pixel` /
  `RdpTextures` (~16%) — que poderão ser acelerados futuramente com HLE opcional de microcódigos ou
  rasterizador RDP multithread/OpenGL se cenas ainda mais pesadas precisarem de folga adicional.

## 5. Modo desempenho, opções de JVM e Android

- **Apresentação com buffer duplo sem bloqueio ([EmulationLoop.java](../ui/src/main/java/org/example/touemu/ui/EmulationLoop.java), [DisplayPanel.java](../ui/src/main/java/org/example/touemu/ui/DisplayPanel.java)):**
  - A thread de emulação copia o quadro para o buffer inativo de um par `int[2][]` e publica o
    snapshot em `volatile` + `AtomicBoolean`, eliminando o `synchronized` em `present()` que
    bloqueava o Swing EDT e a thread de emulação mutuamente.
  - Em `DisplayPanel`, `showPixels(...)` copia diretamente para a `BufferedImage` e o gradiente
    `RadialGradientPaint` do filtro CRT é armazenado em cache (zero alocações por quadro).
- **Desktop (**Preferências → Desempenho**):**
  - **Modo desempenho:** força resolução interna 3D do N64 para `320 × 240`, desativa filtros
    pesados (usando pixel perfeito sem apagar a preferência original) e ativa pulo de 1 quadro de
    exibição (preservando 100% dos quadros de emulação, áudio e gravação).
  - **Pular quadros (vídeo):** configurável em 0, 1 ou 2 quadros de exibição.
  - **Desativar filtros pesados:** ignora suavização, scanlines, grade de LCD e CRT em `DisplayPanel`.
  - **Mostrar % de emulação e tempo de quadro:** opção no rodapé para alternar entre `60 FPS` e
    `60 FPS · 100% · 12.4 ms`.
- **Launchers (`jpackage` em [ui/pom.xml](../ui/pom.xml)):** adicionadas as flags
  `-XX:+UseG1GC`, `-XX:MaxGCPauseMillis=10` e `-XX:+TieredCompilation` para pausas curtas de GC e
  aquecimento rápido do JIT.
- **Android ([GameSession.java](../android/app/src/main/java/org/example/touemu/android/GameSession.java)):**
  - Perfil mais leve por padrão: o N64 inicia em `320 × 240` (`Resolution.NATIVE`) e os núcleos
    experimentais (DS e N64) aplicam pulo adaptativo de exibição (no máximo 1 quadro de vídeo
    pulado quando a emulação atrasa além do prazo do quadro, mantendo CPU e áudio completos).
  - **Limites no Android (não verificado em aparelho real):** sem Android SDK neste ambiente, o APK
    não foi compilado nem medido em hardware móvel; celulares mais lentos ainda podem ficar abaixo da
    cadência nativa devido à interpretação pura em Java da CPU/RSP/RDP.

## 6. Fontes consultadas

Consulte também [FONTES-E-INSPIRACOES.md](FONTES-E-INSPIRACOES.md).

- **Nintendo DS:** [GBATEK](https://mgba-emu.github.io/gbatek/) (arquitetura ARM9/ARM7, TCM, caches,
  timers, VRAM e motores 2D/3D); técnicas arquiteturais públicas de escalonamento por eventos e
  renderização discutidas na documentação de melonDS, DeSmuME e apresentações técnicas públicas do
  DraStic (Exophase).
- **Nintendo 64:** [n64brew wiki](https://n64brew.dev/wiki/), [manual do NEC VR4300](https://n64dev.org/p/U10504EJ7V0UMJ1.pdf),
  [SGI RSP Programmer's Guide](https://ultra64.ca/files/documentation/silicon-graphics/SGI_Nintendo_64_RSP_Programmers_Guide.pdf)
  e [SGI RDP Command Summary](https://ultra64.ca/files/documentation/silicon-graphics/SGI_RDP_Command_Summary.pdf);
  ideias arquiteturais públicas de cache de TLB, loteamento de eventos CPU/RSP e otimização vetorial
  discutidas em Mupen64Plus, ares, ParaLLEl-RDP e Project64.

## 7. Medições iniciais — Nintendo 3DS (PICA200) e GameCube (Flipper) · Marco 3 (experimental)

Ambiente: Linux x86-64, OpenJDK `27.0.1.0.3`, 30 quadros de aquecimento + 120 quadros medidos em cenas sintéticas leves (triângulo texturizado + cópia/apresentação completa dos framebuffers, sem alocações por quadro nos rasterizadores por software):

| Console e cena sintética | Média FPS | Tempo por quadro | Observação honesta |
| --- | ---: | ---: | --- |
| **3DS (PICA200)** — triângulo texturizado Morton 8×8 + TEV + apresentação 400×240 + 320×240 | **153,50 FPS** | **6,51 ms** | Cena sintética leve (1 triângulo); jogos comerciais 3D reais **não verificados** |
| **GameCube (Flipper)** — Gekko + GX FIFO + TEV + EFB→XFB YUY2 640×480 + apresentação VI | **189,24 FPS** | **5,28 ms** | Cena sintética leve (1 triângulo); jogos comerciais 3D reais **não verificados** |

### Medições iniciais em ROMs comerciais reais de teste (Marco 5 · boot parcial sem vídeo ainda)

Ambiente: Linux x86-64, OpenJDK `27.0.1.0.3`, 30 quadros, ROMs externas na pasta local do usuário (fora do Git):

| Jogo real (externo ao repositório) | Média (30 quadros) | Avanço real verificado | Estado honesto |
| --- | ---: | --- | --- |
| **GameCube** — *Luigi's Mansion (USA)* (`.nkit.iso`, 187 MiB) | **159,1 FPS** | Carrega DOL (3,8 MiB) em `0x80003100`, executa 4,5M instr. Gekko, passa reset/unhalt do DSP e executa 2 DMAs de ARAM (`PC=0x801DBAF8`) | **Parcial (boot em progresso; ainda sem vídeo XFB/GX)** |
| **Nintendo 3DS** — *Pokémon X (USA)* (`.3ds`, 2,0 GiB, NoCrypto) | **71,9 FPS** | Carrega `.code` descomprimido via BLZ (5,15 MiB) em `0x100000`, executa 3,6M instr. ARM11 (`LDREX`/`STREX` corrigidos) e 19.565 IPCs HLE (`PC=0x133974`) | **Parcial (boot em progresso; ainda sem vídeo GSP/PICA200)** |

### Medições em ROMs comerciais reais de teste — primeiros quadros reais (evolução pós-Marco 6)

Ambiente: Linux x86-64, OpenJDK `27.0.1.0.3`, benchmark headless (ROMs externas na pasta local do usuário, fora do Git):

| Jogo real (externo ao repositório) | Média medida | Avanço real verificado | Estado honesto |
| --- | ---: | --- | --- |
| **GameCube** — *Luigi's Mansion (USA)* (`.nkit.iso`, 187 MiB) | **13,4 FPS** (`30` aquec. + `240` quadros em `17,92 s`) | Cena 3D completa em `640×480` (mansão, janelas verdes, céu em degradê, árvores, lápides — `62.089` pixels não pretos, `471` DVD DMAs, `718` ARAM DMAs, `260` AI DMAs, `1,63 MiB` GX FIFO, `1.302` triângulos, `356` cópias EFB→XFB) | **Parcial (vídeo 3D real na abertura; gargalo no interpretador Gekko + rasterizador software; DSP nativo pendente)** |
| **Nintendo 3DS** — *Pokémon X (USA)* (`.3ds`, 2,0 GiB, NoCrypto) | **31,1 FPS** (`30` aquec. + `150` quadros em `4,83 s`; `37,3 FPS` em 180 quadros frios) | `6` threads cooperativas ARM11, `4` módulos `.cro` relocados (`ldr:ro`), `346` listas PICA200, `1.323` draw calls, `1.134` triângulos VSH, `131` MemoryFills, `130` DisplayTransfers; gradiente verde-azulado da tela de seleção de idioma na tela inferior + limpeza RGBA8 correta na superior (`56.429` pixels) | **Parcial (vídeo VSH real na tela inicial; textos/UI dependem de Geometry Shader + ETC1; interpretador ARM11 + rasterizador software)** |

> **Nota sobre OpenGL e JIT:** o cache Maven offline contém apenas `lwjgl`, `lwjgl-glfw` e `lwjgl-sdl` (sem `lwjgl-opengl`); por isso, PICA200 e Flipper usam renderização por software (arrays primitivos reutilizados) e as CPUs Gekko/ARM11 operam em interpretador Java puro, funcionando tanto no desktop quanto no Android. Caminho OpenGL dedicado e recompilação dinâmica (JIT) permanecem **pendentes / não verificados**.
