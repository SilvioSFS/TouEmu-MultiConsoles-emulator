# Compatibilidade por console e critérios de aceitação

Atualizado em 30 de dezembro de 2026 (TouEmu `1.0.0` — Roadmap Mestre Prioridades A–G concluídas).

## Critérios de status

- **funciona:** executa jogos e testes com fidelidade consistente, áudio estável e recursos completos.
- **jogável:** cumpre integralmente o critério de **boa experiência** abaixo (imagem correta em todos os marcos do jogo, velocidade `≥ 90%` do console real sem travadas, `1%` mais lento `> 80%`, áudio sem estalos, controles responsivos e estabilidade de `10` minutos com memória estável) — **somente marcado após confirmação explícita do usuário**.
- **parcial:** inicia e avança (com vídeo parcial, velocidade abaixo de `90%`, travamento pós-menu ou recursos pendentes).
- **não inicia:** falha ao abrir ou trava antes de executar.
- **não verificado:** ainda não validado interativamente pelo usuário em jogo real.

> **Regra permanente de honestidade:** nenhum jogo ou console é marcado como **jogável** sem confirmação direta do usuário. Onde a meta de `≥ 90%` de velocidade real ou `10` minutos de estabilidade ainda não foi alcançada ou verificada, a velocidade real medida e o gargalo técnico permanecem documentados abertamente abaixo.

---

## Resumo por console (TouEmu `1.0.0`)

| Console | Estado atual honesto | Núcleo e renderizador | Suítes públicas de precisão e testes (`364/364` PASS) |
| --- | --- | --- | --- |
| **NES** | **funciona** (mapeadores parciais) | `binjnes` (C/JNI) | `nestest` PASS; Blargg `instr_test-v5` 16/16 PASS; `apu_test` 8/8 PASS; `ppu_tests` 5/5 BOOT_OK; smoke test ao vivo no `.deb` (`256×240 @ 60,10 Hz`) |
| **GB / GBC** | **funciona** | `mGBA 0.10.5` (C/JNI) | `cgb-acid2` 100,00% PASS; `dmg-acid2` 99,95% PASS; `cpu_instrs` 10/11 PASS; Mooneye 14/16 PASS; smoke test ao vivo no `.deb` (`160×144 @ 59,73 Hz`) |
| **GBA** | **funciona** | `mGBA 0.10.5` (C/JNI) | `jsmolka/gba-tests` 4/10 PASS, 6/10 FAIL, 3/3 PPU BOOT_OK; `armwrestler-gba-fixed` BOOT_OK; smoke test ao vivo no `.deb` (`240×160 @ 59,73 Hz`) |
| **Nintendo DS** | **parcial** (núcleo completo + `ArmJit` A2/A3 + refinamento 3D/2D + sem fio local na janela principal) | Java próprio (`nds/` + `ArmJit` 4 KiB/LRU/async/superblocos) · OpenGL 3.3+/4.4 (`ds3d_main_v4`) + Software | `rockwrestler.nds` BOOT_OK; `DsHardwareTest` (15), `DsBootTest` (9), `MarcoC1NdsFinalAndJitTest` (10) e `MarcoD2MultiplayerTest` PASS (`656–763 MIPS`, `10.500` blocos LRU com `0` colisões, `BLDCNT`/`OBJWIN`/janelas, `ds3d_main_v4` UV distante + opacos→translúcidos + batching de partículas + PBO ring, `LinkedNdsConsole` 2×2 + toque duplo) |
| **Nintendo 64** | **parcial** (núcleo auditado + `MipsJit` A2/A3 + 4 portas + 16:9; aguarda revalidação ao vivo pós-C2) | Java próprio (`n64/` + `MipsJit` 4 KiB/LRU/async/superblocos/FPU) · OpenGL 3.3+/4.4 + Software | `Dillonb/n64-tests` 26/26 PASS (incluindo `sra`/`srav`); 23 testes N64 + `MarcoC2N64FinalAndJitTest` (10) PASS (`1.050,2 MIPS` = `25,66×`, `10.500` blocos LRU com `0` colisões, fuzzer 40 programas em 31 regs, `.z64`/`.v64`/`.n64`, 4 portas + Controller/Rumble Pak, saves EEPROM/SRAM/FlashRAM, `N64Audio` zero-alloc, 16:9 + GL `2×`) |
| **Nintendo GameCube** | **parcial / não jogável** (em desenvolvimento) | Java próprio (`gamecube/` + `GekkoJit` A2/A3, relógio real `486 MHz`, modo desempenho opcional `25–100%`) · **Vulkan 1.1+ nativo** (`0` erros Khronos Core+Sync) / OpenGL 3.3+ / Software | `gctester_v0.4.dol` BOOT_OK; 11 formatos de textura CPU ref vs. GPU, mipmaps, TEV swaps, `EFB→Tex 0x0..0xC`, alfa XFB opaco `0xFF`, VMA estável (`115,2 MiB`), 4 portas + Netplay 2P, Memory Card YAGCD, `0` travamentos nos relatórios de 60 s; *Luigi's Mansion* atinge `23,7–27,3 ms/q` (`33–37 q/s` méd.), mas cai no laço pós-menu `0x00000000` sob `.nkit.iso` |
| **Nintendo 3DS** | **parcial / não jogável** (em desenvolvimento) | Java próprio (`3ds/` + `Arm11Jit` A2/A3, relógio real `268,12 MHz`, modo desempenho opcional `25–100%`) · **Vulkan 1.1+ nativo** (`0` erros Khronos Core+Sync) / OpenGL 3.3+ / Software | `3DSident.3dsx` BOOT_OK; equivalência pixel a pixel Vulkan vs. OpenGL (`_b0` corrigido), `VMA` plano (`75,2 MiB`), `0` IRQs GSP perdidas, `DSP:Event` 1:1, `HID:Pad`, `ArbitrateAddress 0..4`, serviços HLE completos; *Pokémon X* em `26,0 FPS · 43,0% · 57,72 MIPS` (`50%` relógio, PNGs nítidos de Xerneas e *"PRESS START"*), ainda abaixo de `90%` e sem `GSH` 3D completo |

