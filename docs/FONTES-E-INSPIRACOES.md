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
    local (`LinkedConsole`) alterna os dois núcleos conforme os eventos seriais.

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
    `drawAffine` e rasterizador 3D com span horizontal exato e interpolação incremental.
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
    inspecionada sem execução do firmware; saves de bateria em SRAM (32 KiB), EEPROM (4/16 Kbit) e
    FlashRAM (128 KiB) + 4 Controller Paks de 32 KiB por SHA-256 da ROM normalizada.
  - **Precisão vs. desempenho:** interpretador VR4300 com cache direto de 1.024 páginas da TLB e
    acessos `VarHandle` big-endian em RDRAM; `Rsp.runInternal` unificado com `runCounted` e opcodes
    escalares quentes inline; `Rdp` com early Z-test em `triangle()`, preenchimento 64 bits em `fill()`
    e blending desenrolado com LUT `EXPAND_5`; `N64Video` com mapeamento de colunas pré-calculado por
    quadro ([DESEMPENHO.md](DESEMPENHO.md)); cobertura de FPU, RSP vetorial, texturas e mistura ainda
    parcial. Save states (5 slots, `F5`/`F7` e `auto.state`) e rewind (`F9`, intervalo de 12 quadros)
    funcionam via `StateCodec` (páginas esparsas de 4 KiB + CRC32). Resultados de validação e
    benchmarks ficam em [ESTADO-DO-PROJETO.md](ESTADO-DO-PROJETO.md).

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
