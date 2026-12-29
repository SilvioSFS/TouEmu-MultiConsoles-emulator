# Avisos de Terceiros e Licenças (Third-Party Notices)

O código original do **TouEmu** é licenciado sob a **[Licença MIT](LICENSE)** (`Copyright (c) 2026 TouEmu contributors`).
Os núcleos de **Nintendo DS (`nds`)**, **Nintendo 64 (`n64`)**, **Nintendo GameCube (`gamecube`)**, **Nintendo 3DS (`3ds`)**, a ponte JNI Vulkan (**`touemu_vk`**) e toda a camada `core`/`ui`/`android` são implementações limpas originais sob licença MIT.

Os núcleos nativos de **GBA/GBC (`mGBA`)** e **NES (`binjnes`)**, bem como bibliotecas de interface, gráficos, áudio, descompressão, tipografia e runtime embarcado, pertencem a projetos de terceiros listados abaixo com suas respectivas licenças, origens e obrigações legais em **Linux**, **Windows** e **Android**.

---

## 1. Resumo por Plataforma

| Plataforma / Artefato | Núcleos Nativos Incluídos | Dependências de Runtime Incluídas | Runtime / Bibliotecas de Sistema |
| :--- | :--- | :--- | :--- |
| **Linux x86-64 (`.deb`)** | `libtouemu_mgba.so` (mGBA + `blip_buf` + `inih`), `libtouemu_nes.so` (`binjnes`), `libtouemu_vk.so` (MIT) | LWJGL `3.4.3` (somente `natives-linux`: GLFW, SDL3, VMA, shaderc, libffi, liburing), `junrar 8.1.2`, `jackson-core 2.21.6`, `slf4j 2.0.17`, fonte `Pixelify Sans` | Runtime JRE embarcado gerado por `jpackage` (Eclipse Temurin OpenJDK 21 — GPLv2 + Classpath Exception); `libvulkan1` / Mesa ICD do sistema |
| **Windows x64 (`.exe`)** | `touemu_mgba.dll` (mGBA + `blip_buf` + `inih`, CRT estático `/MT`), `touemu_nes.dll` (`binjnes`, `/MT`), `touemu_vk.dll` (MIT, `/MT`) | LWJGL `3.4.3` (somente `natives-windows`: GLFW, SDL3, VMA, shaderc, libffi), `junrar 8.1.2`, `jackson-core 2.21.6`, `slf4j 2.0.17`, fonte `Pixelify Sans` | Runtime JRE embarcado gerado por `jpackage` (Eclipse Temurin OpenJDK 21 — GPLv2 + Classpath Exception); `vulkan-1.dll` / driver GPU do sistema |
| **Android (`.apk`: `universal`, `arm64-v8a`, `armeabi-v7a`, `x86_64`)** | `lib/<abi>/libtouemu_mgba.so` (mGBA + `blip_buf` + `inih`), `lib/<abi>/libtouemu_nes.so` (`binjnes`), `lib/<abi>/libtouemu_vk.so` (MIT) | **Nenhuma** dependência desktop (não inclui LWJGL, `junrar`, `jackson-core`, `slf4j`, `Pixelify Sans` nem JRE Temurin) | Android Runtime (ART) e `libvulkan.so` fornecidos pelo sistema operacional Android (API 33+) |

---

## 2. Núcleos Nativos (Linux, Windows e Android)

