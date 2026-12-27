# Estudo Técnico e Proposta: Backend Vulkan Futuro no TouEmu

> **Status:** Estudo e proposta arquitetural apenas — **nenhum código Vulkan foi implementado** neste marco. A implementação só será iniciada após aprovação explícita do usuário.

## 1. Contexto e Motivação

O hardware de referência do projeto combina uma **CPU limitada em núcleos/threads** (**Intel Core i3-8100, 4 núcleos / 4 threads**) com uma **GPU dedicada com ampla folga** (**AMD Radeon RX 580 8 GB, arquitetura Polaris 10 / GCN 4**, Linux Mint com drivers Mesa `radeonsi` para OpenGL e `RADV` para Vulkan).

Nos benchmarks dos Marcos 1 a 4 no TouEmu, o perfil de gargalo ficou claro:

- A RX 580 gasta **< 0,3 ms/quadro** na execução real de shaders nos consoles 3D (97–99% ociosa).
- O custo principal está na **CPU**:
  1. Emulação da CPU/RSP/DSP/JIT do console (**75% a 84%** do tempo de quadro — alvo do **Marco 5**);
  2. Sobrecarga de submissão gráfica na CPU (validação de estado OpenGL, compilação/recompilação de variantes de shader no driver, sincronização de contexto único e envios de buffer).

Com o **Marco 4** (batching por estado no N64/DS, `GlPipelineState`, `GlPersistentRingBuffer` via OpenGL 4.4 `glBufferStorage`, cache de localizações de uniformes e contexto GL compartilhado), a sobrecarga por *draw call* em OpenGL já foi drasticamente reduzida no Mesa `radeonsi` (que possui *driver-level threading* `radeonsi_glthread` e baixo overhead comparado ao OpenGL no Windows).

Ainda assim, o OpenGL impõe limites estruturais que o **Vulkan 1.1+** resolve de forma nativa — tanto no desktop (**Linux/Mesa RADV** e **Windows**) quanto no **Android**.

---

## 2. Onde o Vulkan Ajuda de Verdade (i3-8100 + RX 580 + Android)

| Aspecto | OpenGL 3.3 / 4.4 (atual) | Vulkan 1.1+ (proposta futura) | Impacto no i3-8100 + RX 580 |
| :--- | :--- | :--- | :--- |
| **Custo por chamada de desenho** | Driver valida estado implícito (FBO, blend, depth, VAO, texturas) a cada `glDraw*`, mesmo com cache no lado Java. | Estado de pipeline imutável pré-compilado (`VkPipeline`); gravação direta em `VkCommandBuffer`. | Menor uso de CPU na thread de GPU em mapas densos (N64/GC/3DS). |
| **Compilação de shaders sem engasgos** | `glLinkProgram` precisa ocorrer em contexto GL e ainda depende do driver para gerar ISA GCN no primeiro *draw* se não houver binário em cache. | SPIR-V pré-compilado + `VkPipelineCache` em disco + **`VK_EXT_graphics_pipeline_library`** (suportado no Mesa RADV para RX 580) + compilação paralela em thread pool dedicado sem contexto GL. | Elimina virtualmente 100% dos *stutters* de shader na primeira passagem. |
| **Submissão multithread** | Um contexto ativo por thread; contexto compartilhado exige coordenação cuidadosa. | Múltiplos `VkCommandBuffer` graváveis em paralelo (ou 1 thread dedicada de renderização + fila de transferência assíncrona `VK_QUEUE_TRANSFER_BIT` para streaming de texturas). | Aproveita melhor o modelo de 4 núcleos (Marco 5: CPU + GPU + Áudio + UI) sem contenção de contexto. |
| **Troca de texturas e uniformes** | `glBindTexture` + `glUniform*` por lote. | `VkDescriptorSet` / *push constants* (`vkCmdPushConstants`) + *descriptor indexing* (`VK_EXT_descriptor_indexing` no RADV). | Reduz drasticamente o custo por lote em cenas de mundo com dezenas de texturas pequenas (N64 TMEM / Flipper / PICA200). |
| **Cópias de framebuffer (EFB/XFB, VI, DisplayTransfer)** | `glBlitFramebuffer` + PBO assíncrono em anel (funciona bem, mas leitura para CPU exige cuidado com barreiras implícitas). | `vkCmdBlitImage` + `vkCmdCopyImageToBuffer` explícito para buffer mapeado `HOST_VISIBLE | HOST_CACHED` + `VkFence` sem bloqueio. | Controle total de sincronização; zero bloqueios ocultos do driver. |
| **Paridade com Android** | Desktop usa LWJGL OpenGL 3.3 Core; Android ainda depende de renderização por software ou exigiria camada separada OpenGL ES 3.x. | **Vulkan 1.1+** está disponível na maioria dos dispositivos Android modernos (Android 9+/API 28+), permitindo compartilhar shaders SPIR-V e boa parte da arquitetura entre desktop e mobile. | Alto valor estratégico para levar aceleração 3D ao APK Android. |

