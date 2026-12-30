# Auditoria de Procedência do Código Próprio

Atualizado em **30 de dezembro de 2026** (TouEmu `1.0.0`, `SPDX-License-Identifier: MIT`, `Copyright (c) 2026 SilvioSFS`).

Esta auditoria verifica a procedência de **100% do código-fonte próprio do TouEmu**, com foco especial nos módulos escritos do zero em Java (**Nintendo DS `nds/`**, **Nintendo 64 `n64/`**, **Nintendo GameCube `gamecube/`**, **Nintendo 3DS `3ds/`**, **núcleo e emissores JIT `core/`**, **camadas de vídeo OpenGL/Vulkan `ui/gl/` e `ui/vulkan/`**, **pontes JNI/CMake `core/src/main/native/`** e **Android `android/`**), confirmando que **nenhum arquivo ou trecho sob GPL, LGPL ou AGPL** permanece no código próprio.

---

## 1. Resumo Executivo (Veredito)

| Critério auditado | Resultado | Evidência |
| --- | --- | --- |
| Arquivos próprios analisados (produção + testes + scripts + build) | **300 arquivos** (`232` de produção/scripts + `68` de testes) | Varredura integral em `core`, `gba`, `gbc`, `nes`, `nds`, `n64`, `gamecube`, `3ds`, `ui`, `android`, `.github/scripts` e `tools` |
| Arquivos próprios sem `SPDX-License-Identifier: MIT` | **`0`** | `python3 tools/spdx-header.py --check` (`SPDX_CHECK_OK`) |
| Arquivos próprios com cabeçalho GPL / LGPL / AGPL / MPL / copyright de terceiros | **`0`** | Varredura por expressão regular em cabeçalhos e corpo dos 300 arquivos |
| Trechos de código copiados ou traduzidos de projetos copyleft | **`0` encontrados** | Inspeção de todas as referências, algoritmos, constantes e tabelas abaixo |
| Reescritas em sala limpa (*clean-room*) necessárias | **`0` necessárias** | Todo o código próprio é original sob licença MIT |

---

## 2. Escopo e Metodologia da Varredura

Foram inspecionados todos os **300 arquivos-fonte próprios** (`*.java`, `*.c`, `*.h`, `CMakeLists.txt`, `*.cmake`, `*.py`, `*.gradle`), excluindo apenas diretórios gerados (`target/`, `build/`) e textos de licenças de terceiros em `META-INF/licenses/` e `assets/licenses/`:

- **Produção e scripts (`232` arquivos):** `core` (`55`), `gba` (`1`), `gbc` (`1`), `nes` (`2`), `nds` (`16`), `n64` (`17`), `gamecube` (`16`), `3ds` (`21`), `ui` (`79`, incluindo `ui/gl/` e `ui/vulkan/`), `android` (`19`), `.github/scripts` (`2`) e `tools` (`3`).
- **Testes (`68` arquivos):** `ui/src/test` (`67`) e `android/app/src/test` (`1`).

A auditoria executou quatro buscas complementares:
1. **Cabeçalhos de licença e avisos de copyright estrangeiros** (`SPDX-License-Identifier` diferente de `MIT`, `GPL`, `LGPL`, `AGPL`, `Free Software Foundation`, `GNU General Public`, `Mozilla Public`, `All rights reserved`, `Copyright (c)` de terceiros).
2. **Menções a nomes de outros emuladores e projetos** (`Dolphin`, `Citra`, `Azahar`, `Lime3DS`, `Panda3DS`, `melonDS`, `DeSmuME`, `DraStic`, `Mupen64Plus`, `GLideN64`, `ParaLLEl`, `Project64`, `ares`, `mGBA`, `binjnes`, `SameBoy`, `Gambatte`, `Mesen`, `Nestopia`, `RetroArch`, `Blargg`, `Mooneye`, `Yuzu`, `Ryujinx`, `PCSX2`, `DuckStation`, `bsnes`, `Snes9x`).
3. **URLs (`http://` / `https://`)** em todo o código-fonte próprio.
4. **Inspeção manual de tabelas, constantes mágicas, hashes e algoritmos não triviais** nos núcleos `nds`, `n64`, `gamecube`, `3ds`, `core` e `ui/{gl,vulkan}`.

