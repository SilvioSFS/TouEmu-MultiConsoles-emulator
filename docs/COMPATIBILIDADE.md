# Compatibilidade por console

Atualizado em 29 de dezembro de 2026 (Roadmap Mestre — Marco C2: Nintendo 64 otimizado A2/A3 + auditoria completa de hardware/UI, e feedback ao vivo do usuário no Marco C1 DS).

## Critérios de status

- **funciona:** executa jogos e testes com fidelidade consistente, áudio estável e recursos completos.
- **jogável:** mantém pelo menos **90% do FPS nativo**, **1% mais lento acima de 80%**, áudio sem estalos (zero underruns em jogo normal) e controles responsivos — **somente marcado após confirmação do usuário**.
- **parcial:** inicia e avança (com vídeo parcial, quedas de FPS, áudio incompleto ou recursos pendentes).
- **não inicia:** falha ao abrir ou trava antes de executar.
- **não verificado:** ainda não validado interativamente pelo usuário em jogo real.

> **Regra de preenchimento:** as linhas de jogos comerciais abaixo só recebem status final de jogabilidade quando **confirmados pelo usuário**. Medições automáticas em linha de comando (`--benchmark`) aparecem marcadas explicitamente como *medição headless* quando ainda não houve validação interativa completa até o fim do jogo.

---

## Resumo por console (Roadmap Mestre — Marco C2)

| Console | Estado atual honesto | Núcleo e renderizador | Suítes públicas de precisão e testes |
| --- | --- | --- | --- |
| **NES** | **funciona** (mapeadores parciais) | `binjnes` (C/JNI) | `nestest` PASS; Blargg `instr_test-v5` 16/16 PASS; `apu_test` 8/8 PASS; `ppu_tests` 5/5 BOOT_OK |
| **GB / GBC** | **funciona** | `mGBA 0.10.5` (C/JNI) | `cgb-acid2` 100,00% PASS; `dmg-acid2` 99,95% PASS; `cpu_instrs` 10/11 PASS; Mooneye 14/16 PASS |
| **GBA** | **funciona** | `mGBA 0.10.5` (C/JNI) | `jsmolka/gba-tests` 4/10 PASS, 6/10 FAIL, 3/3 PPU BOOT_OK; `armwrestler-gba-fixed` BOOT_OK |
| **Nintendo DS** | **parcial** (núcleo completo + `ArmJit` A2/A3 + refinamento 3D/2D pós-feedback em *NSMB*) | Java próprio (`nds/` + novo `ArmJit` 4 KiB/LRU/async/superblocos) · OpenGL 3.3+/4.4 (`ds3d_main_v4`) + Software | `rockwrestler.nds` BOOT_OK; 15 testes `DsHardwareTest` + 9 `DsBootTest` + 10 `MarcoC1NdsFinalAndJitTest` PASS (`656–763 MIPS`, `10.500` blocos LRU com `0` colisões, `BLDCNT`/`OBJWIN`/janelas, `VTX_10`/Decal/W-buffer/opacos→translúcidos/shadow skip/UV distante `w=500`/batching de partículas, SWI HLE, IPC zero-alloc, áudio 16 ch, 6 layouts/toque) |
| **Nintendo 64** | **parcial** (núcleo auditado + `MipsJit` A2/A3; aguarda confirmação interativa pós-C2) | Java próprio (`n64/` + novo `MipsJit` 4 KiB/LRU/async/superblocos/FPU) · OpenGL 3.3+/4.4 + Software | `Dillonb/n64-tests` 26/26 PASS (incluindo `sra`/`srav`); 23 testes N64 + 10 `MarcoC2N64FinalAndJitTest` PASS (`1.050,2 MIPS` = `25,66×`, `10.500` blocos LRU com `0` colisões, fuzzer 40 programas em 31 regs, `.z64`/`.v64`/`.n64`, PIF 4 portas/Controller Pak/Rumble Pak, saves EEPROM/SRAM/FlashRAM, `N64Audio` zero-alloc, 16:9 + GL `2×`) |
| **Nintendo GameCube** | **parcial / não jogável** (em desenvolvimento) | Java próprio (`gamecube/` + `GekkoJit` A2/A3, relógio real `486 MHz`, modo opcional `25–100%`) · **Vulkan 1.1+ nativo** (`0` erros Khronos Core+Sync) / OpenGL 3.3+ / Software | `gctester_v0.4.dol` BOOT_OK; 11 formatos CPU ref vs. GPU, mipmaps, TEV swaps, `EFB→Tex 0x0..0xC`, alfa XFB opaco, VMA estável (`115,2 MiB`), `0` travamentos; *Luigi's Mansion* a `27,3 ms/q` (`50%` relógio) / `23,7 ms/q` (`100%`), mas ainda cai no laço pós-menu sob `.nkit.iso` |
| **Nintendo 3DS** | **parcial / não jogável** (em desenvolvimento) | Java próprio (`3ds/` + `Arm11Jit` A2/A3, relógio real `268,12 MHz`, modo opcional `25–100%`) · **Vulkan 1.1+ nativo** (`0` erros Khronos Core+Sync) / OpenGL 3.3+ / Software | `3DSident.3dsx` BOOT_OK; equivalência Vulkan vs. OpenGL (`_b0` corrigido), `VMA` plano (`75,2 MiB`), `0` IRQs GSP perdidas, `DSP:Event` 1:1; *Pokémon X* em `26,0 FPS · 43,0% · 57,72 MIPS` (`50%` relógio, PNGs nítidos de Xerneas e *"PRESS START"*), aguardando `GSH` 3D completo e mais velocidade para gameplay |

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
| *New Super Mario Bros. (USA)* | **parcial** | `123,56 FPS` / `23,14 FPS` (Marco 1 `1×`, headless); correções de mapa 3D e explosões aguardando revalidação ao vivo | Usuário confirmou execução pós-C1 e reportou quedas nas explosões de raios e artefatos no mapa; correções aplicadas (`ds3d_main_v4` UV distante, opacos→translúcidos, `glBlendFuncSeparate`, shadow skip, `depthEqual`, batching + PBO ring + fast-path `DsVideo`), revalidação ao vivo pendente | Executa a introdução e o mapa; aguarda revalidação do usuário para confirmar eliminação dos artefatos do mapa e estabilidade de FPS nas explosões. |
| *Metroid Prime - Hunters (USA) (Rev 1)* | **parcial** | **`60 FPS · 100% · 6,9 ms`** (ao vivo pós-C1, RX 580 OpenGL `2×`) | Usuário confirmou correção pós-C1 (`0x04100010` e menu preto resolvidos); campanha completa pendente | Renderização 3D em tela dupla (`2×`) fluida e sem regressões. |

