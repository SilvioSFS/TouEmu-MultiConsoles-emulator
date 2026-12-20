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

## 4. Gargalos restantes após esta rodada (JFR pós-otimização)

- **DS:** `DsMemory.fetch`, `DsMemory.local`, `ArmCpu.register`, `DsMemory.put` e `DsMemory.advance`
  caíram para menos de 1–2% combinados. O custo restante concentra-se no interpretador puro
  (`ArmCpu.step` 33,64%, `ArmCpu.executeArm` 30,91%, `NdsConsole.runFrame` 12,95%). Em jogos 2D/3D
  leves com períodos ociosos (como New Super Mario Bros.), o ganho proporcional tende a aproximar ou
  manter 60 FPS (**não verificado** nas ROMs comerciais até o usuário rodar `--benchmark`); caso
  cenas pesadas ainda caiam abaixo de 60 FPS, o próximo salto estrutural é cache de blocos
  pré-decodificados ou recompilador dinâmico (geração de bytecode JVM) para ARM9/ARM7.
- **N64:** `N64Memory.write` caiu de 12,06% para 1,94% (`MipsCpu.write`) e `Buffer.checkIndex`
  desapareceu. O custo restante concentra-se no interpretador do RSP (`Rsp.step` 19,90%,
  `RspVectors.execute` 12,30%, `RspVectors.transfer` 9,06%, `Rsp.run` 6,96%, `RspVectors.products`
  5,18% — total de 53,4%) e no interpretador VR4300 (`MipsCpu.read` 16,34%, `MipsCpu.dispatch`
  13,59%). Se jogos comerciais ainda ficarem abaixo da meta em cenas pesadas, os próximos passos
  justificados pelo perfil são HLE para microcódigos comuns do RSP (gráficos/áudio) e cache de blocos
  ou recompilador dinâmico para VR4300/RSP.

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
