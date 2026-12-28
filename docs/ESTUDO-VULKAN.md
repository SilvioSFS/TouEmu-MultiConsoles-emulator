# Arquitetura Vulkan Nativa no TouEmu (Marco 4), Proposta DS/N64 e Estudo Android

> **Status (Marco 4 concluído):** Backend **Vulkan 1.1+ nativo** implementado via LWJGL (`lwjgl-vulkan`, `lwjgl-vma`, `lwjgl-shaderc`, `lwjgl-glfw`) para **Nintendo GameCube** e **Nintendo 3DS**, mantendo **OpenGL 3.3+** e **Software (Precisão)** como alternativas selecionáveis em Preferências com fallback automático e registro de motivo. **DS e N64** permanecem como proposta documentada abaixo; **Android Vulkan** permanece como estudo arquitetural documentado.

---

## 1. Arquitetura Implementada no Marco 4 (GameCube e Nintendo 3DS)

1. **Interface comum `GraphicsBackend` ([GraphicsBackend.java](../core/src/main/java/org/example/touemu/core/GraphicsBackend.java)):**
   - Reside em `core/` (Java 17 puro, zero imports `org.lwjgl.*`, 100% compatível com Android).
   - Unifica OpenGL 3.3+ (`GameCubeGlBackend`, `N3dsGlBackend`, `N64GlBackend`, `NdsGlBackend`) e Vulkan 1.1+ (`GameCubeVulkanBackend`, `N3dsVulkanBackend`) com telemetria zero-alocação (`GraphicsBackend.TimingSource`) e relatório estruturado de seleção/fallback (`SelectionReport`).
   - Em **Preferências → Desempenho → Renderizador 3D**, o usuário escolhe entre:
     - **Automático (Vulkan/OpenGL se disponível):** prioriza Vulkan 1.1+ em GameCube e 3DS (com fallback automático para OpenGL registrando o motivo caso falhe) e usa OpenGL 3.3+ em DS e N64;
     - **Vulkan 1.1+ nativo (fallback automático OpenGL):** solicita Vulkan e registra explicitamente o motivo caso caia para OpenGL;
     - **OpenGL 3.3+ (GPU):** força o backend OpenGL existente;
     - **Software (Precisão):** força os rasterizadores em CPU.
2. **Motor Vulkan nativo (`ui/src/main/java/org/example/touemu/ui/vulkan/`):**
   - **`VkContext`:** carrega o loader Vulkan do sistema (`libvulkan.so.1` no Linux / `vulkan-1.dll` no Windows) via LWJGL, seleciona a GPU discreta prioritária (ex.: `AMD Radeon RX 580 · Mesa RADV`), ativa `VK_LAYER_KHRONOS_validation` **somente** em modo de depuração (`-Dtouemu.vk.validation=true` ou `-Dtouemu.gl.debug=true`), inicializa **VMA (`VmaAllocator`)**, mantém **2–3 frames em voo** (`-Dtouemu.vk.framesInFlight=2|3`, padrão `2`) com pools/fences/timestamps GPU (`VK_QUERY_TYPE_TIMESTAMP`) independentes e executa em thread dedicada `TouEmu-VK-N` via fila SPSC lock-free `GlCommandQueue` + `LockSupport.parkNanos` (orçamento de 4 núcleos).
   - **`VkShaderCompiler`:** compila GLSL 450 → SPIR-V em memória via **LWJGL `shaderc`** (sem ferramentas externas no computador do usuário), com cache persistente em disco em `~/.emulador/shader-cache/vk-spv/` e pool de compilação em segundo plano limitado a **1 thread de baixa prioridade** em CPUs de 4 núcleos (máximo 2 em ≥6 núcleos).
   - **`VkPipelineCacheStore`:** mantém cache de pipelines em memória (`ConcurrentHashMap`) e em disco (`~/.emulador/shader-cache/vk-pipelines/<vendor>_<device>_<console>.vkcache`), preservando binários compilados pelo driver entre sessões.
   - **`VkStagingRing` & `VkTextureCache`:** buffers persistentes mapeados via VMA (`CPU_TO_GPU`) particionados por frame em voo + cache LRU de texturas 2D com envio assíncrono (`vkCmdCopyBufferToImage`), fila de descarte adiada (segura para 2–3 frames em voo) e pool de `VkSampler`.
   - **`VkImageTarget`:** EFB/XFB do GameCube e superfícies de cor/profundidade do 3DS como imagens Vulkan (`VkImage`) com cópias GPU→GPU (`vkCmdBlitImage`) e anel assíncrono `GPU_TO_CPU` (VMA mapeado) para readback não-bloqueante no modo Swing/headless.
   - **`GameCubeVulkanBackend` e `N3dsVulkanBackend`:** uber-shaders TEV imediatos em SPIR-V (zero travada na primeira execução) + compilação assíncrona em segundo plano de variantes especializadas, tesoura/alpha compare/neblina/8 texturas no GameCube e 6 estágios TEV/`DisplayTransfer`/3D estereoscópico no 3DS.