---

## Critério de Aceitação Final ("Boa Experiência" por jogo — Prioridade G)

Critério exigido pelo [ROADMAP.md](ROADMAP.md):
1. **Imagem correta nos marcos do jogo**;
2. **Velocidade `≥ 90%` do console real e sem travadas** (ou, quando ainda não alcançável no hardware `i3-8100` 4C/4T + RX 580, **velocidade real medida e gargalo documentados**);
3. **Execução contínua de `10` minutos sem travar e com memória estável** (Heap, Metaspace, Code Cache e VMA estáveis, `0` travamentos do Vigia);
4. **Confirmação explícita do usuário** antes de marcar qualquer título como **`jogável`**.

| Jogo (Console) | Marcos visuais exigidos | Situação atual honesta dos marcos | Velocidade medida (`i3-8100` + `RX 580`) | Meta `≥ 90%` atingida? | Estabilidade `10 min` + memória | Status oficial | Gargalos restantes medidos |
| --- | --- | --- | --- | --- | --- | --- | --- |
| ***Luigi's Mansion*** (GameCube · `.nkit.iso`) | Logo · Título · Novo jogo · Introdução · Controle do personagem | Logo e menu título alcançados com imagem limpa e alfa XFB `0xFF` opaco (pós-B2); após iniciar novo jogo entra no laço `0x00000000` (`.nkit.iso`) | `23,7 ms/q` (`37,1 q/s` méd., `28 FPS · 47% · 229,8 MIPS` em `100%` fiel); `27,3 ms/q` (`33,1 q/s` méd. em `50%` opcional); `GPU HW = 0,43 ms` | **Não** (`47%` em `100%` fiel) | `60 s` validados sem travar (`VMA 115,2 MiB` estável); **`10 min` contínuos: não verificado** | **parcial / não jogável** | 1) Laço pós-menu `0x00000000` sob `.nkit.iso` (testar com `.iso` original sem redução NKit); 2) Custo CPU do `GekkoJit` em `486 MHz` fiel (faltam FPU e Paired Singles compilados no JIT para sair de `~230 MIPS` rumo a `≥ 437 MIPS` / `90%`). |
| ***Pokémon X*** (Nintendo 3DS · `.3ds`) | Logos · Introdução · Título · Novo jogo | Seleção de idioma (Pikachu + `shared_font.bin`), introdução em vídeo (`y2r:u` + Xerneas nítido na floresta `159,25/255`) e tela título *"Pokémon · PRESS START"* confirmados nos PNGs pós-B2; Novo jogo / cenas 3D completas em campo aguardam validação | `26,0 FPS · 43,0% · 57,72 MIPS` (`35,0 ms/q` em `50%` opcional, `GPU HW = 0,12 ms`, `VMA 75,2 MiB` plano); em `100%` fiel (`268,12 MHz`), `~21–24%` na introdução | **Não** (`~22%` em `100%` fiel; `43%` em `50%` opcional) | `60 s` validados sem travar (`VMA 75,2 MiB` plano, LRU `96/96 MiB` estável); **`10 min` contínuos: não verificado** | **parcial / não jogável** | 1) Custo CPU do `Arm11Jit` em `268,12 MHz` fiel (`CPU JIT = 82,6%` do tempo de quadro — falta compilação JIT de VFPv2 e redução adicional do despacho multi-thread); 2) Falta execução de bytecode de **Geometry Shader (`GSH`, `0x280..0x2AF`)** para geometria avançada de cenas 3D em campo. |
| ***Metroid Prime: Hunters*** (Nintendo DS) | Menu · Jogo 3D | Menu e jogo 3D corrigidos e confirmados pelo usuário pós-C1 (`0x04100010` e menu preto resolvidos) | **`60 FPS · 100% · 6,9 ms`** (ao vivo pós-C1, RX 580 OpenGL `2×`) | **Sim (na cena testada)** | **`10 min` contínuos + campanha completa: não verificado** | **parcial** *(aguarda confirmação de 10 min / campanha para `jogável`)* | Validação prolongada (10 min + múltiplas fases) pelo usuário. |
| ***New Super Mario Bros.*** (Nintendo DS) | Introdução · Mapa · Fases | Introdução e mapa rodando; correções de UV distante (`ds3d_main_v4`), opacos→translúcidos, `glBlendFuncSeparate` e batching de explosões aplicadas pós-C2 | `123,56 FPS` headless (Marco 1); pós-refinamento C2 aguarda medição ao vivo | **Não verificado ao vivo pós-refinamento** | **`10 min` contínuos: não verificado** | **parcial** | Revalidação ao vivo pelo usuário para confirmar eliminação dos artefatos do mapa e estabilidade nas explosões de raios. |
| ***The Legend of Zelda: Ocarina of Time*** (Nintendo 64) | Título · Introdução · Mundo/Mapa | Artefatos de texturas e piscadas corrigidos em marcos anteriores; novo `MipsJit` A2/A3 (`1.050 MIPS`) aguarda revalidação ao vivo | **`86,6–98,0 FPS`** (`2×`, pré-C2; acima dos `20 FPS` originais) | **Não revalidado pós-C2** | **`10 min` contínuos: não verificado** | **parcial** | Revalidação ao vivo pós-C2 (`MipsJit` + `16:9` + `N64Audio` zero-alloc) e teste de 10 min pelo usuário. |

