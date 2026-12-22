# Compatibilidade por console

Atualizado em 21 de dezembro de 2026 (Marco 1 — Medição e precisão).

## Critérios de status

- **funciona:** executa jogos e testes com fidelidade consistente, áudio estável e recursos completos.
- **jogável:** mantém pelo menos **90% do FPS nativo**, **1% mais lento acima de 80%**, áudio sem estalos (zero underruns em jogo normal) e controles responsivos — **somente marcado após confirmação do usuário**.
- **parcial:** inicia e avança (com vídeo parcial, quedas de FPS, áudio incompleto ou recursos pendentes).
- **não inicia:** falha ao abrir ou trava antes de executar.
- **não verificado:** ainda não validado interativamente pelo usuário em jogo real.

> **Regra de preenchimento:** as linhas de jogos comerciais abaixo só recebem status final de jogabilidade quando **confirmados pelo usuário**. Medições automáticas em linha de comando (`--benchmark`) aparecem marcadas explicitamente como *medição headless — aguardando confirmação do usuário* quando ainda não houve validação interativa completa.

---

## Resumo por console (Marco 1)

| Console | Estado atual honesto | Núcleo | Suítes públicas de precisão (Marco 1) |
| --- | --- | --- | --- |
| **NES** | **funciona** (mapeadores parciais) | `binjnes` (C/JNI) | `nestest` PASS; Blargg `instr_test-v5` 16/16 PASS; `apu_test` 8/8 PASS; `ppu_tests` 5/5 BOOT_OK |
| **GB / GBC** | **funciona** | `mGBA 0.10.5` (C/JNI) | `cgb-acid2` 100,00% PASS; `dmg-acid2` 99,95% PASS; `cpu_instrs` 10/11 PASS (1 timeout VRAM); Mooneye 14/16 PASS |
| **GBA** | **funciona** | `mGBA 0.10.5` (C/JNI) | `jsmolka/gba-tests` 4/10 PASS, 6/10 FAIL, 3/3 PPU BOOT_OK; `armwrestler-gba-fixed` BOOT_OK |
| **Nintendo DS** | **parcial** (experimental) | Java próprio (`nds/`) | `rockwrestler.nds` BOOT_OK (`47.454` px, ARM9+ARM7 estáveis) |
| **Nintendo 64** | **parcial** (experimental) | Java próprio (`n64/`) | `Dillonb/n64-tests` 24/26 PASS (`sra`/`srav` FAIL); `PeterLemon` 0/3 PASS |
| **Nintendo GameCube** | **parcial** (experimental) | Java próprio (`gamecube/`) | `gctester_v0.4.dol` BOOT_OK (`89,9M` instr., `XFB=sim`) |
| **Nintendo 3DS** | **parcial** (experimental) | Java próprio (`3ds/`) | `3DSident.3dsx` BOOT_OK (`72,0M` instr., `4,96M` SVCs) |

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

| Jogo | Status | FPS médio / 1% mais lento (headless) | Confirmação do usuário | Observações |
| --- | --- | --- | --- | --- |
| *New Super Mario Bros. (USA)* | **parcial** | **123,56 FPS** / **23,14 FPS** (1% low) | Aguardando confirmação interativa no Marco 1 | Média > 2× do nativo, mas 1% low cai abaixo de 80% (47,8 FPS) e causa 57 underruns simulados em 1×. |
| *Metroid Prime - Hunters (USA) (Rev 1)* | **parcial** | **142,40 FPS** / **33,60 FPS** (1% low) | Vídeo validado em rodada anterior; jogabilidade completa aguardando confirmação | Cena 3D e menus exibidos; 1% low abaixo de 80% (60 underruns simulados em 1×). |

### Nintendo 64 (N64)

| Jogo | Status | FPS médio / 1% mais lento (headless) | Confirmação do usuário | Observações |
| --- | --- | --- | --- | --- |
| *The Legend of Zelda: Ocarina of Time (USA) (Rev 2)* | **parcial** | **83,01 FPS** / **16,43 FPS** (1% low) | Menu/vídeo validados em rodada anterior; jogabilidade completa aguardando confirmação | Média 138,5% do campo NTSC, mas picos de até 75,94 ms derrubam o 1% low para 16,43 FPS (205 underruns simulados). |

### Nintendo GameCube (GAMECUBE)

| Jogo | Status | FPS médio / 1% mais lento (headless) | Confirmação do usuário | Observações |
| --- | --- | --- | --- | --- |
| *Luigi's Mansion (USA)* | **parcial** | **11,86 FPS** / **5,25 FPS** (1% low) | Aguardando confirmação interativa | Renderiza cena 3D noturna em 640×480 e tela "PRESS START !"; gargalo de **90,3%** no rasterizador software `FlipperGpu` (76,10 ms/q). |

### Nintendo 3DS (N3DS)

| Jogo | Status | FPS médio / 1% mais lento (headless) | Confirmação do usuário | Observações |
| --- | --- | --- | --- | --- |
| *Pokémon X (USA)* | **parcial** | **30,97 FPS** / **6,78 FPS** (1% low) | Aguardando confirmação interativa | Carrega 4 `.cro`, roda 6 threads ARM11 e renderiza gradiente PICA200 VSH na tela inferior; textos/UI/ETC1 pendentes e **88,7%** do tempo em `Pica200Gpu` software (4 GCs). |

---

## Como atualizar esta tabela

Ao confirmar um jogo no desktop ou no Android, informe o nome do jogo, console, se o áudio e controles ficaram estáveis e o FPS observado — a linha correspondente será atualizada aqui com a confirmação explícita.
