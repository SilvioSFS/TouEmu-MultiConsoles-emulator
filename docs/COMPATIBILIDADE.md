# Compatibilidade por console

Atualizado em 27 de dezembro de 2026 (Ciclo GC/3DS + Vulkan — Marco 6: Fechamento).

## Critérios de status

- **funciona:** executa jogos e testes com fidelidade consistente, áudio estável e recursos completos.
- **jogável:** mantém pelo menos **90% do FPS nativo**, **1% mais lento acima de 80%**, áudio sem estalos (zero underruns em jogo normal) e controles responsivos — **somente marcado após confirmação do usuário**.
- **parcial:** inicia e avança (com vídeo parcial, quedas de FPS, áudio incompleto ou recursos pendentes).
- **não inicia:** falha ao abrir ou trava antes de executar.
- **não verificado:** ainda não validado interativamente pelo usuário em jogo real.

> **Regra de preenchimento:** as linhas de jogos comerciais abaixo só recebem status final de jogabilidade quando **confirmados pelo usuário**. Medições automáticas em linha de comando (`--benchmark`) aparecem marcadas explicitamente como *medição headless* quando ainda não houve validação interativa completa até o fim do jogo.

---

## Resumo por console (Marco 6 — Fechamento)

| Console | Estado atual honesto | Núcleo e renderizador | Suítes públicas de precisão e testes |
| --- | --- | --- | --- |
| **NES** | **funciona** (mapeadores parciais) | `binjnes` (C/JNI) | `nestest` PASS; Blargg `instr_test-v5` 16/16 PASS; `apu_test` 8/8 PASS; `ppu_tests` 5/5 BOOT_OK |
| **GB / GBC** | **funciona** | `mGBA 0.10.5` (C/JNI) | `cgb-acid2` 100,00% PASS; `dmg-acid2` 99,95% PASS; `cpu_instrs` 10/11 PASS; Mooneye 14/16 PASS |
| **GBA** | **funciona** | `mGBA 0.10.5` (C/JNI) | `jsmolka/gba-tests` 4/10 PASS, 6/10 FAIL, 3/3 PPU BOOT_OK; `armwrestler-gba-fixed` BOOT_OK |
| **Nintendo DS** | **parcial** (experimental) | Java próprio (`nds/` + `ArmJit`) · OpenGL 3.3+/4.4 + Software | `rockwrestler.nds` BOOT_OK (`47.454` px); piscadas 3D em tela dupla corrigidas; 15 testes `DsHardwareTest` PASS |
| **Nintendo 64** | **parcial** (experimental) | Java próprio (`n64/` + `MipsJit`) · OpenGL 3.3+/4.4 + Software | `Dillonb/n64-tests` 26/26 PASS (incluindo `sra`/`srav`); artefatos e tremedeira corrigidos; 23 testes N64 PASS |
| **Nintendo GameCube** | **parcial** (experimental) | Java próprio (`gamecube/` + `GekkoJit`) · **Vulkan 1.1+ nativo** / OpenGL 3.3+ / Software | `gctester_v0.4.dol` BOOT_OK; todos os 11 formatos de textura + TLUT + Memory Card YAGCD Slots A/B + JAudio `DSPINT` diferido + testes diferenciais JIT PASS |
| **Nintendo 3DS** | **parcial** (experimental) | Java próprio (`3ds/` + `Arm11Jit`) · **Vulkan 1.1+ nativo** / OpenGL 3.3+ / Software | `3DSident.3dsx` BOOT_OK; NCCH/RomFS AES-128-CTR + `.3dsx` + SaveData metadados + `y2r:u` + `shared_font.bin` + testes diferenciais JIT PASS |

---

## Jogos comerciais por console

### NES

| Jogo | Status | FPS médio / 1% mais lento | Confirmação do usuário | Observações |
| --- | --- | --- | --- | --- |
| *(nenhum título comercial confirmado ainda)* | não verificado | — | Pendente | Referência de ROM pública `nestest.nes`: **604,69 FPS** / **161,43 FPS** (1% low), 0 underruns. |

### Game Boy / Game Boy Color (GB / GBC)

| Jogo | Status | FPS médio / 1% mais lento | Confirmação do usuário | Observações |
| --- | --- | --- | --- | --- |
| *(nenhum título comercial confirmado ainda)* | não verificado | — | Pendente | Referência de ROM pública `cgb-acid2.gbc`: **2.837,80 FPS** / **319,85 FPS** (1% low), 0 underruns. |