### Nintendo 64 (N64)

| Jogo | Status | FPS médio / 1% mais lento (`2×`, RX 580) | Confirmação do usuário | Observações |
| --- | --- | --- | --- | --- |
| *The Legend of Zelda: Ocarina of Time (USA) (Rev 2)* | **parcial** | **`86,63–97,96 FPS`** / **`21,06–31,60 FPS`** (`2×`, picos `-80%` a `-95%`, `0` GC; revalidação pós-C2 `MipsJit` A2/A3 pendente) | Validado visualmente em marcos anteriores (artefatos de texturas e piscadas corrigidos); revalidação pós-C2 e campanha completa pendentes | Acima dos 20 FPS originais do jogo em `2×` (`640×480` interno); novo `MipsJit` (sem teto de 128 classes, superblocos e FPU) e MIPS na barra de status aguardam validação ao vivo. |

### Nintendo GameCube (GAMECUBE)

| Jogo | Status | Velocidade real / FPS (`486 MHz`, `2×`, RX 580 Vulkan) | Confirmação do usuário | Observações |
| --- | --- | --- | --- | --- |
| *Luigi's Mansion (USA)* (`.nkit.iso`) | **parcial / não jogável** | **`17,7–23,1%`** (`10,6–13,8 FPS`, `112,08 effMIPS`, `G1 -Xmx3g` pausa máx `9,61 ms`) | Usuário confirmou evolução estrutural (`DEC` corrigido, artefatos removidos, Memory Card sem corrupção), mas **ainda não jogável / longe de gameplay** | Com o relógio fiel de `486 MHz` (`8,108M` ciclos/q), o `i3-8100` ainda opera bem abaixo de `100%` (faltam FPU/paired-singles no `GekkoJit`, encadeamento direto entre blocos distintos e remoção do teto de `2.048` classes); `EFB→Tex` GPU sem readback e fluxo completo pós-menu até gameplay continuam pendentes. |

### Nintendo 3DS (N3DS)

| Jogo | Status | Velocidade real / FPS (`268,12 MHz`, `2×`, RX 580 Vulkan) | Confirmação do usuário | Observações |
| --- | --- | --- | --- | --- |
| *Pokémon X (USA)* (`.3ds`) | **parcial / não jogável** | Boot: **`23,4%`** (`14,05 FPS`) · Menus estáveis: **`122,7–140,5%`** (`73,6–84,3 FPS`) · Cena 3D comercial: **`~7 FPS` e tela preta** (relato do usuário) | Usuário confirmou evolução estrutural (seleção de idioma com Pikachu + `shared_font.bin`, sem travamento no kernel), mas **ainda não jogável** (tela preta a `~7 FPS` nas cenas 3D) | SaveData `CARD2` 1.024 KiB, `gsp::Gpu` com `0` IRQs perdidas, `ArbitrateAddress 0..4`, bloqueio real sem polling, `y2r:u` sem faixas verdes e `dsp::DSP` Pipe 2 alinhado já funcionam (avança em teste headless até logo *Pokémon X* e tela New Game); **bloqueador principal de gameplay:** falta execução de bytecode de **Geometry Shader (`GSH`, `0x280..0x2AF`)** no PICA200 para cenas 3D (`GEO_PRIM`), além de aceleração do `Arm11Jit` (VFPv2) e pipeline 3D para sair de `~7 FPS`. |

---

## Como atualizar esta tabela

Ao confirmar um jogo no desktop ou no Android, informe o nome do jogo, console, backend gráfico (`Vulkan`, `OpenGL` ou `Software`), se o áudio e os controles ficaram estáveis e o FPS observado — a linha correspondente será atualizada aqui com a confirmação explícita.