---

## 2. Integração com a Janela Swing — Análise Técnica e Escolha Justificada

Hoje o TouEmu apresenta todos os consoles em `DisplayPanel` (Swing `JPanel` + `BufferedImage TYPE_INT_ARGB` + `Graphics2D.drawImage`). Para integrar Vulkan sem leitura GPU→CPU a cada quadro, avaliamos duas arquiteturas:

| Critério | **Opção A (Escolhida): Janela GLFW dedicada (`VkSwapchainWindow`) + modo Swing assíncrono opcional** | **Opção B (Descartada): `java.awt.Canvas` + JAWT nativo (X11/Win32)** |
| :--- | :--- | :--- |
| **Estabilidade no Linux Mint (X11/Wayland) + Java 17–27** | **Alta:** `GLFW_NO_API` + `glfwCreateWindowSurface` funciona nativamente em X11, Wayland e Windows sem tocar em `libjawt.so` nem `XLockDisplay`. | **Frágil:** exige `JAWT_GetAWT` via JNI próprio, trava/dá deadlock com `-Dsun.java2d.opengl=true` (usado pelo Swing no Linux) e quebra no Wayland. |
| **Readback GPU → CPU por quadro** | **0,000 ms (zero readback):** `vkCmdBlitImage` direto da imagem EFB/XFB/3DS para a imagem da `VkSwapchainKHR` + `vkQueuePresentKHR`. | Sem readback, mas sujeito a `VK_ERROR_OUT_OF_DATE_KHR` em corrida com o Swing EDT ao redimensionar painéis/menus. |
| **Recriação segura de swapchain** | Callback `glfwSetFramebufferSizeCallback` + tratamento de `VK_ERROR_OUT_OF_DATE_KHR` / `VK_SUBOPTIMAL_KHR` + pausa segura quando minimizada (`0×0`). | Requer sincronização complexa entre EDT AWT e thread Vulkan durante `ComponentListener`. |
| **Compatibilidade com Swing (captura, filtros, janela única, headless)** | **Total:** quando o usuário mantém a janela única Swing (ou roda `--benchmark` headless), usa o anel assíncrono VMA `GPU_TO_CPU` (`VkImageTarget`); ao marcar **Preferências → Desempenho → Renderizador 3D → Janela Vulkan direta (GLFW sem readback)**, elimina completamente o readback (`0,000 ms`). | Impossibilita filtros/molduras Swing na mesma superfície sem readback. |

**Decisão adotada:** `VkSwapchainWindow` (GLFW dedicada com `VK_KHR_swapchain`, `MAILBOX`/`FIFO` e recriação segura) como caminho de apresentação direta zero-readback, coexistindo com o anel assíncrono VMA para manter 100% intactos os recursos Swing existentes (moldura, filtros, captura de vídeo, screenshots, modo desenvolvedor e benchmarks headless).

---