### Game Boy Advance (GBA)

| Jogo | Status | FPS médio / 1% mais lento | Confirmação do usuário | Observações |
| --- | --- | --- | --- | --- |
| *(nenhum título comercial confirmado ainda)* | não verificado | — | Pendente | Referência de ROM pública `arm.gba`: **3.202,87 FPS** / **369,41 FPS** (1% low), 0 underruns. |

### Nintendo DS (NDS)

| Jogo | Status | FPS médio / 1% mais lento (`2×`, RX 580) | Confirmação do usuário | Observações |
| --- | --- | --- | --- | --- |
| *New Super Mario Bros. (USA)* | **parcial** | `123,56 FPS` / `23,14 FPS` (Marco 1 `1×`, headless) | Aguardando confirmação interativa | Média > 2× do nativo; revalidação em `2×` pós-otimizações pendente. |
| *Metroid Prime - Hunters (USA) (Rev 1)* | **parcial** | **`190,87 FPS`** (`181,75` M6) / **`36,93 FPS`** (`p99 22,36 ms`, `0` GC, `0` underruns) | Validado visualmente pelo usuário (piscadas 3D corrigidas); campanha completa pendente | Renderização 3D em tela dupla (`2×`) sem piscadas em OpenGL 4.4. |

### Nintendo 64 (N64)

| Jogo | Status | FPS médio / 1% mais lento (`2×`, RX 580) | Confirmação do usuário | Observações |
| --- | --- | --- | --- | --- |
| *The Legend of Zelda: Ocarina of Time (USA) (Rev 2)* | **parcial** | **`86,63–97,96 FPS`** / **`21,06–31,60 FPS`** (`2×`, picos `-80%` a `-95%`, `0` GC) | Validado visualmente pelo usuário (artefatos de texturas e piscadas corrigidos); campanha completa pendente | Acima dos 20 FPS originais do jogo em `2×` (`640×480` interno). |

### Nintendo GameCube (GAMECUBE)

| Jogo | Status | FPS médio / 1% mais lento (`2×`, RX 580) | Confirmação do usuário | Observações |
| --- | --- | --- | --- | --- |
| *Luigi's Mansion (USA)* (`.nkit.iso`) | **parcial** (avançando em cena 3D) | **Cutscene 3D Floresta:** **`74,80 FPS`** / **`25,68 FPS`** (Vulkan `2×`, `0/120` picos) · **File Select 3D:** `29,18` (Vulkan) / `38,23 FPS` (OpenGL) | Validado pelo usuário no Marco 3 (artefatos eliminados, File Select limpo sem erro de save) e no Marco 5 (fluidez aprovada); exploração completa da mansão pendente | Passa título, File Select sem erro de Memory Card e executa a cutscene 3D da Floresta (`~1.220 draws/q`) acima de 30 FPS em Vulkan 1.4; `EFB→Tex` no File Select ainda usa readback síncrono. |

### Nintendo 3DS (N3DS)

| Jogo | Status | FPS médio / 1% mais lento (`2×`, RX 580) | Confirmação do usuário | Observações |
| --- | --- | --- | --- | --- |
| *Pokémon X (USA)* (`.3ds`) | **parcial** | **Tela de idioma + logo:** **`169,74 FPS`** / **`80,11 FPS`** (Vulkan `2×`, `0/120` picos) · **`203,30 FPS`** / **`123,46 FPS`** (OpenGL `2×`) | Validado pelo usuário até seleção de idioma com Pikachu + `shared_font.bin` e fluidez no Marco 5; avanço pós-título pendente | Duas telas completas (`400×240 + 320×240`), SaveData `CARD2` 1.024 KiB sem erro, `y2r:u` real com **0 contadores não suportados** e logo *Pokémon X*; após o logo de título, aguarda cena 3D do Prof. Sycamore (Core 0 `0x0011095C` / `dsp::DSP` canal 3) e Geometry Shader (`GSH`) completo para o FMV. |

---

## Como atualizar esta tabela

Ao confirmar um jogo no desktop ou no Android, informe o nome do jogo, console, backend gráfico (`Vulkan`, `OpenGL` ou `Software`), se o áudio e os controles ficaram estáveis e o FPS observado — a linha correspondente será atualizada aqui com a confirmação explícita.
