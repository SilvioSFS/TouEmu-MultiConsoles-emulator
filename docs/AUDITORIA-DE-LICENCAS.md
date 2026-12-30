# Auditoria de Licenças do TouEmu

Atualizado em **30 de dezembro de 2026** (TouEmu `1.0.0`, código próprio sob **Licença MIT**, `SPDX-License-Identifier: MIT`, `Copyright (c) 2026 SilvioSFS`).

Esta auditoria cobre **100% das dependências diretas e transitivas** do **Maven** (todos os 10 módulos), do **Gradle** (`android/`), dos **núcleos nativos C/C++** compilados pelo CMake, das **bibliotecas nativas empacotadas** (LWJGL), dos **ativos/fontes** e das **ferramentas/runtimes de build e empacotamento**, com a licença SPDX confirmada nos arquivos `LICENSE` / `.pom` oficiais de cada projeto.

> **Decisões aprovadas e aplicadas pelo mantenedor (`SilvioSFS`):**
> - **Decisão 1.A (APLICADA):** removidas as dependências `com.github.junrar:junrar:8.1.2` (`LicenseRef-UnRAR`, não-OSI) e `org.slf4j:slf4j-{api,nop}:2.0.17`. `DsBiosArchive.java` agora lê `.zip` com `java.util.zip` puro do JDK (além de arquivos soltos) e exibe orientação clara caso encontre um `.rar` legado. **Restam 0 dependências não-OSI no projeto inteiro.**
> - **Decisão 2.A (CONFIRMADA):** mantido `blip_buf` (`LGPL-2.1`) embutido em `libtouemu_mgba` em conformidade com **LGPL-2.1 §6(a)** (código aberto MIT + scripts reproduzíveis de compilação e relinkagem documentados no Marco 6).

---

## Critérios de classificação

| Classificação | Significado |
| --- | --- |
| **Compatível com MIT** | Licença permissiva OSI/FSF (MIT, BSD-2/3, Zlib, Apache-2.0, OFL-1.1 para fonte). Basta manter aviso de copyright e texto da licença (e `NOTICE` em Apache-2.0). |
| **Compatível com condições** | Pode coexistir com código MIT em um produto distribuído, desde que cumpridas obrigações específicas (copyleft por arquivo, relinkagem LGPL, exceção de classpath ou uso restrito a testes/build fora do pacote final). |
| **Duvidoso / Não-OSI (atenção)** | Licença permissiva de descompressão com restrição de campo de uso (não aprovada pela OSI/FSF). Funciona juridicamente se respeitada a restrição, mas impede classificação 100% Open Source OSI e pode bloquear redistribuição em repositórios estritos. |
| **Incompatível** | Copyleft forte (`GPL` sem exceção, `AGPL`) ou proprietária sem permissão de redistribuição vinculada diretamente ao código MIT. **Nenhum item distribuído do TouEmu é incompatível hoje.** |

---

## 1. Dependências Maven — Desktop (diretas e transitivas)

Verificado diretamente nos 10 arquivos `pom.xml` (`pom.xml`, `core`, `gba`, `gbc`, `nes`, `nds`, `n64`, `3ds`, `gamecube`, `ui`) e nos `.pom`/JARs resolvidos em `~/.m2/repository`:

- **Módulos sem nenhuma dependência externa:** `core`, `gba`, `gbc`, `nes`, `nds`, `n64`, `3ds` e `gamecube` dependem **exclusivamente** do JDK (`java.base`) e de outros módulos `org.emu:*` (MIT).
- Todas as dependências externas do desktop concentram-se em `ui/pom.xml`:

### 1.1 Dependências de compilação e execução (distribuídas no JAR / `.deb` / `.exe`)

