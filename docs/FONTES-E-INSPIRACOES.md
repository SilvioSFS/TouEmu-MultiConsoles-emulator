# Fontes e inspirações técnicas

Este documento registra, por console e por grande otimização do TouEmu, a documentação técnica
pública consultada, os emuladores usados como inspiração arquitetural e as técnicas adotadas.

## Regra permanente

Esta política vale para **toda nova integração de console** e para **toda grande otimização**:

1. **Estudo prévio.** Antes de implementar um console novo ou uma otimização estrutural, estude a
   documentação técnica pública e como emuladores consolidados resolveram o problema.
2. **Registro por console.** Registre nesta página a documentação consultada, os emuladores usados
   como inspiração e as técnicas adotadas (arquitetura, escalonador, estratégia de renderização,
   tratamento de saves e BIOS, e compromissos entre precisão e desempenho).
3. **Implementação do zero (regra de licença).** Use apenas ideias, técnicas e especificações
   públicas. **Não copie nem traduza código** desses projetos (muitos têm licenças como GPL). Todo
   código próprio do TouEmu deve ser escrito do zero.
4. **Validação pública e registro honesto.** Valide com ROMs de teste públicas e registre o
   resultado em [ESTADO-DO-PROJETO.md](ESTADO-DO-PROJETO.md), marcando como **não verificado** tudo
   o que não tiver sido testado no ambiente ou hardware real.
5. **Paridade de arquitetura e recursos.** Todo novo console deve seguir a arquitetura descrita em
   [ARQUITETURA.md](ARQUITETURA.md) e oferecer o mesmo conjunto de recursos dos existentes: áudio,
   avanço rápido, rewind, save states, cheats, controles configuráveis, multiplayer, tema por
   console, biblioteca, leitura de `.zip`, instaladores e Android.

### Referências recomendadas por console

| Console | Documentação técnica pública | Emuladores de referência (inspiração técnica) |
| --- | --- | --- |
| GBA | GBATEK | mGBA, NanoBoyAdvance |
| Nintendo DS | GBATEK | melonDS, DeSmuME |
| GB / GBC | Pan Docs | SameBoy, Gambatte |
| NES | NESdev wiki | Mesen, Nestopia |
| Nintendo 64 | n64brew wiki, manuais públicos VR4300 / SGI RSP / RDP | Mupen64Plus, ares, ParaLLEl |
| PlayStation (PS1) | psx-spx (Nocash) | DuckStation |
| Super Nintendo (SNES) | Fullsnes / documentação pública SNESdev | bsnes, Snes9x |
| PlayStation 2 (PS2) | Documentação pública Emotion Engine / GS / IOP | PCSX2 |
| Outros consoles | Escolher a especificação pública mais reconhecida e registrar aqui | Escolher os emuladores mais respeitados e registrar aqui |

---

## Consoles atualmente integrados

### Game Boy Advance (GBA)

- **Situação no TouEmu:** núcleo nativo integrado via JNI (`gba/` e `core/src/main/native/mgba_bridge.c`).
- **Documentação consultada:** [GBATEK](https://mgba-emu.github.io/gbatek/) (cabeçalho de cartucho,
  tamanho e validação da BIOS de 16 KiB, formatos de trapaça GameShark/CodeBreaker).
- **Núcleo integrado / referências:** mGBA 0.10.5 (integrado como biblioteca nativa sob licença
  MPL 2.0, com SHA-256 verificado no build); NanoBoyAdvance como referência complementar para
  futuros estudos de precisão.
