# Inventário e Licenciamento de Ativos (Assets)

Atualizado em **1 de janeiro de 2027** (TouEmu `1.0.0`, `Copyright (c) 2026 SilvioSFS`).

Este documento lista **todos os ativos não-código** incluídos no repositório e nos instaladores do TouEmu (**fontes**, **ícones**, **logotipos**, **imagens**, **sons**, **temas** e **arquivos de dados/configuração**), indicando origem, plataforma, dimensões/hash, licença aplicável e texto de licença exigido.

---

## 1. Política de Licença dos Ativos Próprios

- **Regra geral (MIT):** todos os ativos originais criados para o TouEmu (ícones, artes em pixel art, paletas, arquivos de tema JSON, molduras programáticas, capturas de tela da documentação e arquivos de configuração) são licenciados sob a **[Licença MIT](../LICENSE)** (`SPDX-License-Identifier: MIT`, `Copyright (c) 2026 SilvioSFS`).
- **Exceção de marca (ver Marco 5):** a Licença MIT concede direitos de **direito autoral** sobre os arquivos, **não direitos de marca**. O nome **TouEmu**, o slogan *"TouEmu, o emulador da nostalgia"*, o logotipo oficial (`touemu-logo.png` e variantes embutidas nos temas `n64.json`/`nds.json`) e o ícone oficial (`touemu-icon.png` / `touemu-icon.ico` / `touemu.png`) identificam a distribuição oficial. Versões modificadas (forks) podem reutilizar livremente o código e a estrutura de temas, mas devem adotar nome, logotipo e ícone próprios conforme a política de marca proposta no **Marco 5** (`docs/MARCA.md`).
- **Ativos de terceiros:** mantêm integralmente suas licenças originais e textos obrigatórios (como a fonte `Pixelify Sans` sob **SIL OFL 1.1**).
- **Ativos sem licença clara:** **`0` encontrados** (nenhuma substituição foi necessária).

---

## 2. Fontes Tipográficas