---

## Jogos comerciais por console (histórico detalhado)

### NES

| Jogo | Status | FPS médio / 1% mais lento | Confirmação do usuário | Observações |
| --- | --- | --- | --- | --- |
| *(nenhum título comercial confirmado ainda)* | não verificado | — | Pendente | Referência de ROM pública `nestest.nes`: **604,69 FPS** / **161,43 FPS** (1% low), `0` underruns. |

### Game Boy / Game Boy Color (GB / GBC)

| Jogo | Status | FPS médio / 1% mais lento | Confirmação do usuário | Observações |
| --- | --- | --- | --- | --- |
| *(nenhum título comercial confirmado ainda)* | não verificado | — | Pendente | Referência de ROM pública `cgb-acid2.gbc`: **2.837,80 FPS** / **319,85 FPS** (1% low), `0` underruns. |

### Game Boy Advance (GBA)

| Jogo | Status | FPS médio / 1% mais lento | Confirmação do usuário | Observações |
| --- | --- | --- | --- | --- |
| *(nenhum título comercial confirmado ainda)* | não verificado | — | Pendente | Referência de ROM pública `arm.gba`: **3.202,87 FPS** / **369,41 FPS** (1% low), `0` underruns. |

### Nintendo DS (NDS)

| Jogo | Status | FPS médio / 1% mais lento (`2×`, RX 580) | Confirmação do usuário | Observações |
| --- | --- | --- | --- | --- |
| *New Super Mario Bros. (USA)* | **parcial** | `123,56 FPS` / `23,14 FPS` (Marco 1 `1×`, headless); pós-refinamento C2 aguarda revalidação ao vivo | Usuário confirmou execução pós-C1 e reportou quedas nas explosões de raios e artefatos no mapa; correções aplicadas (`ds3d_main_v4` UV distante, opacos→translúcidos, `glBlendFuncSeparate`, shadow skip, `depthEqual`, batching + PBO ring + fast-path `DsVideo`), revalidação ao vivo pendente | Aguarda revalidação do usuário para confirmar eliminação dos artefatos do mapa, FPS estável nas explosões e teste de 10 minutos. |
| *Metroid Prime - Hunters (USA) (Rev 1)* | **parcial** | **`60 FPS · 100% · 6,9 ms`** (ao vivo pós-C1, RX 580 OpenGL `2×`) | Usuário confirmou correção pós-C1 (`0x04100010` e menu preto resolvidos); teste de 10 min e campanha completa pendentes | Renderização 3D em tela dupla (`2×`) fluida e sem regressões. |