---

## 3. Avaliação Honesta de Trade-offs e Quando Vale a Pena

É importante ser transparente sobre **custo × benefício**:

1. **No estado atual, a CPU emulada (não o OpenGL) é o maior gargalo:**
   - Enquanto 75–84% do tempo de quadro nos testes de *Ocarina of Time*, *Luigi's Mansion* e *Pokémon X* está em interpretador/RSP/JIT na CPU, trocar OpenGL por Vulkan sozinho **não dobrará o FPS** antes do **Marco 5** (modo de dois núcleos CPU/GPU, *idle skipping* e JIT com *block linking* + invalidação por página).
   - Além disso, no Linux com **Mesa `radeonsi`**, o OpenGL 4.4 com *persistent mapped buffers* + *batching* já é surpreendentemente rápido — o ganho relativo do Vulkan seria ainda maior no **Windows (driver AMD OpenGL)** e em jogos com milhares de *draw calls* distintos por quadro.
2. **Complexidade de engenharia e manutenção em Java/LWJGL:**
   - Vulkan exige gerenciamento explícito de memória (estilo VMA ou alocador por blocos *clean-room*), *render passes* (`VkRenderPass` ou `VK_KHR_dynamic_rendering`), *barriers* de layout de imagem, *descriptor pools* e compilação GLSL → SPIR-V (`lwjgl-shaderc` em tempo de execução ou pré-compilação).
   - O fat JAR desktop cresce alguns MB com `lwjgl-vulkan` e `lwjgl-shaderc` (nativos Linux x64 / Windows x64).
   - A depuração requer `VK_LAYER_KHRONOS_validation` nos testes de desenvolvimento.
3. **Drivers e compatibilidade:**
   - Na **Radeon RX 580 no Linux Mint**, o driver `Mesa RADV` é maduro, suporta Vulkan 1.3, `VK_KHR_dynamic_rendering`, `VK_EXT_graphics_pipeline_library` e `VK_EXT_descriptor_indexing`.
   - Máquinas mais antigas ou ambientes headless sem ICD Vulkan continuam precisando do backend **OpenGL 3.3+** e do **fallback em software** (o backend Vulkan deve ser opcional e com fallback automático).

---

## 4. Arquitetura Proposta (se aprovado)

Para manter a regra de **paridade arquitetural**, **licença MIT (clean-room)** e **zero dependências LWJGL fora de `ui/`**:

1. **Contratos de console inalterados:**
   - `DsGlBackend`, `RdpGlBackend`, `FlipperGlBackend` e `Pica200GlBackend` já abstraem a GPU por console em `nds/`, `n64/`, `gamecube/` e `3ds/`.
   - O backend Vulkan implementaria essas mesmas interfaces (ou interfaces renomeadas para `*HardwareBackend` em uma refatoração leve), permitindo alternar entre **Vulkan**, **OpenGL** e **Software** via `GpuRendererConfig` (e flag `-Dtouemu.gpu.backend=vulkan|opengl|software`).