## 3. SDK Vulkan Local (`Vulkan/vulkansdk-linux-x86_64-1.4.363.1.tar.xz`) e Guia de Instalação/Verificação

### O que é o arquivo na pasta local `Vulkan/`

- **Arquivo identificado:** `Vulkan/vulkansdk-linux-x86_64-1.4.363.1.tar.xz` (**350 MiB**).
- **Conteúdo verificado:** **LunarG Vulkan SDK 1.4.363.1 (Linux x86_64)** contendo ferramentas de desenvolvimento (`glslc`, `glslangValidator`, `spirv-val`, `spirv-opt`, `vulkaninfo`, `vkcube`) e a camada de validação (`1.4.363.1/x86_64/lib/libVkLayer_khronos_validation.so`).
- **Proteção no repositório e instaladores:**
  - `/Vulkan/`, `vulkansdk-*.tar.xz`, `VulkanSDK-*.exe`, `*.vkcache` e `*.spv` estão bloqueados no `.gitignore` (o GitHub rejeita arquivos > 100 MB, o que quebraria a Release automática).
  - **Os instaladores (`.deb`, `.exe` e APK) NÃO incluem o SDK.** O TouEmu usa `lwjgl-vulkan` (carregador do sistema) + `lwjgl-shaderc` + `lwjgl-vma` embutidos; no `.deb`, [linux.args](../ui/src/main/packaging/linux.args) declara `--linux-package-deps "libvulkan1, mesa-vulkan-drivers | vulkan-icd"`.

### Como instalar e verificar o Vulkan (Usuário final vs. Desenvolvedor)

#### Linux Mint (Ubuntu/Debian base) — RX 580 / AMD / Intel
1. **Para rodar o TouEmu (apenas driver do sistema — já presente no Mint moderno):**
   ```bash
   sudo apt update
   sudo apt install -y libvulkan1 mesa-vulkan-drivers vulkan-tools
   ```
   Verifique a GPU e versão do driver (esperado `AMD Radeon RX 580 (RADV POLARIS10)`):
   ```bash
   vulkaninfo --summary
   ```
2. **Opcional — apenas para depuração com `VK_LAYER_KHRONOS_validation` usando o SDK LunarG 1.4.363.1** (site oficial: `https://vulkan.lunarg.com/sdk/home#linux`):
   - Extraia `vulkansdk-linux-x86_64-1.4.363.1.tar.xz` **fora do repositório** (por exemplo em `~/vulkan-sdk/`):
     ```bash
     mkdir -p ~/vulkan-sdk
     tar -xJf Vulkan/vulkansdk-linux-x86_64-1.4.363.1.tar.xz -C ~/vulkan-sdk
     source ~/vulkan-sdk/1.4.363.1/setup-env.sh
     ```
   - Verifique que a camada de validação está ativa:
     ```bash
     vulkaninfo --summary | grep -i khronos_validation
     ```
   - Para rodar o TouEmu com validação ligada (somente depuração):
     ```bash
     java -Dtouemu.vk.validation=true -Dtouemu.gpu=vulkan -jar ui/target/ui-0.1.0-jar-with-dependencies.jar
     ```

#### Windows 10 / 11 (x64)
1. **Para rodar o TouEmu:** basta o driver oficial da GPU (AMD Adrenalin, NVIDIA GeForce ou Intel Arc/Graphics), que já instala `vulkan-1.dll` em `C:\Windows\System32\`.
2. **Opcional — apenas para depuração com `VK_LAYER_KHRONOS_validation`:**
   - Baixe o instalador oficial **LunarG Vulkan SDK** (versão `1.4.363.1` ou superior) em `https://vulkan.lunarg.com/sdk/home#windows` e instale no caminho padrão `C:\VulkanSDK\1.4.363.1\`.
   - Verifique no Prompt de Comando / PowerShell:
     ```powershell
     vulkaninfo --summary
     ```
     (deve listar sua GPU e `VK_LAYER_KHRONOS_validation` nas *Instance Layers*).

---

