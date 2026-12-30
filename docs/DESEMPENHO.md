# Desempenho do TouEmu (linha de base dos 7 consoles, perfis e otimizações)

Este documento registra o método de medição, a linha de base oficial dos **7 consoles** (Marco 1),
perfis com JFR (Java Flight Recorder), otimizações aplicadas gargalo por gargalo, ganhos medidos,
opções de modo desempenho, limites no Android e fontes técnicas consultadas.

> **Regra de licença:** todas as otimizações foram escritas do zero em Java para o TouEmu (MIT),
> usando apenas especificações públicas e técnicas arquiteturais descritas publicamente. Nenhum
> código foi copiado ou traduzido de projetos terceiros.

## Roadmap Mestre — Marco F1 (Prioridade F): Revisão medida das opções da JVM dos launchers (`G1GC` vs. `ZGC Geracional`, `-Xmx` e flags de JIT)

Registrado em **30 de dezembro de 2026** no hardware de teste (`Intel Core i3-8100` 4C/4T @ 3,60 GHz, `AMD Radeon RX 580 2048SP` 8 GB / `RADV POLARIS10` Vulkan `1.4.318`, Linux Mint 22.3), comparando **OpenJDK `21.0.13.1`** (runtime dos instaladores do GitHub Actions) e **OpenJDK `27.0.1.0.3`** (ambiente local de desenvolvimento com LWJGL FFM).

### Carga de benchmark padronizada (idêntica em todas as 7 configurações)

- `60` quadros de aquecimento + `400` quadros medidos em estado estacionário por processo JVM isolado (`chk = 48ced5e9` bit-idêntico em todas as execuções);
- `400` blocos distintos de `GekkoJit` (~`1,6M` instr/q) + `400` blocos distintos de `Arm11Jit` (~`1,2M` instr/q, `134` classes ocultas ativas) + renderização `FlipperGpu` Vulkan ao vivo na RX 580 (`12` quads + `EFB→XFB` `640×480`);
- Conjunto vivo de `256 MiB` (simulando FCRAM 3DS + MEM1/ARAM GameCube + anel de rewind + caches) + `2,25 MiB/quadro` de churn transitório/médio (`> 300 MiB/s` de taxa de alocação sustentada) e `-XX:+TieredCompilation -XX:ReservedCodeCacheSize=384m -Dtouemu.jit.codeBudgetMiB=96 -Dtouemu.jit.compileThreshold=32`.

| Configuração JVM | Runtime | Aquec. (60 q) | **Média `ms/q`** | **`p95`** | **`p99`** | **Pico `max`** | **Pausas STW (cont. / total / máx)** | **RSS Pico (`VmHWM`)** |
| --- | --- | ---: | ---: | ---: | ---: | ---: | --- | ---: |
| **`G1GC` `-Xmx3g` `MaxPause=10` `Par=2 Conc=1 CI=2` (padrão atual)** | **OpenJDK 21.0.13** | `639,0 ms` | **`5,67 ms`** (`176,5 FPS`) | `7,74 ms` | **`11,29 ms`** | **`14,38 ms`** | `20` / `60 ms` / **`5 ms`** | **`732 MiB`** |
| `ZGC Geracional` `-Xmx3g` (`+ZGenerational`, `Par=2 Conc=1 CI=2`) | OpenJDK 21.0.13 | `556,5 ms` | `4,42 ms` (`226,2 FPS`) | `6,19 ms` | `13,66 ms` | `21,51 ms` (+49%) | `10` / **`0 ms`** / **`0 ms`** | `1.134 MiB` (**+402 MiB**) |
| `G1GC` `-Xmx2g` `MaxPause=10` `Par=2 Conc=1 CI=2` | OpenJDK 21.0.13 | `751,7 ms` | `5,74 ms` (`174,4 FPS`) | `7,15 ms` | `15,52 ms` | `18,12 ms` | `5` / `41 ms` / `11 ms` | `851 MiB` |
| `G1GC` `-Xmx4g` `MaxPause=10` `Par=2 Conc=1 CI=2` | OpenJDK 21.0.13 | `651,0 ms` | `5,98 ms` (`167,3 FPS`) | `9,54 ms` | `13,14 ms` | `24,29 ms` | `19` / `74 ms` / `17 ms` | `786 MiB` |
| `G1GC` `-Xmx3g` `MaxPause=10` `Par=2 Conc=1` (`CICompilerCount` auto) | OpenJDK 21.0.13 | `649,7 ms` | `5,73 ms` (`174,6 FPS`) | `8,08 ms` | `11,03 ms` | `12,81 ms` | `21` / `63 ms` / `7 ms` | `718 MiB` |
| **`G1GC` `-Xmx3g` `MaxPause=10` `Par=2 Conc=1 CI=2` + FFM** | **OpenJDK 27.0.1** | `613,3 ms` | **`4,43 ms`** (`225,7 FPS`) | `6,65 ms` | **`11,36 ms`** | **`14,43 ms`** | `11` / `65 ms` / **`9 ms`** | **`793 MiB`** |
| `ZGC Geracional` `-Xmx3g` (`Par=2 Conc=1 CI=2`) + FFM | OpenJDK 27.0.1 | `611,2 ms` | `4,51 ms` (`221,6 FPS`) | `6,32 ms` | `13,73 ms` | `22,61 ms` (+57%) | `10` / **`0 ms`** / **`0 ms`** | `1.144 MiB` (**+351 MiB**) |

### Conclusão e configuração oficial dos launchers (`ui/pom.xml`)

1. **`G1GC` + `-Xmx3g` + `-XX:MaxGCPauseMillis=10` + `-XX:ParallelGCThreads=2` + `-XX:ConcGCThreads=1` + `-XX:CICompilerCount=2` + `-XX:ReservedCodeCacheSize=384m` permanece a melhor configuração padrão para 4 núcleos:**
   - **Menor pico de quadro (`maxMs`):** `14,38 ms` (JDK 21) e `14,43 ms` (JDK 27), contra `21,51 ms` e `22,61 ms` no ZGC Geracional — porque em 4 núcleos físicos, o trabalho concorrente de marcação/relocação e as barreiras de carga do ZGC disputam CPU com a thread de emulação, produzindo caudas `p99`/`max` maiores mesmo com pausas STW de `0 ms`.
   - **Menor consumo de RAM (`RSS`):** `732–793 MiB` no G1GC contra `1.134–1.144 MiB` no ZGC Geracional (`-351` a `-402 MiB` de economia real para máquinas de 8 GiB RAM).
   - **Ponto ótimo de heap (`-Xmx3g`):** `-Xmx2g` elevou o aquecimento (`+18%`) e estourou a meta de pausa (`11 ms`); `-Xmx4g` piorou média (`5,98 ms`), `p99` (`13,14 ms`), pico (`24,29 ms`) e pausa máxima (`17 ms`).
   - **Portabilidade JDK 21 ↔ JDK 27:** as mesmas flags funcionam sem avisos em JDK 17/21/25/27 (enquanto `-XX:+ZGenerational` existe no JDK 21 mas foi removida no JDK 24+).