### Nintendo 64 (N64)

| Jogo | Status | FPS médio / 1% mais lento (`2×`, RX 580) | Confirmação do usuário | Observações |
| --- | --- | --- | --- | --- |
| *The Legend of Zelda: Ocarina of Time (USA) (Rev 2)* | **parcial** | **`86,63–97,96 FPS`** / **`21,06–31,60 FPS`** (`2×`, pré-C2; revalidação pós-C2 `MipsJit` A2/A3 pendente) | Validado visualmente em marcos anteriores (artefatos de texturas e piscadas corrigidos); revalidação pós-C2 e teste de 10 min pendentes | Acima dos 20 FPS originais do jogo em `2×`; novo `MipsJit` (`1.050 MIPS`, sem teto de 128 classes, superblocos e FPU) aguarda validação ao vivo. |

### Nintendo GameCube (GAMECUBE)

| Jogo | Status | Velocidade real / FPS (`486 MHz`, `2×`, RX 580 Vulkan) | Confirmação do usuário | Observações |
| --- | --- | --- | --- | --- |
| *Luigi's Mansion (USA)* (`.nkit.iso`) | **parcial / não jogável** | **`23,7 ms/q`** (`28,0 FPS · 47,0% · 229,8 MIPS` em `100%` fiel pós-A6) · **`27,3 ms/q`** (`33,1 q/s` méd., `VMA 115,2 MiB`, `GPU HW 0,43 ms` em `50%` opcional pós-B2) | Usuário confirmou evolução estrutural (`DEC` por borda, `0` travamentos, VMA estável `115,2 MiB`, alfa XFB opaco corrigido, Memory Card sem corrupção), mas **ainda não jogável** | `GekkoJit` A2/A3 (tabela `4 KiB`, LRU `96 MiB`, async, superblocos, `0` colisões) e os 11 formatos GX estão concluídos; restam o laço pós-menu `0x00000000` sob `.nkit.iso` (testar com `.iso` original), compilação JIT de FPU/Paired Singles para atingir `≥ 90%` em `486 MHz` fiel e teste contínuo de `10 min`. |

### Nintendo 3DS (N3DS)

| Jogo | Status | Velocidade real / FPS (`268,12 MHz`, `2×`, RX 580 Vulkan) | Confirmação do usuário | Observações |
| --- | --- | --- | --- | --- |
| *Pokémon X (USA)* (`.3ds`) | **parcial / não jogável** | **`26,0 FPS · 43,0% · 57,72 MIPS`** (`35,0 ms/q` em `50%` opcional pós-B2, `GPU HW 0,12 ms`, `VMA 75,2 MiB` plano; `~22%` em `100%` fiel) | Usuário confirmou evolução estrutural (idioma com Pikachu + `shared_font.bin`, introdução Xerneas nítida e *"Pokémon · PRESS START"* sem artefatos pós-B2, `0` travamentos), mas **ainda não jogável** | `Arm11Jit` A2/A3 (LRU `96 MiB`, `0` colisões), `DSP:Event` 1:1, `HID:Pad`, `ArbitrateAddress 0..4`, `gsp::Gpu` (`0` IRQs perdidas), `y2r:u` zero-alocação e equivalência Vulkan vs. OpenGL estão concluídos; restam Geometry Shader (`GSH`, `0x280..0x2AF`), compilação JIT de VFPv2 para atingir `≥ 90%` em `268,12 MHz` fiel e teste contínuo de `10 min`. |

---

## Como atualizar esta tabela

Ao confirmar um jogo (ou um teste contínuo de `10` minutos com memória estável) no desktop ou no Android, informe o nome do jogo, console, backend gráfico (`Vulkan`, `OpenGL` ou `Software`), os marcos alcançados, a estabilidade de áudio/controles e o `FPS · %` observado — somente então o status será promovido a **`jogável`**.