### 2.1 mGBA (`0.10.5`) — GBA e GB/GBC
- **Origem oficial:** <https://github.com/mgba-emu/mgba/tree/0.10.5>
- **Arquivo fixado no build:** `https://codeload.github.com/mgba-emu/mgba/tar.gz/refs/tags/0.10.5` (SHA-256: `91d6fbd32abcbdf030d58d3f562de25ebbc9d56040d513ff8e5c19bee9dacf14`)
- **Copyright:** Jeffrey Pfau e contribuidores do mGBA.
- **Licença:** **Mozilla Public License Version 2.0 (MPL-2.0)** — cópia integral em `META-INF/licenses/mGBA.txt` (desktop) e `assets/licenses/mGBA.txt` (Android).
- **Como é compilado no TouEmu:** `core/src/main/native/CMakeLists.txt` compila o mGBA sem modificar nenhum arquivo-fonte do projeto (`LIBMGBA_ONLY=ON`, `DISABLE_DEPS=ON`, `DISABLE_FRONTENDS=ON`, `BUILD_STATIC=ON`) e o vincula às pontes JNI originais `mgba_bridge.c` e `mgba_link.c` (MIT), gerando `libtouemu_mgba.so` (Linux/Android) e `touemu_mgba.dll` (Windows).
- **Obrigações legais (MPL-2.0 §§3.1–3.3):**
  1. **Aviso de copyright e texto da licença:** incluídos nos instaladores desktop (`META-INF/licenses/mGBA.txt` e `META-INF/THIRD-PARTY-NOTICES.md`) e nos APKs Android (`assets/licenses/mGBA.txt` e `assets/licenses/THIRD-PARTY-NOTICES.md`), além dos diálogos *Sobre*.
  2. **Disponibilização do código-fonte (Seção 3.2(a)):** como o código-fonte do mGBA é utilizado sem alterações, a obrigação de informar onde obter a *Source Code Form* dos arquivos cobertos pela MPL-2.0 é cumprida indicando a tag oficial `0.10.5` acima (e o repositório público do TouEmu com `CMakeLists.txt` e pontes JNI). Caso algum arquivo coberto pela MPL-2.0 venha a ser modificado no futuro, as modificações nesses arquivos deverão permanecer sob MPL-2.0 e ser disponibilizadas em código-fonte.
  3. **Obra maior (Seção 3.3):** a MPL-2.0 é copyleft *por arquivo*; os demais arquivos próprios do TouEmu podem permanecer sob licença MIT.

### 2.2 `blip_buf` (embutido no mGBA `0.10.5`, linkado estaticamente em `touemu_mgba`)
- **Origem:** `src/third-party/blip_buf/blip_buf.c` dentro do tarball oficial do mGBA `0.10.5` (biblioteca original de Shay Green / blargg).
- **Copyright:** Copyright (C) 2003–2009 Shay Green.
- **Licença:** **GNU Lesser General Public License Version 2.1 (LGPL-2.1)** — cópia integral em `META-INF/licenses/blip_buf.txt` (desktop) e `assets/licenses/blip_buf.txt` (Android).
- **Verificação técnica:** confirmado via `nm`/`CMakeFiles` que `blip_buf.c.o` é compilado dentro de `libmgba.a` e incorporado em `libtouemu_mgba.so` (Linux/Android) e `touemu_mgba.dll` (Windows).
- **Obrigações legais (LGPL-2.1 §6) — Linux, Windows e Android:**
  1. **Aviso proeminente e cópia da LGPL-2.1:** entregues em `META-INF/licenses/blip_buf.txt` (JAR/instaladores `.deb` e `.exe`), `assets/licenses/blip_buf.txt` (APKs Android) e neste documento.
  2. **Direito de substituição / relinkagem (§6(a)/(b)):** como o TouEmu é distribuído em código aberto (MIT) com os scripts completos de compilação (`core/src/main/native/CMakeLists.txt`, Maven para Linux/Windows e Gradle/NDK para Android), qualquer usuário pode substituir `blip_buf` e recompilar/relinkar `libtouemu_mgba.so` / `touemu_mgba.dll` livremente em todas as plataformas, cumprindo integralmente o §6(a) da LGPL-2.1.