2. **Quando usar `ZGC Geracional` manualmente (via JAR):** em desktops com `≥ 8` núcleos e `≥ 16 GiB` de RAM, passar `-XX:+UseZGC -XX:+ZGenerational` (JDK 21) ou `-XX:+UseZGC` (JDK 24+) zera pausas STW (`< 1 ms`) sem disputar os 4 núcleos com a emulação (comandos documentados em [INSTALADORES.md](INSTALADORES.md#opções-da-jvm-dos-launchers-revisão-medida-para-4-núcleos)).

## Roadmap Mestre — Marco C2 (Prioridade C — Nintendo 64): Novo `MipsJit` (A2/A3) e zero-alocação no `N64Audio`

Registrado em **29 de dezembro de 2026** no hardware de teste (`Intel Core i3-8100` 4C/4T @ 3,60 GHz, `AMD Radeon RX 580 2048SP` 8 GB / `RADV POLARIS10` Vulkan `1.4.318`, Linux Mint 22.3, `OpenJDK 27.0.1.0.3`).

### 1. Ganho medido do novo `MipsJit` no Nintendo 64 (Marco C2 — tabela 4 KiB, LRU, async, superblocos, auto-laços, locais JVM `long` e FPU)

Medido em `MarcoC2N64FinalAndJitTest` (`i3-8100`, **Modo Desenvolvedor DESLIGADO**, relógio nativo VR4300 `Count = 46,875 MHz` / `59,94 Hz` = `782.031` ticks/quadro):

| Carga de teste Nintendo 64 (VR4300 `46,875 MHz Count`, DevMode OFF) | Estágio de execução | **MIPS efetivos** | **`ms/quadro`** | **% do N64 real (`46,88 MHz`)** | Ganho vs. interpretador | Colisões / Orçamento |
| --- | --- | ---: | ---: | ---: | ---: | --- |
| **VR4300** · Laço quente misto ALU + RDRAM + folha `JAL..JR $ra` + `MULT` + FPU `ADD.S` (`15 q` aquecidos) | Interpretador puro (`MipsCpu`) | `40,9` | `19,11 ms` | `87,3%` | `1,00×` | — |
| **VR4300** · Laço quente misto ALU + RDRAM + folha `JAL..JR $ra` + `MULT` + FPU `ADD.S` (`15 q` aquecidos) | **Novo `MipsJit` Marco C2 (superblocos + auto-laço + locais `long` + FPU)** | **`1.050,2`** | **`0,74 ms`** | **`2.240%` (`22,4×`)** | **`25,66×`** | **`0` colisões** / `96 MiB` LRU (`100,0%` JIT, `super=2`) |
| **VR4300** · Carga de estresse **`10.500` blocos distintos** (`42` páginas `4 KiB`, `168 KiB`) | **Novo `MipsJit` Marco C2 (orçamento LRU reduzido para `2 MiB`)** | — | — | — | `100%` paridade bit-a-bit | **`0` colisões**, `≥ 10.000` comp., `> 8.000` descartes LRU, uso `≤ 2,00 MiB` |

- **Redução adicional de custo por quadro no N64:** `N64Audio` reescrito para ring buffer primitivo `int[2]` sem alocação de objetos `Dma` por escrita AI; `N64Console.effectiveCycleCount()` agora expõe os MIPS reais do VR4300 na barra de status; chave de textura no `N64GlBackend` inclui a flag `filter`.
- **Refinamento DS 3D/2D e PBO de texturas (`NdsGlBackend`, `DsShaderGen`, `DsGeometry`, `DsVideo`, `GlTextureCache`) após feedback ao vivo em *New Super Mario Bros.*:**
  - `polyAlpha` por vértice (`ds3d_main_v4`) + máscara `glAttrKey` (colapsando rajadas de partículas translúcidas com `polyAlpha`/`polygonId`/`lightMask` distintos em **1 único draw batch** — verificado em `MarcoC1NdsFinalAndJitTest`: `30` partículas → `1` batch GL, `ASYNC_SLOTS = 64`, `MAX_BATCH_TRIS = 1024`).
  - `GlTextureCache` atualizado para sub-alocação linear de 256 B dentro das 3 regiões persistentes de `4 MiB` (`12 MiB` totais), eliminando stalls `glClientWaitSync` em rajadas de `> 3` texturas animadas por quadro (beneficiando DS, N64, GameCube e 3DS).
  - Fast-path `fullScreenFade` em `DsVideo` para flashes brancos (`BLDCNT` modo 2/3) cobrindo apenas camadas ativas (incluindo preenchimento instantâneo `Arrays.fill` quando `evy >= 16` e `!complexComposite`).
  - LWJGL 3.4.3 configurado automaticamente para o backend FFM (`-Dorg.lwjgl.system.memoryBackend=ffm`) no JDK 25/27, eliminando `100%` dos avisos `sun.misc.Unsafe` (`MemoryBackendUnsafeLegacy`) nos testes e no `.deb`.
- **Medição ao vivo pós-refinamento DS e pós-C2 em jogos comerciais (*New Super Mario Bros.*, *Ocarina of Time*, etc.) na janela Swing:** aguarda validação do usuário (**não verificada localmente**).

## Roadmap Mestre — Marco C1 (Prioridade C — Nintendo DS) e medições limpas ao vivo pós-Marco B2

Registrado em **29 de dezembro de 2026** no hardware de teste (`Intel Core i3-8100` 4C/4T @ 3,60 GHz, `AMD Radeon RX 580 2048SP` 8 GB / `RADV POLARIS10` Vulkan `1.4.318`, Linux Mint 22.3, `OpenJDK 27.0.1.0.3`).

### 1. Medições limpas ao vivo de 60 s pós-Marco B2 (Relatórios automáticos do usuário, **Modo Desenvolvedor DESLIGADO**, Vulkan RX 580)

| Jogo / Console (ROM externa ao Git) | Relógio emulado / CPI | Quadros em `60,1–60,3 s` | **Total `ms/q`** | **FPS · % · MIPS** | VMA (Vulkan) & Caches | Evidências medidas `[12..16]` |
| --- | --- | ---: | ---: | --- | --- | --- |
| **GameCube** · *Luigi's Mansion* (`relatorio_60s_gamecube_20261229-200834`) | `50%` opcional (`243 MHz`) / `CPI 1,00` | `1.997 q` (`33,1 q/s` méd.) | **`27,335 ms`** (`-7,3%` vs. B1 `29,479 ms`) | `33,1 q/s` méd. (final `2,0 FPS` no laço pós-menu `0x00000000`) | **`523 alocs / 115,2 MiB`** (teto `512` tex estável), `GPU HW = 0,429 ms` | **`0` travamentos**, **`0` erros VK**, `25,58M` draws (`99,53%` agrupados), **`xfb.png` e `framebuffer_interno.png` agora 100% opacos (`alpha=255`)** — bug de alfa `0x00` definitivamente resolvido |
| **3DS** · *Pokémon X* (`relatorio_60s_n3ds_20261229-200951`) | `50%` opcional (`134 MHz`) / `CPI 1,00` | `1.551 q` (`25,8 q/s` méd.) | **`35,038 ms`** (**`-19,1%`** vs. B1 `43,326 ms`, **`-33,7%`** vs. A6 `52,870 ms`) | **`26,0 FPS · 43,0% · 57,72 MIPS`** | **`60 alocs / 75,2 MiB`** (plano 100%, `0` vazamentos), `GPU HW = 0,122 ms` | **`0` travamentos**, **`0` erros VK**, `14.527` IRQs GSP (`0` perdidas), `0` não suportado; **PNGs nítidos sem artefatos**: Xerneas na floresta (`159,25/255`) e *"Pokémon · PRESS START"* (`21,89/255`) após correção da colisão `"_b0"` |

### 2. Ganho medido do novo `ArmJit` no Nintendo DS (Marco C1 — tabela 4 KiB, LRU, async, superblocos, locais JVM e flags preguiçosas)

Medido em `MarcoC1NdsFinalAndJitTest` (`i3-8100`, DevMode OFF, relógio nativo ARM9 `67,027964 MHz` / `59,826 Hz` = `1.120.380` ciclos/quadro):

| Carga de teste Nintendo DS (ARM9 `67,03 MHz`, DevMode OFF) | Estágio de execução | **MIPS efetivos** | **`ms/quadro`** | **% do DS real (`67,03 MHz`)** | Ganho vs. interpretador | Colisões / Orçamento |
| --- | --- | ---: | ---: | ---: | ---: | --- |
| **ARM9** · Laço quente contínuo ALU + shift + `SUBS/BNE` (`15 q` aquecidos) | Interpretador (`ArmCpu`) | `75,4` | `14,85 ms` | `112,5%` | `1,00×` | — |
| **ARM9** · Laço quente contínuo ALU + shift + `SUBS/BNE` (`15 q` aquecidos) | **Novo `ArmJit` Marco C1 (superblocos + locais + `SUBS/BNE` preguiçoso + `LOCAL_ADDR`)** | **`763,0`** | **`1,47 ms`** | **`1.138%` (`11,4×`)** | **`10,11×`** | **`0` colisões** / `96 MiB` LRU |
| **ARM9** · Carga de estresse **`10.500` blocos distintos** (`42` páginas `4 KiB`) | **Novo `ArmJit` Marco C1 (orçamento LRU reduzido para `2 MiB`)** | — | — | — | `100%` paridade bit-a-bit | **`0` colisões**, `≥ 10.000` comp., `> 8.000` descartes LRU, uso `≤ 2,00 MiB` |

- **Redução adicional de custo por quadro no DS:** IPC FIFO sem boxing (`int[2][16]` no lugar de `ArrayDeque<Integer>`), cache de `control`/`timerPeriod`/`masterControl` por canal no laço quente de `DsAudio` e fast-path sem alocação em `DsVideo` quando `BLDCNT`/janelas estão inativos.
- **Medição ao vivo pós-C1 em jogos comerciais DS (*Metroid Prime Hunters*, *New Super Mario Bros.*) na janela Swing:** aguarda validação do usuário (**não verificada localmente**).

## Roadmap Mestre — Marco B2 (Prioridade B): Validação ao vivo pós-B1 (fim da explosão VMA), camadas Khronos Core+Sync com 0 erros e equivalência Vulkan vs. OpenGL

Registrado em **29 de dezembro de 2026** no hardware de teste (`Intel Core i3-8100` 4C/4T @ 3,60 GHz, `AMD Radeon RX 580 2048SP` 8 GB / `RADV POLARIS10` Vulkan `1.4.318`, Linux Mint 22.3, `OpenJDK 27.0.1.0.3`).

### 1. Medições limpas ao vivo de 60 s pós-Marco B1 (Relatórios automáticos do usuário, **Modo Desenvolvedor DESLIGADO**, Vulkan RX 580)

| Jogo / Console (ROM externa ao Git) | Relógio emulado / CPI | Quadros em `60,1–60,2 s` | **Total `ms/q`** | **FPS · % · MIPS** | VMA (Vulkan) & Caches | Evidências medidas `[12..16]` |
| --- | --- | ---: | ---: | --- | --- | --- |
| **GameCube** · *Luigi's Mansion* (`relatorio_60s_gamecube_20261229-182139`) | `50%` opcional (`243 MHz`) / `CPI 1,00` | `1.871 q` (`31,1 q/s` méd.) | **`29,479 ms`** | **`32,0 FPS · 54,0% · 131,48 MIPS`** | **`511 alocs / 115,6 MiB`** (`5` blocos / `192 MiB`, teto `512` tex) — **fim definitivo da explosão `6.486 alocs / 590,5 MiB`**! | **`0` travamentos**, `GPU HW = 0,415 ms (1,4%)` (antes `0,928 ms`), `24,93M` draws (`99,53%` agrupados), `0` não suportado; denunciou `xfb.png` com `RGB=(23,43,38)` e **`alpha=0`** (corrigido no B2!) |
| **3DS** · *Pokémon X* (`relatorio_60s_n3ds_20261229-182251`) | `50%` opcional (`134 MHz`) / `CPI 1,00` | `1.264 q` (`21,0 q/s` méd.) | **`43,326 ms`** (`-18,1%` vs. `52,870 ms` pós-A6) | `15,0 FPS · 24,0% · 32,51 MIPS` (cena 3D densa) | `76 alocs / 81,1 MiB`, `39` pipes, `55` tex | **`0` travamentos**, **`1.125.800` triângulos** (`10,9×` mais geometria!), **`143` descartes LRU** estáveis no teto de `96,0/96 MiB` (`7.200` classes descarregadas, `0` colisões), `DSP:Event 2289/2289`, `13.412` IRQs GSP (`0` perdidas), tela inferior menu `181,16/255` |

### 2. Verificação Vulkan Validation + Equivalência Vulkan vs. OpenGL (Marco B2, RX 580)

- **Camadas de validação Khronos (`VK_LAYER_KHRONOS_validation 1.4.363` + `VK_KHRONOS_VALIDATION_VALIDATE_SYNC=true` + `VK_EXT_debug_utils`):** após corrigir `VUID-vkCreateDevice-ppEnabledExtensionNames-01387`, `SYNC-HAZARD-WRITE-AFTER-WRITE` e `VUID-vkResetDescriptorPool-descriptorPool-00313`, toda a suíte de **330 testes** executou com **`0` erros e `0` avisos de validação** (`0` ocorrências em log).
- **Equivalência pixel a pixel Vulkan vs. OpenGL (`MarcoB2VulkanEquivalenceAndQualityTest`, RX 580):**
  - **GameCube (`640×480` XFB, cena completa com clear `alpha=0`, `clearEfbRect`, textura RGB565 + mipmaps, TEV swap, scissor, depth, blend, fog, alpha compare e `ALPHA_UPDATE=0`):** média RGB `< 0,5/255`, `≥ 99,5%` de concordância exata e `100%` alfa `0xFF` em ambos os backends.
  - **Nintendo 3DS (`400×480` duas telas rotacionadas, cena PICA200 completa com textura Morton RGBA8, TEV com `scaleReg 2×`, depth, alpha test 8 bits, blend `bf=0`, `DisplayTransfer` e Stereo 3D `OFF`/`ANAGLYPH`/`SIDE_BY_SIDE`):** média RGB `< 0,75/255` e `≥ 99%` de concordância em todos os 3 modos estereoscópicos (após eliminar a colisão `"_b0"` de blend no cache de pipelines Vulkan que causava `19.600` pixels com desvio de até `86/255`).
- **Probes Vulkan RX 580 pós-Marco B2 (10 quadros frios, DevMode OFF, `100%` fiel / `CPI 1,00`):** GameCube `xfb.png 96,55/255 (37,9%)`, VMA `7 alocs / 57,3 MiB`, `0` erros VK; 3DS `tela_superior 47,17/255`, `tela_inferior 38,69/255`, VMA `7 alocs / 53,8 MiB`, `0` erros VK.
- **Não verificado localmente:** sessão Swing ao vivo nas ROMs comerciais pós-correção de alfa XFB e blend `"_b0"`, e apresentação direta via `VkSwapchainWindow` em monitor X11/Wayland.

## Roadmap Mestre — Marco B1 (Prioridade B): Medições limpas de 60 s pós-A6 (DevMode OFF) e auditoria GX / fim da explosão VMA no GameCube

Registrado em **29 de dezembro de 2026** no hardware de teste (`Intel Core i3-8100` 4C/4T @ 3,60 GHz, `AMD Radeon RX 580 2048SP` 8 GB / `RADV POLARIS10` Vulkan `1.4.318`, Linux Mint 22.3, `OpenJDK 27.0.1.0.3`).

### 1. Medições limpas ao vivo de 60 s pós-Marco A6 (Relatórios automáticos do usuário, **Modo Desenvolvedor DESLIGADO**, Vulkan RX 580)

| Jogo / Console (ROM externa ao Git) | Relógio emulado / CPI | Quadros em `60,13 s` | **Total `ms/q`** | **FPS · % · MIPS** | Divisão `[13.]` principal | Observações & Evidências visuais (PNGs) |
| --- | --- | ---: | ---: | --- | --- | --- |
| **GameCube** · *Luigi's Mansion* | `100%` fiel (`486 MHz`) / `CPI 1,00` | `2.233 q` (`37,1 q/s` méd.) | **`23,674 ms`** (`-55,4%` vs. A5 DevON; `>9×` FPS vs. v0.9.3) | **`28,0 FPS · 47,0% · 229,80 MIPS`** | CPU JIT `11,780 ms (49,8%)`, **GPU cmd CPU `7,974 ms (33,7%)`**, **EFB `2,203 ms (9,3%)`**, GPU HW `0,928 ms (3,9%)`, DevMode `0,000 ms` | **`0` travamentos**, `VI 4463/4463`, `SI 10090/10090`, `DEC 1/1`, `XFB 221,87/255 (87,0%)`; denunciou pico transitório de **`VMA 6.486 alocs / 590,5 MiB`** por `BP 0x66` (`TX_INVALIDATE`) |
| **3DS** · *Pokémon X* | `50%` opcional (`134 MHz`) / `CPI 1,00` | `1.053 q` (`17,5 q/s` méd.) | **`52,870 ms`** | **`22,0 FPS · 36,0% · 48,24 MIPS`** | CPU JIT `43,672 ms (82,6%)`, Interp `6,487 ms (12,3%)`, GPU cmd `1,276 ms (2,4%)`, Y2R `0,698 ms (1,3%)`, GPU HW `0,116 ms`, DevMode `0,000 ms` | **`0` travamentos**, `DSP:Event 1884/1884` (1:1), `0` IRQs GSP perdidas, `0` SVCs/IPCs não suportados; **PNGs validados visualmente pelo usuário**: Xerneas nítido na floresta + logo *"Pokémon X · PRESS START"* perfeito, zero artefatos |

### 2. Impacto medido do Marco B1 (auditoria GX + eliminação da explosão VMA + rastreamento por página de 4 KiB)

- **Causa raiz da explosão VMA (`6.486 alocs / 590,5 MiB`) e dos `7,974 ms/q` (`33,7%`) em `GPU cmd (CPU)` no GameCube:** jogos como *Luigi's Mansion* emitem `BP 0x66` (`GXInvalidateTexAll`) dezenas de vezes por quadro; antes do B1, `GameCubeVulkanBackend.invalidateTextureCache()` chamava `textureCache::clearAllDeferred()`, aposentando e recriando centenas de `VkImage`s por segundo e re-hasheando/redecodificando texturas inalteradas em cada chamada de desenho.
- **Resultado verificado em teste de carga (`MarcoB1GameCubeGxAuditTest`, RX 580 Vulkan `1.4.318`):**
  - Sob **200 rajadas consecutivas de `BP 0x66`** intercaladas com desenhos, o número de alocações VMA permaneceu **estável (`Δ <= +2` alocações)** com `> 150` acertos diretos de cache GPU (antes: centenas/milhares de `VkImage`s pendentes na fila de descarte).
  - Rastreamento por página de `4 KiB` em `GameCubeMemory` (`long[96]` = `768 B` em L1) entrega hits **O(páginas)** sem re-hashear os bytes da textura quando MEM1/TLUT não mudaram, e invalida/atualiza **in-place** (sem criar nova alocação VMA) em toda escrita de CPU, DVD DMA, ARAM DMA, EXI DMA ou `EFB→Tex`, mesmo quando o jogo não emite `BP 0x66`.
  - **Medição ao vivo pós-B1 em *Luigi's Mansion* (60 s, DevMode OFF):** aguarda validação do usuário para medir a queda real em `GPU cmd (CPU)` (`7,974 ms/q`) e confirmar `VMA alocs` estável sem picos (**não verificada localmente**).

## Roadmap Mestre — Marco A6: Modo desempenho opcional ("Relógio da CPU emulada" 25%–100%), resultados ao vivo pós-A5 e documentação técnica do CPI

Registrado em **29 de dezembro de 2026** no hardware de teste (`Intel Core i3-8100` 4C/4T @ 3,60 GHz, `AMD Radeon RX 580 2048SP` 8 GB / `RADV POLARIS10` Vulkan `1.4.318`, Linux Mint 22.3, `OpenJDK 27.0.1.0.3`).

### 1. Evolução ao vivo pós-Marco A5 (relatórios v2 do usuário, Vulkan RX 580, DevMode LIGADO, `100%` fiel / `CPI = 1,00`)

| Jogo / Console (ROM externa ao Git) | Pós-Marco A4 (`ms/q`) | **Pós-Marco A5 (`ms/q`)** | Variação | Principais evidências medidas |
| --- | ---: | ---: | ---: | --- |
| **GameCube** · *Luigi's Mansion* (`486 MHz`) | `82,094 ms` (`747 q` em `63,71 s`) | **`53,060 ms` (`1.174 q` em `65,83 s`)** | **`-35,4%`** | CPU JIT `59,89 → 32,96 ms/q` (`62,1%`), GPU cmd `11,53 ms/q`, GPU HW `0,85 ms/q`, alocação final `6,36 MiB/s`, `0` travamentos e `0` pausas GC nos últimos `5 s` |
| **3DS** · *Pokémon X* (`268,12 MHz`) | `57,947 ms` (`975 q` em `62,37 s`) | **`39,182 ms` (`1.826 q` em `84,35 s`)** | **`-32,4%`** | CPU JIT `45,78 → 31,05 ms/q` (`79,3%`), Y2R `0,41 ms/q`, DisplayTransfer `0,04 ms/q`, GPU HW `0,12 ms/q`; **`DSP:Event 2.654/2.654`** (1:1), **`HID:Pad 1/0`**; **3 framebuffers ativos** (`Sup 29,73`, **`Inf 187,87 = 73,7%`**, **`PICA200 110,33 = 43,3%`**) |

### 2. Documentação técnica do CPI (padrão atual: `1,00`)

- **O que é o CPI no TouEmu:** em [ConsoleClock.java](../core/src/main/java/org/emu/core/ConsoleClock.java), `CPI` (*Cycles Per Instruction*) converte o orçamento exato de ciclos por quadro do hardware real em instruções executadas por quadro:
  $$\text{instruções/quadro} = \frac{\text{Clock efetivo (Hz)} / \text{FPS alvo}}{\text{CPI}}$$
- **Valor padrão atual (`CPI = 1,00` — conservador e transparente):**
  - **GameCube (Gekko / PowerPC 750CXe @ `486 MHz`, `59,94 Hz` NTSC):** `8.108.100` instruções/quadro (`486,00 MIPS` para 100%). No silício real, o Gekko é superescalar de 2 vias (alcança `CPI < 1,0` em código pareado quente sem cache miss), mas com paradas de memória/latência FPU/desvios a média típica de código de jogo fica entre **`1,15` e `1,50`**.
  - **Nintendo 3DS (ARM11 MPCore @ `268,123480 MHz`, `60,00 Hz`):** `4.468.724,67` instruções/quadro (`268,12 MIPS` para 100%). No silício real, o pipeline ARM1176/MPCore de 8 estágios sem emissão superescalar tem média típica de **`1,30` a `1,80` CPI** considerando falhas de cache, dependências `LDR` e `LDM`/`STM` multi-ciclo (em *Pokémon X*, `LDR` + `LDM/STM` representam `67,5%` do histograma!).
- **Regra permanente do projeto:** o padrão permanece **`CPI = 1,00`** (registrado em todo Relatório v2 em `[1. AMBIENTE E EXECUÇÃO]`), **nunca** sendo elevado silenciosamente para inflar FPS ou porcentagem de velocidade. Qualquer proposta futura de ajustar o CPI padrão (por exemplo, modelar ciclos reais por classe de instrução ou adotar `CPI` médio medido de hardware) só poderá ser aplicada com **justificativa técnica documentada e aprovação explícita do usuário**.

### 3. Modo desempenho opcional — "Relógio da CPU emulada" (`25%` a `100%`, desligado por padrão)

- **Escopo:** disponível em **Emulação → Desempenho → Relógio da CPU emulada (GC/3DS)…** (por console e por jogo), com **padrão `100%` e DESLIGADO por padrão**, aviso explícito de alteração do tempo interno do jogo, sugestão automática não invasiva (sem ativar sozinho) quando a velocidade fica `< 50%` por `≥ 8 s`, exibição **`· relógio emulado: N%`** na barra de status e registro explícito no Relatório v2.
- **Comportamento coerente de vídeo e áudio:** com velocidade abaixo de `100%`, a apresentação continua fiel ao tempo emulado (`effSkip = 0` em GC/3DS) e o áudio segue `SlowSpeedAudioPolicy.MUTE_BELOW_90` por padrão (com opções **Desacelerar o áudio** e **Deixar como está** em **Áudio → Áudio abaixo de 90%**).
- **Verificação pós-Marco A6 (probes Vulkan RX 580, DevMode OFF, `100%` padrão):** GameCube `81.081.000` instr / 10 q (`Relógio da CPU emulada: 100% | CPI: 1.00`, `TB = 6.756.750`), 3DS `44.687.243` instr / 10 q (`Relógio da CPU emulada: 100% | CPI: 1.00`, `HID:Pad 1/0`, `0` travamentos). Medição comparativa ao vivo em `100%` vs. `50%` nas ROMs comerciais com DevMode OFF aguarda validação do usuário (**não verificada localmente**).

## Roadmap Mestre — Marco A5: Diagnóstico ao vivo do Relatório v2 (pós-A4) e verificação pós-correções de lógica (GameCube e 3DS)

Registrado em **29 de dezembro de 2026** no hardware de teste (`Intel Core i3-8100` 4C/4T @ 3,60 GHz, `AMD Radeon RX 580 2048SP` 8 GB / `RADV POLARIS10` Vulkan `1.4.318`, Linux Mint 22.3, `OpenJDK 27.0.1.0.3`), com relógios reais de hardware (`486 MHz` no GameCube; `268,123480 MHz` no 3DS; `CPI = 1,0`).

### 1. Breakdown real por quadro medido ao vivo nas ROMs comerciais (Relatório v2 do usuário pós-A4, Vulkan RX 580, DevMode LIGADO)

| Jogo / Console (ROM externa ao Git) | Total `ms/q` | CPU JIT (Tier 2) | CPU interp. | GPU cmd (CPU) | GPU HW real | Y2R / EFB | Apresentação | Áudio | DevMode | Luminância `[16.]` & Diagnóstico |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| **GameCube** · *Luigi's Mansion* (`747 q` em `63,71 s`, `0` trav., `foco=SIM`, `aloc` final `11,4 MiB/s`) | `82,094 ms` | **`59,894 ms` (`73,0%`)** | `5,250 ms` (`6,4%`) | `10,194 ms` (`12,4%`) | `0,587 ms` (`0,7%`) | `3,578 ms` (`4,4%`) | `1,365 ms` (`1,7%`) | `0,090 ms` (`0,1%`) | `1,604 ms` (`2,0%`) | `6.246` blocos (`77,1/96 MiB`, `col=0`); no quadro ~746 entrou em falha `0x801E1B30 → 0x00000000` (`sc`), zerando XFB/EFB (`0,00/255`) |
| **3DS** · *Pokémon X* (`975 q` em `62,37 s`, `0` trav., `foco=SIM`, `13,0 FPS · 22% · 59,23 MIPS`) | `57,947 ms` | **`45,780 ms` (`79,0%`)** | `6,747 ms` (`11,6%`) | `3,225 ms` (`5,6%`) | `0,127 ms` (`0,2%`) | `0,525` (`Y2R`) + `0,111` (`Xfer`) | `1,128 ms` (`1,9%`) | `0,057 ms` (`0,1%`) | `0,241 ms` (`0,4%`) | **`Tela superior 400×240 = 141,28/255 (55,4%)`** (vídeo vivo, `260` Y2R); `Worker #30` em `0x006B7C00..0x006BB1FF` (`2,10M instr/q`); `DSP:Event` tinha `1496 > 977` (corrigido no A5) |

- **Conclusão objetiva do breakdown `[13.]` para os próximos marcos:**
  1. Em ambos os consoles, a **GPU RX 580 está folgada** (`0,587 ms/q` = `0,7%` no GameCube; `0,127 ms/q` = `0,2%` no 3DS) e `Y2R` + `DisplayTransfer` caíram para **`< 1,1%`** do quadro (`0,636 ms/q` somados no 3DS).
  2. O gargalo dominante confirmado é **CPU em JIT Tier 2 + interpretador**: **`79,4%`** do quadro no GameCube (`65,14 ms/q`) e **`90,6%`** no 3DS (`52,53 ms/q`, concentrados na decodificação de vídeo em software pela `Worker #30`).
  3. O **Marco A5** priorizou correções de precisão/lógica sem regressão de velocidade (`314/314` testes, `0` sobrecarga no caminho quente dos JITs); a medição limpa de 60 s com **Modo Desenvolvedor DESLIGADO** em *Luigi's Mansion* e *Pokémon X* pós-Marco A5 permanece **não verificada localmente** até o retorno do usuário.

### 2. Verificação pós-Marco A5 (probes Vulkan 1.4.318 RX 580, DevMode DESLIGADO)

| Probe (10 quadros frios, DevMode OFF, Vulkan RX 580) | Total `ms/q` | CPU JIT / Interp. | Áudio / DevMode | Interrupções `[5.]` | Framebuffers & PNGs `[16.]` |
| --- | ---: | --- | --- | --- | --- |
| **GameCube** (`marco_a4_probe.dol`) | `122,222 ms` | `117,394 ms (96,0%)` / `1,768 ms (1,4%)` | `0,633 ms` / **`0,000 ms`** | `TB = 6.756.750` (`81.081.000 / 12` exato), `0` falhas | `2 PNGs`, `xfb.png` **`96,55/255 (37,9%)`** |
| **3DS** (`marco_a4_probe.3dsx`) | `62,287 ms` | `61,395 ms (98,6%)` / `0,361 ms (0,6%)` | `0,091 ms` / **`0,000 ms`** | **`HID:Pad 1/0` (coalescido)**, `DSP:Event 0/0`, `0` perdidas | `3 PNGs`, `tela_superior.png` `47,17/255`, `tela_inferior.png` `38,69/255` |

## Roadmap Mestre — Marco A4: Métricas separadas (FPS / % / MIPS), Relatório v2 `[13..16]` e resultados reais ao vivo pós-Marco A3

Registrado em **29 de dezembro de 2026** no hardware de teste (`Intel Core i3-8100` 4C/4T @ 3,60 GHz, `AMD Radeon RX 580 2048SP` 8 GB / `RADV POLARIS10` Vulkan `1.4.318`, Linux Mint 22.3, `OpenJDK 27.0.1.0.3`), com relógios reais de hardware (`486 MHz` no GameCube; `268,123480 MHz` no 3DS; `CPI = 1,0`).

### 1. Evolução medida ao vivo nas ROMs comerciais (relatórios do usuário, Vulkan RX 580, DevMode LIGADO)

| Jogo / Console (ROM externa ao Git) | Marco A1 (base) | Marco A2 (JIT 4 KiB + LRU) | **Marco A3 (ao vivo, DevMode ON)** | Travamentos (5 s) | Observações reais medidas |
| --- | --- | --- | --- | ---: | --- |
| **GameCube** · *Luigi's Mansion* (`486 MHz`) | `~4 FPS` + travamento 5 s (`2.048` teto) | Travamento 5 s (`25.652` cls def., `167–197 MiB/s`, Metaspace `74,3 MiB`) | **`23,2 FPS` (`38,7%`, `188,0 MIPS` efetivos)** (`1.735 q` em `74,79 s`) | **`0`** | `4.317` classes ocultas definidas (`4.247` blocos vivos, **`-83,2%`** vs. A2), Metaspace **`45,0 MiB`** (`-39,4%`), `23,32M` draws (`99,55%` agrupados), alocação ainda `~167 MiB/s` (alvo de visibilidade no Relatório v2) |
| **3DS** · *Pokémon X* (`268,12 MHz`) | `~7 FPS` (`~11,7%`) | `14,5 FPS` (`24,2%`, `52,6 MIPS`, `223 MiB/s`) | **`17,94 FPS` (`29,9%`, `80,15 MIPS` efetivos)** (`1.111 q` em `61,94 s`) | **`0`** | Alocação `223 → 140,7 MiB/s` (**`-36,9%`**), **`0`** pausas GC nos últimos 5 s, `11.660` IRQs GSP consumidas (`0` perdidas), `0` SVCs/IPCs não suportados; `Worker #30` executou `2,798 bi` instr (`86%` da CPU) |

> **Regra de medição limpa (Marco A4):** os números acima do Marco A3 ainda foram capturados com o **Modo Desenvolvedor LIGADO**. A partir do **Marco A4**, o TouEmu salva automaticamente um **Relatório v2 completo aos 60 s mesmo com o Modo Desenvolvedor DESLIGADO** (`~/.emulador/diagnosticos/relatorio_60s_<console>_<data>/`), exibindo a divisão exata por etapa (`[13.]`), estatísticas JIT/HLE (`[14.]`), perfil por thread + Top 20 regiões de PC (`[15.]`) e contadores de vídeo + luminância BT.709/PNGs de cada framebuffer (`[16.]`). As medições limpas ao vivo com Modo Desenvolvedor desligado em *Luigi's Mansion* e *Pokémon X* aguardam execução do usuário (**não verificadas localmente**).

### 2. Verificação local do Relatório v2 (probes sintéticos, Vulkan 1.4.318 RX 580, DevMode DESLIGADO)

| Probe (10 quadros frios, DevMode OFF, Vulkan RX 580) | Divisão `[13.]` (`Custo Modo Dev`) | JIT `[14.]` (`% JIT` / colisões) | Perfil `[15.]` (threads & Top PC) | Framebuffers & PNGs `[16.]` (luminância BT.709) |
| --- | --- | --- | --- | --- |
| **GameCube** (`marco_a4_probe.dol`) | `CPU JIT 96,5%`, `Interp 1,4%`, `Apresentação 1,6%`, `Áudio 0,3%`, **`DevMode 0,000 ms (0,0%)`** | `100,0%` JIT (`col=0`, `evict=0`, `0,01/96 MiB`) | `T0 Gekko Main`: `8.108.100 instr/q`, Top `#01 0x80003100..0x800031FF (100,0%)` | `2 PNGs`: `xfb.png` (`640×480`, **`96,55/255` = `37,9%`**), `framebuffer_interno.png` (`640×528`) |
| **3DS** (`marco_a4_probe.3dsx` + worker bloqueada) | `CPU JIT 98,9%`, `Interp 0,8%`, `Áudio 0,1%`, **`DevMode 0,000 ms (0,0%)`** | `100,0%` JIT (`col=0`, `evict=0`, `0,01/96 MiB`) | `T0 Main`: `4.468.724 instr/q` (`0x00100000`, `100%`); `T2 Worker #2`: `0,3 instr/q`, **`bloqueada=99,9% (166,6 ms)`** em `WaitSync1(EVENT)` | `3 PNGs`: `tela_superior.png` (`400×240`, **`47,17/255` = `18,5%`**), `tela_inferior.png` (`320×240`, **`38,69/255` = `15,2%`**), `framebuffer_interno.png` (`240×400`) |

## Roadmap Mestre — Marco A3: Perfilagem JFR (DevMode OFF), redução do custo por quadro, Y2R/DisplayTransfer, HLE de memória e idle skip reforçado

Medido em **29 de dezembro de 2026** no hardware de teste (`Intel Core i3-8100` 4C/4T @ 3,60 GHz, `AMD Radeon RX 580 2048SP` 8 GB / `RADV POLARIS10` Vulkan `1.4.318`, Linux Mint 22.3, `OpenJDK 27.0.1.0.3`), com **Modo Desenvolvedor DESLIGADO**, **relógios reais de hardware** (`486 MHz` no GameCube; `268,123480 MHz` no 3DS), **`CPI = 1,0`** e exatamente as mesmas flags JVM de 4 núcleos (`-Xmx4g -XX:+UseG1GC -XX:MaxGCPauseMillis=10 -XX:CICompilerCount=2 -XX:ReservedCodeCacheSize=256m`).

### 1. Diagnóstico real pós-Marco A2 (relatórios do usuário)

Os relatórios ao vivo enviados pelo usuário após o Marco A2 orientaram diretamente o Marco A3:
- ***Pokémon X* (3DS, Modo Desenvolvedor LIGADO):** dobrou de `~7 FPS` para **`14,5 FPS`** (`882` quadros em `60,76 s`, `3,196 bi` instruções = **`52,6 MIPS`** mesmo com DevMode ativo, `5.785` blocos, `2.514` superblocos, `0` colisões, `8.708` IRQs GSP consumidas sem perda e `27.019` classes ocultas do GameCube descarregadas pelo GC); gargalos restantes: **`223 MiB/s`** de alocação (captura de texturas DevMode + lambdas de `runFrameScheduler` + `PicaShaderGen.stateKey`) e `5.987` conversões `y2r:u`.
- ***Luigi's Mansion* (GameCube, despejo do Vigia em 5 s):** revelou dois gargalos ocultos: (1) `FlipperGpu.drawPrimitives → decodeTextureToArgb → decodeTextureBytes` decodificando e clonando texturas a cada chamada de desenho com DevMode ligado (`167–197 MiB/s` de alocação e quadro `> 5 s`); e (2) **`25.652` classes ocultas definidas para apenas `3.785` blocos vivos** (`7×` de recompilação por falso compartilhamento em páginas de `4 KiB` compartilhando código e dados).

### 2. Perfil JFR Antes vs. Depois (Modo Desenvolvedor DESLIGADO, Vulkan RX 580, `CPI = 1,0`)

| Cenário (`90 quadros`, DevMode OFF, Vulkan 1.4.318 RX 580) | Fase | Tempo (`90 q`) | **FPS** | **% real** | CPU / GPU / Áudio (`ms/q`) | **Alocações JFR (taxa)** | **Pausas GC JFR** | Amostras CPU |
| --- | --- | ---: | ---: | ---: | --- | --- | --- | ---: |
| **GameCube** (`486 MHz`, GX Vulkan + memória/idle/DSP) | Antes (Marco A2) | `0,861 s` | `104,56` | `174,4%` | `9,5 / 0,00 / 0,07` | `8,00 MiB` (`9,29 MiB/s`) | `1` (`5,12 ms`) | `266` |
| **GameCube** (`486 MHz`, GX Vulkan + memória/idle/DSP) | **Depois (Marco A3)** | **`0,269 s`** | **`334,36` (`3,20×`)** | **`557,8%`** | **`2,9 / 0,00 / 0,05`** | **`5,65 MiB` (`-29,4%`)** | `1` (`9,25 ms`) | **`50` (`-81%`)** |
| **GameCube** · Decodificação de `180` texturas `128×128` (`RGB565`/`CMPR`/`RGBA8`) | Antes → **Depois** | `49,92 ms` → **`36,44 ms`** | — | — | `0,277` → **`0,202 ms/tex` (`-27,0%`, `1,37×`)** | zero novas alocs | — | — |
| **3DS** (`268,12 MHz`, `y2r:u` + `DisplayTransfer` + PICA200 Vulkan) | Antes (Marco A2) | `0,473 s` | `190,15` | `316,9%` | `4,1 / 1,19 / 0,02` | `10,72 MiB` (`22,65 MiB/s`) | `1` (`6,89 ms`) | `104` |
| **3DS** (`268,12 MHz`, `y2r:u` + `DisplayTransfer` + PICA200 Vulkan) | **Depois (Marco A3)** | **`0,307 s`** | **`293,55` (`1,54×`)** | **`489,3%`** | **`3,3 / 0,12 / 0,03`** (`GPU 9,9×`) | **`2,83 MiB` (`-73,6%`, `9,24 MiB/s`)** | **`0` (`0,00 ms`)** | **`88`** |

- **Principais culpados eliminados no JFR:**
  - **GameCube:** `GekkoCpu.finishBlock` (`65,4%` CPU), laços `memcpy`/`memset` (`15,0%` CPU) e `FlipperShaderGen.stateKey` (`25,6%` / `2,05 MiB` de alocações) desapareceram do Top JFR; `idleSkips` saltou para `700` (`378,3M` ciclos poupados com borda `DEC` exata) e `GekkoHleMemOps` substituiu cópias/preenchimentos em bloco com 100% de equivalência bit-a-bit.
  - **3DS:** `N3dsKernelHle.runFrameScheduler` (`56,1%` / `6,02 MiB` de alocações por lambdas), `PicaShaderGen.stateKey` (`15,9%` / `1,70 MiB`), `N3dsKernelHle.executeY2rConversion` (`32,7%` CPU) e o giro ocupado de `VkContext.vkThreadMain` (`9,6%` CPU) desapareceram do Top JFR; o tempo de GPU caiu **`9,9×` (`1,19 → 0,12 ms/q`)** com `DisplayTransfer` 100% assíncrono e a saída `y2r:u` manteve **`y2rPix = 0x260913FF`** bit-a-bit idêntica.
- **Nota honesta de meta (`≥ 30 FPS` nas cenas reais):** os ganhos acima foram medidos nas cargas reproduzíveis JFR com Vulkan real na RX 580 e validados em 301 testes automatizados; o FPS final ao vivo no menu de *Luigi's Mansion* e na introdução de *Pokémon X* (ROMs comerciais fora do workspace) permanece **não verificado localmente** até o teste do usuário com Modo Desenvolvedor desligado. Caso a emulação 100% fiel (`486 MHz` / `268,12 MHz`, `CPI = 1,0`) em Java ainda não alcance 100% no `i3-8100` em cenas 3D densas, o **Marco A6** fornecerá o controle opcional de relógio emulado (`25%..100%`, desligado por padrão).

## Roadmap Mestre — Marco A2: Reescrita de `GekkoJit` e `Arm11Jit`, superblocos e ajuste JVM para 4 núcleos

Medido em **29 de dezembro de 2026** no hardware de teste (`Intel Core i3-8100` 4C/4T @ 3,60 GHz, `AMD Radeon RX 580 2048SP` 8 GB / `RADV POLARIS10` Vulkan `1.4.318`, Linux Mint 22.3, `OpenJDK 27.0.1.0.3`), com **Modo Desenvolvedor DESLIGADO**, **relógios reais de hardware** (`486 MHz` no GameCube; `268,123480 MHz` no 3DS) e **`CPI = 1,0`**.

### 1. Ganho medido dos novos JITs (`GekkoJit` e `Arm11Jit` — Antes vs. Depois)

| Console / Carga sintética (`CPI = 1,0`, DevMode OFF) | Estágio de execução | **MIPS efetivos** | **% do hardware real** | Ganho vs. base | Classes / Metaspace |
| --- | --- | ---: | ---: | ---: | --- |
| **GameCube** (`486 MHz`) · Laço quente + chamada folha `bl..blr` | Interpretador (`GekkoCpu`) | `81,2` | `16,7%` | `1,0×` | `0` |
| **GameCube** (`486 MHz`) · Laço quente + chamada folha `bl..blr` | JIT Tier 1 (decodificado) | `90,2` | `18,6%` | `1,1×` | `0` |
| **GameCube** (`486 MHz`) · Laço quente + chamada folha `bl..blr` | **JIT Marco A2 (superbloco + folha inline + locais + `CR0` preguiçoso)** | **`2.005,4–3.309,7`** | **`412,6%–681,0%`** | **`24,7×–40,8×`** | `1` classe |
| **3DS** (`268,12 MHz`) · Laço quente + chamada folha `BL..BX LR` | Interpretador (`Arm11Cpu`) | `56,8` | `21,2%` | `1,0×` | `0` |
| **3DS** (`268,12 MHz`) · Laço quente + chamada folha `BL..BX LR` | JIT Tier 1 (decodificado) | `67,4` | `25,1%` | `1,2×` | `0` |
| **3DS** (`268,12 MHz`) · Laço quente + chamada folha `BL..BX LR` | **JIT Marco A2 (superbloco + folha inline + locais + `NZCV` preguiçoso)** | **`876,0–1.183,5`** | **`326,7%–441,4%`** | **`15,4×–20,8×`** | `1` classe |
| **GameCube** (`486 MHz`) · Working set multi-página `1.200` blocos + ramos + RAM | Marco A2 pré-superbloco (`1.201` classes, `invokeinterface`, `0` col.) | `6,7` | `1,4%` | `1,0×` | `1.201` cls / `7,6 MiB` |
| **GameCube** (`486 MHz`) · Working set multi-página `1.200` blocos + ramos + RAM | **Marco A2 pós-superbloco (`abstract Block`, janela aquecida 400 passes)** | **`68,0`** | **`14,0%`** | **`10,1×`** | **`201` cls (-83%) / `3,3 MiB` (-57%)** |
| **GameCube** (`486 MHz`) · Working set multi-página `1.200` blocos + ramos + RAM | **Marco A2 regime C2 (`8.000` passes, `CI=2 CC=384m T=32`)** | **`87,2`** | **`17,9%`** | **`13,0×`** | `201` cls / `3,3 MiB` |
| **3DS** (`268,12 MHz`) · Working set multi-página `1.200` blocos + ramos + RAM | Marco A2 pré-superbloco (`1.201` classes, `invokeinterface`, `0` col.) | `6,6` | `2,5%` | `1,0×` | `1.201` cls / `7,6 MiB` |
| **3DS** (`268,12 MHz`) · Working set multi-página `1.200` blocos + ramos + RAM | **Marco A2 pós-superbloco (`abstract Block`, janela aquecida 400 passes)** | **`58,3`** | **`21,7%`** | **`8,8×`** | **`201` cls (-83%) / `3,3 MiB` (-57%)** |
| **3DS** (`268,12 MHz`) · Working set multi-página `1.200` blocos + ramos + RAM | **Marco A2 regime C2 (`8.000` passes, `CI=2 CC=384m T=32`)** | **`70,9`** | **`26,5%`** | **`10,7×`** | `201` cls / `3,3 MiB` |

- **Carga de estresse com `> 10.000` blocos (`MarcoA2JitRewriteTest`):** com `10.500` blocos distintos por console sob orçamento reduzido de `4 MiB`, tanto `GekkoJit` quanto `Arm11Jit` compilaram `> 10.000` blocos com **`0` colisões** de tabela, descartaram `> 9.000` blocos por LRU mantendo `codeBudgetUsedBytes ≤ 4 MiB` e confirmaram contadores vivos subindo e descendo sem atingir o antigo teto de `2.048`.

### 2. Matriz de ajuste JVM para 4 núcleos (`i3-8100` 4C/4T)

Medida em **9 processos JVM novos e independentes** executando a mesma carga (`1.200` blocos multi-página + laço quente com chamada folha inlineada, compilação assíncrona ativa, `201 + 201` superblocos compilados e `0` descartes de fila):

| `-XX:CICompilerCount` | `-XX:ReservedCodeCacheSize` | `-Dtouemu.jit.compileThreshold` | Aquecimento | **GC Working Set** (`% 486 MHz`) | **GC Laço Quente** | **3DS Working Set** (`% 268 MHz`) | **3DS Laço Quente** | CodeCache usado | Metaspace |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `2` | `240m` | `32` | `487 ms` | **`68,0 MIPS` (`14,0%`)** | `1.865,2 MIPS` | `47,7 MIPS` (`17,8%`) | `528,8 MIPS` | `3,6 / 240 MiB` | `3,3 MiB` |
| `3` | `240m` | `32` | `495 ms` | `48,4 MIPS` (`10,0%`) | `1.083,7 MIPS` | `47,4 MIPS` (`17,7%`) | `840,9 MIPS` | `3,8 / 240 MiB` | `3,3 MiB` |
| `4` | `240m` | `32` | `554 ms` | `51,1 MIPS` (`10,5%`) | `1.749,7 MIPS` | `32,1 MIPS` (`12,0%`) | `768,4 MIPS` | `3,8 / 240 MiB` | `3,3 MiB` |
| `2` | `128m` | `32` | `389 ms` | `40,5 MIPS` (`8,3%`) | `1.292,1 MIPS` | `38,5 MIPS` (`14,4%`) | `756,4 MIPS` | — | `3,4 MiB` |
| **`2` (adotado)** | **`384m` (adotado)** | **`32` (adotado)** | **`369 ms`** | `55,7 MIPS` (`11,5%`) \* | **`3.309,7 MIPS`** | **`58,3 MIPS` (`21,7%`)** \* | `732,7 MIPS` | `3,5 / 384 MiB` | **`3,3 MiB`** |
| `2` | `240m` | `16` | `404 ms` | `56,8 MIPS` (`11,7%`) | — | `42,4 MIPS` (`15,8%`) | `918,5 MIPS` | — | `3,4 MiB` |
| `2` | `240m` | `48` | `438 ms` | `59,0 MIPS` (`12,1%`) | — | `27,3 MIPS` (`10,2%`) | — | — | — |
| `2` | `240m` | `64` | `499 ms` | `52,3 MIPS` (`10,8%`) | — | `51,3 MIPS` (`19,1%`) | — | — | — |
| `2` | `240m` | `96` | `479 ms` | `60,5 MIPS` (`12,4%`) | — | `42,8 MIPS` (`16,0%`) | — | — | — |

\* Em regime C2 estabilizado (`8.000` passes com a combinação adotada `CI=2 CC=384m T=32`): **`87,2 MIPS` (`17,9%`)** no GameCube e **`70,9 MIPS` (`26,5%`)** no 3DS.

- **Decisão aplicada nos launchers (`ui/pom.xml`):**
  1. **`-XX:CICompilerCount=2` (1 C1 + 1 C2):** em 4 núcleos / 4 threads, elevar para `3` ou `4` gera contenção direta com Emulação, GPU, Áudio e `TouEmu-JIT` (`CI=4` reduziu `3DS_WS` em **`-33%`** e `GC_WS` em **`-25%`**, além de aumentar o aquecimento para `554 ms`).
  2. **`-XX:ReservedCodeCacheSize=384m`:** reserva espaço virtual suficiente para até `96 MiB` de classes JIT compiladas pelo HotSpot C2 sem despejos prematuros do Code Cache (sem aumentar o RSS enquanto não usado) e entregou o menor tempo de aquecimento (`369 ms`).
  3. **`-Dtouemu.jit.codeBudgetMiB=96` e `-Dtouemu.jit.compileThreshold=32`:** elimina definitivamente a saturação em `2.048` blocos (observada em 15 s no despejo do Vigia em *Luigi's Mansion*) mantendo equilíbrio ótimo entre latência de primeira compilação e descarte LRU limpo.

### 3. Nota honesta de teto arquitetural em Java e próximos gargalos (Marco A3)

- **Onde o JIT em Java já sobra (`> 300%`):** laços internos quentes inteiros com chamadas folha inlineadas atingem **`2.005–3.310 MIPS`** no GameCube (`412%–681%` de `486 MHz`) e **`876–1.184 MIPS`** no 3DS (`326%–441%` de `268,12 MHz`).
- **Teto medido em conjuntos largos de código (`~71–87 MIPS`):** em workloads que percorrem centenas de superblocos distintos por quadro sem permanecer em um único laço, o despacho megamórfico `invokevirtual` sobre centenas de classes ocultas + instruções de ponto flutuante ainda interpretadas (`FPU`/`psq_l`/`psq_st` no Gekko e `VFPv2` no ARM11) estabiliza em **`~87 MIPS` (`18%` de `486 MHz`)** no GameCube e **`~71 MIPS` (`27%` de `268,12 MHz`)** no 3DS sob `i3-8100`.
- **Gargalo imediato confirmado pelo despejo real do usuário (alvo do Marco A3):** no menu de *Luigi's Mansion*, a thread de emulação travou `> 5 s` em `FlipperGpu.drawPrimitives → decodeTextureToArgb → decodeTextureBytes` gerando **`171,4 MiB/s`** de alocação; e no 3DS (*Pokémon X*), a CPU emulada já fica ociosa boa parte do quadro enquanto `y2r:u` e `DisplayTransfer`/`TextureCopy` dominam o custo por quadro. Medições ao vivo em *Luigi's Mansion* e *Pokémon X* pós-Marco A2 ficam pendentes até a validação do usuário com as ROMs locais.

## Roadmap Mestre — Marco A1: Vigia de travamento (5 s), telemetria periódica (memória/VMA/JIT/caches) e diagnóstico opcional

Implementado em **28 de dezembro de 2026** (hardware de teste: `i3-8100` 4C/4T + `AMD Radeon RX 580 2048SP` / `RADV POLARIS10`, Vulkan `1.4.318`, Linux Mint 22.3, `OpenJDK 27.0.1.0.3`):

- **Custo zero no laço quente:** a amostragem periódica de 5 s (`Heap`, `Metaspace`, `Code Cache`, GC, taxa de alocação em MiB/s via `ThreadMXBean`, classes ocultas do JIT, `vmaGetHeapBudgets` cacheado na thread Vulkan, tamanhos de caches GPU e estado de filas/travas) roda na thread daemon de prioridade mínima `TouEmu-Vigia`, sem alocações nem bloqueios na thread de emulação ou na EDT do Swing.
- **Baseline de telemetria observada na RX 580 (Vulkan 1.4.318, `marco_a1_probe.dol` / `marco_a1_probe.3dsx`):**
  - **GameCube Vulkan:** `VMA alocs=7, blocos=3, alocado=57,3 MiB / blocos=96,0 MiB (orçamento 12.924,6 MiB)`, `Caches GPU: texturas=0, shaders=5, pipelines=0`, `Code Cache 6,2/240 MiB`, `Metaspace 11,1 MiB`, `Classes JIT ocultas ativas=1`.
  - **3DS Vulkan:** `VMA alocs=7, blocos=3, alocado=53,8 MiB / blocos=96,0 MiB (orçamento 12.924,6 MiB)`, `Caches GPU: texturas=0, shaders=8, pipelines=2`, `Code Cache 7,0/240 MiB`, `Metaspace 12,3 MiB`, `Classes JIT ocultas ativas=2`.
- **Launchers e diagnóstico opcional:** `-XX:+HeapDumpOnOutOfMemoryError` e módulo `jdk.jfr` incluídos nos instaladores `.deb` (`40,40 MiB`) e `.exe`; gravação contínua JFR opcional via `--diag-jfr` ou **Preferências → Desempenho → Gravação contínua JFR**; linha de comando opcional com `-Xlog:gc*` documentada em [INSTALADORES.md](INSTALADORES.md).

## Ciclo Precisão & Relógio GC/3DS — Marco 2: Relógio fiel ao hardware (`486 MHz` / `268,12 MHz`), MIPS reais e otimizações de JIT

Medido em **27 de dezembro de 2026** no hardware de teste (`Intel Core i3-8100` 4C/4T @ 3,60 GHz, `AMD Radeon RX 580 2048SP` 8 GB com `RADV POLARIS10` / Vulkan 1.4.318, Linux Mint 22.3, `OpenJDK 27.0.1.0.3`), com **Modo Desenvolvedor DESLIGADO** e **CPI = 1,0** (único parâmetro configurável frente ao hardware real, via `-Dtouemu.cpi.gc` e `-Dtouemu.cpi.3ds`; **nenhuma opção reduz ciclos por quadro**).

### Modelo de relógio e fórmula da porcentagem de velocidade

- **Nintendo GameCube (`ConsoleClock.gameCube`):**
  - Clock real da CPU Gekko: **`486.000.000 Hz` (`486 MHz`)**; `Timebase` e `Decrementer` derivados diretamente dos ciclos executados na razão exata **`ciclos / 12` (`40,5 MHz`)** (verificada nos benchmarks: `486.486.000 / 40.540.500 = 12,0000`).
  - Orçamento real por quadro: **`8.108.100 ciclos/quadro`** em NTSC (`60000/1001 ≈ 59,94006 Hz` → `675.675` ticks de TB/quadro) e **`9.720.000 ciclos/quadro`** em PAL (`50,0 Hz` → `810.000` ticks de TB/quadro), divididos em 15 fatias coerentes com VI, DSP, DVD e áudio.
  - Alvo de 100% com `CPI = 1,0`: **`486,00 MIPS` efetivos**.
- **Nintendo 3DS (`ConsoleClock.n3ds`):**
  - Clock real da CPU ARM11 MPCore: **`268.123.480 Hz` (`268,12 MHz`)**; `SystemTick` derivado continuamente dos ciclos executados (acumulador fracionário de `4.468.724,666...` ciclos/quadro → exatamente `268.123.480` ticks em 60 quadros).
  - Alvo de 100% com `CPI = 1,0`: **`268,12 MIPS` efetivos**.
- **Conta da porcentagem de velocidade exibida na barra de status:**

$$\text{Velocidade (\%)} = \frac{\text{MIPS efetivos}}{\text{Clock real (MHz)} / \text{CPI}} \times 100 = \frac{\text{Tempo emulado}}{\text{Tempo de parede}} \times 100$$

> **Nota sobre comparação com marcos anteriores:** os benchmarks anteriores do GameCube (`~74–84 FPS`) usavam um teto artificial de `500.000` instruções/quadro (`~30 MHz`, 16,2× abaixo do Gekko real). A partir do Marco 2, o orçamento é **100% fiel ao hardware real** (`8,108M` ciclos/quadro no GameCube e `4,469M` ciclos/quadro no 3DS), priorizando precisão absoluta sobre fluidez artificial.

### Desempenho real medido (Antes vs. Depois das otimizações de JIT — DevMode OFF, Vulkan RX 580)

| Console / Cenário (ROM externa ao Git) | Fase JIT | Tempo parede (`emu`) | FPS real | **Velocidade (%)** | **MIPS efetivos** (conta) | MIPS ativos (sem idle) | Blocos JIT | Fallbacks interp. | Taxa de ligação |
| --- | --- | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: |
| **GameCube** · *Luigi's Mansion* (`q 30..90`, `60 q`, `486 MHz`) | Antes (Marco 2 base) | `5,916 s` (`1,001 s`) | `10,14` | **`16,92%`** | `82,23` (`82,23 / 486,00`) | `52,60` (`36,0% idle`) | `512` (teto) | `9.029.870` | `57,0%` |
| **GameCube** · *Luigi's Mansion* (`q 30..90`, `60 q`, `486 MHz`) | **Depois (JIT Marco 2)** | **`4,340 s`** (`1,001 s`) | **`13,82`** | **`23,06%` (+36,3%)** | **`112,08`** (`112,08 / 486,00`) | **`71,69`** (`36,0% idle`) | `2.048` | **`2.473.514` (-72,6%)** | **`78,2%` (+21,2 pp)** |
| **3DS** · *Pokémon X* boot ativo (`q 0..20`, `20 q`, `268,12 MHz`) | Antes (Marco 2 base) | `1,867 s` (`0,333 s`) | `10,71` | **`17,85%`** | `47,87` (`47,87 / 268,12`) | `10,07` (Core 0) | `398` | `1.028.997` | `91,9%` |
| **3DS** · *Pokémon X* boot ativo (`q 0..20`, `20 q`, `268,12 MHz`) | **Depois (JIT Marco 2)** | **`1,341 s`** (`0,333 s`) | **`14,92`** | **`24,87%` (+39,3%)** | **`66,67`** (`66,67 / 268,12`) | **`14,03`** (Core 0) | `1.680` | **`143.887` (-86,0%)** | `91,8%` |
| **3DS** · *Pokémon X* estável (`q 20..60`, `40 q`, `268,12 MHz`) | Antes (Marco 2 base) | `1,317 s` (`0,667 s`) | `30,37` | **`50,62%`** | `135,73` (`135,73 / 268,12`) | `1,35` (Core 0) | `512` (teto) | `1.177.042` | `91,8%` |
| **3DS** · *Pokémon X* estável (`q 20..60`, `40 q`, `268,12 MHz`) | **Depois (JIT Marco 2)** | **`0,839 s`** (`0,667 s`) | **`47,67`** | **`79,44%` (+56,9%)** | **`213,01`** (`213,01 / 268,12`) | `2,12` (Core 0) | `2.048` | **`195.281` (-83,4%)** | `91,9%` |

### Otimizações de JIT aplicadas e custo do Modo Desenvolvedor

- **Otimizações de `GekkoJit` e `Arm11Jit` (validadas diferencialmente bit-a-bit contra os interpretadores em `Marco2ClockAndJitTest`):**
  1. **Ampliação de capacidade e blocos maiores:** cache de `32.768` entradas, blocos de até `128` instruções, `COMPILE_THRESHOLD = 48`, teto de `2.048` classes compiladas e `MIN_JIT_BLOCK_INSNS = 2`; `Arm11Jit` compartilhado entre Core 0, Core 1 e todas as worker threads (evitando recompilar os mesmos blocos em cada thread).
  2. **Compilação nativa de auto-laços (self-loops) em bytecode JVM:** blocos com salto condicional de volta ao próprio início executam todas as iterações dentro de um único método compilado `Block.run(cpu, gpr, mem, budget)` até sair do laço ou esgotar o orçamento seguro (respeitando `DEC`, `idle skip` e `SMC`), eliminando a saída de método a cada iteração.
  3. **Cobertura ampliada de instruções em bytecode:** `bc`, `blr`, `mfspr/mtspr LR/CTR`, `slw`/`srw`/`sraw`/`srawi`/`rlwimi`, `lbzx`/`lhzx`/`lhax`/`stbx`/`sthx` no `GekkoJit` (além de pular checagem SMC intra-bloco em blocos somente-leitura e manter `hasDecHandler` cacheado em `GameCubeMemory`); `B`/`BL` condicional, `BX Rm`, ALU com shift imediato (`LSL`/`LSR`/`ASR`/`ROR`), `CMN`, `TST`, `MUL`/`MLA`, `LDR`/`STR`/`LDRB`/`STRB` com pré/pós-indexação, writeback e registrador de deslocamento no `Arm11Jit`.
- **Custo do Modo Desenvolvedor (medido em *Luigi's Mansion*, `q 30..90`):**
  - **Desligado:** `4,340 s` (`13,82 FPS`, `23,06%`, `112,08 MIPS` efetivos) — caminho quente livre de histograma e rastreamento por instrução.
  - **Ligado (amostragem 1-a-cada-64 blocos + cauda de 32 instr. no fim do quadro):** `4,227 s` (`14,19 FPS`, `23,68%`, `115,08 MIPS` efetivos) — diferença dentro da variância normal (~2,6%), confirmando custo desprezível tanto desligado quanto ligado.
- **Gargalo restante documentado com honestidade:** com o clock fiel de `486 MHz` no GameCube (`CPI = 1,0`), o `i3-8100` atinge **`23,06%` (`112,08 MIPS`)** em *Luigi's Mansion* porque `2.048` blocos já atingem o teto de classes compiladas e instruções de ponto flutuante (`lfs`/`psq_l`/FPU) e encadeamento entre blocos distintos ainda retornam ao dispatcher Java; no 3DS em regime estável (*Pokémon X*), já alcança **`79,44%` (`213,01 MIPS` / `47,67 FPS`)**.

### Atualização — Marco 3 (3DS: interrupções GSP 3dbrew, `TriggerCmdReqQueue` FIFO e despertar direcionado de eventos)

Medido em **28 de dezembro de 2026** no mesmo hardware (`i3-8100`, `RX 580` Vulkan 1.4.318, DevMode OFF, `CPI = 1,0`, relógio real `268,123480 MHz`):

| Cenário 3DS (*Pokémon X*, ROM externa ao Git) | Marco 2 → Marco 3 (Tempo parede / `emu`) | FPS real | **Velocidade (%)** | **MIPS efetivos** | Trabalho gráfico (`draws` / `xfers`) |
| --- | --- | ---: | ---: | ---: | --- |
| Boot ativo (`q 0..20`, `20 q`) | `1,341 s` → `1,844 s` (`0,333 s`) | `14,92` → `10,84` | `24,87%` → `18,07%` | `66,67` → `48,46` | `114 / 12` → **`324 / 28` (+184% draws, +133% xfers)** |
| Regime estável (`q 20..60`, `40 q`) | `0,839 s` → **`0,581 s`** (`0,667 s`) | `47,67` → **`68,87`** | `79,44%` → **`114,78%` (+44,5%)** | `213,01` → **`307,75`** | `1.440 / 52` → **`3.844 / 108` (+167% draws, +108% xfers)** |

- **Por que o regime estável superou `100%` (e o boot ficou mais pesado em draws):** ao corrigir os IDs permutados (`PPF=4`, `P3D=5`, `DMA=6`), remover o sono artificial ao acordar do evento GSP e eliminar despertares espúrios em `WaitSynchronizationN`, *Pokémon X* passou a concluir **100%** das interrupções `PSC0`/`PSC1`/`PPF`/`P3D` sem girar esperando sinais trocados — iniciando a renderização completa das duas telas já nos primeiros 20 quadros e atingindo **`114,78%`** em regime estável com mais que o dobro de chamadas de desenho.

### Atualização — Marco 4 (3DS: `ArbitrateAddress` 0..4, bloqueio real sem polling e escalonador preemptivo por prioridade/afinidade)

Medido em **28 de dezembro de 2026** no mesmo hardware (`Intel Core i3-8100`, `RX 580` Vulkan 1.4.318, **DevMode OFF**, `CPI = 1,0`, relógio exato `268,123480 MHz`, zero underclocking):

| Cenário 3DS (*Pokémon X*, ROM externa ao Git) | Marco 3 → Marco 4 (Tempo parede / `emu`) | FPS real | **Velocidade (%)** | **MIPS efetivos** (conta) | Instruções ativas (`dInsns`) | Trabalho gráfico (`draws` / `xfers`) |
| --- | --- | ---: | ---: | --- | ---: | --- |
| Boot ativo (`q 0..20`, `20 q`) | `1,844 s` → **`1,423 s`** (`0,333 s`) | `10,84` → **`14,05`** | `18,07%` → **`23,42%` (+29,6%)** | `48,46` → **`62,79`** (`62,79 / 268,12`) | `19.929.189` (`link 92,0%`) | `324 / 28` → **`422 / 30` (+30% draws)** |
| Regime estável (`q 20..80`, `60 q` = `1,000 s`) | `0,581 s` (`40 q`) → **`0,815 s`** (`60 q`) | `68,87` → **`73,64`** | `114,78%` → **`122,73%` (+6,9%)** | `307,75` → **`329,06`** (`329,06 / 268,12`) | **`4.272.637`** (`link 91,6%`) | **`5.702 / 150`** (`dSysTick=268.123.480` exatos) |

- **Eliminação completa do polling de núcleo:** em 120 quadros de *Pokémon X* (DevMode ON: `3,84 s` / `31,25 FPS`), `Worker #2` (`srv:notif`) executou apenas **`150`** instruções e `Worker #3` (`apt:notif`/`apt:resume`) apenas **`517`** instruções; quando todas as threads estão legitimamente bloqueadas em `ArbitrateAddress`/`WaitSync1`/`WaitSyncN`, o escalonador avança `SystemTick` em O(1) até o próximo prazo ou VBlank sem desperdiçar um único ciclo de CPU do host, entregando **`122,73%`** de velocidade real com `268.123.480` ticks/s exatos.

### Atualização — Marco 5 (Empacotamento LWJGL por plataforma, `-Dsun.java2d.opengl=true` vs. XRender e G1GC vs. ZGC geracional)

Medido em **28 de dezembro de 2026** no mesmo hardware (`Intel Core i3-8100` 4C/4T @ 3,60 GHz, `AMD Radeon RX 580 2048SP` 8 GB / `RADV POLARIS10` Vulkan 1.4.318, Linux Mint 22.3, `OpenJDK 27.0.1.0.3`), com **DevMode OFF**, **Vulkan 2×** e relógios exatos de hardware (`486 MHz` no GameCube; `268,123480 MHz` no 3DS; `CPI = 1,0`).

#### 1. Comparação G1GC vs. ZGC geracional (com JFR `jdk.GCPhasePause`, `-Xmx2g` e `-Xmx3g`)

| Console / Cenário (ROM externa ao Git) | Configuração GC / Heap | FPS real | **Velocidade (%)** | **1% mais lento** (`p99/máx`) | Pausas JFR (`qtd` / total / **máx**) | Heap em uso | **RSS pico (SO)** |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| **GameCube** · *Luigi's Mansion* (`20 + 50 q`) | `G1GC -Xmx2g` | `10,46` | `17,45%` | `4,09 FPS` (`244,47 ms`) | `6` / `54,07 ms` / `23,16 ms` | `132 MiB` | `350,8 MiB` |
| **GameCube** · *Luigi's Mansion* (`20 + 50 q`) | **`G1GC -Xmx3g` (adotado)** | **`10,61`** | **`17,70%`** | **`6,56 FPS` (`152,39 ms`)** | `5` / `30,22 ms` / **`9,61 ms` (-58,5%)** | `133 MiB` | `363,2 MiB` |
| **GameCube** · *Luigi's Mansion* (`20 + 50 q`) | `ZGC geracional -Xmx2g` | `9,43` | `15,73%` (`-9,8%`) | `5,39 FPS` (`185,61 ms`) | `5` / `0,048 ms` / `0,012 ms` | `160 MiB` | `396,2 MiB` |
| **GameCube** · *Luigi's Mansion* (`20 + 50 q`) | `ZGC geracional -Xmx3g` | `10,48` | `17,48%` | `5,96 FPS` (`167,67 ms`) | `0` / `0,000 ms` / `0,000 ms` | `204 MiB` | `406,8 MiB` |
| **3DS** · *Pokémon X* (`20 + 80 q`) | `G1GC -Xmx2g` | **`84,29`** | **`140,48%`** | `33,12 FPS` (`30,19 ms`) | `9` / `73,08 ms` / `16,45 ms` | `189 MiB` | `414,3 MiB` |
| **3DS** · *Pokémon X* (`20 + 80 q`) | **`G1GC -Xmx3g` (adotado)** | `79,93` | `133,21%` | `33,42 FPS` (`29,92 ms`) | `10`\* / `77,38 ms` / `13,72 ms` | `223 MiB` | `409,8 MiB` |
| **3DS** · *Pokémon X* (`20 + 80 q`) | `ZGC geracional -Xmx2g` | `83,66` | `139,43%` | **`35,73 FPS` (`27,98 ms`)** | `5` / `0,066 ms` / `0,022 ms` | `298 MiB` | `470,9 MiB` |
| **3DS** · *Pokémon X* (`20 + 80 q`) | `ZGC geracional -Xmx3g` | `76,42` | `127,36%` | `21,36 FPS` (`46,81 ms`) | `5` / `0,048 ms` / `0,014 ms` | `265 MiB` | `507,0 MiB` |

\* No 3DS com `G1GC -Xmx3g`, todas as `10` pausas ocorreram durante os 20 quadros de aquecimento; durante a janela medida de 80 quadros houve **`0` pausas de GC**.

- **Decisão fundamentada nos launchers (`ui/pom.xml`):**
  1. **Manter G1GC (`-XX:+UseG1GC -XX:MaxGCPauseMillis=10 -XX:ParallelGCThreads=2 -XX:ConcGCThreads=1`) e elevar o teto de heap para `-Xmx3g`:** em 4 núcleos (`i3-8100`), o ZGC geracional entrega pausas sub-milissegundo (`≤ 0,022 ms`), porém suas barreiras de carga consomem mais CPU (queda de `-9,8%` em `-Xmx2g` no GameCube e `-4,4%` em `-Xmx3g` no 3DS) e `+45` a `+100 MiB` a mais de RSS, enquanto elevar o G1GC de `2 GiB` para **`3 GiB`** cortou a maior pausa do GameCube em **`-58,5%`** (`23,16 ms → 9,61 ms`), subiu o `1% mais lento` de `4,09` para **`6,56 FPS`** e entregou a maior velocidade no GameCube (`17,70%`).
  2. **Compatibilidade entre JDK 21 (CI) e JDK 24+/27:** no OpenJDK 21 (runtime Temurin embarcado pelo `jpackage`), o ZGC geracional exige `-XX:+UseZGC -XX:+ZGenerational`, flag que foi removida e causa falha de inicialização no OpenJDK 24+/27 (`Unrecognized VM option 'ZGenerational'`). O G1GC com `-Xmx3g` funciona sem alterações em JDK 17, 21, 24 e 27.

#### 2. Avaliação da remoção de `-Dsun.java2d.opengl=true` (Linux)

| Configuração Java2D (Linux headless, `OpenJDK 27.0.1.0.3`, RX 580) | Blit `640×480 → 1280×960` (`ms/q`, 180 q) | Inicialização Vulkan (`VkContext`) | Inicialização OpenGL (`GlContext`) |
| --- | ---: | ---: | ---: |
| Com `-Dsun.java2d.opengl=true` (anterior) | `2,325 ms/q` | `443,6 ms` | `130,8 ms` |
| **Sem `-Dsun.java2d.opengl=true` (atual; launcher usa `-Dsun.java2d.xrender=true`)** | **`2,309 ms/q`** | `476,9 ms` | **`125,8 ms`** |

- **Decisão:** `-Dsun.java2d.opengl=true` foi removido de `Main.java` e substituído por **`-Dsun.java2d.xrender=true`** no perfil `jpackage-linux` (`ui/pom.xml`). A medição confirma desempenho idêntico no blit 2D sem o risco conhecido de contenção GLX/Mesa/Wayland contra os contextos EGL/Vulkan do LWJGL. *Nota honesta:* a renderização visual da janela Swing sob XRender em monitor X11/Wayland ao vivo fica marcada como **não verificada** neste ambiente sem `DISPLAY`.

#### 3. Redução de tamanho por perfis LWJGL específicos da plataforma (`ui/pom.xml`)

| Artefato Linux x86-64 | Antes (LWJGL 4 plataformas no mesmo JAR) | Depois (perfil `lwjgl-linux-x64`) | Redução |
| --- | ---: | ---: | ---: |
| Fat JAR (`ui-0.1.0-jar-with-dependencies.jar`) | `35.388.824 B` (`33,75 MiB`) | **`21.669.686 B` (`20,67 MiB`)** | **`-38,8%` (`-13,08 MiB`)** |
| Instalador `.deb` (`touemu_0.1.0-1_amd64.deb`) | `~53 MiB` | **`42.015.330 B` (`40,07 MiB`)** | **`-24%`** |
| Nativos LWJGL de outras plataformas no JAR | 18 artefatos (`windows`, `linux-arm64`, `windows-arm64`) | **`0`** | **`-100%`** |

### Fechamento — Marco 6 (Resumo consolidado do ciclo Precisão & Relógio GC/3DS e gargalos restantes para jogabilidade)

| Eixo | Linha de base do ciclo (relógio real `CPI = 1,0`) | Estado no Marco 6 (`org.emu`, Vulkan RX 580, DevMode OFF) | Gap honesto até jogabilidade real (`100%`) |
| --- | --- | --- | --- |
| **GameCube** (*Luigi's Mansion*, `486 MHz` reais) | Tela preta (`DEC` `1/6,27M`); após corrigir `DEC`: `16,92%` (`82,23 effMIPS`) | **`17,7–23,1%`** (`112,08 effMIPS`, `G1 -Xmx3g` pausa máx `9,61 ms`, razão `TB = 12,0000` exata) | **Não jogável:** faltam **`~4,3×`** de ganho em CPU Gekko para atingir `100%` (`486 MIPS`) no `i3-8100` (compilar FPU/paired-singles no `GekkoJit`, encadeamento direto entre blocos distintos, remover teto de `2.048` classes) + `EFB→Tex` sem readback síncrono e DSP AX/JAudio completo. |
| **3DS** (*Pokémon X*, `268,12 MHz` reais) | `PSC0/PSC1/PPF/P3D` `0` atendidas + polling em `ArbitrateAddress`; boot `17,85%`, estável `50,62%` | Boot **`23,42%`** (`62,79 effMIPS`), menus estáveis **`122,7–140,5%`** (`329+ effMIPS`, `0` polling, `0` IRQs GSP perdidas); **cenas 3D comerciais `~7 FPS` e tela preta** (validação do usuário) | **Não jogável:** faltam execução de bytecode de **Geometry Shader (`GSH`, `0x280..0x2AF`)** no PICA200 (causa da tela preta em cenas 3D) e aceleração do `Arm11Jit` (VFPv2/encadeamento) + renderização PICA200 nas cenas 3D comerciais para sustentar `100%` (`30–60 FPS`). |
| **Empacotamento & JVM** | JAR `33,75 MiB` (4 SOs LWJGL), `.deb` `~53 MiB`, `-Xmx2g`, `-Dsun.java2d.opengl=true` | JAR **`20,67 MiB` (`-38,8%`)**, `.deb` **`40,07 MiB` (`-24%`)**, `G1 -Xmx3g`, `-Dsun.java2d.xrender=true`, `THIRD-PARTY-NOTICES.md` + smoke tests CI em `.deb`/`.exe`/`.apk` | Execução do `.exe` Windows, build NDK de `.apk` Android e sessão visual XRender ao vivo aguardam validação no CI / hardware do usuário. |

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

## 0.6. Otimização 3D (Cutscenes e Mapa/Mundo) — Marco 1: Telemetria de 9 etapas, cenas problemáticas e linha de base JFR

Medida em **26 de dezembro de 2026** no hardware de referência (`Intel Core i3-8100 3.60 GHz` 4C/4T, **`AMD Radeon RX 580 2048SP`** / `Mesa radeonsi ACO`, `15,6 GiB RAM`, `Linux Mint 22.3` kernel `7.0.0-56-generic`, `OpenJDK 27.0.1.0.3`, `-Xmx2g -XX:+UseG1GC -XX:MaxGCPauseMillis=10`) com o novo coletor de **9 etapas por quadro** (`FrameStageMetrics` + `FrameStageCollector` + `GlContext` com consultas assíncronas `GL_TIME_ELAPSED`) e gravação **JFR** (`-XX:StartFlightRecording=settings=profile`).

> **Nota sobre `async-profiler`:** o utilitário `asprof` / `async-profiler` não está instalado neste sistema; a perfilagem de linha de base foi executada com **JFR do OpenJDK 27** (`jfr view hot-methods`).

### Linha de base das 9 etapas por quadro (consoles 3D na RX 580 + OpenGL 3.3+)

| Jogo real (externo ao Git) | Quadros | FPS médio | 1% lento (`p99` / `máx`) | Picos >2× | CPU (`ms/q`) | Cmd GPU (`ms/q`) | **GPU real*** (`GL_TIME_ELAPSED`) | Texturas (`méd`/`máx`) | Shaders (`méd`/`máx`) | Readback FB (`méd`/`máx`) | Áudio / GC / Apres. (`ms/q`) | Principal culpado automático (média / picos >2×) |
| --- | --- | ---: | --- | ---: | ---: | ---: | ---: | --- | --- | --- | --- | --- |
| **GameCube** · *Luigi's Mansion* | 60+240 | **86,76** | `20,60` (`46,4` / `49,2 ms`) | **6 / 240 (2,50%)** | **5,82** (51,7%) | **4,01** (35,6%) | **`0,183 ms`** (1,6%) | 0,01 / 2,23 ms | 0,00 / 0,48 ms | **1,21 / 5,59 ms** (10,8%) | 0,05 / 0,01 / 0,13 | **CPU** na média (`5,82 ms/q`) e nos picos >2× (`37,20 ms/q`, 81,7%); JFR: `executeEfbCopy` + `presentXfbYuy2` = **33,0% da CPU** |
| **3DS** · *Pokémon X* | 30+180 | **132,50** | `35,11` (`26,3` / `28,5 ms`) | **0 / 180 (0,00%)** | 2,30 (31,6%) | **4,83** (66,4%) | **`0,050 ms`** (0,7%) | 0,03 / 4,46 ms | 0,00 / 0,14 ms | 0,00 / 0,00 ms | 0,04 / 0,00 / 0,07 | **Comandos GPU** na média (`4,83 ms/q`, 66,4%, máx `19,40 ms`) |
| **N64** · *Zelda: Ocarina of Time* | 120+600 | **76,29** | **`16,72`** (`42,3` / `108,4 ms`) | **41 / 600 (6,83%)** | **8,63** (66,8%) | **2,77** (21,4%, máx `75,8 ms`) | **`0,421 ms`** (3,3%) | **1,01 / 9,85 ms** (7,8%) | 0,00 / 0,69 ms | 0,40 / 3,15 ms (3,1%) | 0,02 / 0,01 / 0,08 | **CPU** na média (`8,63 ms/q`, 66,8%) e nos picos >2× (`18,20 ms/q`) + **Cmd GPU** (`15,14 ms/q`) + **Texturas** (`5,01 ms/q`) |
| **DS** · *Metroid Prime Hunters* | 120+600 | **203,98** | `37,62` (`22,2` / `35,2 ms`) | **1 / 600 (0,17%)** | **3,82** (81,3%) | 0,45 (9,6%) | **`0,037 ms`** (0,8%) | 0,00 / 0,29 ms | 0,00 / 0,00 ms | 0,24 / 2,59 ms (5,1%) | 0,14 / 0,01 / 0,04 | **CPU** na média (`3,82 ms/q`, 81,3%) e no pico >2× (`34,50 ms/q`, 98,2%) |
| **DS** · *New Super Mario Bros.* | 120+600 | **129,84** | `28,69` (`30,6` / `49,4 ms`) | **1 / 600 (0,17%)** | **5,09** (68,0%) | **1,81** (24,3%) | **`0,020 ms`** (0,3%) | 0,01 / 4,53 ms | 0,00 / 0,00 ms | 0,24 / 1,33 ms (3,3%) | 0,28 / 0,00 / 0,04 | **CPU** na média (`5,09 ms/q`, 68,0%) \| no pico >2×: **Comandos GPU** (`28,86 ms/q`, 58,5%) + Texturas (`4,53 ms`) |

*\* **GPU real (`GL_TIME_ELAPSED`)** é medido de forma assíncrona no relógio de hardware da RX 580 usando um anel de 4 consultas OpenGL (sem stall de pipeline). Os números provam que a **RX 580 fica 96,7% a 99,7% ociosa** (`0,02` a `0,42 ms/q`), confirmando que quase todo o gargalo está na CPU (i3-8100), na tradução de comandos gráficos, nas cópias EFB/XFB e no envio de texturas.*

### Principais métodos quentes no JFR (`jfr view hot-methods`, linha de base Marco 1)

- **GameCube (*Luigi's Mansion*):** `FlipperGpu.executeEfbCopy` (**17,39%**) + `GameCubeConsole.presentXfbYuy2` (**15,58%**) = **32,97% da CPU** apenas convertendo EFB→XFB YUY2→ARGB na CPU após `GlFramebuffer.readArgb`, somados a `GekkoJit.executeBlock` (15,22%) e `GekkoCpu.execBc` (7,25%).
- **3DS (*Pokémon X*):** `N3dsMemory.getOrAllocPage` (**18,13%**), `Arm11Cpu` (`execDecodedArm` 9,38% + `execDataProc` 6,88% + `execLdmStm` 4,38% + `execSingleTransfer` 3,13%), `Pica200Gpu` (`blitGspScreen` 5,63% + `readPixel` 5,00% + `drawPrimitives` 3,75% + `fillMemoryRegion` 3,13% + `displayTransfer` 3,13%) e `Pica200VertexShader.run` (3,13%).
- **N64 (*Zelda: Ocarina of Time*):** `MipsCpu.execute`/`run`/`dispatch` (**39,62%**) e interpretador **RSP** (`Rsp.runInternal` 15,05% + `RspVectors.products` 9,86% + `RspVectors.execute` 5,36% + `RspVectors.executeRare` 3,81% + `RspVectors.transfer` 3,29% = **37,37%**).
- **DS (*Metroid Prime Hunters* / *NSMB*):** `ArmCpu.executeArm` (18,36% / 17,74%), `ArmCpu.runSlice` (11,72% / 11,51%), `ArmJit.lookupOrDecode` (8,01% / 6,60%), `DsMemory` (17,0% / 11,9%) e `DsVideo` (`drawAffine` 6,04% + `drawSprites` 4,72% no *NSMB*; `captureFrame` 2,93% no *Metroid*).

### Como marcar cenas problemáticas e rodar o benchmark de cena (`--benchmark-scene`)

1. **Durante o jogo na janela desktop:** pressione **`Ctrl+Shift+M`** (ou abra **Emulação → Desempenho → Marcar cena problemática…**), informe uma descrição curta (ex.: `"Cutscene inicial da mansão"` ou `"Mapa Hyrule Field"`). O TouEmu salva em `~/.emulador/cenas-problematicas/<data>_<console>_<slug>/` (fora do repositório Git):
   - `state.bin` (save state exato);
   - `scene.properties` (descrição, console, caminho da ROM, renderizador e resumo do culpado nos últimos 10s);
   - `last10s_frames.csv` (tempos das 9 etapas dos últimos 10 segundos);
   - `inputs.csv` (máscaras de entrada capturadas na janela, se houver).
2. **Painel gráfico em tempo real (opcional):** pressione **`F8`** ou marque **Emulação → Desempenho → Painel de desempenho (gráfico por etapa)** para ver o gráfico empilhado por etapa, linha de tempo real da GPU, linhas de referência `1×` e `2×`, FPS, 1% mais lento, contagem de picos >2× e o culpado ao vivo.
3. **Reproduzir e medir sem interface (gera CSV + texto + culpado):**

```bash
java -Xmx2g -XX:+UseG1GC -XX:MaxGCPauseMillis=10 -Djava.awt.headless=true \
  -jar ui/target/ui-0.1.0-jar-with-dependencies.jar \
  --benchmark-scene ~/.emulador/cenas-problematicas/PASTA_DA_CENA \
  --bios-dir BIOS --warmup 30 --frames 300
```

Opções extras: `--csv /caminho/saida.csv`, `--out /caminho/relatorio.txt`, `--rom /caminho/ROM` (caso a ROM tenha mudado de pasta). O modo `--benchmark` também aceita `--csv` e `--out`.

### Como medir o uso da GPU no Linux (Mesa / `radeonsi` na RX 580)

Para acompanhar uso real da GPU, VRAM, chamadas de desenho e compilações de shaders no driver Mesa (`radeonsi`) da Radeon RX 580 no Linux Mint:

1. **HUD nativo do Mesa (`GALLIUM_HUD`, sem instalar nada extra):**
   ```bash
   GALLIUM_HUD="fps,cpu,GPU-load,VRAM-usage,requested-VRAM,shader-compilations,draw-calls" \
     java -Xmx2g -jar ui/target/ui-0.1.0-jar-with-dependencies.jar
   ```
   *(Para salvar o gráfico em CSV pelo próprio Mesa, adicione `GALLIUM_HUD_DUMP_DIR=/tmp/mesa-hud`.)*
2. **`radeontop` (monitor de terminal em tempo real para placas AMD):**
   ```bash
   sudo apt install radeontop
   radeontop -c -t 100
   ```
   Observe especialmente **Graphics Pipe (`gpu`)**, **VRAM** e **Shader Interpolator**.
3. **`amdgpu_top` (alternativa detalhada com utilização por motor e temperatura/clock)** ou leitura direta do kernel via `sysfs` (sem sudo):
   ```bash
   watch -n 0.5 cat /sys/class/drm/card*/device/gpu_busy_percent
   ```

## 0.7. Otimização 3D (Cutscenes e Mapa/Mundo) — Marco 2: Eliminar travadas e picos

Medido em **26 de dezembro de 2026** no mesmo hardware de referência (`Intel Core i3-8100 3.60 GHz` 4C/4T, **`AMD Radeon RX 580 2048SP`** / Mesa `radeonsi`, `15,6 GiB RAM`, `Linux Mint 22.3`, `OpenJDK 27.0.1.0.3`, `-Xmx2g -XX:+UseG1GC -XX:MaxGCPauseMillis=10 -XX:ParallelGCThreads=2 -XX:ConcGCThreads=1`), comparando diretamente com a linha de base do **Marco 1**:

### Comparativo antes e depois (Marco 1 → Marco 2 na RX 580 + OpenGL 3.3+)

| Jogo real (externo ao Git) | Quadros | FPS médio (M1 → M2) | 1% mais lento (M1 → M2) | Picos >2× (M1 → M2) | Texturas `ms/q` (M1 → M2) | Readback FB `ms/q` (M1 → M2) | Shaders `ms/q` (méd / máx) | Underruns 1× (M1 → M2) | Observação visual / JFR |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| **GameCube** · *Luigi's Mansion* | 60+240 | `86,76` → **`122,98–138,01`** (**+42% a +59%**) | `20,60` → **`25,99–28,85`** | `6/240 (2,50%)` → **`1–3/240 (0,42–1,25%)`** | `0,01` → `0,02` | `1,21` (`máx 5,59`) → **`0,29–0,35`** (`máx 0,92`) | `0,00` / `0,48` | `10` → **`0–2`** | Tela título completa restaurada (`3.562` → **`189.609` px**: mansão, logo, `©2001 Nintendo`, `PRESS START !`); `Vídeo` `5,37` → **`1,52 ms/q` (3,5×)**; **0 GC** no JFR |
| **3DS** · *Pokémon X* (cache quente) | 30+180 | `132,50` → **`179,40`** (**+35,4%**, 299% nativo) | `35,11` → **`30,73`** (`p99 25,2 / máx 32,5 ms`) | **`0/180 (0,00%)`** | `0,03` → `0,07` | `0,00` → `0,22` (PBO ativo com imagem real!) | `0,004` / `0,53` | **`0`** | OpenGL saiu de **0 px (tela preta)** para **`66.240` px** na tela inferior (paridade de cobertura com Software + ETC1/ETC1A4); **0 GC** |
| **N64** · *Zelda: Ocarina of Time* | 120+600 | `76,29` → **`79,33`** (+4,0%) | `16,72` → `15,59` (ZGC: **`23,66`**) | `41/600 (6,83%)` → **`23/600 (3,83%)`** (-44%) | **`1,01` (`máx 9,85`) → `0,03–0,05` (20×–30×!)** | `0,40` (`máx 3,15`) → **`0,11–0,14` (3,5×)** | `0,00` / `0,54` | `115` → **`86`** | Hash de conteúdo TMEM (`FastHash`) + staging persistente eliminou gargalo de texturas; gargalo residual segue 100% em CPU/RSP (Marcos 4–5) |
| **DS** · *Metroid Prime Hunters* | 120+600 | `203,98` → `186,83` (312% nativo) | `37,62` → `37,20` | **`1/600 (0,17%)`** | `0,00` → `0,00` | `0,24` (`máx 2,59`) → **`0,10` (2,4×)** | `0,00` / `0,00` | **`0`** | PBO assíncrono reduziu readback em 2,4×; **0 GC** |
| **DS** · *New Super Mario Bros.* | 120+600 | `129,84` → `115,11` (192% nativo) | `28,69` → `27,20` | `1/600` → `4/600 (0,67%)` | `0,01` → `0,01` | `0,24` (`máx 1,33`) → **`0,10` (2,4×)** | `0,00` / `0,00` | `20` → `18` | Readback 2,4× menor; **0 GC**; gargalo residual em CPU ARM9/2D (Marco 5) |

### Prova por JFR: eliminação do gargalo EFB→XFB e ausência de pausas de GC

- **GameCube (*Luigi's Mansion*, `jfr view hot-methods` após Marco 2):**
  - No Marco 1, `FlipperGpu.executeEfbCopy` (**17,39%**) + `GameCubeConsole.presentXfbYuy2` (**15,58%**) somavam **32,97% da CPU** fazendo conversão YUY2→ARGB após `glReadPixels` síncrono.
  - No Marco 2, com cópia EFB→XFB residente na GPU (`glBlitFramebuffer` em `GameCubeGlBackend.copyEfbToXfbGpu`) + apresentação por **PBO assíncrono com triple buffering**, ambos os métodos **desapareceram da lista de métodos quentes do JFR**, `Vídeo` caiu de `5,37` → **`1,52 ms/q` (3,5× mais rápido)**, `Readback FB` caiu de `1,21` (`máx 5,59 ms`) → **`0,29 ms/q` (`máx 0,92 ms`)**, e o JFR registrou **0 pausas de GC** durante toda a execução.
- **Alocações eliminadas nos laços quentes OpenGL:** adicionamos `GlShaderLibrary.lookupCached(...)` nos backends de **GameCube, 3DS e N64** para consultar o programa especializado em cache **antes** de clonar arrays de registradores (`bpRegs.clone()` / `picaRegs.clone()`), zerando alocações por *draw call* em estado quente.

### Comparação empírica de GC em 4 núcleos (`i3-8100`): G1GC ajustado vs. ZGC Geracional

Testado sem JFR no `OpenJDK 27.0.1.0.3` (`-Xmx2g`), comparando **G1GC ajustado para 4 núcleos** (`-XX:+UseG1GC -XX:MaxGCPauseMillis=10 -XX:ParallelGCThreads=2 -XX:ConcGCThreads=1`) contra **ZGC Geracional** (`-XX:+UseZGC -XX:ConcGCThreads=1`):

| Jogo real (externo ao Git) | G1GC 4-core: FPS / 1% lento | G1GC: Picos >2× / Heap / GC | ZGC Geracional: FPS / 1% lento | ZGC: Picos >2× / Heap / GC |
| --- | --- | --- | --- | --- |
| **GameCube** · *Luigi's Mansion* | `122,98` / **`25,99 FPS`** | `3` / **`78 MiB`** / `0 GC` | `131,12` / `20,60 FPS` | `2` / `148 MiB` / `0 GC` |
| **3DS** · *Pokémon X* | **`179,40`** / `30,73 FPS` | **`0`** / **`98 MiB`** / `0 GC` | `153,76` / **`35,86 FPS`** | **`0`** / `170 MiB` / `0 GC` |
| **N64** · *Zelda: Ocarina of Time* | `79,33` / `15,59 FPS` | `23` / **`88 MiB`** / `1 GC (4 ms)` | **`79,93–85,31`** / **`20,23–23,66 FPS`** | `5–34` / `174 MiB` / `0 GC` |
| **DS** · *Metroid Prime Hunters* | **`186,83`** / **`37,20 FPS`** | **`1`** / **`150 MiB`** / `0 GC` (0 underruns) | `175,90` / `26,95 FPS` | `1` / `250 MiB` / `0 GC` (32 underruns) |
| **DS** · *New Super Mario Bros.* | `115,11` / `27,20 FPS` | **`4`** / **`92 MiB`** / `0 GC` | **`124,94`** / `25,64 FPS` | `9` / `174 MiB` / `0 GC` |

- **Decisão aplicada aos launchers (`ui/pom.xml`):** manter **G1GC ajustado para 4 núcleos** como padrão (`-XX:+UseG1GC -XX:MaxGCPauseMillis=10 -XX:ParallelGCThreads=2 -XX:ConcGCThreads=1 -XX:+TieredCompilation`), pois entrega **0–1 GC**, melhor `1% mais lento` em GameCube e DS (0 underruns em *Metroid* vs. 32 no ZGC devido ao custo de barreiras de carga do ZGC competindo nos 4 núcleos do i3-8100) e **~1,7× menos memória RAM**. Para usuários com 6+ núcleos ou que prefiram priorizar o N64, **ZGC Geracional** segue disponível via `-XX:+UseZGC -XX:ConcGCThreads=1`.

### Aquecimento do JIT (medição fria vs. quente) e AppCDS

- **Medição em *Luigi's Mansion* (GameCube, 60 quadros medidos):**
  - Execução fria (`--warmup 0`): `109,17 FPS`, **`1% mais lento 12,93 FPS` (`máx 77,32 ms`, 2 picos >2×)**.
  - Após aquecimento (`--warmup 30`): **`224,10 FPS`**, **`1% mais lento 143,81 FPS` (`máx 6,95 ms`, 0 picos >2×)** — **redução de 11,1× no pior quadro inicial**.
- **Solução aplicada (`EmulatorWindow.warmup3dConsoleIfEnabled`):** ao abrir um jogo de DS, N64, GameCube ou 3DS no desktop, o TouEmu captura o estado inicial, executa um aquecimento silencioso limitado (até **12 quadros ou 250 ms**, com áudio descartado) para aquecer HotSpot C2 + cache de shaders/PBO e **restaura exatamente o estado inicial** antes do primeiro quadro exibido ao jogador (pode ser desligado com `-Dtouemu.jit.warmup=false`).
- **AppCDS:** já medido na seção 0.1 no OpenJDK 27 (`51,4 ms` sem AppCDS vs. `54,6 ms` com AppCDS, `-6,2%`); mantido desativado porque o CDS padrão da JVM já cobre as classes da plataforma.

### Gargalos restantes (honestidade técnica para os Marcos 3–5)

- **N64 (*Zelda: Ocarina of Time*):** mesmo com `Texturas` 20×–30× mais rápido (`0,03–0,05 ms/q`) e `Readback FB` 3,5× mais rápido (`0,11 ms/q`), os **23 picos >2×** e o `1% mais lento` (`15,59–23,66 FPS`) vêm do **interpretador RSP + VR4300 na CPU** (alvos dos Marcos 4 e 5: HLE de microcódigos/vértices na GPU + thread separada/JIT).
- **DS (*New Super Mario Bros.* / *Metroid*):** picos residuais vêm da CPU ARM9 e renderização 2D (Marco 5).
- **Compatibilidade comercial (*Luigi's Mansion* e *Pokémon X*):**
  - *Luigi's Mansion* agora renderiza a tela de título 3D completa (mansão, logo, `©2001 Nintendo` e `PRESS START !` limpos sem caixas pretas) a **123–138 FPS**; porém, avançar após pressionar `START` para a tela de seleção de arquivo ainda depende de compatibilidade adicional de hardware GameCube (EXI/DSP/PAD).
  - *Pokémon X* saiu de tela preta (`0 px`) no OpenGL para **`66.240` px** na tela inferior (igualando o modo Software) a **179 FPS**, além de ganhar decodificação **ETC1/ETC1A4**; porém, a geometria da tela inferior ainda apresenta distorção de coordenadas/viewport, a tela superior permanece preta (`0 px`) e o avanço comercial completo ainda depende de cobertura adicional de VSH/Geometry Shader e serviços HLE do 3DS.

## 0.8. Otimização 3D (Cutscenes e Mapa/Mundo) — Marco 3: Cutscenes + correções de estabilidade e controles

Medido em **26 de dezembro de 2026** no mesmo hardware de referência (`Intel Core i3-8100 3.60 GHz` 4C/4T, **`AMD Radeon RX 580 2048SP`** / Mesa `radeonsi`, `15,6 GiB RAM`, `Linux Mint 22.3`, `OpenJDK 27.0.1.0.3`, `-Xmx2g -XX:+UseG1GC -XX:MaxGCPauseMillis=10 -XX:ParallelGCThreads=2 -XX:ConcGCThreads=1 -XX:+TieredCompilation`):

### Comparativo Marco 1 → Marco 2 → Marco 3 na RX 580 + OpenGL 3.3+

| Jogo real (externo ao Git) | Quadros | FPS médio (M1 → M2 → M3) | 1% mais lento (M1 → M3) | Pior quadro `máx` (M1 → M3) | Picos >2× (M1 → M3) | Texturas / Readback FB (`ms/q`) | Underruns 1× (M1 → M3) | GC | Destaques Marco 3 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | --- | --- |
| **GameCube** · *Luigi's Mansion* | 60+240 | `86,76` → `122,98` → **`149,02`** (**+71,8%**) | `20,60` → **`24,31`** (`p99 28,2 ms`) | `49,2` → **`42,5 ms`** | `6/240` → **`2/240 (0,83%)`** | `0,007` / **`0,242`** | `10` → **`0`** | 1 (3 ms) | `AsyncDiscReader` mapeado em memória + prefetch; Flipper Fog + GPU YUY2→RGB; **`SI_SR.RDST0` corrigido (`START` agora avança a tela título e dispara DVD #472!)** |
| **N64** · *Zelda: Ocarina of Time* | 120+600 | `76,29` → `79,33` → **`86,22`** (**+13,0%**) | `16,72` → **`25,06`** (**+49,9%!**) | `108,4` → **`49,3 ms`** (**2,2× menor!**) | `41/600` → **`19/600 (3,17%)`** (**-54%**) | **`0,023`** / **`0,109`** | `115` → **`56`** (**-51%**) | 1 (1 ms) | **Tremedeira da tela eliminada** (`presentFbo` cronológico único); `glClear` fast-path em fills; blend aditivo de cutscene; 10 shaders pré-compilados |
| **3DS** · *Pokémon X* | 30+180 | `132,50` → `179,40` → **`169,23`** (Bloco 2: `271,2`) | `35,11` → **`25,49`** (85% de 30 FPS) | `28,5` → `39,2 ms` | `1/180 (0,56%)` | `0,055` / `0,223` | **`0`** | 1 (5 ms) | `AsyncDiscReader` no RomFS de 2 GiB; HLE `mvd:STD` + `FmvVideoPipeline`; HID `pressed`/`released` corrigidos; aquecimento com `reset()` limpo |
| **DS** · *Metroid Prime Hunters* | 120+600 | `203,98` → `186,83` → **`196,93`** (329% nativo) | `37,62` → **`38,21`** (`p99 22,2 ms`) | `35,2` → **`34,7 ms`** | **`1/600 (0,17%)`** | `0,003` / **`0,080`** | **`0`** | **0 (0 ms)** | Cutscene Actimagine + 3D com 0 GC e 0 underruns |

### Avaliação honesta do Marco 3

- **Ganhos concretos:**
  - **N64 (*Zelda OoT*):** o `1% mais lento` saltou de `16,72` para **`25,06 FPS` (+49,9%)** — acima dos `20 FPS` originais do jogo — com pior quadro caindo de `108,4 ms` para **`49,3 ms`** e eliminação completa da tremedeira temporal de troca de `VI_ORIGIN`.
  - **GameCube (*Luigi's Mansion*):** atingiu **`149,02 FPS`** (**+71,8%** vs Marco 1), **`0` underruns**, `p99 28,2 ms` e `START` agora responde corretamente na tela título graças à correção de `SI_SR.RDST0` (bit 29) e `SI_COMCSR.RDSTINT` (bit 28).
  - **FMV assíncrono + YUV→RGB na GPU (`FmvVideoPipeline` + `GlYuvConverter` + `N3dsMvdVideoHle` + `GameCubeThpHle`):** validados em testes unitários e ao vivo na RX 580 (YUV420P e YUY2 BT.601 na GPU + pulo de quadros de vídeo mantendo áudio sincronizado).
- **Limitações mantidas de forma honesta:**
  - O decodificador HLE de `mvd:STD` / `THP` trata cabeçalhos, filas assíncronas e buffers I420/YUY2 sem travar a CPU; decodificação completa de macroblocos H.264 CABAC/CAVLC (3DS) e JPEG DCT de quadros THP comprimidos (GameCube) ainda não está implementada (usando quadro neutro seguro para nunca travar a emulação).
  - *Pokémon X* ainda tem distorção geométrica na tela inferior e tela superior preta (pendentes do tradutor de Vertex/Geometry Shaders PICA200 do **Marco 4** e serviços HLE adicionais), e a tela após `PRESS START !` em *Luigi's Mansion* ainda requer validação interativa no monitor.

## 0.9. Otimização 3D (Cutscenes e Mapa/Mundo) — Marco 4: Renderização do mapa e do mundo (1× e 2× na RX 580)

Medido em **26 de dezembro de 2026** no mesmo hardware de referência (`Intel Core i3-8100 3.60 GHz` 4C/4T, **`AMD Radeon RX 580 2048SP`** / Mesa `radeonsi ACO`, `15,6 GiB RAM`, `Linux Mint 22.3`, `OpenJDK 27.0.1.0.3`, `-Xmx2g -XX:+UseG1GC -XX:MaxGCPauseMillis=10 -XX:ParallelGCThreads=2 -XX:ConcGCThreads=1 -XX:+TieredCompilation`), testando tanto **`1×`** (comparação direta Marco 1 → 4) quanto **`2×`** (novo perfil padrão para RX 580 / GPUs dedicadas com filtro leve e MSAA desligado):

### Comparativo Marco 1 → Marco 3 → Marco 4 (1× e 2×) na RX 580 + OpenGL 4.4 Persistente

| Jogo real (externo ao Git) | Escala | FPS médio (M1 → M3 → M4) | 1% mais lento (M1 → M4) | Pior quadro `máx` (M1 → M4) | Picos >2× (M1 → M4) | `Comandos GPU` (M1 → M4) | **`GPU real`*** (`GL_TIME_ELAPSED`) | Underruns 1× (M1 → M4) | GC |
| --- | :---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| **N64** · *Zelda: Ocarina of Time* (120+600) | **`1×`** | `76,29` → `86,22` → **`101,37`** (**+32,9%**) | `16,72` → **`23,88`** (`p99 27,95 ms`) | `108,4` → `58,64 ms` | `41/600` → **`5/600 (0,83%)`** (**-88%**) | `2,77` (`máx 75,8`) → **`1,074 ms/q`** | **`0,038 ms/q`** (0,4%) | `115` → **`6`** (**-94,8%**) | 1 (4 ms) |
| **N64** · *Zelda: Ocarina of Time* (120+600) | **`2×`** | **`97,96 FPS`** (`640×480` interno!) | **`31,60 FPS`** (**+89% vs M1**, `p99 22,75 ms`) | **`47,86 ms`** (**2,3× menor**) | **`2/600 (0,33%)`** (**-95%!**) | **`1,017 ms/q`** (`máx 9,54 ms` — **7,9× menor**) | **`0,127 ms/q`** (1,3%) | **`4`** (**-96,5%!**) | 1 (3 ms) |
| **GameCube** · *Luigi's Mansion* (60+240) | **`1×`** | `86,76` → `149,02` → **`139,39`** (+60,7%) | `20,60` → **`24,24`** (`p99 25,15 ms`) | `49,2` → **`41,34 ms`** | `6/240` → **`2/240 (0,83%)`** | `4,01` → **`0,696 ms/q`** (**5,8× menor**) | **`0,166 ms/q`** (2,4%) | `10` → **`0`** | 4 (12 ms) |
| **GameCube** · *Luigi's Mansion* (60+240) | **`2×`** | **`149,38 FPS`** (**+72,2% vs M1**, 249% nativo) | **`28,58 FPS`** (`p99 33,13 ms`) | **`36,23 ms`** (**-26% vs M1**) | **`2/240 (0,83%)`** | **`0,789 ms/q`** (**5,1× menor**) | **`0,249 ms/q`** (3,9%) | **`0`** | 2 (11 ms) |
| **3DS** · *Pokémon X* (30+180) | **`1×`** | `132,50` → `169,23` → **`179,89`** (+35,8%) | `35,11` → `24,26` (`p99 26,04 ms`) | `28,5` → `41,22 ms` | `1/180 (0,56%)` | `4,83` → **`2,439 ms/q`** (**2,0× menor**) | **`0,094 ms/q`** (1,8%) | **`0`** | 1 (3 ms) |
| **3DS** · *Pokémon X* (30+180) | **`2×`** | **`176,50 FPS`** (294% nativo) | **`33,63 FPS`** (`p99 24,92 ms`) | **`29,74 ms`** | **`0/180 (0,00%)`** | **`2,571 ms/q`** | **`0,122 ms/q`** (2,3%) | **`0`** | 1 (2 ms) |
| **DS** · *Metroid Prime Hunters* (120+600) | **`1×`** | `203,98` → `196,93` → **`211,23`** (353% nativo) | `37,62` → `37,42` (`p99 22,41 ms`) | `35,2` → **`34,94 ms`** | **`1/600 (0,17%)`** | `0,45` → `0,444 ms/q` | **`0,044 ms/q`** (1,0%) | **`0`** | **0 (0 ms)** |
| **DS** · *Metroid Prime Hunters* (120+600) | **`2×`** | **`211,47 FPS`** (353,5% nativo) | **`40,96 FPS`** (`p99 19,91 ms`) | `35,32 ms` | **`1/600 (0,17%)`** | **`0,435 ms/q`** | **`0,062 ms/q`** (1,4%) | **`0`** | **0 (0 ms)** |

*\* **`GPU real` (`GL_TIME_ELAPSED`) em `2×`** prova que a Radeon RX 580 continua 96%–99% ociosa mesmo em resolução interna dobrada (`0,062` a `0,249 ms/q`), entregando imagem muito mais nítida praticamente a **custo zero de FPS**.*

### Ganhos e diagnóstico honesto do Marco 4

- **Salto no N64 (*Zelda: Ocarina of Time*):** o agrupamento por estado de triângulos + `GlPersistentRingBuffer` (OpenGL 4.4 `glBufferStorage` persistente) + `GlPipelineState` + cache de localizações de uniformes elevou o FPS médio para **`101,37 FPS` (`1×`) / `97,96 FPS` (`2×`)**, derrubou os picos `> 2×` em **-95%** (`41` → **`2/600`**), cortou underruns simulados em **-96,5%** (`115` → **`4`**) e levou o `1% mais lento` para **`31,60 FPS`** (acima dos 20 FPS originais do jogo).
- **Correções visuais no N64 (mistura de texturas e blocos pretos em Kokiri Forest):** corrigidos seis bugs simultâneos de precisão no caminho OpenGL (`Rdp`, `RdpTextures`, `RdpShaderGen`, `N64GlBackend`):
  1. Invalidação de cache de hash de textura em `SetTile (0x35)` e `SetTileSize (0x32)` + correção da paleta `CI4` (`t.bits == 4` + base/stride no seed) — **causa raiz da mistura de texturas entre tiles reutilizando a mesma TMEM**;
  2. Correção de perspectiva verdadeira por hardware (`gl_Position.w = 1.0 / (1/w)` normalizado);
  3. Amostrador `TEXEL1` real (`uTex1` + `vUv1`) em shaders de 2 ciclos (em vez de repetir `TEXEL0`);
  4. Descarte alfa `CVG_X_ALPHA` (`uAlphaCutout`, `discard` quando `alpha < 0.125`) eliminando blocos pretos em cercas, folhas e telhados;
  5. Dimensões exatas de repetição (`1 << maskS` / `1 << maskT`) em `tileWrapWidth`/`tileWrapHeight`;
  6. `GL_POLYGON_OFFSET_FILL` para decalques (`ZMODE == 3`), evitando *Z-fighting* no chão e paredes.
- **Perfil de resolução `2×` automático para RX 580 (`GpuRendererConfig` + `OpenGlBackendFactory`):** GPUs desktop dedicadas (como RX 580) passam a usar **`2×` interno** com filtragem leve e MSAA desligado por padrão na interface desktop (controlável via `-Dtouemu.gl.scale=1|2` ou menu **Tela → Qualidade gráfica**).
- **Estudo e proposta Vulkan (sem implementação):** avaliação técnica completa para `i3-8100 + RX 580 (Mesa RADV)` + Android documentada em [ESTUDO-VULKAN.md](ESTUDO-VULKAN.md), aguardando aprovação explícita do usuário antes de qualquer código Vulkan.
- **Gargalos restantes (honestidade técnica para o Marco 5 e compatibilidade):**
  - **CPU emulada agora domina 80% a 86% do quadro** em N64 (`8,61 ms/q`, 85,9%), GameCube (`5,15 ms/q`, 79,8%) e DS (`3,82 ms/q`, 84,6%) — provando que o próximo salto de desempenho depende diretamente do **Marco 5** (thread separada de comandos GPU / modo de dois núcleos, *idle skipping* e JIT com ligação direta de blocos + invalidação por página).
  - **GameCube (*Luigi's Mansion* pós-`START`):** o botão `START` agora avança além da tela título e carrega recursos da tela de arquivos (`/kawano/dmman/pressed/hakase_icon.bti` e `"SCRNblo1"`), mas em seguida o jogo aciona `OSPanic` → `PPCHalt()` em `0x801D9FB8` (`LR=0x801E1B0C`), resultando na tela preta observada após o clique em `START`. Segue registrado honestamente como **parcial**.
  - **3DS (*Pokémon X*):** o tradutor limpo de Vertex/Geometry Shaders PICA200→GLSL 330 (`PicaShaderTranslator`) foi criado e validado ao vivo na RX 580 (compilação e ligação VS+GS), mas a geometria comercial em *Pokémon X* (bandas diagonais na tela inferior + tela superior preta) ainda depende da integração completa de atributos/viewport PICA200 + serviços HLE do 3DS e permanece **parcial**.

## 0.10. Otimização 3D (Cutscenes e Mapa/Mundo) — Marco 5: CPU e threads em 4 núcleos + correção das piscadas N64/DS

Medido em **26 de dezembro de 2026** no hardware de referência (`Intel Core i3-8100 3.60 GHz` 4C/4T, **`AMD Radeon RX 580 2048SP`** / Mesa `radeonsi ACO`, `15,6 GiB RAM`, `Linux Mint 22.3`, `OpenJDK 27.0.1.0.3`, `-Xmx2g -XX:+UseG1GC -XX:MaxGCPauseMillis=10 -XX:ParallelGCThreads=2 -XX:ConcGCThreads=1 -XX:+TieredCompilation`, `cores=4, dualCoreGpu=ON, bgWorkers=1`) em resolução interna **`2×`**:

### Resultados Marco 5 (`2×` na RX 580) + Métricas de Cache de Blocos JIT

| Jogo real (externo ao Git) | FPS médio (M1 → M4 2× → M5 2×) | Bloco final / pico FPS | 1% mais lento (`p99` / `máx`) | `CPU` / `Cmd GPU` (`ms/q`) | `GPU real` (`GL_TIME_ELAPSED`) | Underruns / GC | Métricas JIT (`hit` / `block links` / `idle skips` / `inv`) |
| --- | ---: | ---: | --- | --- | ---: | --- | --- |
| **GameCube** · *Luigi's Mansion* (60+240) | `86,76` → `149,38` → **`175,38`** (**+102,1% vs M1!**) | **Bloco 2: `343,84 FPS`** | `21,00` (`35,16` / `59,59 ms`) | **`4,26`** (-17,3% vs M4) / **`0,551`** (**7,3× vs M1**) | **`0,243 ms/q`** (4,5%) | `3` / 3 (8 ms) | **`hit=94,2%`**, **`links=95,3%` (`17,1M`)**, `compiled=128`, **`idleSkips=1.854` (`54,5M` ciclos)**, `inv=2.695` |
| **3DS** · *Pokémon X* (30+180) | `132,50` → `176,50` → **`246,80`** (**+86,3% vs M1!**) | **Bloco 2: `755,66 FPS`** | `18,46` (`30,13` / `54,18 ms`, 1 pico >2×) | **`1,97`** / **`0,944`** (**5,1× vs M1**) | **`0,071 ms/q`** (2,0%) | `1` / **0 (0 ms)** | **`hit=94,0%`**, **`links=91,9%` (`3,44M`)**, `compiled=419` (cap 512), `inv=3` |
| **N64** · *Zelda: Ocarina of Time* (120+600) | `76,29` → `97,96` → **`85,86`** (`143,2%` nativo) | `66,95–264,88 FPS` | **`21,06`** (`36,61` / `64,26 ms`, 11 picos vs 41 M1) | `9,72` / `1,219` | **`0,135 ms/q`** (1,2%) | `23` / 1 (4 ms) | `hit=4,4%`* (`4,30M/98,1M`), `links=26,6%` (`1,14M`), `compiled=128`, **`idleSkips=250.956` (`430,3M` ciclos)**, `inv=2` |
| **DS** · *Metroid Prime Hunters* (120+600) | `203,98` → `211,47` → **`190,87`** (`319,0%` nativo) | `206,40–349,02 FPS` | **`36,93`** (`22,36` / `38,46 ms`, 1 pico) | `3,91` / **`0,494`** | **`0,036 ms/q`** (0,7%) | **`0`** / **0 (0 ms)** | `hit=4,4%`* (`1,62M/37,1M`), `links=32,6%` (`528k`), `compiled=128`, `inv=79.902` |

*\* Nota honesta sobre `hit=4,4%` em N64 e DS: `MipsJit` e `ArmJit` executam blocos frios (`< 256` hits) e instruções FPU/CP0/Thumb no interpretador, contabilizando cada chamada fria em `cacheMisses`; para os blocos quentes compilados, o encadeamento direto atinge `26,6%–32,6%` (e `91,9%–95,3%` em GameCube/3DS).*

### Principais aprendizados empíricos do Marco 5 (i3-8100 4C/4T)

1. **Causa raiz das piscadas em *Zelda OoT* e *Metroid Prime Hunters* corrigida definitivamente:**
   - Em `GlPersistentRingBuffer`, o tamanho de cada região (`2 MiB` no N64 e `1 MiB` no DS) **não era múltiplo do stride do vértice** (`2.097.152 % 48 = 32` bytes no N64; `1.048.576 % 40 = 16` bytes no DS). Ao girar para as regiões 1 e 2 do anel, `firstVertex = byteOffset / stride` lia vértices deslocados em 16–32 bytes, fazendo a tela piscar periodicamente. Alinhamos `REGION_ALIGN = 23.040` (MMC de `256, 48, 40, 36, 32, 16`) + alinhamento global em `writeFloats` (coberto por teste de regressão ao vivo em `Marco5CpuThreadsTest`).
   - Em `NdsGlBackend.finishFrame`, o PBO assíncrono com atraso de 1 quadro trocava a imagem da tela superior com a inferior em jogos DS de 3D em tela dupla (`POWCNT1` + `DISPCAPCNT`, como a abertura de *Metroid Prime Hunters*). Trocar o readback de `256×192` (192 KiB, `0,36 ms/q` na RX 580) para leitura exata no mesmo quadro (`readPixelsTopDownArgb`) eliminou as piscadas mantendo **190,87 FPS** e **0 GC / 0 underruns**.
2. **Descoberta empírica sobre `MAX_COMPILED_CLASSES` no HotSpot C2:**
   - Testamos `512` vs `128` classes ocultas por console na i3-8100: no **3DS (`Arm11Jit`)**, `512` elevou *Pokémon X* de `91,95` → **`246,80 FPS`** (`CPU 7,82 → 1,97 ms/q`, compilando `419` blocos quentes da `.code` de 5,15 MiB); já em **GameCube (`GekkoJit`)**, **N64 (`MipsJit`)** e **DS (`ArmJit`)**, manter **`128`** evita picos de compilação C2 e megamorfismo (elevando *Luigi's Mansion* de `147,67` → **`175,38 FPS`**, Bloco 2 **`343,84 FPS`**, e *Metroid* de `171,21` → **`190,87 FPS`**).
3. **Orçamento estrito de 4 núcleos (`CoreThreadPolicy`):** em CPUs com `≤ 4` núcleos, `ShaderDiskCache` fica limitado a **1 thread de baixa prioridade** (`bgWorkers=1`) e o loop GPU (`GlContext` + `GlCommandQueue`) usa espera adaptativa com `LockSupport.parkNanos` (zero espera ocupada desperdiçando núcleo).
4. **Gargalos residuais honestos:** *Zelda OoT* manteve excelente folga (`85,86 FPS`, 143% do nativo), mas o custo restante na CPU (`9,72 ms/q`) segue concentrado no interpretador **RSP vetorial** + instruções FPU/CP0 fora do subconjunto JIT; *Luigi's Mansion* pós-`START` (`OSPanic` → `PPCHalt 0x801D9FB8`) e a imagem comercial de *Pokémon X* seguem **parciais**.

## 0.11. Otimização 3D (Cutscenes e Mapa/Mundo) — Marco 6: Tabela consolidada antes e depois (Marco 1 → Marco 6), perfil `i3 + RX 580`, Android e Vulkan nativo V1

Medido em **27 de dezembro de 2026** no hardware de referência (`Intel Core i3-8100 3.60 GHz` 4C/4T, **`AMD Radeon RX 580 2048SP`** / Mesa `radeonsi` OpenGL 4.6 Core + **`RADV POLARIS10` Vulkan `1.4.318`**, `15,6 GiB RAM`, `Linux Mint 22.3`, `OpenJDK 27.0.1.0.3`), usando exatamente as flags atualizadas dos launchers (`-Xms256m -Xmx2g -XX:+UseG1GC -XX:MaxGCPauseMillis=10 -XX:ParallelGCThreads=2 -XX:ConcGCThreads=1 -XX:+TieredCompilation -Dtouemu.dualcore.gpu=true`) e o novo perfil automático **`i3 + RX 580`** (`2×` interno, filtro leve, MSAA desligado).

> **Nota sobre cenas marcadas:** no momento da medição final do Marco 6, a pasta de cenas do usuário (`~/.emulador/cenas-problematicas/`) ainda não continha cenas gravadas via `Ctrl+Shift+M`; por isso, a tabela consolidada abaixo compara exatamente os **4 jogos 3D reais** usados desde a linha de base do Marco 1 (`1×`) até o Marco 6 (**`2×`**, com 4× mais pixels na RX 580). Assim que cenas específicas de cutscenes/mapas forem marcadas com `Ctrl+Shift+M`, o comando `--benchmark-scene` gera o relatório CSV/texto dedicado.

### Tabela consolidada antes e depois (Marco 1 `1×` → Marco 6 `2×`, perfil `i3 + RX 580`)

| Console · Jogo real (externo ao Git) | Meta original (1% low > 80%) | Marco 1 (`1×`) FPS / 1% low / >2× / máx | Marco 6 (`2×`) FPS / 1% low / >2× / máx | Evolução FPS & `Cmd GPU` / `Texturas` | `GPU real` (`2×`) & GC | Meta de fluidez (avaliação honesta) |
| --- | --- | --- | --- | --- | --- | --- |
| **GameCube** · *Luigi's Mansion* (`60+240`) | `30 FPS` (`1% low ≥ 24`) | `86,76` / `20,60` / `6/240 (2,50%)` / `49,2 ms` | **`184,06`** (Bloco 2 `380,40`) / **`24,00`** / **`4/240 (1,67%)`** / **`42,49 ms`** | **+112,1% FPS** · `Cmd GPU` `4,01` → **`0,436 ms/q` (9,2× menor)** | `0,249 ms/q` · 3 GC | **Atingida na medição** (`1% low = 24,00 FPS`, 80% de 30 FPS); compatibilidade pós-`START` segue **parcial**. |
| **N64** · *Zelda: Ocarina of Time* (`120+600`) | `20 FPS` (`1% low ≥ 16`) | `76,29` / `16,72` / `41/600 (6,83%)` / `108,4 ms` | **`86,63`** (M4 `97,96–101,37`) / **`17,72`** / **`8/600 (1,33%)`** / **`89,37 ms`** | **+13,6% FPS** · picos `>2×` **`-80%`** · `Texturas` `1,01` → **`0,041 ms/q` (24,6×)** · underruns `115` → **`17` (-85%)** | `0,138 ms/q` · **`0 GC`** | **Atingida** (`1% low = 17,72 FPS`, 88,6% de 20 FPS, artefatos e piscadas corrigidos); gargalo restante: RSP vetorial + FPU na CPU (`9,57 ms/q`). |
| **3DS** · *Pokémon X* (`30+180`) | `30 FPS` (`1% low ≥ 24`) | `132,50`* (0 px GL!) / `35,11` / `0/180` / `28,5 ms` | **`125,06`** (M5 `246,80`, `66.240 px` + ETC1) / **`26,02`** / `2/180 (1,11%)` / `38,44 ms` | `Cmd GPU` `4,83` → **`2,781 ms/q`** · **`0` underruns** · `JIT links=88,0% (4,26M)` | `0,108 ms/q` · 1 GC | **Atingida na fluidez** (`1% low = 26,02 FPS`, 86,7% de 30 FPS); imagem comercial completa segue **parcial** (código PICA200/HLE). |
| **DS** · *Metroid Prime Hunters* (`120+600`) | `60 FPS` (`1% low ≥ 48`) | `203,98` / `37,62` / `1/600 (0,17%)` / `35,2 ms` | **`181,75`** (M5 `190,87`, sem piscadas 3D) / `30,05` (`p99 23,69 ms`) / `2/600 (0,33%)` / `48,05 ms` | `303,8%` do nativo em `2×` com readback exato sem piscadas | `0,033 ms/q` · **`0 GC`** | **Quase atingida** (`p99 = 23,69 ms`, apenas `2/600` picos); 1 pico frio de CPU ARM9 (`38,45 ms` na descompressão inicial) segurou o 1% low abaixo de 48 FPS. |

*\* No Marco 1, *Pokémon X* em OpenGL produzia tela preta (`0 px`) antes das correções de sub-superfície `DisplayTransfer` e decodificador ETC1/ETC1A4 do Marco 2.*

### Perfil automático `"i3 + RX 580"`, perfis genéricos e Android leve

- **Detecção automática (`HardwareProfile.detectWithGpu` + `OpenGlBackendFactory`):** ao abrir um console 3D, o TouEmu consulta a GPU ativa (OpenGL/Vulkan) e aplica o preset ideal por hardware e console:
  - **`I3_RX580_DISCRETE_GPU` (`2–4` núcleos + GPU dedicada como RX 580):** `2×` interno em DS, N64, GameCube e 3DS, filtragem leve, MSAA desligado, `dualCoreGpu=true`, `bgWorkers=1`, `adaptiveFrameSkip=false`.
  - **`DESKTOP_HIGH` (`≥ 6` núcleos + GPU dedicada):** `2×` interno, `dualCoreGpu=true`, `bgWorkers=2`, `adaptiveFrameSkip=false`.
  - **`DESKTOP_BALANCED` / `DESKTOP_LOW`:** `1×` interno, `adaptiveFrameSkip=true`, economia de CPU em máquinas sem GPU dedicada.
  - **`ANDROID_LITE` / `ANDROID_BALANCED` (`AndroidSettings.applyLightweightMobileDefaultsIfFirstRun`):** na primeira execução no Android, fixa `1×`, `adaptiveFrameSkip=true`, `antiAliasing=false`, `n64.doubleResolution=false` e `dualCoreGpu=false` em SoCs de até 4 núcleos.
- **Sondagem Vulkan nativa V1 verificada ao vivo na RX 580 (`libtouemu_vk.so` + `NativeVulkan`):**
  - Resultado real obtido na RX 580 via `NativeVulkan.probe()` (sem SDK em tempo de compilação; carga dinâmica limpa de `libvulkan.so.1`):
    `Vulkan 1.4.318 · AMD Radeon RX 580 2048SP (RADV POLARIS10) [DISCRETE, 8192 MiB VRAM, gfxQ=0, xferQ=1, dynRender, GPL, bindless]`
  - Pronto para a **Fase V2** (pipeline Vulkan de comandos/apresentação e backend 3D dedicado) aproveitando `VK_KHR_dynamic_rendering`, `VK_EXT_graphics_pipeline_library`, `VK_EXT_descriptor_indexing` e o SDK local em `Vulkan/` para validação (`VK_LAYER_KHRONOS_validation`, `glslc`, `spirv-val`).

## 0.12. Pós-Marco 6 (Parte 1) — Compatibilidade GameCube e 3DS em `2×` na RX 580

Medido em **27 de dezembro de 2026** na mesma RX 580 + i3-8100 (`-Xms256m -Xmx2g -XX:+UseG1GC -XX:MaxGCPauseMillis=10 -XX:ParallelGCThreads=2 -XX:ConcGCThreads=1 -XX:+TieredCompilation -Dtouemu.dualcore.gpu=true -Dtouemu.gl.scale=2`), comprovando que as correções de compatibilidade de GameCube (*Luigi's Mansion* pós-`START`) e 3DS (*Pokémon X* com renderização OpenGL completa em 400×240 + 320×240, Pikachu e menu de idioma) **mantiveram e até elevaram** o desempenho:

| Jogo real (externo ao Git) | Quadros | FPS médio (M6 → Parte 1) | 1% mais lento (`p99` / `máx`) | Picos >2× | CPU / Cmd GPU / GPU real (`ms/q`) | Underruns 1× | Avanço visual verificado |
| --- | --- | ---: | ---: | ---: | --- | ---: | --- |
| **GameCube** · *Luigi's Mansion* (`2×`) | 60+240 | `184,06` → **`194,09 FPS`** (`323,8%` nativo; Bloco 2 `327,49`) | **`35,57 FPS`** (`12,35` / `40,96 ms`) | **`1/240 (0,42%)`** | `3,89` / `0,44` / **`0,247 ms`** | **`0`** | `PPCHalt` eliminado após `START` via `DI TCINT` assíncrono; avança para tela **New Game / Prof. E. Gadd** (`57.039` draws, `253.889` tris, `277.735 px`) |
| **3DS** · *Pokémon X* (`2×`) | 60+180 | `125,06` → **`142,26 FPS`** (`237,1%` nativo; Bloco 2 `201,83`) | `19,35 FPS` (`34,66` / `51,69 ms`) | `3/180 (1,67%)` | `2,50` / `3,74` / **`0,171 ms`** | `2` | **400×240 + 320×240 completos** (`96.000 + 76.800 px`, `2.183+` draws): papel de parede 3D pastel, Pikachu, SaveData+ExtData limpos, menu de idioma e `A` → `Begin game` |

## 1. Benchmark sem interface (`--benchmark`)

O executável desktop aceita o modo sem interface em [Benchmark.java](../ui/src/main/java/org/emu/ui/Benchmark.java):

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

## 0.13. Ciclo GC/3DS + Vulkan — Marco 4: Comparativo OpenGL 3.3+ (`radeonsi`) vs. Vulkan 1.4 (`RADV`) na RX 580

Medido em **27 de dezembro de 2026** no hardware de referência (**Intel Core i3-8100 4C/4T**, **AMD Radeon RX 580 8 GB**, Linux Mint, OpenJDK `27.0.1.0.3`, resolução interna **`2×`**, `dualCoreGpu=ON`, `60` quadros de aquecimento + `240` quadros medidos com caches quentes em disco; nenhuma cena problemática marcada ainda em `~/.emulador/cenas-problematicas/`):

| Jogo real (externo ao Git, `2×`) | Backend | FPS médio | 1% mais lento (`p99` / máx) | Picos `> 2×` | Comandos GPU | Texturas | Shaders | Readback FB | Hash CPU |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| **GameCube** · *Luigi's Mansion* | **OpenGL 3.3+ (`radeonsi`)** | **84,04 FPS** | **25,76 FPS** (`28,36` / `41,51 ms`) | `2/240` (`0,83%`) | `6,67 ms/q` | `0,372 ms/q` | `0,006 ms/q` | `0,292 ms/q` | `0xeb95e14e2e51f5dc` |
| **GameCube** · *Luigi's Mansion* | **Vulkan 1.4.318 (`RADV`)** | **81,36 FPS** (`spvHits=2`) | **22,32 FPS** (`23,42` / `54,91 ms`) | `2/240` (`0,83%`) | `6,76 ms/q` | `0,444 ms/q` | **`0,002 ms/q`** | `0,454 ms/q` | `0xeb95e14e2e51f5dc` |
| **3DS** · *Pokémon X* | **OpenGL 3.3+ (`radeonsi`)** | **142,95 FPS** | **31,92 FPS** (`29,48` / `32,65 ms`) | `0/240` (`0,00%`) | `3,84 ms/q` | `0,023 ms/q` | `0,001 ms/q` | `0,261 ms/q` | `0xe9ed4d641420b22a` |
| **3DS** · *Pokémon X* | **Vulkan 1.4.318 (`RADV`)** | **144,97 FPS** (`+1,4%`, `spvHits=5`) | **29,41 FPS** (`29,52` / `37,27 ms`) | `1/240` (`0,42%`) | `3,92 ms/q` | **`0,007 ms/q` (3,3× menor)** | **`0,000 ms/q`** | `0,300 ms/q` | `0xe9ed4d641420b22a` |

### Análise honesta e medição de apresentação (Swing vs. Swapchain Vulkan)

- **Ganho medido com `VK_FORMAT_B8G8R8A8_UNORM` zero-swizzle + submissão única por quadro (3DS):** na primeira execução Vulkan, o 3DS fazia duas submissões separadas (tela superior + inferior) causando `Readback FB = 2,514 ms/q` (`94,84 FPS`). Ao compor as duas telas na GPU em um único alvo `400×480` e trocar para `B8G8R8A8_UNORM` em massa (`IntBuffer`), `Readback FB` caiu **8,4×** (`2,514` → **`0,300 ms/q`**), `Texturas` caiu **4,1×** (`0,029` → **`0,007 ms/q`**) e o FPS saltou para **`144,97 FPS`** (superando OpenGL em `+1,4%`, com `0,000 ms` de shader graças ao cache SPIR-V `spvHits=5`).
- **GameCube (`Luigi's Mansion`):** Vulkan (`81,36 FPS`) empatou praticamente com OpenGL (`84,04 FPS`) em modo headless, já obtendo **`p99` menor (`23,42 ms` vs. `28,36 ms`)** e `Shaders` 3× menor (`0,002 ms/q`), com `Hash CPU` 100% idêntico.
- **Custo medido do readback Swing vs. `VkSwapchainWindow`:** no modo Swing/headless, `Readback FB` consome `0,30–0,45 ms/q` (e até `14 ms` em picos isolados de sincronização); com a janela GLFW Vulkan dedicada (`Preferências → Desempenho → Renderizador 3D → Janela Vulkan direta`), o blit ocorre 100% na GPU (`vkCmdBlitImage` → `vkQueuePresentKHR`) eliminando completamente o readback (`0,000 ms/q`).
- **Gargalo restante para o Marco 5:** tanto em OpenGL quanto em Vulkan, **`Comandos GPU` na CPU** (`6,76 ms/q` no GC e `3,92 ms/q` no 3DS) + **CPU emulada** (`4,34 ms/q` GC / `2,49 ms/q` 3DS) representam ~90% do tempo de quadro — serão atacados diretamente no Marco 5 (batching por estado, vertex shaders na GPU, otimizações de CPU/JIT e compatibilidade de progressão).

## 0.14. Ciclo GC/3DS + Vulkan — Marco 5: Desempenho de GameCube e 3DS (batching, shaders SPIR-V especializados, renderpass persistente, JIT e desbloqueio da cutscene 3D de *Luigi's Mansion*)

Medido em **27 de dezembro de 2026** no hardware de referência (`Intel Core i3-8100 3.60 GHz` 4C/4T, **`AMD Radeon RX 580 2048SP`** — Mesa `RADV POLARIS10` Vulkan `1.4.318` vs. Mesa `radeonsi ACO` OpenGL `4.6 Core`, `15,6 GiB RAM`, `Linux Mint 22.3`, `OpenJDK 27.0.1.0.3`, resolução interna **`2×`** com cache de shaders aquecido):

### Tabela antes (Marco 4) vs. depois (Marco 5) na RX 580 (`2×`, 120 quadros medidos por cena)

| Cena real (externa ao Git) | Backend (`2×`) | FPS médio (M4 → M5) | 1% mais lento (`p99` / `máx`) | Picos >2× (meta 30 FPS) | `CPU` / `GPU real` | `Texturas` / `Shaders` / `Readback` | Agrupamento & Cache / JIT |
| --- | --- | ---: | ---: | :---: | --- | --- | --- |
| **GameCube** · *Luigi's Mansion* — **Cutscene 3D Floresta** (`~1.220 draws/q`, desbloqueada pós-`FILE 1`!) | **Vulkan 1.4 (`RADV`)** | *(travava em `FILE 1`)* → **`74,80 FPS`** | **`25,68 FPS`** (`28,70` / `38,95 ms`) | **`0/120 (0%)`** | `9,48` / **`0,26 ms/q`** | `0,183` / **`0,000`** / `0,670 ms` | **`merges=253.092`**, `spec=16`, `spvHits=18`, `JIT=512` (`29,19M` execs) |
| **GameCube** · *Luigi's Mansion* — **Cutscene 3D Floresta** (`~1.220 draws/q`) | **OpenGL 3.3+ (`radeonsi`)** | *(travava em `FILE 1`)* → **`74,32 FPS`** | `18,28 FPS` (`46,02` / `54,71 ms`) | **`0/120 (0%)`** | `9,65` / `0,21 ms/q` | `0,727` / `0,000` / `0,442 ms` | `cacheHits=21`, `JIT=512`, `GC=0,000 ms` |
| **GameCube** · *Luigi's Mansion* — **File Select 3D + `EFB→Tex`** (`f=330..450`) | **Vulkan 1.4 (`RADV`)** | **`29,18 FPS`** | `14,99 FPS` (`64,91` / `66,69 ms`) | `54/120`* | `14,10` / `0,84 ms/q` | **`1,830`** / `0,003` / `4,517 ms` | **`merges=61.549`**, `spec=16`, `spvHits=18`, `VkImage` in-place |
| **GameCube** · *Luigi's Mansion* — **File Select 3D + `EFB→Tex`** (`f=330..450`) | **OpenGL 3.3+ (`radeonsi`)** | **`38,23 FPS`** | `17,34 FPS` (`54,19` / `57,66 ms`) | `14/120`* | `10,92` / `0,85 ms/q` | `8,779` / `0,000` / `1,612 ms` | `cacheHits=21`, `tex=166`, `GC=0,000 ms` |
| **3DS** · *Pokémon X* — **Idioma + 2 telas** (`400×240 + 320×240`) | **Vulkan 1.4 (`RADV`)** | `144,97` → **`169,74 FPS`** (**+17,1%**) | `29,41` → **`80,11 FPS`** (**+172%!** `10,51` / `12,48 ms`) | **`0/120 (0%)`** | `1,94` / **`0,16 ms/q`** | **`0,000`** / **`0,000`** / **`0,217 ms`** | **`merges=767`**, **`rp=175`**, `spec=6`, `spvHits=11`, `JIT=512` |
| **3DS** · *Pokémon X* — **Idioma + 2 telas** (`400×240 + 320×240`) | **OpenGL 3.3+ (`radeonsi`)** | `142,95` → **`203,30 FPS`** (**+42,2%**) | `31,92` → **`123,46 FPS`** (`7,28` / `8,10 ms`) | **`0/120 (0%)`** | `1,66` / `0,15 ms/q` | **`0,000`** / **`0,000`** / `0,263 ms` | `cacheHits=9`, `JIT=512`, `GC=0,000 ms` |

*\* No File Select 3D de Luigi's Mansion, o orçamento de referência da tabela de medição foi 60 Hz (`16,67 ms`); o jogo nativo roda a 30 FPS (`33,33 ms`).*

### Avaliação honesta do Marco 5 (metas e gargalos restantes)

- **Meta de 30 FPS estáveis atingida nas cenas 3D de GameCube e 3DS:**
  - **Cutscene 3D da Floresta em *Luigi's Mansion* (`~1.220 draw calls/quadro`):** **Vulkan 1.4 atingiu `74,80 FPS`** com **`1% mais lento = 25,68 FPS` (85,6% da meta de 30 FPS)**, **`0/120` picos >2×**, `0,000 ms` de compilação de shaders (`spvHits=18`, `spec=16`), **`253.092` agrupamentos de chamadas GX** e **0 ms de GC** — superando o OpenGL (`74,32 FPS`, `1% low 18,28 FPS`, `p99 46,02 ms`) em fluidez de cauda (`+40,5%` no 1% mais lento!).
  - ***Pokémon X* (3DS):** **Vulkan 1.4 saltou para `169,74 FPS`** com **`1% mais lento = 80,11 FPS` (+172% vs. Marco 4)**, `p99 = 10,51 ms` (2,8× menor) e **`0/120` picos >2×**, graças ao renderpass aberto persistente por superfície (`rp=175`), agrupamento de `TRIANGLE_LIST` (`merges=767`) e 6 shaders PICA200 SPIR-V especializados (`spvHits=11`).
- **Gargalo restante honestamente documentado (`File Select 3D` em Vulkan):**
  - No File Select de *Luigi's Mansion*, o jogo executa cópias `EFB → Textura` síncronas (`FlipperGpu.readEfbArgb`), gerando `Readback = 4,517 ms/q` no Vulkan (`29,18 FPS`, vs. `38,23 FPS` no OpenGL). A atualização in-place de `VkImage` no `VkTextureCache` cortou `Texturas` para **`1,830 ms/q` (4,8× menor que os `8,779 ms/q` do OpenGL)**, mas manter `EFB → Textura` 100% em imagem GPU (sem baixar a EFB para MEM1) segue como próxima melhoria natural para elevar também cenas com `EFB→Tex` intenso.
  - Em *Pokémon X*, após o logo de título, o jogo ainda entra em laço de espera na Core 0 (`0x0011095C`) / Core 5 (`dsp::DSP::ReadPipeIfPossible` canal 3) antes da cena 3D do Prof. Sycamore; o desbloqueio completo do gameplay 3D de *Pokémon X* e a execução de bytecode de Geometry Shader (`GSH`) continuam registrados como **parciais**.

## 0.15. Ciclo GC/3DS + Vulkan — Marco 6 (Fechamento): resumo consolidado e instaladores

Fechamento consolidado em **27 de dezembro de 2026** no hardware de referência (`Intel Core i3-8100 4C/4T` + `AMD Radeon RX 580 8 GB`, Mesa `RADV` Vulkan `1.4.318` / `radeonsi` OpenGL `4.6`):

- **Evolução de ponta a ponta (Marco 1 → Marco 6):**
  - **GameCube (*Luigi's Mansion*):** de `11,86 FPS` (`1% low 5,25`, software, artefatos e travamento no menu/save corrompido) para **`74,80 FPS` (`1% low 25,68 FPS`, `0/120` picos >2×)** na **Cutscene 3D da Floresta (`~1.220 draws/q`)** em **Vulkan 1.4 (`2×`)**, sem artefatos e com cartão de memória YAGCD Slots A/B limpo.
  - **Nintendo 3DS (*Pokémon X*):** de `30,97 FPS` (`1% low 6,78`, software, sem textos/ETC1 e erro de save) para **`169,74 FPS` (`1% low 80,11 FPS`, `0/120` picos >2×)** em **Vulkan 1.4 (`2×`)** e **`203,30 FPS` (`1% low 123,46 FPS`)** em **OpenGL (`2×`)**, com duas telas completas (`400×240 + 320×240`), `shared_font.bin`, SaveData `CARD2` sem erros e `y2r:u` real com 0 não suportados.
  - **N64 (*Zelda OoT*) e DS (*Metroid Prime Hunters*):** preservados sem regressões (`86,63–97,96 FPS` em `2×` no N64; `181,75–190,87 FPS` em `2×` no DS, ambos sem piscadas nem artefatos).
- **Instalador Linux `.deb` verificado ao vivo (`mvn -o -Pinstaller verify`):** gerado `touemu_0.1.0-1_amd64.deb` (**53 MiB**, sem SDK Vulkan embutido), `Depends: ..., libvulkan1, mesa-vulkan-drivers | vulkan-icd`, runtime `jpackage` com `java.desktop,java.management,jdk.unsupported` e flags G1GC para 4 núcleos. `.exe` (Windows) e `.apk` (Android) ficam a cargo do workflow `.github/workflows/release.yml` (com `proguard-rules.pro` protegendo `NativeVulkan` e fontes Android verificados em `--release 17` com 0 LWJGL fora de `ui/`).

## 5. Modo desempenho, opções de JVM e Android

- **Apresentação com buffer duplo sem bloqueio ([EmulationLoop.java](../ui/src/main/java/org/emu/ui/EmulationLoop.java), [DisplayPanel.java](../ui/src/main/java/org/emu/ui/DisplayPanel.java)):**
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
- **Android ([GameSession.java](../android/app/src/main/java/org/emu/android/GameSession.java)):**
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