| Dependência (`groupId:artifactId`) | Versão | Origem | Escopo | Licença confirmada (SPDX) | Fonte verificada | Classificação |
| --- | --- | --- | --- | --- | --- | --- |
| `com.fasterxml.jackson.core:jackson-core` | `2.21.6` | Direta (`ui`) | `compile` | **`Apache-2.0`** *(embute `FastDoubleParser` e `Schubfach` sob **`MIT`**)* | `jackson-core-2.21.6.pom` + `META-INF/LICENSE`, `META-INF/NOTICE`, `META-INF/FastDoubleParser-LICENSE`, `META-INF/Schubfach-LICENSE` | **Compatível com MIT** *(preservar `LICENSE` e `NOTICE`)* |
| `org.lwjgl:lwjgl` (+ `natives-{os}`) | `3.4.3` | Direta (`ui`) | `compile` / `runtime` | **`BSD-3-Clause`** *(nativo inclui `libffi` **`MIT`** e `liburing` **`MIT`** no Linux)* | `lwjgl-3.4.3.pom` (`https://www.lwjgl.org/license`) + `META-INF/licenses/{LWJGL,libffi,liburing}.txt` | **Compatível com MIT** |
| `org.lwjgl:lwjgl-opengl` (+ `natives-{os}`) | `3.4.3` | Direta (`ui`) | `compile` / `runtime` | **`BSD-3-Clause`** *(specs Khronos `Apache-2.0`/`MIT`)* | `lwjgl-opengl-3.4.3.pom` | **Compatível com MIT** |
| `org.lwjgl:lwjgl-egl` | `3.4.3` | Direta (`ui`) | `compile` | **`BSD-3-Clause`** *(somente bindings Java, sem `.so`/`.dll` próprio)* | `lwjgl-egl-3.4.3.pom` | **Compatível com MIT** |
| `org.lwjgl:lwjgl-vulkan` | `3.4.3` | Direta (`ui`) | `compile` | **`BSD-3-Clause`** *(somente bindings Java; usa `libvulkan.so.1`/`vulkan-1.dll` do SO)* | `lwjgl-vulkan-3.4.3.pom` | **Compatível com MIT** |
| `org.lwjgl:lwjgl-glfw` (+ `natives-{os}`) | `3.4.3` | Direta (`ui`) | `compile` / `runtime` | **`BSD-3-Clause`** (binding) + **`Zlib`** (`libglfw.so` / `glfw.dll`) | `lwjgl-glfw-3.4.3.pom` + `META-INF/licenses/GLFW.txt` | **Compatível com MIT** |
| `org.lwjgl:lwjgl-sdl` (+ `natives-{os}`) | `3.4.3` | Direta (`ui`) | `compile` / `runtime` | **`BSD-3-Clause`** (binding) + **`Zlib`** (`libSDL3.so` / `SDL3.dll`) | `lwjgl-sdl-3.4.3.pom` + `META-INF/licenses/SDL3.txt` | **Compatível com MIT** |
| `org.lwjgl:lwjgl-vma` (+ `natives-{os}`) | `3.4.3` | Direta (`ui`) | `compile` / `runtime` | **`BSD-3-Clause`** (binding) + **`MIT`** (`liblwjgl_vma.so` / `lwjgl_vma.dll`) | `lwjgl-vma-3.4.3.pom` + `META-INF/licenses/VMA.txt` | **Compatível com MIT** |
| `org.lwjgl:lwjgl-shaderc` (+ `natives-{os}`) | `3.4.3` | Direta (`ui`) | `compile` / `runtime` | **`BSD-3-Clause`** (binding) + **`Apache-2.0`** (`libshaderc.so`/`shaderc.dll`, com `glslang` **`BSD-3-Clause`**/**`MIT`**) | `lwjgl-shaderc-3.4.3.pom` + `META-INF/licenses/shaderc.txt` | **Compatível com MIT** |

> **Removidas na Decisão 1.A:** `com.github.junrar:junrar:8.1.2` (`LicenseRef-UnRAR`, não-OSI) e `org.slf4j:slf4j-{api,nop}:2.0.17` foram eliminadas de `ui/pom.xml`, dos instaladores e dos avisos de terceiros; `LicenseRef-UnRAR` agora falha automaticamente no gate de licenças do CI.

### 1.2 Dependências Maven apenas de teste (NÃO distribuídas nos instaladores)

| Dependência (`groupId:artifactId`) | Versão | Origem | Escopo | Licença confirmada (SPDX) | Classificação |
| --- | --- | --- | --- | --- | --- |
| `org.junit.jupiter:junit-jupiter` | `5.14.4` | Direta (`ui`) | `test` | **`EPL-2.0`** | **Compatível com condições** *(somente teste; fora do pacote final)* |
| `org.junit.jupiter:junit-jupiter-api` | `5.14.4` | Transitiva (`via junit-jupiter`) | `test` | **`EPL-2.0`** | **Compatível com condições** *(somente teste)* |
| `org.junit.jupiter:junit-jupiter-engine` | `5.14.4` | Transitiva (`via junit-jupiter`) | `test` | **`EPL-2.0`** | **Compatível com condições** *(somente teste)* |
| `org.junit.jupiter:junit-jupiter-params` | `5.14.4` | Transitiva (`via junit-jupiter`) | `test` | **`EPL-2.0`** | **Compatível com condições** *(somente teste)* |
| `org.junit.platform:junit-platform-commons` | `1.14.4` | Transitiva (`via junit-jupiter-api`) | `test` | **`EPL-2.0`** | **Compatível com condições** *(somente teste)* |
| `org.junit.platform:junit-platform-engine` | `1.14.4` | Transitiva (`via junit-jupiter-engine`) | `test` | **`EPL-2.0`** | **Compatível com condições** *(somente teste)* |
| `org.apiguardian:apiguardian-api` | `1.1.2` | Transitiva (`via junit-jupiter-api`) | `test` | **`Apache-2.0`** | **Compatível com MIT** *(somente teste)* |
| `org.opentest4j:opentest4j` | `1.3.0` | Transitiva (`via junit-jupiter-api`) | `test` | **`Apache-2.0`** | **Compatível com MIT** *(somente teste)* |

---

## 2. Dependências Gradle — Android (`android/`)

Verificado diretamente em `android/app/build.gradle` e `android/settings.gradle`:

- **Dependências Java de runtime no APK:** **nenhuma** biblioteca externa Java (0 dependências em `implementation`/`api`/`runtimeOnly`). O app usa apenas a SDK padrão do Android (`API 33..37`) e os módulos Java próprios (`core`, `gba`, `gbc`, `nes`, `nds`, `n64`, `3ds`, `gamecube`).
- **Bibliotecas nativas empacotadas no APK (`arm64-v8a`, `armeabi-v7a`, `x86_64`):** exatamente as mesmas 3 da Seção 3 (`libtouemu_mgba.so`, `libtouemu_nes.so`, `libtouemu_vk.so`).

| Dependência / Plugin Gradle | Versão | Escopo | Licença confirmada (SPDX) | Classificação |
| --- | --- | --- | --- | --- |
| `com.android.application` (Android Gradle Plugin) | `9.4.0` | Build apenas (não distribuído) | **`Apache-2.0`** | **Compatível com MIT** *(ferramenta de build)* |
| `junit:junit` | `4.13.2` | `testImplementation` (não distribuído) | **`EPL-1.0`** | **Compatível com condições** *(somente teste)* |
| `org.hamcrest:hamcrest-core` | `1.3` | Transitiva (`via junit 4.13.2`, não distribuído) | **`BSD-3-Clause`** | **Compatível com MIT** *(somente teste)* |

---

## 3. Núcleos Nativos e Bibliotecas Embutidas (Linux, Windows e Android)

Verificado diretamente nos `115` arquivos-objeto `.o` compilados em `core/target/native/_deps/mgba-build`, em `core/src/main/native/CMakeLists.txt`, em `core/src/main/native/binjnes.cmake`, via `ldd` em `libtouemu_*.so` e nos arquivos `LICENSE` originais baixados e validados por SHA-256:

| Componente | Versão / Commit fixado | Artefato gerado | Licença confirmada (SPDX) | Vinculação / Dependências dinâmicas (`ldd`) | Classificação |
| --- | --- | --- | --- | --- | --- |
| **mGBA** (GBA e GB/GBC) | Tag `0.10.5` (`SHA-256: 91d6fbd3...`) | `libtouemu_mgba.so` / `touemu_mgba.dll` | **`MPL-2.0`** (`mgba-src/LICENSE`) | Biblioteca nativa separada via JNI (`mgba_bridge.c`/`mgba_link.c` MIT); `ldd` mostra apenas `libc`/`libm` (sem FFmpeg, libzip, zlib, SQLite, Lua, PNG nem Discord-RPC — todos desabilitados no build) | **Compatível com condições** *(ver Seção 3.1)* |
| **`blip_buf`** (embutido no mGBA `0.10.5`) | `src/third-party/blip_buf/blip_buf.c` | Linkado estaticamente em `libmgba.a` → `libtouemu_mgba` | **`LGPL-2.1-only`** / **`LGPL-2.1-or-later`** (`mgba-src/res/licenses/blip_buf.txt`) | Confirmado em `CMakeFiles/mgba.dir/src/third-party/blip_buf/blip_buf.c.o` (único componente LGPL no projeto) | **Compatível com condições** *(ver Seção 3.2 e 5.2)* |
| **`inih`** (embutido no mGBA `0.10.5`) | `src/third-party/inih/ini.c` | Linkado estaticamente em `libmgba.a` → `libtouemu_mgba` | **`BSD-3-Clause`** (`mgba-src/res/licenses/inih.txt`) | Confirmado em `CMakeFiles/mgba.dir/src/third-party/inih/ini.c.o` | **Compatível com MIT** |
| **`binjnes`** (NES) | Commit `e2f5871a28ff189daa82b70be9324a42e2aaf9fd` (10 arquivos com SHA-256) | `libtouemu_nes.so` / `touemu_nes.dll` | **`MIT`** (`binjnes-source/LICENSE`) | Biblioteca nativa separada via JNI (`nes_bridge.c` MIT); `ldd` mostra apenas `libc` (`libm` no Android) | **Compatível com MIT** |
| **`touemu_vk`** (ponte Vulkan JNI) | Código próprio (`core/src/main/native/touemu_vk.c`) | `libtouemu_vk.so` / `touemu_vk.dll` | **`MIT`** (`Copyright (c) 2026 SilvioSFS`) | Carrega dinamicamente `libvulkan.so.1`/`vulkan-1.dll` do SO em runtime; zero SDK Vulkan empacotado | **Compatível com MIT** |

### 3.1 Detalhamento de conformidade do `mGBA` (`MPL-2.0`)

- **Escopo copyleft por arquivo (MPL-2.0 §§3.1–3.3):** a MPL-2.0 exige que apenas os arquivos originalmente cobertos pela MPL-2.0 (e eventuais modificações neles) permaneçam sob MPL-2.0. O restante do TouEmu (pontes JNI em C, código Java `core`/`gba`/`gbc`/`nds`/`n64`/`gamecube`/`3ds`/`ui`/`android`) pode permanecer sob **MIT** numa *Larger Work* (§3.3).
- **Estado no TouEmu:** nenhum arquivo-fonte do mGBA é modificado (`CMakeLists.txt` compila o tarball oficial `0.10.5` intacto com `LIBMGBA_ONLY=ON`).
- **Como cumprir sempre:**
  1. Distribuir cópia integral de `mGBA.txt` nos instaladores (`.deb`, `.exe`, `.apk`) e exibi-la em **Ajuda → Licenças…** — **já atendido**.
  2. Manter acessível o link para a *Source Code Form* exata (`https://github.com/mgba-emu/mgba/tree/0.10.5` e o tarball com SHA-256 fixado em `CMakeLists.txt`) em `THIRD-PARTY-NOTICES.md`, `README.md` e nas notas da Release — **já atendido**.

### 3.2 Detalhamento de conformidade do `blip_buf` (`LGPL-2.1` linkado estaticamente)

- **Situação técnica verificada:** `blip_buf.c` (Copyright 2003–2009 Shay Green) é compilado estaticamente dentro de `libmgba.a`, que por sua vez entra em `libtouemu_mgba.so` (Linux/Android) e `touemu_mgba.dll` (Windows).
- **Obrigação da LGPL-2.1 §6:** ao distribuir uma obra ligada a uma biblioteca LGPL-2.1, o distribuidor deve permitir ao usuário modificar a biblioteca e **relinkar** a versão modificada com o aplicativo, por um de dois meios:
  - **§6(a) — Recompilação / relinkagem a partir do código-fonte ou objetos:** fornecer o código-fonte completo (ou arquivos-objeto) e instruções/scripts de build para que qualquer usuário possa substituir `blip_buf.c` e gerar uma nova `libtouemu_mgba.so` / `touemu_mgba.dll` (ou trocar a `.so`/`.dll` no pacote).
  - **§6(b) — Ligação dinâmica (shared library):** fornecer a biblioteca LGPL como `.so`/`.dll` separada carregada dinamicamente.
- **Como o TouEmu cumpre a obrigação:**
  1. **Licença integral + aviso proeminente:** `blip_buf.txt` (LGPL-2.1 integral) é distribuído em `META-INF/licenses/blip_buf.txt` (desktop), `assets/licenses/blip_buf.txt` (Android), `THIRD-PARTY-NOTICES.md` e **Ajuda → Licenças…** — **já atendido**.
  2. **Relinkagem (§6(a)):** como **todo** o código do TouEmu (incluindo `mgba_bridge.c`, `mgba_link.c`, `CMakeLists.txt`, Maven e Gradle) é aberto sob MIT, qualquer pessoa pode baixar o mGBA `0.10.5`, alterar `src/third-party/blip_buf/blip_buf.c`, apontar `-Dmgba.archive=/caminho/mgba-modificado.tar.gz` (ou `-PmgbaArchive=...` no Android) e recompilar `libtouemu_mgba` completamente. No **Marco 6**, adicionaremos scripts dedicados de build reproduzível para Linux, Windows e Android documentando exatamente esse procedimento passo a passo.
  3. **Atenção para forks fechados (comerciais):** se terceiros fizerem um fork **proprietário (código fechado)** do TouEmu mantendo `libtouemu_mgba`, precisarão continuar cumprindo a LGPL-2.1 §6 (fornecendo os `.o` / biblioteca separada ou trocando para link dinâmico) e a MPL-2.0 do mGBA — isso ficará explícito no guia de fork (**Marco 6**).

---

## 4. Ativos, Fontes, Runtime Java e Ferramentas de Empacotamento

| Item | Versão | Distribuição | Licença confirmada (SPDX) | Classificação |
| --- | --- | --- | --- | --- |
| Fonte `Pixelify Sans` (`PixelifySans-Regular.ttf`) | 2021 | Desktop (JAR / `.deb` / `.exe`) | **`OFL-1.1`** (`ui/src/main/resources/org/emu/ui/font/OFL.txt`) | **Compatível com MIT** *(manter `OFL.txt`; não vender fonte isoladamente)* |
| Runtime Java embarcado (Eclipse Temurin OpenJDK) | `21` (CI) / `27` (dev local) | Desktop (`.deb` / `.exe` via `jpackage`) | **`GPL-2.0-with-classpath-exception`** | **Compatível com condições** *(Classpath Exception mantém TouEmu MIT; `runtime/legal/` preservado pelo `jpackage`)* |
| WiX Toolset 3 | `3.14.1` | Apenas CI Windows (não distribuído) | **`MS-RL`** | **Compatível com condições** *(ferramenta de build)* |
| Ícones e temas próprios do TouEmu | 2026 | Desktop e Android | **`MIT`** *(auditado em detalhe no Marco 4)* | **Compatível com MIT** |

---

## 5. Decisões Tomadas sobre Itens Duvidosos ou Condicionais

### 5.1 `com.github.junrar:junrar:8.1.2` (`LicenseRef-UnRAR` — não-OSI) — **RESOLVIDO (Decisão 1.A aplicada)**

- **Decisão aprovada (`1.A`):** **removido `junrar 8.1.2` e `slf4j-nop 2.0.17`** (eliminando também `slf4j-api 2.0.17`) de `ui/pom.xml`, removido `META-INF/licenses/junrar-UnRAR.txt`, reescrito `DsBiosArchive.java` usando exclusivamente `java.util.zip.ZipFile` do JDK para aceitar `Nintendo DS Bios and Firmware.zip` / `ds_bios.zip` / `nds_bios.zip` (além de arquivos soltos `bios7.bin`/`bios9.bin`/`firmware.bin`, que continuam com prioridade) e adicionada orientação clara em português caso o usuário ainda tenha um `.rar` legado na pasta `BIOS/`.
- **Resultado jurídico:** o TouEmu passou a ter **0 dependências não-OSI** em todas as plataformas (Linux, Windows e Android) e o gate `tools/check-licenses.py` agora **rejeita `LicenseRef-UnRAR` automaticamente**.

### 5.2 `blip_buf` (`LGPL-2.1`) dentro de `libtouemu_mgba` — **CONFIRMADO (Decisão 2.A)**

- **Decisão aprovada (`2.A`):** manter `libmgba` compilado em `libtouemu_mgba` cumprindo **LGPL-2.1 §6(a)** (código-fonte aberto MIT + entrega de `blip_buf.txt` em todos os pacotes + scripts reproduzíveis de compilação/relinkagem para Linux, Windows e Android no Marco 6).

---

## 6. Verificação Automática de Licenças no CI

O script [tools/check-licenses.py](../tools/check-licenses.py) (testado em [tools/test_check_licenses.py](../tools/test_check_licenses.py)) está integrado ao workflow [.github/workflows/release.yml](../.github/workflows/release.yml) nos jobs **Linux/Windows (`--maven --native`)** e **Android (`--gradle --native`)**:

- Lê todos os `pom.xml`, resolve dependências diretas e transitivas nos `.pom` do repositório Maven local, analisa `android/app/build.gradle` e audita as declarações nativas em `core/src/main/native/{CMakeLists.txt,binjnes.cmake}`.
- **Falha o build automaticamente** se surgir qualquer dependência com licença não permitida (`GPL-*`, `AGPL-*`, `LGPL-*` fora do `blip_buf` embutido, `MPL-2.0` fora do `mGBA 0.10.5`, proprietária, desconhecida ou nova dependência não-OSI).
- Gera relatório em Markdown com todas as dependências, escopos, versões, licenças SPDX e veredito.

Para executar localmente a qualquer momento:

```bash
python3 tools/check-licenses.py --maven --gradle --native --report /tmp/relatorio-licencas.md
```