## 4. Proposta Futura para Nintendo DS e Nintendo 64 (Somente Estudo — Não Implementado)

No Marco 4, **DS** e **N64** continuam em **OpenGL 3.3+ / 4.4** (com fallback automático e motivo registrado quando `VULKAN` é selecionado), pois já entregam `181–211 FPS` (DS) e `86–101 FPS` (N64) na RX 580 sem gargalo de GPU. Para uma etapa futura (se aprovado):

- **Nintendo 64 (`N64VulkanBackend` implementando `RdpGlBackend` + `GraphicsBackend`):**
  - Reaproveita o agrupamento de lotes por estado (até 4.096 vértices/chamada) e traduz o Color Combiner de 1/2 ciclos + `TEXEL0`/`TEXEL1` + `CVG_X_ALPHA` + `ZMODE_DEC` (`depthBiasConstantFactor`) para GLSL 450 → SPIR-V via `VkShaderCompiler`.
  - Mantém o caminho software automático para alvos offscreen não-RGBA (`I8`/`CI8`/`IA`) como o menu de pausa de *Ocarina of Time*.
  - Ganho esperado: redução extra de overhead de driver no Windows (driver AMD OpenGL) e menor variância de `p99` em mapas densos; no Linux/Mesa `radeonsi`, ganho modesto enquanto o gargalo principal continuar na CPU VR4300/RSP.
- **Nintendo DS (`NdsVulkanBackend` implementando `DsGlBackend` + `GraphicsBackend`):**
  - Pipeline simples com 1 shader SPIR-V fixo (modos Modulation/Decal/Toon, 7 formatos de textura DS, alpha test e neblina 3D) e readback síncrono de 256×192 (192 KiB) para composição exata no mesmo quadro com os motores 2D A/B (`POWCNT1` + `DISPCAPCNT`).
  - Ganho esperado: baixo no Linux (DS 3D já gasta `0,033 ms/q` na RX 580), útil principalmente para unificar a pilha gráfica caso o Vulkan seja levado ao Android.

---

## 5. Estudo Documentado: Backend Vulkan no Android (Somente Estudo — Não Implementado)

- **Situação atual:** `core/` e os 7 módulos de console são 100% livres de `org.lwjgl.*` (verificado em `--release 17`); `core/src/main/native/touemu_vk.c` já compila no Android NDK (`android/app/build.gradle`) carregando `libvulkan.so` dinamicamente em tempo de execução para sondagem de hardware.
- **Arquitetura recomendada para futuro suporte 3D Vulkan no Android (API 28+ / Android 9+):**
  1. **Não usar LWJGL no Android:** LWJGL é voltado a JVM desktop. Em vez disso, expandir `touemu_vk.c` (ou módulo C/C++ NDK próprio) para receber listas compactas de draw calls por quadro em uma única chamada JNI (`ByteBuffer` direto), reduzindo overhead JNI em CPUs ARM móveis.
  2. **Superfície nativa `ANativeWindow`:** obter o `ANativeWindow*` do `SurfaceView` via `ANativeWindow_fromSurface` e criar `VK_KHR_android_surface` (`vkCreateAndroidSurfaceKHR`), apresentando direto sem copiar para `Bitmap`/`Canvas`.
  3. **Shaders SPIR-V pré-compilados no build:** em vez de empacotar `libshaderc` no APK (que adicionaria ~10 MB por ABI), compilar os uber-shaders GLSL 450 do GameCube/3DS/DS/N64 para `.spv` durante o build Gradle e empacotar apenas alguns KB de SPIR-V em `assets/shaders/`.
  4. **Perfil térmico e memória móvel:** limitar resolução interna a `1×`, usar `VK_IMAGE_USAGE_TRANSIENT_ATTACHMENT_BIT` + `LAZILY_ALLOCATED` para depth buffers em GPUs tiled (Adreno/Mali) evitando tráfego de RAM, e manter fallback automático para os renderizadores software atuais em aparelhos sem Vulkan 1.1.