| Ativo | Caminho no repositório | Plataformas | Origem e autoria verificadas (metadados TTF `name`) | Licença (SPDX) | Texto obrigatório incluído |
| --- | --- | --- | --- | --- | --- |
| **Pixelify Sans Regular** (`93.780 B`, SHA-256 `5436d485d171…`) | [PixelifySans-Regular.ttf](../ui/src/main/resources/org/emu/ui/font/PixelifySans-Regular.ttf) | Desktop (`.deb`, `.exe`, JAR) | `Version 1.000` · Copyright 2021 The Pixelify Sans Project Authors (<https://github.com/eifetx/Pixelify-Sans>) · Designer: Stefie Justprince / Typecalism Foundryline | **`OFL-1.1`** (*SIL Open Font License Version 1.1*) | [OFL.txt](../ui/src/main/resources/org/emu/ui/font/OFL.txt) (`4.488 B`) empacotado no JAR/instaladores, exibido em **Ajuda → Licenças…**, referenciado em [THIRD-PARTY-NOTICES.md](../THIRD-PARTY-NOTICES.md) e verificado em `SmokeTestRunner` e no CI |
| Fontes lógicas do sistema (`Font.SANS_SERIF` / Roboto) | Não empacotadas (fornecidas pelo SO / JVM / Android) | Desktop e Android | Sistema operacional do usuário (usadas nos estilos `GEOMETRIC` e `VECTOR` das gerações N64–3DS e na UI Android) | Licença do sistema operacional | Não aplicável (não redistribuídas) |

**Obrigações da SIL OFL 1.1 (verificadas):**
1. A fonte não é vendida isoladamente (condição 1).
2. Cada distribuição desktop que embute `PixelifySans-Regular.ttf` leva o texto integral [OFL.txt](../ui/src/main/resources/org/emu/ui/font/OFL.txt) e o aviso de copyright em [THIRD-PARTY-NOTICES.md](../THIRD-PARTY-NOTICES.md) e em **Ajuda → Licenças…** (condição 2).
3. A fonte é usada sem modificações (condições 3–5).
4. O Android não empacota `PixelifySans-Regular.ttf` (usa apenas tipografia nativa do sistema).

---

## 3. Ícones e Logotipos

| Ativo | Caminho no repositório | Detalhes técnicos | Plataformas | Origem | Licença |
| --- | --- | --- | --- | --- | --- |
| **Ícone principal (PNG)** | [touemu-icon.png](../ui/src/main/resources/org/emu/ui/art/touemu-icon.png) | `256×256`, RGBA 8-bit, `1.578 B`, SHA-256 `aae6204af03e…` — portátil retrô em pixel art com `"T"` | Desktop (janela, `.deb`) | Original do TouEmu (`SilvioSFS`) | **MIT** *(sujeito à exceção de marca)* |
| **Ícone Windows (ICO)** | [touemu-icon.ico](../ui/src/main/resources/org/emu/ui/art/touemu-icon.ico) | Multi-resolução `7` entradas (`16`, `24`, `32`, `48`, `64`, `128`, `256` @ 32 bpp), `6.540 B`, SHA-256 `90050f85a6c2…` | Desktop (`.exe` via `jpackage`) | Gerado a partir de `touemu-icon.png` (`SilvioSFS`) | **MIT** *(sujeito à exceção de marca)* |
| **Ícone Android (PNG + Adaptive Icon XML)** | [touemu.png](../android/app/src/main/res/drawable-nodpi/touemu.png), [launcher_foreground.xml](../android/app/src/main/res/drawable/launcher_foreground.xml), [ic_launcher.xml](../android/app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml), [colors.xml](../android/app/src/main/res/values/colors.xml) | `touemu.png` `256×256`, `1.578 B` (idêntico byte a byte a `touemu-icon.png`, SHA-256 `aae6204af03e…`), fundo `#1E1C2A`, inset `19%` | Android (`.apk`) | Original do TouEmu (`SilvioSFS`) | **MIT** *(sujeito à exceção de marca)* |
| **Logotipo principal (PNG)** | [touemu-logo.png](../ui/src/main/resources/org/emu/ui/art/touemu-logo.png) | `120×30`, RGBA 8-bit, `539 B`, SHA-256 `16b0f91a5ec7…` — wordmark `"TouEmu"` em pixel art | Desktop (tela inicial) | Original do TouEmu (`SilvioSFS`) | **MIT** *(sujeito à exceção de marca)* |
| **Ícone e logotipo embutidos — Tema N64** | Base64 (`iconPng` / `logoPng`) dentro de [n64.json](../ui/src/main/resources/org/emu/ui/themes/n64.json) | `iconPng` `128×128` (`2.038 B`, cubo geométrico `"T"`, SHA-256 `9346213eaec6…`); `logoPng` `138×32` (`959 B`, `"TouEmu"`, SHA-256 `53f6bdf1aec9…`) | Desktop | Original do TouEmu (`SilvioSFS`); verificado visualmente (zero logotipos de terceiros) | **MIT** *(sujeito à exceção de marca)* |
| **Ícone e logotipo embutidos — Tema DS** | Base64 (`iconPng` / `logoPng`) dentro de [nds.json](../ui/src/main/resources/org/emu/ui/themes/nds.json) | `iconPng` `128×128` (`2.700 B`, portátil duas telas `"T"`, SHA-256 `6bcc2f5e0ca6…`); `logoPng` `138×32` (`960 B`, `"TouEmu"`, SHA-256 `076b417fbc30…`) | Desktop | Original do TouEmu (`SilvioSFS`); verificado visualmente (zero logotipos de terceiros) | **MIT** *(sujeito à exceção de marca)* |

---

## 4. Imagens da Documentação

| Ativo | Caminho no repositório | Detalhes técnicos | Conteúdo verificado | Origem | Licença |
| --- | --- | --- | --- | --- | --- |
| **Captura da tela inicial** | [docs/tela-inicial.png](tela-inicial.png) | `568×497`, RGB 8-bit, `9.656 B`, SHA-256 `e8521957fce0…` | Tela inicial do próprio TouEmu (logo, menus e botão *Abrir ROM*); zero arte de jogos de terceiros | Original do TouEmu (`SilvioSFS`) | **MIT** *(sujeito à exceção de marca para o logotipo)* |
| **Captura de janela com cartucho NES** | [docs/cartucho-nes.png](cartucho-nes.png) | `600×716`, RGB 8-bit, `7.646 B`, SHA-256 `9c78ec132826…` | Janela do TouEmu com tela preta sintética (`teste.nes`); zero arte de jogos de terceiros | Original do TouEmu (`SilvioSFS`) | **MIT** |

*(Observação cosmética sem impacto de licença: `docs/tela-inicial.png` exibe a legenda antiga de 3 consoles `GBA · GBC · NES` e pode ser atualizada futuramente quando desejar.)*

---

## 5. Sons e Efeitos de Áudio

- **Arquivos de som incluídos no repositório ou nos instaladores:** **nenhum (`0` arquivos `.wav`, `.ogg`, `.mp3`, `.flac`, `.mid`)**.
- Todo o áudio reproduzido pelo aplicativo é sintetizado em tempo real pelos processadores emulados (APU/DSP de cada console) a partir dos cartuchos fornecidos pelo usuário. A interface não embute sons de terceiros nem efeitos proprietários.

---

## 6. Temas e Aparência Visual

### 6.1 Arquivos de tema JSON empacotados (Desktop)

| Tema | Caminho | Geração visual | Ativos embutidos | Origem e licença |
| --- | --- | --- | --- | --- |
| **Alto contraste** | [high-contrast.json](../ui/src/main/resources/org/emu/ui/themes/high-contrast.json) | Geração 1 (`VECTOR`, alto contraste `#000000`/`#FFFFFF`/`#FFE600`) | Nenhum (apenas paleta e estilo) | Original do TouEmu (`SilvioSFS`) — **MIT** |
| **DS · Polar** | [nds.json](../ui/src/main/resources/org/emu/ui/themes/nds.json) | Geração 5 (camadas de vidro, `VECTOR`) | `logoPng` + `iconPng` próprios (Seção 3) | Original do TouEmu (`SilvioSFS`) — **MIT** *(marca à parte)* |
| **N64 · Grafite** | [n64.json](../ui/src/main/resources/org/emu/ui/themes/n64.json) | Geração 3 (`GEOMETRIC`, sombreamento chapado) | `logoPng` + `iconPng` próprios (Seção 3) | Original do TouEmu (`SilvioSFS`) — **MIT** *(marca à parte)* |
| **GameCube · Índigo** | [gamecube.json](../ui/src/main/resources/org/emu/ui/themes/gamecube.json) | Geração 4 (`VECTOR`, volumes arredondados/brilho) | Nenhum (apenas paleta e estilo) | Original do TouEmu (`SilvioSFS`) — **MIT** |
| **3DS · Aqua** | [n3ds.json](../ui/src/main/resources/org/emu/ui/themes/n3ds.json) | Geração 6 (`VECTOR`, profundidade/paralaxe/halo fosco) | Nenhum (apenas paleta e estilo) | Original do TouEmu (`SilvioSFS`) — **MIT** |

### 6.2 Temas e molduras programáticas (Desktop e Android)

- **Desktop:** [RetroTheme.java](../ui/src/main/java/org/emu/ui/RetroTheme.java) (tema padrão *Retrô* + molduras dos 7 consoles), [VisualGeneration.java](../core/src/main/java/org/emu/core/VisualGeneration.java) (6 gerações visuais) e [DisplayPanel.java](../ui/src/main/java/org/emu/ui/DisplayPanel.java) (desenho vetorial das molduras). Todos originais sob **MIT**.
- **Android:** [AndroidTheme.java](../android/app/src/main/java/org/emu/android/AndroidTheme.java) (7 paletas padrão por console + 8 predefinições incluindo *Preto OLED* e *Alto contraste*). Todos originais sob **MIT**.

---

## 7. Arquivos de Dados e Recursos de Configuração

| Arquivo | Caminho | Finalidade | Origem e licença |
| --- | --- | --- | --- |
| Banco de compatibilidade/saves | [game-database.json](../core/src/main/resources/org/emu/core/game-database.json) | 9 registros factuais (ID do cartucho, capacidade de save e notas técnicas) | Original do TouEmu (`SilvioSFS`) — **MIT** |
| Política de qualidade gráfica | [console-quality.properties](../core/src/main/resources/org/emu/core/console-quality.properties) | Habilitação por console de **Tela → Qualidade gráfica** | Original do TouEmu (`SilvioSFS`) — **MIT** |
| Versão empacotada | [touemu-version.properties](../ui/src/main/resources/touemu-version.properties) | Metadado de versão preenchido pelo Maven no build | Original do TouEmu (`SilvioSFS`) — **MIT** |
| Recursos XML Android | [strings.xml](../android/app/src/main/res/values/strings.xml), [data_extraction.xml](../android/app/src/main/res/xml/data_extraction.xml) | Textos PT e regras de backup do APK | Original do TouEmu (`SilvioSFS`) — **MIT** |

---

## 8. Conclusão da Auditoria de Ativos

- **Ativos de terceiros:** `1` (`PixelifySans-Regular.ttf`, **`OFL-1.1`**), com texto integral [OFL.txt](../ui/src/main/resources/org/emu/ui/font/OFL.txt) incluído, exibido em **Ajuda → Licenças…** e exigido no smoke test (`SmokeTestRunner`) e no workflow de Release.
- **Ativos próprios:** todos originais (`SilvioSFS`), sob **Licença MIT** (com exceção de marca para nome/ícone/logotipo/slogan detalhada no Marco 5).
- **Ativos sem licença clara / que precisem de substituição:** **`0`**.
- **Ativos proprietários de consoles (BIOS, fontes Nintendo, arte comercial de jogos, áudio de jogos):** **`0`** no repositório e nos instaladores.