2. **Reaproveitamento total dos geradores GLSL existentes:**
   - Os geradores limpos do TouEmu (`DsShaderGen`, `RdpShaderGen`, `FlipperShaderGen`, `PicaShaderGen` e `PicaShaderTranslator`) já produzem GLSL estruturado.
   - Com um modo de emissão Vulkan-GLSL (`#version 450`, `layout(binding = ...)` e `layout(push_constant)`), o `lwjgl-shaderc` compila para SPIR-V com cache em disco (`ShaderDiskCache` + `VkPipelineCache`).
3. **Plano incremental sugerido (4 fases, após conclusão dos Marcos 5 e 6):**
   - **Fase V1 — Infraestrutura `ui/vulkan/`:** `VkContext` (instância, escolha de GPU física priorizando discreta como RX 580, fila gráfica + transferência), `VkMemoryAllocator` simples em blocos, `VkStagingRing` mapeado persistentemente, `VkShaderCompiler` (GLSL 450 → SPIR-V + `VkPipelineCache`) e apresentação offscreen/swapchain.
   - **Fase V2 — Prova de conceito no N64 (`N64VulkanBackend`):** validar ganhos reais de CPU/frame-time em *Zelda: Ocarina of Time* comparando diretamente contra `N64GlBackend` no mesmo benchmark de cenas do Marco 1.
   - **Fase V3 — GameCube e 3DS (`GameCubeVulkanBackend`, `N3dsVulkanBackend`):** aproveitar `VK_EXT_graphics_pipeline_library` para TEV/PICA200 sem *stutter* e *push constants* para matrizes/uniformes.
   - **Fase V4 — DS 3D e ponte Android (`VkSurface` via NDK/JNI opcional):** unificar o pipeline 3D para o aplicativo móvel.

---

## 5. Recomendação e Uso do SDK Vulkan Local (`Vulkan/vulkansdk-linux-x86_64-1.4.363.1.tar.xz`)

- **SDK identificado no repositório local:** encontramos `Vulkan/vulkansdk-linux-x86_64-1.4.363.1.tar.xz` (`366 MB`, LunarG Vulkan SDK 1.4.363.1 contendo `glslc`, `glslangValidator`, `spirv-val`, `spirv-opt`, `vulkaninfo`, cabeçalhos C `vulkan/vulkan.h` e `VK_LAYER_KHRONOS_validation`).
  - Adicionamos `/Vulkan/` ao `.gitignore` para evitar enviar o pacote de 366 MB ao Git (acima do limite de 100 MB do GitHub) e garantir que o SDK nunca entre no JAR/instalador final — em produção o driver Mesa RADV (Linux) ou o driver da GPU (Windows/Android) já fornece `libvulkan.so.1` / `vulkan-1.dll`.
  - **Como o SDK local será muito útil quando iniciarmos o backend Vulkan nativo:**
    1. **Caminho JNI nativo C (`touemu_vk` em `core/target/native`, mesmo CMake já usado por `mGBA`/`NES`):** compilar uma ponte C limpa usando os cabeçalhos do SDK (`vulkan/vulkan.h`) para enviar um quadro inteiro de comandos gráficos em 1 chamada JNI (overhead quase zero na CPU i3-8100 e reutilizável direto no Android NDK API 28+);
    2. **Compilação e validação de shaders SPIR-V:** usar `glslc` / `spirv-val` / `spirv-opt` do SDK nos testes automatizados e `VK_LAYER_KHRONOS_validation` no desenvolvimento para garantir zero erros de barreira/memória na RX 580.
- **Sequência recomendada:** concluir o **Marco 6** (perfis de hardware + instaladores `.deb`/`.exe`/APK) e, em seguida, iniciar a **Fase V1 + V2 (N64)** do backend Vulkan nativo usando o SDK local e validando contra o mesmo benchmark do OpenGL 4.4.
