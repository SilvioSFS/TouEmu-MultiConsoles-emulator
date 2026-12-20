# Desempenho do Nintendo DS e do Nintendo 64

Este documento registra o método de medição, a linha de base com JFR (Java Flight Recorder),
as otimizações aplicadas gargalo por gargalo, os ganhos medidos, as opções de modo desempenho,
os limites conhecidos no Android e as fontes técnicas consultadas.

> **Regra de licença:** todas as otimizações foram escritas do zero em Java para o TouEmu (MIT),
> usando apenas especificações públicas e técnicas arquiteturais descritas publicamente. Nenhum
> código foi copiado ou traduzido de projetos terceiros.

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

- **DS (`Arm9Cache`, `ArmCpu`, `DsVideo`):**
  - Cache MRU de 1 entrada (`lastBase`/`lastLineOffset`) e caminhos diretos `read32`/`read16` via
    `VarHandle` em `Arm9Cache` (aproveitando buscas sequenciais na mesma linha de 32 bytes de I-cache).
  - Busca direta no `codeCache` e `LE_INT`/`LE_SHORT` em `ArmCpu.step()` e `runSlice()`.
  - Saída imediata em páginas VRAM sem banco mapeado (`if (pages[slot] == 0) return 0;`) em
    `DsVideo.mapped()`, eliminando 4,2% de chamadas inúteis a `overlapping()`.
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

| Console e ROM | Linha de base anterior (17/12) | Rodada 2 final (19/12) | Ganho | Blocos de 120 quadros (Rodada 2) | Tempo CPU / Vídeo / Áudio |
| --- | ---: | ---: | ---: | --- | --- |
| **DS · New Super Mario Bros. (USA)** | 70,48 FPS (Bloco 10: 43) | **86,33 FPS** (Bloco 10: **51,60**) | **+22,5%** | `124 · 126 · 139 · 137 · 99 · 78 · 78 · 70 · 63 · 52` | 8,81 / 2,47 / 0,30 ms/q |
| **DS · Metroid Prime - Hunters (USA, Rev 1)** | — | **419,23 FPS** | — | `86 · 316 · 445 · 1015 · 1031 · 1038 · 1046 · 1037 · 1039 · 1024` | 1,99 / 0,33 / 0,06 ms/q |
| **N64 · Zelda: Ocarina of Time (USA, Rev 2)** | 50,31 FPS (Bloco 10: 42) | **77,27 FPS** (Bloco 10: **64,93**) | **+53,6% (1,54×)** | `294 · 87 · 87 · 71 · 71 · 67 · 67 · 69 · 66 · 65` | 12,66 / 0,25 / 0,02 ms/q |

- **Precisão verificada no Zelda:** checksum dos quadros (`0x97b65c00`) e estado final da CPU
  (`0x5cf6b5c1afdd81f7`) permaneceram **100% idênticos bit a bit** em todas as variantes testadas;
  todos os 10 blocos ficaram **acima de 64,9 FPS** (acima da cadência nativa de 59,94 Hz).
- **ROMs sintéticas de carga contínua (240 quadros):** `ds_stress.nds` subiu de **22,19** (base
  inicial) → **43,00** (R1) → **44,63 FPS** (R2, hashes `0x64b17e76` / `0x2b7e91b6c72668f1`
  idênticos); `n64_stress.z64` subiu de **37,91** (base inicial) → **55,42** (R1) → **57,72 FPS**
  (R2, hashes `0x012a5084` / `0x20df5af61a16be40` idênticos).

### Gargalos restantes após a Rodada 2

- **DS:** em *New Super Mario Bros.*, os blocos 1–9 já ficam acima de 60 FPS (63–139 FPS), e o bloco
  10 (cena mais carregada) subiu de 43 para 51,60 FPS (`CPU 8,81 ms/q`, `Vídeo 2,47 ms/q`). Os
  próximos ganhos dependem de otimizar `ArmCpu.executeArm` / `ArmCpu.step` e `DsVideo` 2D/3D (ex.:
  renderização 3D por faixas ou paralelismo entre `DsVideo` e emulação).
- **N64:** em *Zelda: Ocarina of Time*, todos os 10 blocos do trecho medido já superam 60 FPS
  (64,9–294,5 FPS, média 77,27 FPS). Os maiores custos restantes ficam em `MipsCpu` (~21%),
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