### 2.3 `inih` (embutido no mGBA `0.10.5`, linkado estaticamente em `touemu_mgba`)
- **Origem:** `src/third-party/inih/ini.c` dentro do tarball oficial do mGBA `0.10.5` (<https://github.com/benhoyt/inih>).
- **Copyright:** Copyright (c) 2009, Ben Hoyt.
- **Licença:** **BSD-3-Clause (New BSD License)** — cópia integral em `META-INF/licenses/inih.txt` (desktop) e `assets/licenses/inih.txt` (Android).
- **Obrigações legais:** preservar aviso de copyright, condições e isenção de garantia nas distribuições binárias (atendido via `inih.txt` e este arquivo em Linux, Windows e Android).

### 2.4 `binjnes` — Nintendo Entertainment System (NES)
- **Origem oficial:** <https://github.com/binji/binjnes/tree/e2f5871a28ff189daa82b70be9324a42e2aaf9fd>
- **Commit fixado no build:** `e2f5871a28ff189daa82b70be9324a42e2aaf9fd` (10 arquivos baixados e validados individualmente por SHA-256 em `core/src/main/native/binjnes.cmake`).
- **Copyright:** Copyright 2021 Ben Smith.
- **Licença:** **MIT License** — cópia integral em `META-INF/licenses/binjnes.txt` (desktop) e `assets/licenses/binjnes.txt` (Android).
- **Modificações aplicadas em tempo de compilação (`binjnes.cmake`):** suporte a códigos Game Genie (até 64 patches), silenciamento por canal no mixer da APU sem afetar temporizadores/IRQs, liberação de `audio_buffer.data` no destrutor, correção de contagem de bancos CHR NES 2.0 / validação de tamanhos PRG/CHR, supressão de `printf` verbosos e remoção do campo não utilizado `u128` em `vec.h` para `armeabi-v7a` (Android).
- **Obrigações legais (MIT):** manter o aviso de copyright e o texto da licença MIT em todas as distribuições binárias (Linux `.deb`, Windows `.exe` e Android `.apk`). Não há obrigação de copyleft nem de divulgação de código-fonte adicional, embora todos os patches estejam públicos em `core/src/main/native/binjnes.cmake`.

### 2.5 `touemu_vk` — Sonda e Carregador Dinâmico Vulkan JNI (código próprio)
- **Origem:** `core/src/main/native/touemu_vk.c` (implementação limpa original do TouEmu usando apenas a ABI C pública do Khronos Vulkan, sem incluir nem redistribuir o Vulkan SDK).
- **Licença:** **MIT License** (`Copyright (c) 2026 TouEmu contributors`).

---

## 3. Dependências de Runtime — Somente Desktop (Linux `.deb` e Windows `.exe`)

Nenhuma das dependências desta seção é compilada ou empacotada no APK Android.

### 3.1 LWJGL `3.4.3` (`lwjgl`, `lwjgl-opengl`, `lwjgl-egl`, `lwjgl-glfw`, `lwjgl-sdl`, `lwjgl-vulkan`, `lwjgl-vma`, `lwjgl-shaderc`)
- **Origem oficial:** <https://www.lwjgl.org/> / <https://github.com/LWJGL/lwjgl3>
- **Copyright:** Copyright (c) 2012–present Lightweight Java Game Library.
- **Licença dos bindings LWJGL:** **BSD-3-Clause** (`META-INF/licenses/LWJGL.txt`).
- **Bibliotecas nativas de terceiros empacotadas dentro dos artefatos LWJGL (filtradas por plataforma nos perfis Maven):**
  - **GLFW** (`lwjgl-glfw` — `libglfw.so` / `glfw.dll`): Copyright (c) 2002–2006 Marcus Geelnard; Copyright (c) 2006–2010 Camilla Löwy — **zlib/libpng License** (`META-INF/licenses/GLFW.txt`).
  - **SDL3** (`lwjgl-sdl` — `libSDL3.so` / `SDL3.dll`, usado apenas para leitura de gamepads): Copyright (C) 1997–2026 Sam Lantinga e contribuidores do Simple DirectMedia Layer (<https://libsdl.org/>) — **zlib License** (`META-INF/licenses/SDL3.txt`).
  - **Vulkan Memory Allocator (VMA)** (`lwjgl-vma` — `liblwjgl_vma.so` / `lwjgl_vma.dll`): Copyright (c) 2017–2026 Advanced Micro Devices, Inc. (<https://github.com/GPUOpen-LibrariesAndSDKs/VulkanMemoryAllocator>) — **MIT License** (`META-INF/licenses/VMA.txt`).
  - **shaderc / glslang / SPIRV-Tools** (`lwjgl-shaderc` — `libshaderc.so` / `shaderc.dll`, compilação GLSL → SPIR-V em memória): Copyright The Shaderc Authors (Google LLC) e The Khronos Group Inc. (<https://github.com/google/shaderc>) — **Apache License 2.0** (com componentes glslang sob **BSD-3-Clause / MIT**, em `META-INF/licenses/shaderc.txt`).
  - **libffi** (embutida em `liblwjgl.so` / `lwjgl.dll`): Copyright (c) 1996–2020 Anthony Green, Red Hat, Inc. e outros — **MIT License** (`META-INF/licenses/libffi.txt`).
  - **liburing** (Linux): Copyright 2020 Jens Axboe — **MIT License** (`META-INF/licenses/liburing.txt`).
  - **Khronos OpenGL / EGL / Vulkan API Specs & Headers** (`lwjgl-opengl`, `lwjgl-egl`, `lwjgl-vulkan`): Copyright The Khronos Group Inc. — **Apache-2.0 / MIT**.
- **Obrigações legais:** preservar avisos de copyright, textos de licença BSD-3 / MIT / zlib / Apache-2.0 nas distribuições binárias (atendido em `META-INF/licenses/` e neste arquivo). Não há obrigação de copyleft.

### 3.2 `junrar` `8.1.2` (`com.github.junrar:junrar`)
- **Origem oficial:** <https://github.com/junrar/junrar>
- **Copyright:** Copyright (c) 2007 innoSysTec (R) GmbH, Germany (autor original: Edmund Wagner) e mantenedores do `junrar`.
- **Licença:** **UnRAR License** (licença permissiva proprietária com restrição de uso; cópia em `META-INF/licenses/junrar-UnRAR.txt`).
- **Obrigações e restrição importante:**
  - Permite redistribuição em código-fonte e binário para **descompressão** de arquivos `.rar` (único uso no TouEmu).
  - **Restrição obrigatória:** *o código-fonte e os binários do `junrar` / UnRAR **não podem ser usados para recriar o algoritmo de compressão RAR**.*
  - **Observação de conformidade:** por conter essa restrição de campo de uso, a UnRAR License **não é uma licença OSI/FSF**; deve permanecer claramente destacada em qualquer redistribuição do desktop (o Android não inclui `junrar`).

### 3.3 Jackson Core `2.21.6` (`com.fasterxml.jackson.core:jackson-core`)
- **Origem oficial:** <https://github.com/FasterXML/jackson-core>
- **Copyright:** Copyright 2007–present Tatu Saloranta e contribuidores FasterXML.
- **Licença:** **Apache License 2.0** (`META-INF/LICENSE` e `META-INF/NOTICE` preservados no JAR).
- **Subcomponentes sombreados dentro de `jackson-core`:**
  - **FastDoubleParser** (Copyright © 2023 Werner Randelshofer) — **MIT License** (`META-INF/FastDoubleParser-LICENSE` e `META-INF/FastDoubleParser-ThirdParty-LICENSE`).
  - **Schubfach** (Copyright 2018–2020 Raffaello Giulietti) — **MIT License** (`META-INF/Schubfach-LICENSE`).
- **Obrigações legais (Apache-2.0 §4):** manter cópia da licença Apache-2.0 e o conteúdo do arquivo `NOTICE` nas redistribuições binárias (preservados no JAR e resumidos aqui).

### 3.4 SLF4J `2.0.17` (`org.slf4j:slf4j-api` e `org.slf4j:slf4j-nop`)
- **Origem oficial:** <https://www.slf4j.org/> / <https://github.com/qos-ch/slf4j>
- **Copyright:** Copyright (c) 2004–2025 QOS.ch Sarl (Switzerland).
- **Licença:** **MIT License** (dependência transitiva de `junrar` + provedor silencioso `slf4j-nop`).
- **Obrigações legais:** preservar aviso de copyright e texto MIT (cumprido neste documento).

### 3.5 Fonte Tipográfica `Pixelify Sans`
- **Origem oficial:** <https://github.com/eifetx/Pixelify-Sans> (`ui/src/main/resources/org/emu/ui/font/PixelifySans-Regular.ttf`).
- **Copyright:** Copyright 2021 The Pixelify Sans Project Authors.
- **Licença:** **SIL Open Font License Version 1.1 (OFL-1.1)** — cópia integral em `org/emu/ui/font/OFL.txt`.
- **Obrigações legais (OFL-1.1):** a fonte pode ser embutida e redistribuída com o TouEmu desde que acompanhada do aviso de copyright e do texto integral `OFL.txt` (já incluído no JAR) e nunca seja vendida isoladamente.

### 3.6 Runtime Java Embarcado nos Instaladores `.deb` e `.exe` (`jpackage`)
- **Origem oficial:** Eclipse Adoptium / Eclipse Temurin OpenJDK 21 (<https://adoptium.net/>), empacotado automaticamente pelo `jpackage` no workflow `.github/workflows/release.yml`.
- **Licença:** **GNU General Public License Version 2.0 with the Classpath Exception (GPL-2.0-with-classpath-exception)**.
- **Obrigações legais:** o próprio `jpackage` inclui os arquivos oficiais de copyright e licença na pasta `runtime/legal/` dentro do instalador `.deb` e `.exe`. Graças à *Classpath Exception*, a combinação do runtime Java com o TouEmu não impõe GPL ao código MIT do TouEmu.

---

## 4. Dependências Apenas de Teste e Ferramentas de Build (Não Distribuídas)

Estas bibliotecas são usadas apenas em testes automatizados ou na geração de pacotes no CI e **não** entram nos instaladores finais:

| Componente | Versão | Uso | Licença | Origem |
| :--- | :--- | :--- | :--- | :--- |
| **JUnit Jupiter** | `5.14.4` | Testes unitários desktop (`scope=test`) | **EPL-2.0** | <https://junit.org/junit5/> |
| **JUnit 4** | `4.13.2` | Testes unitários Android (`testImplementation`) | **EPL-1.0** | <https://junit.org/junit4/> |
| **Android Gradle Plugin** | `9.4.0` | Build do módulo `android/` | **Apache-2.0** | <https://developer.android.com/build> |
| **WiX Toolset 3** | `3.14.1` | Geração do instalador `.exe` no CI Windows | **MS-RL** | <https://github.com/wixtoolset/wix3> |

---

## 5. Notas sobre BIOS, Drivers e Vulkan SDK

- **Nenhum arquivo proprietário de BIOS, firmware, chave AES ou ROM** é distribuído com o TouEmu.
- **Nenhum binário do LunarG Vulkan SDK** é empacotado ou redistribuído nos instaladores `.deb`, `.exe` ou `.apk`. O TouEmu usa apenas o carregador Vulkan do sistema operacional (`libvulkan.so.1` no Linux/Android e `vulkan-1.dll` no Windows), os bindings LWJGL (desktop) e a compilação GLSL → SPIR-V via `lwjgl-shaderc` (desktop).
- As referências técnicas públicas consultadas para as implementações limpas de DS, N64, GameCube e 3DS estão registradas em [docs/FONTES-E-INSPIRACOES.md](docs/FONTES-E-INSPIRACOES.md).