- **Técnicas adotadas:**
  - **Arquitetura:** `GbaConsole` encapsula `MgbaConsole` sobre o contrato `Console` (`Video`,
    `Audio`, `Input`), compartilhado entre desktop e Android.
  - **Escalonador:** avanço por quadro completo delegado ao núcleo nativo; o desktop sincroniza a
    taxa nativa em `EmulationLoop` com ajuste leve pela ocupação da fila PCM.
  - **Renderização:** framebuffer ARGB entregue pelo núcleo nativo e exibido via `DisplayPanel`
    (Java2D no desktop) ou `SurfaceView` (Android), com filtros e moldura por console.
  - **Saves e BIOS:** BIOS opcional de 16.384 bytes validada por `BootRom` (ou inicialização direta
    quando ausente/inválida); save states em 5 slots + slot automático + estado rápido e rewind no
    desktop.
  - **Precisão vs. desempenho:** alta compatibilidade e desempenho nativo em C via mGBA; cabo link
    local (`LinkedConsole`) alterna os dois núcleos conforme os eventos seriais. No pós-processamento
    opcional de **Qualidade gráfica**, `PixelScaler` (em `core/`) implementa do zero sob licença MIT
    os algoritmos públicos **Scale2x / EPX** (Eric's Pixel Expansion), **Ampliação suavizada de bordas
    2×** (`edgeSmooth2x`) e **anti-aliasing 1× sensível a bordas**, sem alterar o núcleo nem o modo
    **Original**.

### Game Boy / Game Boy Color (GB / GBC)

- **Situação no TouEmu:** núcleo nativo integrado via JNI (`gbc/` e `core/src/main/native/mgba_bridge.c`).
- **Documentação consultada:** Pan Docs (cabeçalho de cartucho, checksum, tabela de tamanhos e boot
  ROM de 2.304 bytes).
- **Núcleo integrado / referências:** mGBA 0.10.5 (MPL 2.0); SameBoy e Gambatte como referências
  técnicas para comportamento de hardware.
- **Técnicas adotadas:**
  - **Arquitetura:** `GbcConsole` reutiliza `MgbaConsole` e o mesmo contrato `Console`, aceitando
    `.gb`, `.gbc`, `.dmg`, `.cgb` e `.sgb` (sem acessórios específicos do Super Game Boy).
  - **Escalonador:** quadro completo gerenciado pelo núcleo nativo, sincronizado à cadência nativa
    (~59,73 Hz) pelo loop da interface.
  - **Renderização:** saída ARGB nativa com suporte a paletas de apresentação no desktop.
  - **Saves e BIOS:** boot ROM opcional de 2.304 bytes (inicialização direta em `0x0100` quando
    ausente); save states, estado automático e rewind integrados no desktop.
  - **Precisão vs. desempenho:** desempenho nativo em C com compatibilidade consolidada; cabo link
    local e netplay experimental disponíveis no desktop.

### Nintendo Entertainment System (NES)

- **Situação no TouEmu:** núcleo nativo integrado via JNI (`nes/` e `core/src/main/native/nes_bridge.c`).
- **Documentação consultada:** NESdev wiki (cabeçalhos iNES e NES 2.0, PRG/CHR/trainer) e
  [decodificação pública de Game Genie](https://tuxnes.sourceforge.net/gamegenie.html).
- **Núcleo integrado / referências:** binjnes (integrado como biblioteca nativa sob licença MIT, com
  revisão fixada e SHA-256 verificado); Mesen e Nestopia como referências para cobertura futura de
  mapeadores e precisão de PPU/APU.
- **Técnicas adotadas:**
  - **Arquitetura:** `NesConsole` conecta a ponte JNI do binjnes aos contratos de `core`, com
    suporte a duas portas de controle.
  - **Escalonador:** quadro completo pelo núcleo nativo com drenagem de PCM mono duplicado para
    estéreo no desktop.
  - **Renderização:** framebuffer nativo enviado ao `DisplayPanel` / `SurfaceView`.
  - **Saves e BIOS:** não exige BIOS; suporta save states, estado rápido, rewind e Game Genie no
    desktop.
  - **Precisão vs. desempenho:** execução rápida em C; cobertura de mapeadores ainda parcial conforme
    o suporte do binjnes.

### Nintendo DS (NDS)

- **Situação no TouEmu:** núcleo experimental escrito do zero em Java (`nds/`).
- **Documentação consultada:**
  - [GBATEK](https://mgba-emu.github.io/gbatek/) (mapa de memória, CP15, TCM, caches, DMA, timers,
    interrupções, FIFO IPC, SPI, toque, área segura KEY1, motores 2D A/B, geometria 3D e áudio de
    16 canais).
- **Emuladores usados como inspiração (apenas ideias públicas, código escrito do zero):**
  - melonDS e DeSmuME (organização de dois núcleos ARM9/ARM7, pipeline 2D/3D, área segura e saves).
  - Ideias públicas de otimização discutidas em apresentações técnicas do DraStic (Exophase) e em
    análises clean-room públicas (DSperate), aplicadas de forma independente no mapeamento de VRAM.
- **Técnicas adotadas:**
  - **Arquitetura:** núcleo próprio em Java (`NdsConsole`, `ArmCpu`, `DsMemory`, `DsVideo`,
    `DsGeometry`, `DsAudio`, `DsSerial`, `DsWireless`, `DsFirmware`, `DsSecureArea`, `Eeprom`).
    Dois ciclos de ARM9 por ciclo de ARM7; interpretação de ARM e Thumb com cobertura parcial; CP15,
    TCM e cache de instruções/dados na RAM principal.
  - **Escalonador:** `runFrame()` avança 263 scanlines de 2.130 ciclos de barramento (~59,83 Hz),
    usando fatias limitadas ao próximo evento (`HBlank`/`VBlank`/timer, mesmo com timers ativos) com
    absorção interna de stalls de I/D-cache, drenagem completa de DMA repetitivo de cartucho e
    cálculo de PCM por linha com saldo fracionário entre quadros.
  - **Renderização 2D/3D e captura:** composição sincronizada no início do VBlank (linha 192) com
    suporte a `DISPCAPCNT` (`0x04000064`), troca adiada de buffers 3D (`SWAP_BUFFERS`), sprites
    bitmap 1D e 2D (`DISPCNT` bit 6), resolução direta de páginas VRAM em `drawText`/`drawSprites`/
    `drawAffine` e motor 3D (`DsGeometry`) com pilha de matrizes de Vetores (32 níveis), 4 luzes
    direcionais (`NORMAL`, `DIF_AMB`, `SPE_EMI`, `LIGHT_VECTOR`, `LIGHT_COLOR`, `SHININESS`), modos
    de transformação de UV 1/2/3, testes de hardware (`BOX_TEST` em `GXSTAT` bit 1, `POS_TEST` em
    `0x620..0x62c`, `VEC_TEST` em `0x630..0x634`), recorte em clip-space no plano próximo sem
    alocações, culling de faces frontais/traseiras (`POLYGON_ATTR` bits 6–7 + alternância em strips),
    transparência alfa (`DISP3DCNT` bit 3, `ALPHA_TEST_REF`, texturas `A3I5`/`A5I3`), `CLEAR_COLOR`/
    `CLEAR_DEPTH` (limpeza preguiçosa do plano traseiro), profundidade igual e neblina 3D (`FOG_*`).
  - **Renderização:** renderização por software dos motores 2D A/B, sprites e motor 3D com matrizes,
    profundidade e texturas; composição das telas adiada até a exibição ou gravação (com opção de
    pular quadros de exibição no Modo desempenho); tabelas de páginas de VRAM com referências
    pré-resolvidas, máscara de endereço por banco e tabela pré-calculada BGR555→ARGB de 32.768
    entradas (`COLOR_LUT`).
  - **Saves e BIOS:** pasta externa `BIOS/` configurável para `bios7.bin` (16 KiB), `bios9.bin`
    (4 KiB) e `firmware.bin` (256 KiB), com leitura opcional em memória de RAR via Junrar;
    inicialização direta e decifração KEY1 em memória quando a área segura está cifrada; saves de
    bateria EEPROM (512 B a 64 KiB) e Flash (256 KiB a 1 MiB) persistidos por SHA-256 da ROM.
  - **Precisão vs. desempenho:** prioriza funcionalidade em Java puro com acessos `VarHandle`
    little-endian em `DsMemory`, cache MRU de 1 entrada com `read32`/`read16` em `Arm9Cache`, busca
    direta em `ArmCpu`, saída rápida de páginas VRAM não mapeadas em `DsVideo` e otimizações guiadas
    por perfil JFR em jogos reais ([DESEMPENHO.md](DESEMPENHO.md)); temporização de cache e fila 3D
    ainda são aproximadas; save states (5 slots, estado rápido `F5`/`F7` e `auto.state`) e rewind
    (`F9`, intervalo de 12 quadros) funcionam via `StateCodec` (páginas esparsas de 4 KiB + CRC32);
    netplay segue pendente. Resultados de validação e benchmarks ficam em
    [ESTADO-DO-PROJETO.md](ESTADO-DO-PROJETO.md).

### Nintendo 64 (N64)

- **Situação no TouEmu:** núcleo experimental escrito do zero em Java (`n64/`).
- **Documentação consultada:**
  - [n64brew wiki](https://n64brew.dev/wiki/Flash) (incluindo comandos da FlashRAM MX29L1100 e
    arquitetura do console);
  - [Mapa de memória do N64](https://n64.readthedocs.io/);
  - [Manual do NEC VR4300](https://n64dev.org/p/U10504EJ7V0UMJ1.pdf);
  - [SGI Nintendo 64 RSP Programmer's Guide](https://ultra64.ca/files/documentation/silicon-graphics/SGI_Nintendo_64_RSP_Programmers_Guide.pdf);
  - [SGI RDP Command Summary](https://ultra64.ca/files/documentation/silicon-graphics/SGI_RDP_Command_Summary.pdf);
  - [Referência de variantes do IPL3 / CIC por CRC32](https://fileformats.org/code/firmware/n64/cic/);
  - [Comandos Joybus / EEPROM (libdragon)](https://libdragon.dev/ref/group__joybus__commands.html);
  - Testes públicos de hardware em domínio público de [PeterLemon/N64](https://github.com/PeterLemon/N64).
- **Emuladores usados como inspiração (apenas ideias públicas, código escrito do zero):**
  - Mupen64Plus, ares, ParaLLEl-RDP e Project64 (organização do boot HLE, interpretação VR4300/RSP,
    cache de decodificação/IMEM e estratégia de rasterização).
- **Técnicas adotadas:**
  - **Arquitetura:** núcleo próprio em Java (`N64Console`, `MipsCpu`, `N64Memory`, `Rsp`,
    `RspVectors`, `Rdp`, `N64Video`, `N64Audio`, `Pif`, `N64Controller`, `CartridgeSave`). RDRAM de
    4 MiB, DMA por PI/SI/SP, interrupções MI/VI, contador CP0, TLB parcial, FPU parcial e 4 portas
    Joybus com Controller Pak e Rumble Pak.
  - **Escalonador:** avança o contador CP0 a 46.875.000 Hz preservando ciclos fracionários entre
    quadros (~59,94 Hz NTSC e 50 Hz PAL), executando em fatias limitadas por eventos (`VI`,
    `CP0 Compare` e lotes de até 64 ciclos com RSP ativo, sincronizando exatamente o RSP ao tocar
    SP/DP/MI ou DMEM/IMEM), além de avanço rápido em laços de espera ociosa da CPU e AI em lotes com
    saldo fracionário.
  - **Renderização:** rasterizador RDP em software lendo comandos da RDRAM ou DMEM, com suporte a
    320 × 240 (amostragem pontual) e 640 × 480 (4 amostras por pixel e filtragem de 3 pontos), além
    de tabela RGBA5551 e conversão direta do framebuffer pela VI. Caminho acelerado ou multithread
    fica sujeito a medições futuras.
  - **Saves e BIOS:** boot HLE como padrão (identificação do IPL3 por CRC32 com cópia inicial de
    1 MiB para variantes conhecidas ou execução direta na DMEM); `pif.rom` (1.984 bytes) opcional e
    inspecionada sem execução do firmware; detecção automática de save (`SaveType.AUTO` via
    `N64SaveDetector`, seguindo o cabeçalho avançado `ED` do n64brew e tabela limpa de IDs comerciais
    de 2 letras com fallback para SRAM 32 KiB) com opção manual para SRAM (32 KiB), EEPROM (4/16
    Kbit) e FlashRAM (128 KiB) + 4 Controller Paks de 32 KiB por SHA-256 da ROM normalizada.
  - **Precisão vs. desempenho:** interpretador VR4300 com cache direto de 1.024 páginas da TLB e
    acessos `VarHandle` big-endian em RDRAM; `Rsp.runInternal` unificado com `runCounted` e opcodes
    escalares quentes inline; `Rdp` com early Z-test em `triangle()`, preenchimento 64 bits em `fill()`,
    blending desenrolado com LUT `EXPAND_5` (incluindo `RGBA16`, `RGBA32`, `I8`/`CI8` e `IA88`) e
    `PRIM_LOD_FRAC` no combiner; `N64Audio` expondo bits `AI_STATUS` de espelho FULL (bit 0) e DMA
    habilitado (bit 25); `N64Video` com mapeamento de colunas pré-calculado por quadro
    ([DESEMPENHO.md](DESEMPENHO.md)); cobertura de FPU, RSP vetorial, texturas e mistura ainda
    parcial. Save states (5 slots, `F5`/`F7` e `auto.state`) e rewind (`F9`, intervalo de 12 quadros)
    funcionam via `StateCodec` (páginas esparsas de 4 KiB + CRC32). Resultados de validação e
    benchmarks ficam em [ESTADO-DO-PROJETO.md](ESTADO-DO-PROJETO.md).

### Nintendo 3DS (N3DS)

- **Situação no TouEmu:** núcleo **experimental** no módulo Maven `3ds/` (`org.example.touemu.n3ds`), com Marcos 1–6 concluídos e **primeiros quadros reais via Vertex Shader PICA200 verificados em *Pokémon X*** (ainda sem jogabilidade comercial completa).
- **Documentação consultada:**
  - [3dbrew wiki](https://www.3dbrew.org/wiki/Main_Page): arquitetura CTR (ARM11 MPCore + ARM9), formatos [NCSD (`.3ds`/`.cci`)](https://www.3dbrew.org/wiki/NCSD), [NCCH (`.cxi`/`.cfa`)](https://www.3dbrew.org/wiki/NCCH), [CIA](https://www.3dbrew.org/wiki/CIA), [3DSX](https://www.3dbrew.org/wiki/3DSX_Format), [CRO0 (`ldr:ro`)](https://www.3dbrew.org/wiki/CRO0), [RomFS](https://www.3dbrew.org/wiki/RomFS), [AES Engine e KeyScrambler CTR](https://www.3dbrew.org/wiki/AES_Registers) (`ROL128((ROL128(KeyX, 2) ^ KeyY) + C, 87)`), serviços de sistema HLE (`srv:`, `apt:u`, `gsp::Gpu` + fila de interrupções/framebuffers compartilhados, `hid:USER`, `fs:USER`, `dsp::DSP`, `ldr:ro`, `cfg:u`), [GPU PICA200](https://www.3dbrew.org/wiki/GPU/Internal_Registers) e [PICA200 Shader Instruction Set (DVLE)](https://www.3dbrew.org/wiki/Shader_Instruction_Set).
  - [ARM Architecture Reference Manual (ARMv6K / VFPv2)](https://developer.arm.com/).
- **Emuladores usados como inspiração (apenas ideias públicas, código escrito do zero sob licença MIT):**
  - **Citra**, **Azahar / Lime3DS** e **Panda3DS** (organização do carregador NCSD/NCCH/CIA/3DSX/CRO0, derivação de chaves AES-128-CTR por slot `0x2C`/`0x25`/`0x18`/`0x1B`, serviços HLE do kernel/SO, escalonamento cooperativo de threads e pipeline PICA200 VSH/TEV/GSP). Nenhum código foi copiado ou traduzido.
- **Técnicas adotadas:**
  - **Arquitetura:** módulo Maven `3ds/` (`N3dsConsole`, `Arm11Cpu`, `Arm9Cpu`, `N3dsMemory`, `N3dsFileSystem`, `N3dsCartridge`, `N3dsKeys`, `N3dsFirmware`, `N3dsLoader`, `N3dsCroLoader`, `N3dsKernelHle`, `Pica200Gpu`, `Pica200VertexShader`, `N3dsDspAudio`, `N3dsInput`) integrado em `ui/` e compartilhado no Gradle em `android/`.
  - **CPU e escalonador:** interpretador ARM11 (ARMv6K incluindo `LDREX`/`STREX` e `UQSUB8`, Thumb-1, VFPv2 e CP15 TLS) + ARM946E-S com FIFOs PXI, memória virtual paginada sob demanda (4 KiB), carregamento dinâmico de módulos `.cro` (`ldr:ro` com relocações internas e ligação reversa em `static.crs`) e escalonamento cooperativo *round-robin* de threads trabalhadoras com bloqueio real em `SVC 0x24`/`0x25`.
  - **Renderização (PICA200):** fila de comandos GSP (`RequestDma`, `SubmitCmdList`, `SetMemoryFill`, `SetDisplayTransfer`, `SetTextureCopy`) com fila de interrupções (`PSC0`/`PSC1`/`PDC0`/`PDC1`/`P3D`/`DMA`/`PPF`), pacotes de 11 bits + `CMDBUF_JUMP0/1`, interpretador de Vertex Shader (`DVLE`), atributos multi-buffer + `VSH_NUM_ATTR` + `SH_OUTMAP`, 6 estágios TEV (cor + alfa separados), Z-buffer 24 bits, texturas Morton 8×8 (`RGBA8`, `RGB8`, `RGB565`, `RGB5A1`, `RGBA4`, `LA8`, `L8`, `A8`, `LA4`, `L4`, `A4`), apresentação dupla (400×240 + 320×240, RGBA8 `0xRRGGBBAA` LE / BGR8 / RGB565) e 3D estereoscópico opcional (Anaglifo / Lado a lado).
  - **Áudio, entrada, saves e BIOS:** mixer DSP HLE de 24 vozes (`32.728 Hz`, PCM8/PCM16/ADPCM 4 bits) + `dsp::DSP` (Pipe 2 e buffer estático TLS); entrada HID compartilhada (Circle Pad, C-stick, ZL/ZR, toque inferior, acelerômetro e giroscópio); `SaveData` persistido + save states `T3DS` (CRC32) + rewind + cheats Gateway/AR; `boot9.bin`/`boot11.bin` via `BIOS/3ds.zip` com extração de KeyX + `aes_keys.txt` + RomFS nível 3 *streamed* para imagens grandes.
  - **Precisão vs. desempenho e pendências:** interpretador Java + rasterizador software (sem OpenGL nem JIT; **31,1 FPS** em *Pokémon X*); **Qualidade gráfica** segue desativada (`N3DS.enabled=false`). Faltam Geometry Shaders, decodificador ETC1/ETC1A4, áudio DSP TeakLite mais completo e multiplayer sem fio UDS/NWM.

### Nintendo GameCube (GAMECUBE)

- **Situação no TouEmu:** núcleo **experimental** no módulo Maven `gamecube/` (`org.example.touemu.gamecube`), com Marcos 1–6 concluídos e **primeiro vídeo 3D real em 640×480 verificado em *Luigi's Mansion*** (ainda sem jogabilidade comercial completa).
- **Documentação consultada:**
  - [Yet Another GameCube Documentation (YAGCD)](https://www.gc-forever.com/yagcd/): mapa de memória (MEM1 24 MiB, ARAM 16 MiB, Locked L1 Cache 16 KiB, registros CP/PE/VI/PI/MI/DSP/DI/SI/EXI/AI), Write Gather Pipe (`0xCC008000`), formato de disco (`boot.bin`, `bi2.bin`, `apploader`, `FST`, `.dol`), `IPL.bin` (2 MiB), GPU Flipper (GX FIFO, VCD/VAT, Display Lists, TEV, texturas em blocos incluindo `CMPR`/DXT1, EFB→XFB YUY2), DSP IROM/AI DMA e protocolo Joybus/SI + Memory Card.
  - [IBM PowerPC 750CL / Gekko User's Manual](https://wiibrew.org/wiki/Hardware/Broadway) (ISA PowerPC 32 bits + FPU IEEE 754 + Paired Singles `psq_l`/`psq_st`/`ps_*`).
  - Documentação pública dos formatos compactados **CISO** (`CISO`), **GCZ** (`0xB10BC001`, zlib) e **RVZ** (`RVZ\x01`, WIA/RVZ).
- **Emuladores usados como inspiração (apenas ideias públicas, código escrito do zero sob licença MIT):**
  - **Dolphin** (leitores de disco ISO/GCM/CISO/GCZ/RVZ, boot HLE de `.dol`/BI2 vs. IPL opcional, temporização de interrupções PI/DEC/VI/PE/AIDINT, protocolo DSP IROM e pipeline Flipper GX/TEV/EFB→XFB). Nenhum código foi copiado ou traduzido.
- **Técnicas adotadas:**
  - **Arquitetura:** módulo Maven `gamecube/` (`GameCubeConsole`, `GekkoCpu`, `GameCubeMemory`, `GameCubeDvd`, `GameCubeDisc`, `GameCubeFirmware`, `GameCubeDsp`, `GameCubeAudio`, `FlipperGpu`, `GameCubeController`, `GameCubeMemoryCard`) integrado em `ui/` e compartilhado no Gradle em `android/`.
  - **CPU, barramento e escalonador:** interpretador PowerPC Gekko (inteiros 32 bits, FPU simples/dupla, Paired Singles com quantizadores `GQR`, BATs, TimeBase, `DEC` e `PI_INTSR` sensíveis a nível), `VI` em meias-linhas (`1..525`/`625`) com cruzamento exato de `VI_DI0..DI3`, `EXI0` (Memory Card Slot A + IPL/RTC/SRAM), `DI` DMA e fatiamento de `AI DMA` contínuo (`AIDINT`) durante o quadro.
  - **Renderização (Flipper):** Write Gather Pipe 32/64 bits em `0xCC008000` alimentando o parser GX FIFO (`CP`/`XF`/`BP`, `GX_CALL_DISPLAY_LIST`, `GX_LOAD_INDX_A/B/C/D`, `PE_DONE`/`PE_TOKEN`), montagem completa de vértices `VCD`/`VAT` (incluindo índices de matriz), transformação ModelView+Projeção+Viewport (removendo o viés `+342,0`), texturas em blocos (`I4`, `I8`, `IA4`, `IA8`, `RGB565`, `RGB5A3`, `RGBA8`, `CMPR`/DXT1), combinador TEV de 16 estágios, EFB 640×528 + Z-buffer 24 bits e cópia EFB→XFB em YUY2 para exibição via `VI_TFBL`.
  - **Áudio, entrada, saves, BIOS e multiplayer:** `AI DMA` contínuo (`48`/`32 kHz`, volume L/R, `AIDINT`) + DSP IROM handshake + decodificador ARAM ADPCM; 4 portas SI/Joybus (analógico, C-stick, gatilhos analógicos, Z, rumble) + **Netplay TCP experimental de 2 jogadores**; Memory Card 512 KiB + save states `TGCS` (CRC32) + rewind + cheats Gecko/AR; detecção de `IPL.bin` solto ou em `BIOS/GCN_BIOS.zip` (USA/EUR/JAP) com boot HLE.
  - **Precisão vs. desempenho e pendências:** interpretador Java + rasterizador software (sem OpenGL nem JIT; **13,4 FPS** em *Luigi's Mansion*); **Qualidade gráfica** segue desativada (`GAMECUBE.enabled=false`). Faltam otimização/JIT de CPU, renderização OpenGL dedicada e execução completa de microcódigos DSP (AX/MusyX).

---

## Modelo para novos consoles e grandes otimizações

Ao iniciar uma nova integração de console ou uma otimização estrutural, adicione uma seção acima
preenchendo todos os campos abaixo:

```markdown
### <Nome do console ou da otimização>

- **Situação no TouEmu:** módulo, escopo e estado atual.
- **Documentação consultada:** links e especificações técnicas públicas estudadas.
- **Emuladores usados como inspiração:** projetos consultados apenas por ideias/técnicas públicas
  (confirmando que nenhum código foi copiado ou traduzido).
- **Técnicas adotadas:**
  - **Arquitetura:** organização de CPU, memória, barramento e periféricos.
  - **Escalonador:** estratégia de ciclos, eventos e sincronização de áudio/vídeo.
  - **Renderização:** pipeline 2D/3D, software ou GPU, cache e recorte.
  - **Saves e BIOS:** tipos de mídia, detecção, criptografia e inicialização direta/HLE.
  - **Precisão vs. desempenho:** compromissos adotados e critérios de medição/regressão.
- **Validação pública:** ROMs de teste públicas usadas e link para os resultados em
  [ESTADO-DO-PROJETO.md](ESTADO-DO-PROJETO.md).
- **Paridade de recursos:** áudio, avanço rápido, rewind, save states, cheats, controles
  configuráveis, multiplayer, tema por console, biblioteca, leitura de `.zip`, instaladores e
  Android (indicando claramente o que já está coberto e o que segue pendente ou não verificado).
```