---

## 3. Evidências Encontradas e Classificação

### 3.1 Cabeçalhos de licença e palavras-chave `GPL`/`LGPL`/`AGPL`/`Copyright` (`37` ocorrências em produção/scripts)

**Nenhum arquivo próprio possui cabeçalho de licença estrangeira.** Todas as 37 ocorrências são referências técnicas, textos informativos de UI ou regras do próprio auditor de licenças:

| Arquivo e linha | Ocorrência / contexto | Classificação |
| --- | --- | --- |
| [NativeVulkan.java](../core/src/main/java/org/emu/core/NativeVulkan.java#L31) | `+ (graphicsPipelineLibrary ? ", GPL" : "")` — sigla da extensão Vulkan `VK_EXT_graphics_pipeline_library` | **Falso positivo (sigla Vulkan)** |
| [EmulatorWindow.java](../ui/src/main/java/org/emu/ui/EmulatorWindow.java#L844-L846) | Diálogo **Sobre** citando `Copyright (c) 2026 SilvioSFS · Licença MIT` e resumo de terceiros (`mGBA MPL-2.0`, `blip_buf LGPL-2.1`) | **Aviso legal legítimo (UI)** |
| [LicensesDialog.java](../ui/src/main/java/org/emu/ui/LicensesDialog.java#L45-L150) | Diálogo **Ajuda → Licenças…** exibindo `LICENSE` (MIT) e os textos de terceiros empacotados | **Aviso legal legítimo (UI)** |
| [AndroidDialogs.java](../android/app/src/main/java/org/emu/android/AndroidDialogs.java#L1218-L1234) | Diálogo **Sobre / Licenças** no Android exibindo MIT e terceiros (`mGBA`, `blip_buf`, `inih`, `binjnes`) | **Aviso legal legítimo (UI)** |
| [tools/check-licenses.py](../tools/check-licenses.py#L52-L371) e [tools/test_check_licenses.py](../tools/test_check_licenses.py#L36-L170) | Regras e testes sintéticos do verificador de licenças que **bloqueia** `GPL`/`LGPL`/`AGPL`/`UnRAR` no CI | **Ferramenta de conformidade** |

### 3.2 Menções a outros emuladores nos núcleos próprios, JIT e vídeo

| Arquivo e linha | Trecho encontrado | Classificação e evidência |
| --- | --- | --- |
| [ArmJit.java](../nds/src/main/java/org/emu/nds/ArmJit.java#L21) | `Architecture (inspired by GBATEK and melonDS/DeSmuME block-caching principles...)` | **Nota de inspiração conceitual (Javadoc).** Implementado do zero sobre `JvmBytecodeEmitter` (bytecode JVM `.class` v61); zero código traduzido de C++. |
| [MipsJit.java](../n64/src/main/java/org/emu/n64/MipsJit.java#L21) | `Architecture (inspired by public NEC VR4300 documentation, n64brew, and Mupen64Plus/ares...)` | **Nota de inspiração conceitual (Javadoc).** Implementado do zero em Java/bytecode JVM. |
| [GekkoJit.java](../gamecube/src/main/java/org/emu/gamecube/GekkoJit.java#L21) | `Architecture (inspired by public Dolphin / PowerPC 750CL documentation, written from scratch)` | **Nota de inspiração conceitual (Javadoc).** Implementado do zero em Java/bytecode JVM. |
| [Arm11Jit.java](../3ds/src/main/java/org/emu/n3ds/Arm11Jit.java#L21) | `Architecture (inspired by public ARMv6K / 3dbrew / Citra JIT principles, written from scratch)` | **Nota de inspiração conceitual (Javadoc).** Implementado do zero em Java/bytecode JVM. |
| [GekkoHleMemOps.java](../gamecube/src/main/java/org/emu/gamecube/GekkoHleMemOps.java#L12) | `HLE acceleration of hot PowerPC / Dolphin SDK memory and cache loops` | **Referência de hardware/SDK oficial da Nintendo.** "Dolphin SDK" é o codinome oficial do SDK da Nintendo para GameCube, não o emulador Dolphin. |
| [GameCubeDisc.java](../gamecube/src/main/java/org/emu/gamecube/GameCubeDisc.java#L25-L73) | Leitura de cabeçalhos públicos `CISO`, `GCZ`, `NKIT`, `RVZ` | **Especificação pública de formatos de imagem de disco** (zero código de terceiros). |
| [Arm11Cpu.java](../3ds/src/main/java/org/emu/n3ds/Arm11Cpu.java#L1193-L1263) | Comentários `ARMv6K parallel add/subtract (SADD8/SSUB8/...)` | **Falso positivo (`parallel` = instruções SIMD ARMv6K)**, não o emulador ParaLLEl. |
| [Pica200Gpu.java](../3ds/src/main/java/org/emu/n3ds/Pica200Gpu.java#L1147-L1148) e [GameCubeVulkanBackend.java](../ui/src/main/java/org/emu/ui/vulkan/GameCubeVulkanBackend.java#L329-L367) | Variável local `aRes` / `ares` (*alpha result*) no estágio TEV | **Falso positivo (`ares` = variável de resultado do canal alfa)**, não o emulador `ares`. |
| [MgbaConsole.java](../core/src/main/java/org/emu/core/MgbaConsole.java), [LinkedConsole.java](../core/src/main/java/org/emu/core/LinkedConsole.java), [NesConsole.java](../nes/src/main/java/org/emu/nes/NesConsole.java), `core/src/main/native/{mgba_bridge.c,mgba_link.c,nes_bridge.c,CMakeLists.txt,binjnes.cmake}` | Pontes JNI próprias (MIT) e scripts CMake para os núcleos nativos separados `mGBA 0.10.5` (`MPL-2.0`) e `binjnes` (`MIT`) | **Integração nativa documentada** em [THIRD-PARTY-NOTICES.md](../THIRD-PARTY-NOTICES.md) e [AUDITORIA-DE-LICENCAS.md](AUDITORIA-DE-LICENCAS.md). |
| [AccuracySuite.java](../ui/src/main/java/org/emu/ui/AccuracySuite.java) | Leitura de protocolos de resultado de ROMs de teste públicas (**Blargg** `$6000`/`$A000` e **Mooneye**) | **Protocolo público de ROMs de teste** (nenhum código das ROMs é incluído no repositório). |

### 3.3 URLs presentes no código-fonte próprio (`20` ocorrências)

Todas as URLs em código-fonte pertencem exclusivamente a três categorias verificadas (zero links para repositórios copyleft de terceiros):
- **Scripts de download com SHA-256 fixado (`3`):** [CMakeLists.txt](../core/src/main/native/CMakeLists.txt#L36) (`mGBA 0.10.5`) e [binjnes.cmake](../core/src/main/native/binjnes.cmake#L75) (`binjnes`).
- **Avisos de licença na UI (`5`):** [LicensesDialog.java](../ui/src/main/java/org/emu/ui/LicensesDialog.java#L53-L97) (links oficiais de `mGBA`, `binjnes`, `LWJGL`, `SDL3` e `Jackson Core`).
- **Namespaces XML e testes sintéticos do auditor de licenças (`12`):** [tools/check-licenses.py](../tools/check-licenses.py#L19) e [tools/test_check_licenses.py](../tools/test_check_licenses.py#L55-L177).

### 3.4 Tabelas de constantes e algoritmos não triviais auditados

Cada tabela numérica e constante de hardware dos núcleos próprios foi conferida quanto à sua procedência técnica:

| Arquivo e linha | Tabela / constante auditada | Origem pública verificada | Situação |
| --- | --- | --- | --- |
| [DsAudio.java](../nds/src/main/java/org/emu/nds/DsAudio.java#L17) | `IMA_STEPS[89]` e `IMA_INDEX[8]` | Padrão público **IMA ADPCM** (1992) e **GBATEK** (*DS Sound Channels*) | **Limpa (padrão público de hardware)** |
| [DsSecureArea.java](../nds/src/main/java/org/emu/nds/DsSecureArea.java#L14-L15) | `"encryObj"` e constante `0xE7FFDEFFE7FFDEFFL` | Especificação pública **GBATEK** (*DS Cartridge Secure Area*); S-box/P-box KEY1 vêm estritamente da `bios7.bin` do usuário | **Limpa (especificação de hardware; zero segredo proprietário)** |
| [N64SaveDetector.java](../n64/src/main/java/org/emu/n64/N64SaveDetector.java#L13-L71) | Tabela de 50 IDs de 2 letras → tipo de chip de save + cabeçalho `"ED"` | Catálogo factual de hardware (IDs de cartucho → EEPROM/SRAM/FlashRAM) + especificação pública **n64brew** (`ED` Advanced Header) | **Limpa (dados factuais de hardware)** |
| [GameCubeDvd.java](../gamecube/src/main/java/org/emu/gamecube/GameCubeDvd.java#L52-L53) | `DTK_COEF1` (`{0,60,115,98}`), `DTK_COEF2` (`{0,0,-52,-55}`) | Coeficientes padrão **CD-XA ADPCM** / **YAGCD** (*DVD Audio Streaming*) | **Limpa (padrão público de áudio)** |
| [GameCubeMemoryCard.java](../gamecube/src/main/java/org/emu/gamecube/GameCubeMemoryCard.java#L14-L38) | Constantes de comandos EXI, bloco e checksums de cabeçalho | Especificação pública **YAGCD §12.1–§12.3** | **Limpa (especificação pública)** |
| [Pica200Gpu.java](../3ds/src/main/java/org/emu/n3ds/Pica200Gpu.java#L1177) | `ETC1_MODIFIERS[8][4]` | Especificação pública Khronos **`OES_compressed_ETC1_RGB8_texture`** (Tabela 3.17.2) | **Limpa (padrão aberto Khronos)** |
| [N3dsDspAudio.java](../3ds/src/main/java/org/emu/n3ds/N3dsDspAudio.java#L48) | `PIPE2_INIT_OFFSETS[16]` | Especificação pública **3dbrew** (*DSP Shared Memory*) | **Limpa (mapa de memória de hardware)** |
| [N3dsCroLoader.java](../3ds/src/main/java/org/emu/n3ds/N3dsCroLoader.java#L140) | `rebaseHeaderOffsets[18]` | Especificação pública **3dbrew** (*CRO0 Header Format*) | **Limpa (formato binário público)** |
| [N3dsFirmware.java](../3ds/src/main/java/org/emu/n3ds/N3dsFirmware.java#L28-L33) | Hashes SHA-256 públicos de verificação de `boot9.bin`/`boot11.bin` | Hashes públicos **3dbrew** (apenas verificação de integridade; **zero chaves Nintendo embutidas** — `N3dsKeys.java` lê estritamente da pasta `BIOS/` do usuário) | **Limpa (hashes públicos de validação)** |
| [N3dsKernelHle.java](../3ds/src/main/java/org/emu/n3ds/N3dsKernelHle.java#L355-L365) | Cabeçalho stub mínimo de 20 bytes `"CFNT"` | Stub mínimo sintético para quando `shared_font.bin` do usuário não está presente (**zero glifos/bitmaps proprietários da Nintendo**) | **Limpa (stub sintético)** |
| [FastHash.java](../core/src/main/java/org/emu/core/FastHash.java#L15-L17) | Constantes de mistura `0x9E3779B97F4A7C15L`, `0xBF58476D1CE4E5B9L`, `0x94D049BB133111EBL` | Constantes matemáticas públicas **SplitMix64** / razão áurea (domínio público / CC0, Steele et al. 2014) | **Limpa (algoritmo matemático público)** |

---

## 4. Salvaguardas Contínuas

Para evitar que código ou cabeçalhos copyleft entrem acidentalmente no código próprio no futuro:
1. **`tools/spdx-header.py --check`** (no CI `prepare` em [.github/workflows/release.yml](../.github/workflows/release.yml)) garante que todo arquivo-fonte próprio carregue `SPDX-License-Identifier: MIT`.
2. **`MitLicenseMarco1Test`** (executado em `mvn verify`) verifica automaticamente que nenhum arquivo-fonte próprio possui cabeçalho `GPL`/`LGPL`/`AGPL`/`MPL` ou copyright de terceiros.
3. No **Marco 7**, a política detalhada de licenças permitidas/proibidas para referências e trechos de terceiros será consolidada em [AGENTS.md](../AGENTS.md), [FONTES-E-INSPIRACOES.md](FONTES-E-INSPIRACOES.md) e `docs/CODIGO-DE-TERCEIROS.md`.
